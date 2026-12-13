package org.unmojang.loki;

import org.unmojang.loki.hooks.Hooks;
import org.unmojang.loki.util.HttpUtil;
import org.unmojang.loki.util.Json;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;

public final class Discovery {
    static final String PATH = "/minecraft/client";

    public static String getJson(String query) {
        ServerRoutes routes = RequestInterceptor.routes;
        String upstream = routes.base(ServerRoutes.DISCOVERY);
        Json.JSONObject live = new Json.JSONObject();
        if (upstream != null && !Hooks.OFFLINE_MODE) {
            try {
                live = fetch(upstream + PATH + (query == null ? "" : "?" + query));
            } catch (Exception e) {
                Loki.log.warn("Failed to fetch discovery, using bundled endpoints", e);
            }
        }
        merge(template(), live, routes);
        return live.toString();
    }

    private static Json.JSONObject fetch(String url) throws IOException {
        URL target = new URL(url);
        HttpURLConnection conn = RequestInterceptor.openWithParent(target, Hooks.DEFAULT_HANDLERS.get(target.getProtocol()));
        try {
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) throw new IOException("Discovery returned HTTP " + status);
            return new Json.JSONObject(HttpUtil.readStream(conn.getInputStream()));
        } finally {
            conn.disconnect();
        }
    }

    private static void merge(Json.JSONObject defaults, Json.JSONObject live, ServerRoutes routes) {
        for (String key : defaults.keySet()) {
            Object fallback = defaults.opt(key);
            if (!fallback.getClass().isInstance(live.opt(key))) live.put(key, fallback);
        }
        for (String key : live.keySet()) {
            Object value = live.opt(key);
            Object fallback = defaults.opt(key);
            if (value instanceof Json.JSONObject) {
                Json.JSONObject child = defaults.optJSONObject(key);
                merge(child == null ? new Json.JSONObject() : child, (Json.JSONObject) value, routes);
            } else if ("uri".equals(key) && value instanceof String) {
                // Explicit routes take precedence over live discovery.
                String uri = (String) value;
                if (fallback instanceof String && routes.hasExplicitRoute((String) fallback)) uri = (String) fallback;
                live.put(key, routes.rewriteForClient(uri));
            } else if ("validUris".equals(key) && value instanceof Json.JSONArray) {
                Json.JSONArray uris = (Json.JSONArray) value;
                for (int i = 0; i < uris.length(); i++) {
                    Object uri = uris.opt(i);
                    if (uri instanceof String) uris.put(i, routes.rewriteForClient((String) uri));
                }
            }
        }
    }

    private static Json.JSONObject template() {
        String session = "https://sessionserver.mojang.com";
        String services = "https://api.minecraftservices.com";
        String signalingHost = "https://signaling-afd.franchise.minecraft-services.net";

        Json.JSONObject authentication = newEndpoints();
        putEndpoint(authentication, "getPublicKeys", services + "/publickeys", null);

        Json.JSONObject sessionEp = newEndpoints();
        putEndpoint(sessionEp, "join", session + "/session/minecraft/join", null);
        putEndpoint(sessionEp, "verify", session + "/session/minecraft/hasJoined", null);
        putEndpoint(sessionEp, "getProfileById", session + "/session/minecraft/profile/{profileId}", null);

        Json.JSONObject player = newEndpoints();
        putEndpoint(player, "getCertificates", services + "/player/certificates", null);
        putEndpoint(player, "getBlocklist", services + "/privacy/blocklist", null);
        putEndpoint(player, "getAttributes", services + "/player/attributes", null);
        putEndpoint(player, "updateAttributes", services + "/player/attributes", null);
        putEndpoint(player, "sendReport", services + "/player/report", null);
        putEndpoint(player, "getFriends", services + "/friends", null);
        putEndpoint(player, "updateFriends", services + "/friends", null);
        putEndpoint(player, "updatePresence", services + "/presence", null);

        Json.JSONArray textureUris = new Json.JSONArray();
        textureUris.put("http://textures.minecraft.net/texture/{textureId}");
        textureUris.put("https://textures.minecraft.net/texture/{textureId}");
        Json.JSONObject profiles = newEndpoints();
        putEndpoint(profiles, "getByName", services + "/minecraft/profile/lookup/name/{name}", null);
        putEndpoint(profiles, "getManyByName", services + "/minecraft/profile/lookup/bulk/byname", null);
        putEndpoint(profiles, "getTexture", "http://textures.minecraft.net/texture/{textureId}", textureUris);

        Json.JSONObject telemetry = newEndpoints();
        putEndpoint(telemetry, "sendEvents", services + "/eventlog/v1/events", null);

        Json.JSONObject signaling = newEndpoints();
        putEndpoint(signaling, "getConfiguration", signalingHost + "/api/v1.0/configuration/java", null);
        putEndpoint(signaling, "connect", "{signalingUri}/ws/v1.0/messaging/connect/java", null);

        Json.JSONObject discovery = new Json.JSONObject();
        discovery.put("product", "minecraft");
        discovery.put("authentication", authentication);
        discovery.put("session", sessionEp);
        discovery.put("player", player);
        discovery.put("profiles", profiles);
        discovery.put("telemetry", telemetry);
        discovery.put("signaling", signaling);

        Json.JSONObject root = new Json.JSONObject();
        root.put("environment", "PROD");
        root.put("product", "minecraft");
        root.put("discovery", discovery);
        return root;
    }

    private static Json.JSONObject newEndpoints() {
        Json.JSONObject holder = new Json.JSONObject();
        holder.put("endpoints", new Json.JSONObject());
        return holder;
    }

    private static void putEndpoint(Json.JSONObject holder, String key, String uri, Json.JSONArray validUris) {
        Json.JSONObject endpoint = new Json.JSONObject();
        endpoint.put("uri", uri);
        if (validUris != null) endpoint.put("validUris", validUris);
        holder.getJSONObject("endpoints").put(key, endpoint);
    }
}
