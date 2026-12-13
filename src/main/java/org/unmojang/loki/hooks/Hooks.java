package org.unmojang.loki.hooks;

import org.unmojang.loki.util.HttpUtil;
import org.unmojang.loki.util.Json;
import org.unmojang.loki.util.UuidBatcher;
import org.unmojang.loki.util.logger.NilLogger;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

@SuppressWarnings({"unused", "CallToPrintStackTrace"})
public class Hooks {
    public static boolean OFFLINE_MODE = false;
    public static final Map<String, URLStreamHandler> DEFAULT_HANDLERS = new ConcurrentHashMap<String, URLStreamHandler>();

    private static final NilLogger log = NilLogger.get("Loki");
    private static final int UUID_CACHE_MAX = 256;
    private static final Map<String, String> nameToUUIDCache = uuidCache();
    private static final Map<String, TextureEntry> uuidToTexturesCache = uuidCache();
    private static final long TEXTURE_CACHE_TTL_MS = 300000L; // 5 minutes
    private static volatile long textureRateLimitUntil = 0L;
    private static volatile WeakReference<Object> lanHost = new WeakReference<Object>(null);

    private static final int NEGATIVE_CACHE_MAX = 512;
    private static final Map<String, Long> negativeLookupCache = Collections.synchronizedMap(
            new LinkedHashMap<String, Long>(16, 0.75f) {
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > NEGATIVE_CACHE_MAX;
                }
            });
    private static final long NEGATIVE_CACHE_TTL_MS = 60000L;
    private static final ConcurrentHashMap<String, Boolean> pendingLookups = new ConcurrentHashMap<String, Boolean>();
    private static final ExecutorService TEXTURE_FETCH_POOL = Executors.newFixedThreadPool(4, new ThreadFactory() {
        private final AtomicInteger threadId = new AtomicInteger(1);
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "Loki-TextureFetch-" + threadId.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    });

    private static final HttpUtil.ConnectionFactory ACCOUNT_API = new HttpUtil.ConnectionFactory() {
        public HttpURLConnection open(String pathSuffix) throws Exception {
            String base = System.getProperty("minecraft.api.account.host", "https://api.mojang.com");
            return (HttpURLConnection) new URL(base + pathSuffix).openConnection();
        }
    };

    private static final UuidBatcher uuidBatcher = new UuidBatcher("Loki-Uuid", new UuidBatcher.Resolver() {
        public Map<String, String> batchLookup(List<String> usernames) throws Exception {
            return HttpUtil.batchLookupUUIDs(ACCOUNT_API, usernames);
        }
        public String singleLookup(String username) throws Exception {
            return HttpUtil.singleLookupUUID(ACCOUNT_API, username);
        }
    });

    public static Object constantSupplier(final Object value) {
        try {
            Class<?> supplier = Class.forName("java.util.function.Supplier");
            return Proxy.newProxyInstance(Hooks.class.getClassLoader(), new Class<?>[]{supplier},
                    new InvocationHandler() {
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String name = method.getName();
                            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                            if ("equals".equals(name)) return proxy == args[0];
                            if ("toString".equals(name)) return "ConstantSupplier(" + value + ")";
                            return value; // Supplier.get()
                        }
                    });
        } catch (ClassNotFoundException e) {
            throw new RuntimeException("java.util.function.Supplier unavailable", e);
        }
    }

    public static Object buildServicesKeySet(final ClassLoader cl) {
        try {
            Class<?> keyInfoClass = Class.forName("com.mojang.authlib.services.ServicesKeyInfo", false, cl);
            final Object keyInfo = Proxy.newProxyInstance(cl, new Class<?>[]{keyInfoClass},
                    new InvocationHandler() {
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String name = method.getName();
                            if ("validateProperty".equals(name)) return Boolean.TRUE;
                            if ("signature".equals(name)) return servicesKeySignature();
                            if ("keyBitCount".equals(name) || "signatureBitCount".equals(name)) return 4096;
                            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                            if ("equals".equals(name)) return proxy == args[0];
                            if ("toString".equals(name)) return "LokiServicesKeyInfo";
                            return null;
                        }
                    });
            final List<Object> keys = Collections.singletonList(keyInfo);

            Class<?> keySetClass = Class.forName("com.mojang.authlib.services.ServicesKeySet", false, cl);
            return Proxy.newProxyInstance(cl, new Class<?>[]{keySetClass},
                    new InvocationHandler() {
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String name = method.getName();
                            if ("keys".equals(name)) return keys;
                            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                            if ("equals".equals(name)) return proxy == args[0];
                            if ("toString".equals(name)) return "LokiServicesKeySet";
                            return Collections.emptyList();
                        }
                    });
        } catch (Exception e) {
            throw new RuntimeException("Failed to build Loki ServicesKeySet", e);
        }
    }

    private static Signature servicesKeySignature() {
        // Dummy unless Loki.verify_signatures; null owner, as 26.3+ authlib bundles no Mojang key
        return ProfileKeys.certificateSignature(null);
    }

    // thanks yushijinhun!
    // https://github.com/yushijinhun/authlib-injector/blob/aff141877cccaec8c5ffe7a542efa139cc64bcde/src/main/java/moe/yushi/authlibinjector/transform/support/ConcatenateURLTransformUnit.java
    // https://github.com/yushijinhun/authlib-injector/issues/126
    public static URL concatenateURL(URL url, String query) {
        try {
            if (url.getQuery() != null && url.getQuery().length() != 0) {
                return new URL(url.getProtocol(), url.getHost(), url.getPort(), url.getFile() + "&" + query);
            } else {
                return new URL(url.getProtocol(), url.getHost(), url.getPort(), url.getFile() + "?" + query);
            }
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException("Could not concatenate given URL with GET arguments!", e);
        }
    }

    public static String[] transformMainArgs(String[] args, String serverName) {
        for (int i = 0; i < args.length; i++) {
            if (i + 1 >= args.length) break;
            if ("--userType".equals(args[i]) && "mojang".equals(args[i + 1])) {
                args[i + 1] = "msa";
                log.info("Setting accountType to msa");
            }
            if ("--versionType".equals(args[i]) && serverName.length() != 0) {
                log.info("Setting versionType to server name: " + serverName);
                args[i + 1] = serverName;
            }
        }
        return args;
    }

    public static String transformProfileJson(String json) {
        try {
            Json.JSONObject profileObj = new Json.JSONObject(json);
            Json.JSONArray properties = profileObj.getJSONArray("properties");

            Iterator<Object> iter = properties.iterator();
            while (iter.hasNext()) {
                Object elem = iter.next();
                if (elem instanceof Json.JSONObject) {
                    String name = ((Json.JSONObject) elem).getString("name");
                    if (!"textures".equals(name)) {
                        iter.remove();
                    }
                }
            }

            return profileObj.toString();
        } catch (Exception e) {
            return json;
        }
    }

    // thanks yushijinhun!
    // https://github.com/yushijinhun/authlib-injector/blob/6425a2745264593da7e35896d12c6ea23638d679/src/main/java/moe/yushi/authlibinjector/transform/support/YggdrasilKeyTransformUnit.java#L116-L166
    public static Signature createDummySignature() {
        Signature sig = new Signature("dummy") {
            @Override
            protected boolean engineVerify(byte[] sigBytes) { return true; }
            @Override
            protected void engineUpdate(byte[] b, int off, int len) {}
            @Override
            protected void engineUpdate(byte b) {}
            @Override
            protected byte[] engineSign() { throw new UnsupportedOperationException(); }
            @Override @Deprecated
            protected void engineSetParameter(String param, Object value) {}
            @Override
            protected void engineInitVerify(PublicKey publicKey) {}
            @Override
            protected void engineInitSign(PrivateKey privateKey) { throw new UnsupportedOperationException(); }
            @Override @Deprecated
            protected Object engineGetParameter(String param) { return null; }
        };
        try { sig.initVerify((PublicKey)null); } catch (InvalidKeyException e) { throw new RuntimeException(e); }
        return sig;
    }


    public static String getMpPass(Object applet) {
        if (applet == null) return null;
        String mppass = null;
        try {
            Class<?> appletClass = Class.forName("java.applet.Applet");
            if (!appletClass.isInstance(applet)) return null;
            Method getParameter = appletClass.getMethod("getParameter", String.class);

            // original mppass; returned if we are unable to fetch
            mppass = (String) getParameter.invoke(applet, new Object[] { "mppass" });

            String sessionId = (String) getParameter.invoke(applet, new Object[] { "session" });
            if (sessionId == null) sessionId = (String) getParameter.invoke(applet, new Object[] { "sessionid" });
            String ip = (String) getParameter.invoke(applet, new Object[] { "server" });
            String port = (String) getParameter.invoke(applet, new Object[] { "port" });
            if (sessionId == null || ip == null || port == null)
                return mppass; // singleplayer?

            String accessToken;
            if (!sessionId.contains(":") && !sessionId.contains("%3A")) { // maybe it can be in the raw format here too?
                accessToken = sessionId;
            } else {
                String[] parts = sessionId.split(sessionId.contains(":") ? ":" : "%3A");
                if (parts.length < 3 || parts[1].length() == 0 || parts[2].length() == 0) {
                    log.error("could not parse session ID: " + sessionId);
                    return mppass;
                }

                accessToken = parts[1];
            }

            // Skip getting the mppass if we're offline
            if (OFFLINE_MODE) return mppass;

            URL url = new URL(System.getProperty("minecraft.api.session.host", "https://sessionserver.mojang.com")
                    + "/mppass?ip=" + URLEncoder.encode(ip, "UTF-8")
                    + "&port=" + port);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("Authorization", "Bearer " + accessToken);
            if (conn.getResponseCode() != 200) return mppass;
            mppass = HttpUtil.readStream(conn.getInputStream());
        } catch (Exception ignored) {}
        log.debug("Fetched MpPass: " + mppass);
        return mppass;
    }

    public static void injectMCOSELanServerJvmArgs(List<String> command) {
        command.addAll(Arrays.asList(LauncherHooks.getLokiJVMArgs()));
    }

    private static <V> Map<String, V> uuidCache() {
        return Collections.synchronizedMap(new LinkedHashMap<String, V>(16, 0.75f, true) {
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > UUID_CACHE_MAX;
            }
        });
    }

    private static final class TextureEntry {
        final String[] data;
        final long expiry;
        TextureEntry(String[] data) {
            this.data = data;
            expiry = System.currentTimeMillis() + (data == null ? NEGATIVE_CACHE_TTL_MS : TEXTURE_CACHE_TTL_MS);
        }
    }

    private static TextureEntry cachedTextures(String uuid) {
        TextureEntry entry = uuidToTexturesCache.get(uuid);
        return entry != null && System.currentTimeMillis() < entry.expiry ? entry : null;
    }

    private static String[] loadTextures(String uuid) {
        TextureEntry cached = cachedTextures(uuid);
        if (cached != null) return cached.data;
        if (OFFLINE_MODE || System.currentTimeMillis() < textureRateLimitUntil) return null;

        String[] data = null;
        try {
            data = fetchTexturesData(uuid);
        } catch (UuidBatcher.RateLimitedException e) {
            textureRateLimitUntil = System.currentTimeMillis() + e.retryAfterMs;
            return null;
        } catch (Exception e) {
            log.debug("Failed to load textures for " + uuid, e);
        }
        uuidToTexturesCache.put(uuid, new TextureEntry(data));
        return data;
    }

    private static String[] fetchTexturesData(String uuid) throws Exception {
        URL url = new URL(System.getProperty("minecraft.api.session.host", "https://sessionserver.mojang.com")
                + "/session/minecraft/profile/" + URLEncoder.encode(uuid, "UTF-8") + "?unsigned=false");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        try {
            int status = conn.getResponseCode();
            if (status == 429) throw UuidBatcher.rateLimited(conn);
            if (status != 200) return null;
            Json.JSONArray props = new Json.JSONObject(HttpUtil.readStream(conn.getInputStream())).getJSONArray("properties");
            for (int i = 0; i < props.length(); i++) {
                Json.JSONObject prop = props.getJSONObject(i);
                if ("textures".equals(prop.optString("name", ""))) {
                    return new String[]{ prop.getString("value"), prop.optString("signature", null) };
                }
            }
            return null;
        } finally {
            conn.disconnect();
        }
    }

    private static void submitTextureFetch(final String username, final String uuid) {
        TEXTURE_FETCH_POOL.execute(new Runnable() {
            public void run() {
                try {
                    if (loadTextures(uuid) != null) {
                        log.info("Successfully fetched missing textures for player " + username);
                    }
                } finally {
                    pendingLookups.remove(username);
                }
            }
        });
    }

    private static String[] resolveTextures(final String username) {
        String uuid = nameToUUIDCache.get(username);
        if (uuid != null) {
            TextureEntry cached = cachedTextures(uuid);
            if (cached != null) return cached.data;
        }

        Long expiry = negativeLookupCache.get(username);
        if (expiry != null && System.currentTimeMillis() < expiry) return null;

        if (System.currentTimeMillis() < textureRateLimitUntil) return null; // back off after a 429

        if (pendingLookups.putIfAbsent(username, Boolean.TRUE) == null) {
            if (uuid != null) {
                submitTextureFetch(username, uuid);
            } else {
                uuidBatcher.resolve(username, new UuidBatcher.Callback() {
                    public void onResolved(String name, String resolvedUuid) {
                        if (resolvedUuid == null) {
                            negativeLookupCache.put(name, System.currentTimeMillis() + NEGATIVE_CACHE_TTL_MS);
                            pendingLookups.remove(name);
                            return;
                        }
                        nameToUUIDCache.put(name, resolvedUuid);
                        submitTextureFetch(name, resolvedUuid);
                    }
                });
            }
        }
        return null;
    }

    public static void rememberLanHost(Object profile) {
        lanHost = new WeakReference<Object>(profile);
    }

    public static void prepareLanHost() {
        fillTextures(lanHost.get(), true);
    }

    public static void repairUnsignedTextures(Object profile, boolean secure) {
        if (secure) fillTextures(profile, false);
    }

    public static void fillSignedTextures(Object profile, boolean secure) {
        if (secure) fillTextures(profile, true);
    }

    private static void fillTextures(Object profile, boolean includeMissing) {
        if (profile == null) return;
        try {
            Object map = profile.getClass().getMethod("getProperties").invoke(profile);
            Collection<?> textures = (Collection<?>) map.getClass().getMethod("get", Object.class).invoke(map, "textures");
            if (textures.isEmpty()) {
                if (!includeMissing) return;
            } else {
                Object first = textures.iterator().next();
                if (Boolean.TRUE.equals(first.getClass().getMethod("hasSignature").invoke(first))) return;
            }

            UUID id = (UUID) profile.getClass().getMethod("getId").invoke(profile);
            if (id == null) return;
            String[] data = loadTextures(id.toString().replace("-", ""));
            if (data == null || data[1] == null || data[1].length() == 0) return;
            replaceTextures(map, textureProperty(profile, data));
        } catch (Exception e) {
            log.warn("Failed to load signed textures", e);
        }
    }

    private static void replaceTextures(Object map, Object property) throws Exception {
        map.getClass().getMethod("removeAll", Object.class).invoke(map, "textures");
        map.getClass().getMethod("put", Object.class, Object.class).invoke(map, "textures", property);
    }

    private static Object textureProperty(Object profile, String[] texturesData) throws Exception {
        Class<?> propertyClass = profile.getClass().getClassLoader()
                .loadClass("com.mojang.authlib.properties.Property");
        Constructor<?> ctor = propertyClass.getConstructor(String.class, String.class, String.class);
        return ctor.newInstance("textures", texturesData[0], texturesData[1]);
    }

    private static Object getMissingTexturesProperty(Object profile) {
        try {
            Object propertiesMap;
            try {
                propertiesMap = profile.getClass().getMethod("getProperties").invoke(profile); // ~<=1.21.1
            } catch (NoSuchMethodException e) {
                propertiesMap = profile.getClass().getMethod("properties").invoke(profile); // ~1.21.10+
            }
            Method containsKey = propertiesMap.getClass().getMethod("containsKey", Object.class);
            if (Boolean.TRUE.equals(containsKey.invoke(propertiesMap, "textures"))) return null;

            String username;
            try {
                username = (String) profile.getClass().getMethod("getName").invoke(profile); // ~<=1.21.1
            } catch (NoSuchMethodException e) {
                username = (String) profile.getClass().getMethod("name").invoke(profile); // ~1.21.10+
            }
            if (username == null || username.length() == 0) return null;

            String[] texturesData = resolveTextures(username);
            if (texturesData == null) return null;

            return textureProperty(profile, texturesData);
        } catch (Throwable t) {
            t.printStackTrace();
            return null;
        }
    }

    public static Object getTextures(Object instance, Object profile, boolean requireSecure) {
        try {
            Object property = getMissingTexturesProperty(profile);
            if (property != null) {
                Object propertiesMap;
                try {
                    propertiesMap = profile.getClass().getMethod("getProperties").invoke(profile); // ~<=1.21.1
                } catch (NoSuchMethodException e) {
                    propertiesMap = profile.getClass().getMethod("properties").invoke(profile); // ~1.21.10+
                }
                replaceTextures(propertiesMap, property);
            }
            Method original = instance.getClass().getDeclaredMethod("getTextures$original", profile.getClass(), boolean.class);
            original.setAccessible(true);
            return original.invoke(instance, profile, requireSecure);
        } catch (Throwable t) {
            t.printStackTrace();
            return null;
        }
    }

    public static Object getPackedTextures(Object instance, Object profile) {
        try {
            Object property = getMissingTexturesProperty(profile);
            if (property != null) return property;
            Method original = instance.getClass().getDeclaredMethod("getPackedTextures$original", profile.getClass());
            original.setAccessible(true);
            return original.invoke(instance, profile);
        } catch (Throwable t) {
            t.printStackTrace();
            return null;
        }
    }

    public static synchronized void registerExternalFactory(URLStreamHandlerFactory factory) {
        if (factory == null) return;
        try {
            // Protocols that Loki needs to accept from external factories
            String[] protos = new String[] {"http", "https", "modjar"};
            for (String p : protos) {
                try {
                    URLStreamHandler h = factory.createURLStreamHandler(p);
                    if (h != null) {
                        DEFAULT_HANDLERS.put(p, h);
                        log.debug("Registered external handler for " + p + " from factory " + factory.getClass().getName());
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }
}
