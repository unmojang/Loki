package org.unmojang.loki;

import org.unmojang.loki.hooks.*;
import org.unmojang.loki.transformers.UserAgentTransformer;
import org.unmojang.loki.util.Base64;
import org.unmojang.loki.util.BouncyCastleUtils;
import org.unmojang.loki.util.HttpUtil;
import org.unmojang.loki.util.Json;

import javax.net.ssl.*;
import java.io.*;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.net.*;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.*;
import java.util.jar.*;

@SuppressWarnings("HttpUrlsUsage")
public class LokiUtil {
    public static String SERVER_NAME = "";
    public static List<String> SERVER_TEXTURE_DOMAINS = new ArrayList<String>();
    public static boolean FOUND_ALI = false;
    public static final Map<String, String> MANIFEST_ATTRS = new ConcurrentHashMap<String, String>();
    public static final int JAVA_MAJOR = getJavaVersion();
    @SuppressWarnings("ArraysAsListWithZeroOrOneArgument")
    private static final List<String> MISCONFIGURED_API_SERVERS = Arrays.asList(
            "skin.prinzeugen.net"
    );
    public static URL LAUNCHER_VERSION_URL = null;
    private static Instrumentation INST;
    private static boolean USER_AGENT_OVERRIDDEN = false;

    private static void initManifestAttributes() {
        if (!MANIFEST_ATTRS.isEmpty()) return;
        try {
            CodeSource codeSource = LokiUtil.class.getProtectionDomain().getCodeSource();
            if (codeSource != null && codeSource.getLocation() != null) {
                JarFile jar = null;
                try {
                    jar = new JarFile(new File(codeSource.getLocation().toURI()));
                    for (Map.Entry<Object, Object> entry : jar.getManifest().getMainAttributes().entrySet()) {
                        MANIFEST_ATTRS.put(entry.getKey().toString(), entry.getValue().toString());
                    }
                } finally {
                    if (jar != null) jar.close();
                }
            }
        } catch (Throwable t) {
            Loki.log.error("Failed to read manifest attributes", t);
        }
    }

    public static String getAgentVersion() {
        initManifestAttributes();
        String version = MANIFEST_ATTRS.get("Implementation-Version");
        return version != null ? version : Loki.class.getPackage().getImplementationVersion();
    }

    @SuppressWarnings("BooleanMethodIsAlwaysInverted")
    static boolean areWeOnline(final String host, final int port) {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<Boolean> future = executor.submit(new Callable<Boolean>() {
            public Boolean call() {
                InetAddress addr;
                try {
                    addr = InetAddress.getByName(host);
                } catch (UnknownHostException e) {
                    return false;
                }
                Socket socket = new Socket();
                try {
                    socket.connect(new InetSocketAddress(addr, port), 1500);
                    return true;
                } catch (ConnectException e) {
                    return false;
                } catch (Exception e) {
                    return true; // DNS worked; let tryConnect sort out the specific error
                } finally {
                    try { socket.close(); } catch (IOException ignored) {}
                }
            }
        });

        try {
            return future.get(2000, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return false;
        } catch (ExecutionException e) {
            return false;
        } catch (InterruptedException e) {
            return false;
        } finally {
            executor.shutdownNow();
        }
    }

    private static void exitBrokenTLS() {
        Loki.log.error("**** TLS FAILED TO NEGOTIATE A CIPHER!");
        if (JAVA_MAJOR <= 7) {
            Loki.log.error("TLS has failed, and Loki has preemptively terminated to prevent broken");
            Loki.log.error("network connectivity. You can either upgrade Java to 8 or Azul Zulu's");
            Loki.log.error("7u352, use HTTP if your API server permits it, or install BouncyCastle");
            Loki.log.error("to fix your TLS implementation. BouncyCastle is extremely unlikely to");
            Loki.log.error("work, but for information on how to do so, refer to the following:");
            Loki.log.error("https://github.com/betacraftuk/legacyfix/blob/9c8919e0b5455fec4cc3d5fca200cde3e426e243/docs/Modern%20TLS%20on%20old%20Java.md");
        } else {
            Loki.log.error("TLS has failed, and Loki has preemptively terminated to prevent broken");
            Loki.log.error("network connectivity. More than likely, this is because the version");
            Loki.log.error("of Java which was downloaded by your launcher for you is *severely*");
            Loki.log.error("out of date.");
            Loki.log.error("");
            Loki.log.error("You should upgrade to a more recent version of Java " + JAVA_MAJOR + ". Azul Zulu or");
            Loki.log.error("Eclipse Temurin are good choices on Windows or MacOS. On GNU/Linux,");
            Loki.log.error("BSDs, or anything else you can probably find a copy of OpenJDK in your");
            Loki.log.error("package manager. You can also use HTTP if your API server supports");
            Loki.log.error("that, but this is not recommended due to the insecure nature of");
            Loki.log.error("unencrypted HTTP connections.");
        }
        System.exit(1);
    }

    private static boolean tryConnect(String url) throws UnknownHostException {
        try {
            HttpsURLConnection conn = (HttpsURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.connect();
            if (conn.getResponseCode() == HttpURLConnection.HTTP_FORBIDDEN) {
                Loki.log.error("**** CONNECTION WAS FORBIDDEN TO THE API SERVER!");
                if (Loki.log.isDebugEnabled()) logForbiddenResponse(conn);
                Loki.log.error("Loki was forbidden from connecting to your API server. This may be due");
                Loki.log.error("to your API server using Cloudflare, which blocks connections to Java");
                Loki.log.error("user agents. See Loki's troubleshooting documentation for more");
                Loki.log.error("information and potential solutions.");
                System.exit(1);
            }
            return true;
        } catch (SSLHandshakeException e) {
            String message = e.getMessage();
            if (message != null && message.endsWith("handshake_failure")) exitBrokenTLS();
            return false;
        } catch (UnknownHostException e) {
            throw e;
        } catch (SSLException e) {
            exitBrokenTLS();
            return false;
        } catch (Exception e) {
            if ("handshake_failure(40)".equals(e.getMessage())) {
                Loki.log.error("**** BOUNCYCASTLE FAILED TO NEGOTIATE A CIPHER!");
                Loki.log.error("BouncyCastle has failed to resolve your TLS troubles, and there is no");
                Loki.log.error("workaround to resolve this at the moment. You can either upgrade Java,");
                Loki.log.error("use HTTP if your API server supports that, or ask your API server to");
                Loki.log.error("support AES128-SHA or AES256-SHA ciphers.");
                System.exit(1);
            }
            Loki.log.error("**** LOKI FAILED TO CONNECT TO THE API SERVER!");
            Loki.log.error("Something went wrong while attempting to connect to your API server.");
            Loki.log.error("More than likely, this is due to your API server being misconfigured");
            Loki.log.error("in some way, or having some sort of technical difficulties. Please");
            Loki.log.error("contact your API server operator and provide the full game log. If you");
            Loki.log.error("are the API server operator, you may file an issue on Loki detailing");
            Loki.log.error("the problem. Please provide the full game log, the API server's URL,");
            Loki.log.error("and as much information about your API server environment as possible.");
            Loki.log.error("Connection failed", e);
            throw new RuntimeException(e);
        }
    }

    private static void logForbiddenResponse(HttpURLConnection conn) {
        String status = conn.getHeaderField(0);
        Loki.log.debug("API server response: " + (status != null ? status : "HTTP 403"));

        InputStream in = conn.getErrorStream();
        if (in == null) return;
        try {
            Reader reader = new InputStreamReader(in, "UTF-8");
            try {
                int limit = 8192;
                char[] body = new char[limit + 1];
                int length = 0;
                while (length < body.length) {
                    int read = reader.read(body, length, body.length - length);
                    if (read == -1) break;
                    length += read;
                }
                if (length > 0) {
                    String message = new String(body, 0, Math.min(length, limit));
                    Loki.log.debug("API server error body: " + Json.JSONObject.quote(message)
                            + (length > limit ? " (truncated)" : ""));
                }
            } finally {
                reader.close();
            }
        } catch (IOException e) {
            Loki.log.debug("Failed to read API server error body", e);
        }
    }

    public static String normalizeUrl(String url) {
        String lower = url.toLowerCase(Locale.ENGLISH);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            url = "https://" + url;
        }
        return url;
    }

    public static String canonicalizeUrl(String url) {
        url = normalizeUrl(url);
        int schemeEnd = url.indexOf("://") + 3;
        int pathStart = url.indexOf('/', schemeEnd);
        if (pathStart == -1) pathStart = url.length();
        return url.substring(0, pathStart).toLowerCase(Locale.ENGLISH) + url.substring(pathStart);
    }

    private static void checkConnectivity(String serverUrl) {
        if (Hooks.OFFLINE_MODE || serverUrl == null || serverUrl.length() == 0) return;
        String url = canonicalizeUrl(serverUrl);
        try {
            URL parsedUrl = new URL(url);
            String host = parsedUrl.getHost();
            int port = parsedUrl.getPort() == -1 ? parsedUrl.getDefaultPort() : parsedUrl.getPort();
            if (!areWeOnline(host, port)) {
                Loki.log.warn("Server is unreachable, are we offline? Launching in offline mode.");
                Hooks.OFFLINE_MODE = true;
                return;
            }

            if (url.startsWith("http://")) return;

            boolean canConnect = tryConnect(url);
            if (canConnect) {
                Loki.log.debug("Java's truststore is recent enough to connect to the API server");
                return;
            }

            Loki.log.warn("**** OUTDATED JAVA CERTIFICATE STORE DETECTED!");
            Loki.log.warn("Certificate validation has been disabled to allow connections to the");
            Loki.log.warn("API server. This allows Loki to function despite the old certificates,");
            Loki.log.warn("but this is extremely insecure and may expose you to man-in-the-middle");
            Loki.log.warn("attacks. You should upgrade to a more recent release of Java as soon");
            Loki.log.warn("as possible to restore proper certificate validation.");

            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, new TrustManager[]{
                    new X509TrustManager() {
                        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                        public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                        public void checkServerTrusted(X509Certificate[] certs, String authType) {}
                    }
            }, new SecureRandom());
            HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());
            try {
                // Necessary for Java 27+ HttpClient
                Method setDefault = SSLContext.class.getMethod("setDefault", SSLContext.class);
                setDefault.invoke(null, sc);
            } catch (NoSuchMethodException ignored) {} // Java 5?

            HttpsURLConnection.setDefaultHostnameVerifier(new HostnameVerifier() {
                public boolean verify(String hostname, SSLSession session) {
                    return true;
                }
            });
        } catch (Exception e) {
            Loki.log.error("Connection failed", e);
            throw new RuntimeException(e);
        }
    }

    private static void conditionallySetUserAgent(String url) {
        if (USER_AGENT_OVERRIDDEN || url == null || url.length() == 0) return;
        try {
            String host = new URL(canonicalizeUrl(url)).getHost();
            if (MISCONFIGURED_API_SERVERS.contains(host) || Loki.modify_user_agent) {
                USER_AGENT_OVERRIDDEN = true;
                addRetransformTransformer(new UserAgentTransformer("Loki/" + getAgentVersion()), INST);
                retransformClass("sun.net.www.protocol.http.HttpURLConnection", INST);
                retransformClass("jdk.internal.net.http.HttpRequestImpl", INST);
            }
        } catch (MalformedURLException ignored) {}
    }

    private static String getAuthlibInjectorApiLocation(String server) {
        if (Hooks.OFFLINE_MODE) {
            try {
                URL url = new URL(server);
                String path = url.getPath();
                if (path.length() == 0 || path.equals("/")) {
                    server = server.replaceAll("/$", "") + "/authlib-injector";
                    Loki.log.warn("Guessing Authlib-Injector API route: " + server);
                }
            } catch (MalformedURLException ignored) {}
            return server;
        }
        try {
            URL url = new URL(server);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setDoInput(true);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.connect();
            String apiLocation = conn.getHeaderField("X-Authlib-Injector-Api-Location");
            if (apiLocation == null) return null;
            if (server.startsWith("http://")) return apiLocation.replaceFirst("^https://", "http://");
            return apiLocation;
        } catch (Exception e) {
            Loki.log.error("Failed to get authlib-injector API location", e);
            return null;
        }
    }

    // See configuration.md for information on prefetched metadata
    private static String decodePrefetchedMetadata() {
        String encoded = System.getProperty("authlibinjector.yggdrasil.prefetched");
        if (encoded == null || encoded.length() == 0) {
            encoded = System.getProperty("org.to2mbn.authlibinjector.config.prefetched"); // ancient
        }
        if (encoded == null || encoded.length() == 0) return null;

        try {
            return new String(Base64.decode(encoded.trim()), "UTF-8");
        } catch (Exception e) {
            Loki.log.warn("Ignoring unreadable prefetched API metadata", e);
            return null;
        }
    }

    // Turns one PEM armoured key into the Base64 DER ProfileKeys reads, if it is one
    private static void appendKey(StringBuilder keys, String pem) {
        if (pem == null) return;
        String der = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        if (der.length() == 0) return;
        if (keys.length() != 0) keys.append(",");
        keys.append(der);
    }

    private static void initServerMetadata(String authlibInjectorApiLocation) {
        String prefetched = decodePrefetchedMetadata();
        if (prefetched == null && Hooks.OFFLINE_MODE) {
            SERVER_NAME = "Offline";
            return;
        }
        try {
            String jsonText = prefetched;
            if (jsonText != null) {
                Loki.log.debug("Using prefetched API metadata");
            } else {
                HttpURLConnection conn = (HttpURLConnection) new URL(authlibInjectorApiLocation).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.connect();

                if (conn.getResponseCode() != 200) return;
                jsonText = HttpUtil.readStream(conn.getInputStream());
            }
            Json.JSONObject json = new Json.JSONObject(jsonText);

            Json.JSONObject meta = json.optJSONObject("meta");
            if (meta != null) {
                SERVER_NAME = meta.optString("serverName", "");
                // GeyserMC's Floodgate Global Linking
                // https://github.com/yushijinhun/authlib-injector/pull/295
                if (meta.optBoolean("feature.floodgate_global_linking", false)) {
                    RequestInterceptor.registerAliHost("api.geysermc.org", authlibInjectorApiLocation + "/geyser");
                }
            }

            Json.JSONArray skinDomainsArr = json.optJSONArray("skinDomains");
            if (skinDomainsArr != null && !skinDomainsArr.isEmpty() && SERVER_TEXTURE_DOMAINS.isEmpty()) {
                for (int i = 0; i < skinDomainsArr.length(); i++) {
                    SERVER_TEXTURE_DOMAINS.add(skinDomainsArr.getString(i));
                }
                Loki.log.debug("Added texture domains: " + SERVER_TEXTURE_DOMAINS);
            }

            // Signing keys for ProfileKeys, from the document already fetched
            StringBuilder signatureKeys = new StringBuilder();
            Json.JSONArray signatureKeysArr = json.optJSONArray("signaturePublickeys");
            if (signatureKeysArr != null) {
                for (int i = 0; i < signatureKeysArr.length(); i++) {
                    appendKey(signatureKeys, signatureKeysArr.getString(i));
                }
            }
            if (signatureKeys.length() == 0) {
                appendKey(signatureKeys, json.optString("signaturePublickey", ""));
            }
            if (signatureKeys.length() != 0) {
                System.setProperty(ProfileKeys.PROP_SIGNATURE_KEYS, signatureKeys.toString());
                Loki.log.debug("Added signing keys from authlib-injector metadata");
            }
        } catch (Exception e) {
            Loki.log.error("Failed to get server metadata", e);
        }
    }

    private static void initAuthlibInjectorAPI(String server) {
        server = canonicalizeUrl(server);
        String authlibInjectorApiLocation = getAuthlibInjectorApiLocation(server);
        if (authlibInjectorApiLocation == null) authlibInjectorApiLocation = server;
        while (authlibInjectorApiLocation.endsWith("/")) authlibInjectorApiLocation = authlibInjectorApiLocation.substring(0, authlibInjectorApiLocation.length() - 1);
        Loki.log.info("Using authlib-injector API Server: " + authlibInjectorApiLocation);
        System.setProperty("minecraft.api.env", "custom");
        System.setProperty("minecraft.api.account.host", authlibInjectorApiLocation + "/api");
        System.setProperty("minecraft.api.auth.host", authlibInjectorApiLocation + "/authserver");
        System.setProperty("minecraft.api.profiles.host", authlibInjectorApiLocation + "/api");
        System.setProperty("minecraft.api.session.host", authlibInjectorApiLocation + "/sessionserver");
        System.setProperty("minecraft.api.services.host", authlibInjectorApiLocation + "/minecraftservices");
        RequestInterceptor.registerAliHost("signaling-afd.franchise.minecraft-services.net", authlibInjectorApiLocation + "/signaling");

        // Velocity
        System.setProperty("mojang.sessionserver", authlibInjectorApiLocation + "/sessionserver/session/minecraft/hasJoined");

        initServerMetadata(authlibInjectorApiLocation);
    }

    private static void initAPIHostProperties() {
        String[][] hosts = {
                {"minecraft.api.session.host", "SessionHost"},
                {"minecraft.api.services.host", "ServicesHost"}
        };
        for (String[] host : hosts) {
            String value = MANIFEST_ATTRS.get(host[1]);
            if (System.getProperty(host[0]) == null && value != null && value.length() != 0) {
                System.setProperty(host[0], value);
            }
        }
    }

    public static void apply1_21_9Fixes() {
        String accountHost = RequestInterceptor.YGGDRASIL_MAP.get("api.mojang.com");
        if (accountHost == null) return;
        if (System.getProperty("minecraft.api.profiles.host") == null) {
            System.setProperty("minecraft.api.profiles.host", accountHost);
        }
        if (System.getProperty("minecraft.api.account.host") == null) {
            System.setProperty("minecraft.api.account.host", accountHost);
        }
    }

    private static String getALIAgentArgsURL() {
        for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (!arg.startsWith("-javaagent:") || arg.indexOf('=') == -1) continue;

            String jarPath = arg.substring("-javaagent:".length(), arg.indexOf('='));
            String agentArg = arg.substring(arg.indexOf('=') + 1);

            JarFile jarFile = null;
            try {
                jarFile = new JarFile(jarPath);
                Enumeration<JarEntry> entries = jarFile.entries();

                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    if (entry.getName().startsWith("moe/yushi/authlibinjector/") ||
                            entry.getName().startsWith("org/to2mbn/authlibinjector/")) {

                        return agentArg;
                    }
                }
            } catch (Exception ignored) {} finally {
                if (jarFile != null) try { jarFile.close(); } catch (IOException ignored) {}
            }
        }
        return null;
    }

    public static void hijackALIAgentArgs() {
        Loki.log.warn("**** AUTHLIB-INJECTOR DETECTED!");
        Loki.log.warn("Authlib-Injector is in use, which could potentially break Loki!");
        Loki.log.warn("Loki has prevented Authlib-Injector from patching anything else, but");
        Loki.log.warn("it may have ran before Loki and already caused some problems! You");
        Loki.log.warn("are *strongly encouraged* to disable Authlib-Injector at this point!");

        String aliAgentArgsURL = getALIAgentArgsURL();

        if (aliAgentArgsURL != null) {
            conditionallySetUserAgent(aliAgentArgsURL);
            checkConnectivity(aliAgentArgsURL);
            initAuthlibInjectorAPI(aliAgentArgsURL);
        }
        FOUND_ALI = true;
    }

    private static void hookFutureClassLoaders(Instrumentation inst, File jarFile) throws Exception {
        final URL jarUrl = jarFile.toURI().toURL();
        final Map<ClassLoader, Boolean> injectedLoaders =
                Collections.synchronizedMap(new WeakHashMap<ClassLoader, Boolean>());
        ClassFileTransformer injector = new ClassFileTransformer() {
            public byte[] transform(ClassLoader loader, String name, Class<?> c, ProtectionDomain pd, byte[] bytes) {
                if (loader == null || injectedLoaders.containsKey(loader)) return null;
                try {
                    if (loader instanceof URLClassLoader) {
                        Method m = URLClassLoader.class.getDeclaredMethod("addURL", URL.class);
                        m.setAccessible(true);
                        m.invoke(loader, jarUrl);
                    } else {
                        Method fwd = loader.getClass().getMethod("addUrlFwd", URL.class);
                        fwd.setAccessible(true);
                        fwd.invoke(loader, jarUrl);
                    }
                } catch (Throwable ignored) {}
                injectedLoaders.put(loader, true);
                return null;
            }
        };

        addRetransformTransformer(injector, inst);
    }

    private static void pinHookClasses() {
        ClassLoader loader = LokiUtil.class.getClassLoader();
        JarFile jar = null;
        try {
            File agentJar = new File(LokiUtil.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            jar = new JarFile(agentJar);
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (!name.endsWith(".class")) continue;
                if (!name.contains("/hooks/") && !name.contains("/util/")) continue;
                String binaryName = name.substring(0, name.length() - ".class".length()).replace('/', '.');
                try {
                    Class.forName(binaryName, false, loader);
                } catch (Throwable ignored) {}
            }
            Loki.log.debug("Pinned hook classes to the agent classloader");
        } catch (Throwable t) {
            Loki.log.error("Failed to pin hook classes", t);
        } finally {
            if (jar != null) try { jar.close(); } catch (IOException ignored) {}
        }
    }

    private static void appendHooksToClasspath(Instrumentation inst) {
        try {
            File agentJar = new File(LokiUtil.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!agentJar.exists()) throw new RuntimeException("Agent JAR not found");

            File tmpJar = File.createTempFile("Loki-hooks", ".jar");
            tmpJar.deleteOnExit();

            JarInputStream jis = null;
            JarOutputStream jos = null;
            try {
                jis = new JarInputStream(new FileInputStream(agentJar));
                jos = new JarOutputStream(new FileOutputStream(tmpJar));
                JarEntry entry;
                while ((entry = jis.getNextJarEntry()) != null) {
                    String name = entry.getName();
                    if ((name.contains("/hooks/") || name.contains("/util/")) && name.endsWith(".class")) {
                        JarEntry newEntry = new JarEntry(name);
                        jos.putNextEntry(newEntry);

                        byte[] buffer = new byte[8192];
                        int read;
                        while ((read = jis.read(buffer)) != -1) {
                            jos.write(buffer, 0, read);
                        }
                        jos.closeEntry();
                    }
                }
            } finally {
                if (jis != null) jis.close();
                if (jos != null) jos.close();
            }

            // appending to bootstrap class loader seems to only be necessary on Java 9+ and causes IllegalAccessErrors
            // on Java 8 and below.
            if (JAVA_MAJOR > 8) {
                try {
                    Method m = Instrumentation.class.getMethod("appendToBootstrapClassLoaderSearch", JarFile.class);
                    m.invoke(inst, new JarFile(tmpJar));
                } catch (NoSuchMethodException ignored) {}
            }
            hookFutureClassLoaders(inst, tmpJar);
            Loki.log.debug("Appended hooks to classpath");
        } catch (Exception e) {
            Loki.log.error("Failed to append hooks to classpath", e);
        }
    }

    private static boolean isRetransformSupported(Instrumentation inst) {
        try {
            Method m = Instrumentation.class.getMethod("isRetransformClassesSupported");
            Object result = m.invoke(inst);
            if (result instanceof Boolean) {
                return (Boolean) result;
            }
        } catch (Throwable ignored) {}

        return false;
    }


    private static boolean hasBouncyCastle() {
        try {
            Class.forName("org.bouncycastle.jce.provider.BouncyCastleProvider"); // prov
            Class.forName("org.bouncycastle.jsse.provider.BouncyCastleJsseProvider"); // tls
            Class.forName("org.bouncycastle.oer.BitBuilder"); // util
            return true;
        } catch (LinkageError ignored) {
            return false;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    public static void earlyInit(String agentArgs, Instrumentation inst) {
        INST = inst;
        if (!isRetransformSupported(inst)) {
            if (JAVA_MAJOR > 5) { // Causes more problems on Java 9+, and we shouldn't encounter this anyway
                Loki.log.error("RETRANSFORMATION IS NOT SUPPORTED?! EXITING!");
                System.exit(1);
            }
            Loki.log.warn("**** RETRANSFORMATION IS NOT SUPPORTED!");
            Loki.log.warn("Class retransformation is not supported on Java 5.");
            Loki.log.warn("Domain blocking, the Authlib-Injector killer, Chat signing (1.19+),");
            Loki.log.warn("and many other features will be unavailable!");
            Loki.log.warn("If possible, upgrade to at least Java 6 to restore this functionality!");
            Loki.log.warn("Forge 1.13+ support can be fixed by setting the JVM argument");
            Loki.log.warn("`-DLoki.disable_factory=true`");
            // fallback to fix Fabric
            System.setProperty("fabric.debug.disableClassPathIsolation", "true");
        }

        initManifestAttributes();

        String[] proxyProps = {"http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort"};
        for (String prop : proxyProps) {
            if (System.getProperty(prop) != null) {
                Loki.log.warn("Clearing " + prop + " to prevent interference with URL factory");
                System.clearProperty(prop);
            }
        }

        if (hasBouncyCastle()) {
            Loki.log.info("Using provided BouncyCastle to fix HTTPS");
            try {
                BouncyCastleUtils.init();
            } catch (Exception e) {
                Loki.log.error("Could not init BouncyCastle", e);
            }
        }

        // Authlib-Injector API
        String authlibInjectorURL = (System.getProperty("Loki.url") != null) // Prioritize Loki.url
                ? System.getProperty("Loki.url") : (agentArgs != null && agentArgs.length() != 0)
                ? agentArgs
                : MANIFEST_ATTRS.get("AuthlibInjectorAPIServer");
        if (authlibInjectorURL != null && authlibInjectorURL.length() != 0) {
            conditionallySetUserAgent(authlibInjectorURL);
            checkConnectivity(authlibInjectorURL);
            initAuthlibInjectorAPI(authlibInjectorURL);
        } else {
            String sessionHost = System.getProperty("minecraft.api.session.host", MANIFEST_ATTRS.get("SessionHost"));
            String hasJoinedUrl = sessionHost.replaceAll("/+$", "") + "/session/minecraft/hasJoined";
            System.setProperty("mojang.sessionserver", hasJoinedUrl); // Velocity
            conditionallySetUserAgent(sessionHost);
            checkConnectivity(hasJoinedUrl);
        }

        initAPIHostProperties();

        if (Loki.launcher_version != null && !Hooks.OFFLINE_MODE) {
            LAUNCHER_VERSION_URL = Ygglib.getVersionJarURL(Loki.launcher_version);
            LauncherHooks.currentVersionId = Loki.launcher_version; // Provide version ID to LauncherHooks
        }

        // Pin the hook classes to this classloader before appendHooksToClasspath
        pinHookClasses();
        appendHooksToClasspath(inst);
    }

    private static int getJavaVersion() {
        String version = System.getProperty("java.version");
        try {
            // Pre-Java 9
            if (version.startsWith("1.")) {
                return Integer.parseInt(version.substring(2, 3));
            } else {
                int dotIndex = version.indexOf('.');
                int dashIndex = version.indexOf('-');
                int endIndex = (dotIndex > 0) ? dotIndex : (dashIndex > 0 ? dashIndex : version.length());
                return Integer.parseInt(version.substring(0, endIndex));
            }
        } catch (Exception e) {
            Loki.log.error("COULD NOT DETERMINE JAVA VERSION?! EXITING!");
            System.exit(1);
            throw new IllegalStateException("Unreachable");
        }
    }

    public static void addRetransformTransformer(ClassFileTransformer transformer, Instrumentation inst) {
        try {
            try {
                Method m = Instrumentation.class.getMethod("addTransformer", ClassFileTransformer.class, boolean.class);
                m.invoke(inst, transformer, Boolean.TRUE);
            } catch (NoSuchMethodException e) {
                inst.addTransformer(transformer); // fallback for Java 5
            }
        } catch (Throwable t) {
            Loki.log.error("Failed to add retransform transformer!", t);
        }
    }

    public static void retransformClass(String className, Instrumentation inst) {
        try {
            Class<?> targetClass = Class.forName(className);
            try {
                Method m = Instrumentation.class.getMethod("retransformClasses", Class[].class);
                m.invoke(inst, new Object[] { new Class<?>[] { targetClass } });
            } catch (NoSuchMethodException ignored) {}
        } catch (ClassNotFoundException ignored) {} catch (Throwable t) {
            Loki.log.error(String.format("Failed to retransform %s!", className), t);
        }
    }

    public static String getFqmn(String className, String name, String desc) {
        return className.replace('/', '.') + "::" + name + desc;
    }
}
