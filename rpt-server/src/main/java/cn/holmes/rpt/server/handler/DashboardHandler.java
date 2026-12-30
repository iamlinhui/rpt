package cn.holmes.rpt.server.handler;

import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ServerConfig;
import cn.holmes.rpt.base.serialize.json.JacksonUtil;
import cn.holmes.rpt.base.utils.Attributes.Server;
import cn.holmes.rpt.base.utils.TransportFactory;
import cn.holmes.rpt.server.cache.ServerChannelCache;
import cn.holmes.rpt.server.cache.TrafficStatsCache;
import cn.holmes.rpt.server.cache.TrafficStatsCache.ClientSnapshot;
import cn.holmes.rpt.server.cache.TrafficStatsCache.GlobalSnapshot;
import cn.holmes.rpt.server.cache.TrafficStatsCache.RuleSnapshot;
import cn.holmes.rpt.server.utils.AuthGuard;
import cn.holmes.rpt.server.utils.FullHttpHelper;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.*;
import io.netty.handler.timeout.IdleStateEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.text.SimpleDateFormat;
import java.util.*;

/**
 * Dashboard HTTP API + 静态页面处理器
 */
public class DashboardHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final Logger logger = LoggerFactory.getLogger(DashboardHandler.class);

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) throws Exception {
        ServerConfig config = ConfigHolder.getServerConfig();
        if (config != null) {
            String user = config.getDashboardUser();
            String pass = config.getDashboardPassword();
            if (user != null && !user.isEmpty()) {
                if (!AuthGuard.authenticate(ctx, req, user + ":" + (pass != null ? pass : ""))) {
                    return;
                }
            }
        }

        String path = new QueryStringDecoder(req.uri()).path();
        HttpMethod method = req.method();

        if (method == HttpMethod.GET && "/api/overview".equals(path)) {
            handleOverview(ctx, req);
        } else if (method == HttpMethod.DELETE && path.startsWith("/api/clients/")) {
            handleKick(ctx, req, path.substring("/api/clients/".length()));
        } else if (method == HttpMethod.GET && "/favicon.ico".equals(path)) {
            serveFavicon(ctx, req);
        } else if (method == HttpMethod.GET && !path.startsWith("/api/")) {
            serveDashboard(ctx, req);
        } else {
            sendJson(ctx, req, HttpResponseStatus.NOT_FOUND, Collections.singletonMap("error", "Not Found"));
        }
    }

    private void handleOverview(ChannelHandlerContext ctx, FullHttpRequest req) throws Exception {
        ServerConfig config = ConfigHolder.getServerConfig();
        long now = System.currentTimeMillis();
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");

        List<Map<String, Object>> clients = new ArrayList<>();
        List<Map<String, Object>> rules = new ArrayList<>();
        int totalTunnels = 0;
        long activeSessions = 0;

        for (Map.Entry<String, Channel> entry : ServerChannelCache.getServerChannelMap().entrySet()) {
            String serverId = entry.getKey();
            Channel ch = entry.getValue();
            if (ch == null || !ch.isActive()) {
                continue;
            }
            String clientKey = Optional.ofNullable(ch.attr(Server.CLIENT_KEY).get()).orElse("");
            Long connectTimeMs = ch.attr(Server.CONNECT_TIME).get();
            long clientUptimeMs = connectTimeMs != null ? Math.max(0L, now - connectTimeMs) : 0L;

            ClientSnapshot snap = TrafficStatsCache.clientSnapshot(serverId);
            activeSessions += snap.activeSessions;

            List<Map<String, Object>> tunnelsList = new ArrayList<>();
            Set<Channel> tunnelSet = ch.attr(Server.TUNNEL_SET).get();
            if (tunnelSet != null) {
                for (Channel tunnel : tunnelSet) {
                    if (tunnel == null || !tunnel.isActive()) {
                        continue;
                    }
                    Set<String> streamSet = tunnel.attr(Server.STREAM_SET).get();
                    Map<String, Object> tItem = new LinkedHashMap<>();
                    tItem.put("id", tunnel.id().asShortText());
                    tItem.put("remoteAddress", tunnel.remoteAddress() != null ? tunnel.remoteAddress().toString() : "");
                    tItem.put("streams", streamSet != null ? streamSet.size() : 0);
                    tItem.put("writable", tunnel.isWritable());
                    tunnelsList.add(tItem);
                }
            }
            tunnelsList.sort((a, b) -> {
                int cmp = Integer.compare(((Number) b.get("streams")).intValue(), ((Number) a.get("streams")).intValue());
                return cmp != 0 ? cmp : String.valueOf(a.get("id")).compareTo(String.valueOf(b.get("id")));
            });
            totalTunnels += tunnelsList.size();

            Map<String, Object> client = new LinkedHashMap<>();
            client.put("channelId", serverId);
            client.put("clientKey", clientKey);
            client.put("remoteAddress", ch.remoteAddress() != null ? ch.remoteAddress().toString() : "");
            client.put("connectTime", connectTimeMs != null ? sdf.format(new Date(connectTimeMs)) : "");
            client.put("connectTimeMs", connectTimeMs != null ? connectTimeMs : 0L);
            client.put("uptimeMs", clientUptimeMs);
            client.put("ruleCount", snap.rules.size());
            client.put("activeSessions", snap.activeSessions);
            client.put("totalSessions", snap.totalSessions);
            client.put("bytesIn", snap.bytesIn);
            client.put("bytesOut", snap.bytesOut);
            client.put("speedIn", snap.speedIn);
            client.put("speedOut", snap.speedOut);
            client.put("tunnels", tunnelsList);
            clients.add(client);

            for (RuleSnapshot rule : snap.rules) {
                Map<String, Object> rItem = new LinkedHashMap<>();
                rItem.put("ruleKey", rule.ruleKey);
                rItem.put("proxyType", rule.proxyType.name());
                rItem.put("target", rule.target);
                rItem.put("remotePort", rule.remotePort);
                rItem.put("domain", rule.domain);
                rItem.put("description", rule.description);
                rItem.put("authEnabled", rule.authEnabled);
                rItem.put("clientId", serverId);
                rItem.put("clientKey", clientKey);
                rItem.put("activeSessions", rule.activeSessions);
                rItem.put("totalSessions", rule.totalSessions);
                rItem.put("bytesIn", rule.bytesIn);
                rItem.put("bytesOut", rule.bytesOut);
                rItem.put("speedIn", rule.speedIn);
                rItem.put("speedOut", rule.speedOut);
                rules.add(rItem);
            }
        }

        clients.sort((a, b) -> Long.compare(((Number) b.get("connectTimeMs")).longValue(), ((Number) a.get("connectTimeMs")).longValue()));
        rules.sort((a, b) -> {
            long spA = ((Number) a.get("speedIn")).longValue() + ((Number) a.get("speedOut")).longValue();
            long spB = ((Number) b.get("speedIn")).longValue() + ((Number) b.get("speedOut")).longValue();
            int cmp = Long.compare(spB, spA);
            if (cmp != 0) {
                return cmp;
            }
            long trA = ((Number) a.get("bytesIn")).longValue() + ((Number) a.get("bytesOut")).longValue();
            long trB = ((Number) b.get("bytesIn")).longValue() + ((Number) b.get("bytesOut")).longValue();
            cmp = Long.compare(trB, trA);
            if (cmp != 0) {
                return cmp;
            }
            return String.valueOf(a.get("ruleKey")).compareTo(String.valueOf(b.get("ruleKey")));
        });

        GlobalSnapshot g = TrafficStatsCache.globalSnapshot();
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("uptimeMs", g.uptimeMs);
        server.put("uptimeText", formatDuration(g.uptimeMs));
        server.put("transport", TransportFactory.isEpoll() ? "epoll" : "nio");
        server.put("serverPort", config != null ? config.getServerPort() : 0);
        server.put("httpPort", config != null ? config.getHttpPort() : 0);
        server.put("dashboardPort", config != null ? config.getDashboardPort() : 0);
        server.put("onlineClients", clients.size());
        server.put("totalTunnels", totalTunnels);
        server.put("totalRules", rules.size());
        server.put("activeSessions", activeSessions);
        server.put("totalSessions", g.totalSessions);
        server.put("bytesIn", g.bytesIn);
        server.put("bytesOut", g.bytesOut);
        server.put("speedIn", g.speedIn);
        server.put("speedOut", g.speedOut);
        server.put("connectFailures", g.connectFailures);
        server.put("backpressureEvents", g.backpressureEvents);
        server.put("authFailures", g.authFailures);

        Map<String, Object> overview = new LinkedHashMap<>();
        overview.put("server", server);
        overview.put("history", g.history);
        overview.put("rules", rules);
        overview.put("clients", clients);
        sendJson(ctx, req, HttpResponseStatus.OK, overview);
    }

    private void handleKick(ChannelHandlerContext ctx, FullHttpRequest req, String channelId) throws Exception {
        Channel ch = ServerChannelCache.getServerChannelMap().get(channelId);
        Map<String, Object> result = new LinkedHashMap<>();
        if (ch != null && ch.isActive()) {
            ch.close();
            result.put("success", true);
            result.put("message", "Client disconnected");
        } else {
            result.put("success", false);
            result.put("message", "Client not found or already disconnected");
        }
        sendJson(ctx, req, HttpResponseStatus.OK, result);
    }

    private void serveDashboard(ChannelHandlerContext ctx, FullHttpRequest req) {
        byte[] bytes = FullHttpHelper.loadResource("static/dashboard.html");
        FullHttpResponse resp = FullHttpHelper.buildResponse(ctx, HttpResponseStatus.OK, bytes);
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/html; charset=UTF-8");
        FullHttpHelper.writeKeepAlive(ctx, req, resp);
    }

    private void serveFavicon(ChannelHandlerContext ctx, FullHttpRequest req) {
        byte[] bytes = FullHttpHelper.loadResource("static/favicon.ico");
        FullHttpResponse resp = FullHttpHelper.buildResponse(ctx, HttpResponseStatus.OK, bytes);
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "image/x-icon");
        resp.headers().set(HttpHeaderNames.CACHE_CONTROL, "max-age=86400");
        FullHttpHelper.writeKeepAlive(ctx, req, resp);
    }

    private void sendJson(ChannelHandlerContext ctx, FullHttpRequest req, HttpResponseStatus status, Object data) throws Exception {
        byte[] json = JacksonUtil.getJsonMapper().writeValueAsBytes(data);
        FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(json));
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8");
        resp.headers().set(HttpHeaderNames.CONTENT_LENGTH, json.length);
        FullHttpHelper.writeKeepAlive(ctx, req, resp);
    }

    private static String formatDuration(long millis) {
        long seconds = Math.max(0L, millis / 1000);
        long days = seconds / 86400;
        long hours = (seconds % 86400) / 3600;
        long minutes = (seconds % 3600) / 60;
        if (days > 0) {
            return String.format("%dd %dh %dm", days, hours, minutes);
        }
        if (hours > 0) {
            return String.format("%dh %dm", hours, minutes);
        }
        return String.format("%dm", minutes);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            ctx.close();
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        logger.debug("[dashboard] connection error: {}", cause.getMessage());
        ctx.close();
    }
}
