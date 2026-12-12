package cn.holmes.rpt.server.session;

import cn.holmes.rpt.base.mux.ChannelBuffer;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Server;
import cn.holmes.rpt.server.cache.TrafficStatsCache;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;

import java.util.Map;
import java.util.Set;

/**
 * 服务端外部连接会话生命周期与背压公共操作。
 */
public final class ServerSessions {

    private ServerSessions() {
    }

    public static void drainBuffer(Channel localChannel) {
        ChannelBuffer buffer = localChannel.attr(Server.BUFFER).get();
        if (buffer != null) {
            buffer.drain();
        }
    }

    public static void releaseBuffer(Channel localChannel) {
        ChannelBuffer buffer = localChannel.attr(Server.BUFFER).getAndSet(null);
        if (buffer != null) {
            buffer.release();
        }
        localChannel.attr(Server.PAUSED).set(null);
    }

    public static void unbind(Channel localChannel, Channel serverChannel, String sessionId) {
        if (serverChannel != null && sessionId != null) {
            Map<String, Channel> channelMap = serverChannel.attr(Server.CHANNELS).get();
            if (channelMap != null) {
                channelMap.remove(sessionId, localChannel);
            }
        }
        Channel tunnel = localChannel.attr(Server.PROXY).getAndSet(null);
        if (tunnel != null && tunnel.isActive() && serverChannel != null && sessionId != null) {
            String serverId = serverChannel.id().asLongText();
            Set<String> streamSet = tunnel.attr(Server.STREAM_SET).get();
            if (streamSet != null && streamSet.remove(sessionId)) {
                TrafficStatsCache.onSessionClose(serverId, localChannel.attr(Server.RULE_KEY).get());
            }
            Meta meta = new Meta().setChannelId(sessionId).setServerId(serverId);
            tunnel.writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, meta, Unpooled.EMPTY_BUFFER));
        }
    }

    public static void resumeReadIfAllowed(Channel localChannel, Channel tunnel) {
        if (!Boolean.TRUE.equals(localChannel.attr(Server.PAUSED).get()) && (tunnel == null || tunnel.isWritable())) {
            localChannel.config().setAutoRead(true);
        }
    }
}
