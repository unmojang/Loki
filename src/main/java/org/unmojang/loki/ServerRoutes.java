package org.unmojang.loki;

import org.unmojang.loki.util.Json;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ServerRoutes {
    static final String DISCOVERY = "discovery.minecraftservices.com";
    // TODO: Keep in sync with https://github.com/yushijinhun/authlib-injector/blob/develop/wiki/src/en/yggdrasil-server-technical-specification.md#allowed-domains
    private static final String[] HOSTS = {
            "api.mojang.com", "authserver.mojang.com", "sessionserver.mojang.com",
            "api.minecraftservices.com", DISCOVERY, "signaling-afd.franchise.minecraft-services.net",
            "mcoapi.minecraft.net", "pc.realms.minecraft.net", "www.minecraft.net"
    };

    // Paths may contain unescaped templates.
    private static final Pattern URL_PREFIX = Pattern.compile(
            "^(https?|wss)://([a-z0-9.-]+)(?::[0-9]+)?(?=[/?#]|$)", Pattern.CASE_INSENSITIVE);

    private final Map<String, String> targets;
    private final Set<String> explicit = new HashSet<String>();

    ServerRoutes(Map<String, String> targets) {
        this.targets = targets;
    }

    ServerRoutes(String root, Json.JSONObject routes) {
        targets = new HashMap<String, String>();
        targets.put("api.mojang.com", root + "/api");
        targets.put("authserver.mojang.com", root + "/authserver");
        targets.put("sessionserver.mojang.com", root + "/sessionserver");
        targets.put("api.minecraftservices.com", root + "/minecraftservices");

        if (routes == null) return;
        String scheme = root.substring(0, root.indexOf(':') + 1);
        for (String host : HOSTS) {
            Object value = routes.opt(host);
            if (value instanceof String && valid((String) value)) {
                String destination = (String) value;
                targets.put(host, destination.startsWith("//") ? scheme + destination : destination);
                explicit.add(host);
            }
        }
    }

    private static boolean valid(String value) {
        if (value.endsWith("/")) return false;
        try {
            URI uri = new URI(value).parseServerAuthority();
            String protocol = uri.getScheme();
            return (protocol == null || "http".equalsIgnoreCase(protocol) || "https".equalsIgnoreCase(protocol))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null && !uri.getRawAuthority().endsWith(":")
                    && uri.getPort() != 0 && uri.getPort() <= 65535;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    String base(String host) {
        return targets.get(host);
    }

    void install() {
        RequestInterceptor.routes = this;
        String account = rewriteForClient("https://api.mojang.com");
        String session = rewriteForClient("https://sessionserver.mojang.com");
        System.setProperty("minecraft.api.env", "custom");
        System.setProperty("minecraft.api.account.host", account);
        System.setProperty("minecraft.api.profiles.host", account);
        System.setProperty("minecraft.api.auth.host", rewriteForClient("https://authserver.mojang.com"));
        System.setProperty("minecraft.api.session.host", session);
        System.setProperty("minecraft.api.services.host", rewriteForClient("https://api.minecraftservices.com"));
        System.setProperty("mojang.sessionserver", session + "/session/minecraft/hasJoined");
    }

    boolean hasDestinationHost(String host) {
        for (String target : targets.values()) {
            try {
                if (host.equalsIgnoreCase(new URI(LokiUtil.normalizeUrl(target)).getHost())) return true;
            } catch (URISyntaxException ignored) {}
        }
        return false;
    }

    boolean hasExplicitRoute(String url) {
        Matcher match = URL_PREFIX.matcher(url);
        return match.find() && explicit.contains(match.group(2).toLowerCase(Locale.ENGLISH));
    }

    String rewriteForClient(String url) {
        return rewrite(url, RequestInterceptor.FACTORY_ENABLED);
    }

    String rewrite(String url, boolean deferToFactory) {
        if (!url.regionMatches(true, 0, "http", 0, 4) && !url.regionMatches(true, 0, "wss", 0, 3)) return url;
        Matcher match = URL_PREFIX.matcher(url);
        if (!match.find()) return url;
        String host = match.group(2).toLowerCase(Locale.ENGLISH);
        boolean wss = "wss".equalsIgnoreCase(match.group(1));
        if (wss && !explicit.contains(host)) return url;
        String target = base(host);
        if (target == null || target.length() == 0) return url;
        String suffix = url.substring(match.end());
        if (deferToFactory && !wss) {
            if (DISCOVERY.equals(host) && (suffix.equals(Discovery.PATH) || suffix.startsWith(Discovery.PATH + "?"))) return url;
            // Defer overlapping routes so the factory applies exactly one mapping.
            Matcher destination = URL_PREFIX.matcher(target);
            if (destination.find()) {
                String nextHost = destination.group(2).toLowerCase(Locale.ENGLISH);
                if (targets.containsKey(nextHost)) return url;
            }
        }
        if (wss) target = "wss:" + target.substring(target.indexOf("//"));
        else target = LokiUtil.normalizeUrl(target);
        while (target.endsWith("/")) target = target.substring(0, target.length() - 1);
        return target + suffix;
    }
}
