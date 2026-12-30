package cn.holmes.rpt.server.cache;

import cn.holmes.rpt.base.utils.StringUtils;
import io.netty.channel.Channel;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class ServerChannelCache {

    /**
     * domain --> serverChannel 全局
     */
    private static final Map<String, Channel> SERVER_DOMAIN_CHANNEL_MAP = new ConcurrentHashMap<>();

    private static final Map<String, String> SERVER_DOMAIN_TOKEN = new ConcurrentHashMap<>();

    private static final Map<String, Channel> SERVER_CHANNEL_MAP = new ConcurrentHashMap<>();

    public static Map<String, Channel> getServerDomainChannelMap() {
        return SERVER_DOMAIN_CHANNEL_MAP;
    }

    public static Map<String, String> getServerDomainToken() {
        return SERVER_DOMAIN_TOKEN;
    }

    public static Map<String, Channel> getServerChannelMap() {
        return SERVER_CHANNEL_MAP;
    }

    /**
     * 在域名桶锁内原子绑定通道与可选 AuthGuard token，避免并发解绑/重绑导致新域名 token 被误删。
     */
    public static boolean bindDomain(String domain, Channel serverChannel, String token) {
        boolean[] bound = {false};
        SERVER_DOMAIN_CHANNEL_MAP.compute(domain, (key, existing) -> {
            if (existing != null) {
                return existing;
            }
            if (StringUtils.hasText(token)) {
                SERVER_DOMAIN_TOKEN.put(key, token);
            } else {
                SERVER_DOMAIN_TOKEN.remove(key);
            }
            bound[0] = true;
            return serverChannel;
        });
        return bound[0];
    }

    public static void remove(List<String> domainList, Channel expectedChannel) {
        if (domainList == null) {
            return;
        }
        for (String domain : domainList) {
            SERVER_DOMAIN_CHANNEL_MAP.computeIfPresent(domain, (key, channel) -> {
                if (channel != expectedChannel) {
                    return channel;
                }
                SERVER_DOMAIN_TOKEN.remove(key);
                return null;
            });
        }
    }
}
