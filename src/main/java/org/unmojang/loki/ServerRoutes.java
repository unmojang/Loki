package org.unmojang.loki;

import org.unmojang.loki.util.Json;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ServerRoutes {
    static final String DISCOVERY = "discovery.minecraftservices.com";
    // TODO: Keep in sync with https://github.com/yushijinhun/authlib-injector/blob/develop/wiki/src/en/yggdrasil-server-technical-specification.md#allowed-domains
    private static final List<String> HOSTS = Arrays.asList(
            "api.mojang.com", "authserver.mojang.com", "sessionserver.mojang.com",
            "api.minecraftservices.com", DISCOVERY, "signaling-afd.franchise.minecraft-services.net",
            "mcoapi.minecraft.net", "pc.realms.minecraft.net", "www.minecraft.net"
    );

    // Paths may contain unescaped templates.
    private static final Pattern URL_PREFIX = Pattern.compile(
            "^(https?|wss?)://([a-z0-9.-]+)(?::([0-9]+))?(?=[/?#]|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern KEY = Pattern.compile(
            "(?:(?:https?|wss?)://)?([^:/]+)(?::([1-9][0-9]{0,4}))?", Pattern.CASE_INSENSITIVE);

    // Keys are lowercase scheme://host:port, host:port or host.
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
        for (String key : routes.keySet()) {
            Object value = routes.opt(key);
            if (validKey(key) && value instanceof String && valid((String) value)) {
                String destination = (String) value;
                String normalized = normalizeKey(key);
                targets.put(normalized, destination.startsWith("//") ? scheme + destination : destination);
                explicit.add(normalized);
            }
        }
    }

    private static boolean validKey(String key) {
        Matcher match = KEY.matcher(key);
        return match.matches() && HOSTS.contains(match.group(1).toLowerCase(Locale.ENGLISH))
                && (match.group(2) == null || Integer.parseInt(match.group(2)) <= 65535);
    }

    private static String normalizeKey(String key) {
        String normalized = key.toLowerCase(Locale.ENGLISH);
        int schemeEnd = normalized.indexOf("://");
        if (schemeEnd < 0 || normalized.lastIndexOf(':') > schemeEnd) return normalized;
        return normalized + ":" + defaultPort(normalized.substring(0, schemeEnd));
    }

    private static String defaultPort(String scheme) {
        return "http".equals(scheme) || "ws".equals(scheme) ? "80" : "443";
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
        return lookup("https", host, null, false);
    }

    boolean isRouted(URL url) {
        return lookup(url.getProtocol(), url.getHost(), url.getPort() < 0 ? null : String.valueOf(url.getPort()), false) != null;
    }

    private String lookup(String scheme, String host, String port, boolean explicitOnly) {
        scheme = scheme.toLowerCase(Locale.ENGLISH);
        host = host.toLowerCase(Locale.ENGLISH);
        port = port == null ? defaultPort(scheme) : port.replaceFirst("^0+(?=.)", "");
        for (String key : new String[] { scheme + "://" + host + ":" + port, host + ":" + port, host }) {
            String target = targets.get(key);
            if (target != null && (!explicitOnly || explicit.contains(key))) return target;
        }
        return null;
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
        return match.find() && lookup(match.group(1), match.group(2), match.group(3), true) != null;
    }

    String rewriteForClient(String url) {
        return rewrite(url, RequestInterceptor.FACTORY_ENABLED);
    }

    String rewrite(String url, boolean deferToFactory) {
        if (!url.regionMatches(true, 0, "http", 0, 4) && !url.regionMatches(true, 0, "ws", 0, 2)) return url;
        Matcher match = URL_PREFIX.matcher(url);
        if (!match.find()) return url;
        String host = match.group(2).toLowerCase(Locale.ENGLISH);
        String scheme = match.group(1).toLowerCase(Locale.ENGLISH);
        boolean webSocket = scheme.startsWith("ws");
        String target = lookup(scheme, host, match.group(3), webSocket);
        if (target == null || target.length() == 0) return url;
        String suffix = url.substring(match.end());
        if (deferToFactory && !webSocket) {
            if (DISCOVERY.equals(host) && (suffix.equals(Discovery.PATH) || suffix.startsWith(Discovery.PATH + "?"))) return url;
            // Defer overlapping routes so the factory applies exactly one mapping.
            Matcher destination = URL_PREFIX.matcher(target);
            if (destination.find() && lookup(destination.group(1), destination.group(2), destination.group(3), false) != null) return url;
        }
        if (webSocket) target = scheme + ":" + target.substring(target.indexOf("//"));
        else target = LokiUtil.normalizeUrl(target);
        while (target.endsWith("/")) target = target.substring(0, target.length() - 1);
        return target + suffix;
    }
}
