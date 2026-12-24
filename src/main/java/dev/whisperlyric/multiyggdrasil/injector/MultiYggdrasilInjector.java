package dev.whisperlyric.multiyggdrasil.injector;

import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;

import dev.whisperlyric.multiyggdrasil.injector.config.BaseYggdrasilSource;
import dev.whisperlyric.multiyggdrasil.injector.config.Settings;
import dev.whisperlyric.multiyggdrasil.injector.config.YggdrasilConfig;
import dev.whisperlyric.multiyggdrasil.injector.httpd.FallbackProxyFilter;
import dev.whisperlyric.multiyggdrasil.injector.httpd.MultiSourceQueryProfileFilter;
import dev.whisperlyric.multiyggdrasil.injector.httpd.MultiSourceQueryUUIDsFilter;
import dev.whisperlyric.multiyggdrasil.injector.httpd.MultiSourceSessionFilter;
import dev.whisperlyric.multiyggdrasil.injector.httpd.MultiSourceURLRedirector;
import dev.whisperlyric.multiyggdrasil.injector.httpd.SourceRouter;
import dev.whisperlyric.multiyggdrasil.injector.transform.AuthlibTimeoutTransformUnit;
import dev.whisperlyric.multiyggdrasil.injector.transform.UnpackTexturesTransformUnit;
import moe.yushi.authlibinjector.httpd.*;
import moe.yushi.authlibinjector.transform.ClassTransformer;
import moe.yushi.authlibinjector.transform.support.*;
import moe.yushi.authlibinjector.util.KeyUtils;

/**
 * MultiYggdrasil Injector — uses authlib-injector's battle-tested
 * bytecode transformers and HTTP server, with multi-source Yggdrasil
 * routing layered on top via custom URLFilters.
 */
public final class MultiYggdrasilInjector {
    private MultiYggdrasilInjector() {}

    private static boolean booted = false;
    private static Instrumentation instrumentation;
    private static boolean retransformSupported;
    private static ClassTransformer classTransformer;
    private static URLProcessor urlProcessor;

    public static synchronized void bootstrap(Instrumentation inst) {
        if (booted) {
            log("INFO", "Already started, skipping");
            return;
        }
        booted = true;
        instrumentation = inst;

        retransformSupported = instrumentation.isRetransformClassesSupported();
        if (!retransformSupported) {
            log("WARNING", "Retransform is not supported");
        }

        log("INFO", "MultiYggdrasil Injector starting with authlib-injector backend...");

        // Load MultiYggdrasil config
        YggdrasilConfig config = loadConfig();
        List<BaseYggdrasilSource> sources = config.getSources();
        Settings settings = config.getSettings();

        StringBuilder sourceList = new StringBuilder();
        for (BaseYggdrasilSource source : sources) {
            if (sourceList.length() > 0) {
                sourceList.append(", ");
            }
            sourceList.append(source.getName());
        }
        log("INFO", "Loaded " + sources.size() + " source(s) in priority order: " + sourceList);

        // The game side waits gameTimeoutMs for the local proxy; what the proxy does upstream
        // (one bounded request per source) has to fit in there
        int gameTimeoutMs = settings.getGameTimeoutMs() > 0
                ? settings.getGameTimeoutMs()
                : AuthlibTimeoutTransformUnit.AUTHLIB_TIMEOUT_MS;
        int worstCaseMs = settings.getConnectTimeoutMs() + settings.getReadTimeoutMs();
        if (worstCaseMs + 1000 > gameTimeoutMs) {
            log("WARNING", "connectTimeoutMs + readTimeoutMs (" + worstCaseMs
                    + "ms) leaves no room under the game-side timeout (" + gameTimeoutMs
                    + "ms): lookups on a slow source will fail on the game side."
                    + " Raise gameTimeoutMs or lower the upstream timeouts.");
        }

        SourceRouter router = new SourceRouter(sources, settings);
        MultiSourceURLRedirector redirector = new MultiSourceURLRedirector(sources.get(0));

        // Build the URLFilter chain:
        // Our multi-source filters go FIRST (they check specific paths),
        // then authlib-injector's original filters handle the rest.
        List<URLFilter> filters = new ArrayList<>();

        // 1. Multi-source session filter: hasJoined & join across all sources
        filters.add(new MultiSourceSessionFilter(router, settings.isSkinRestore()));

        // 2. Multi-source profile query
        filters.add(new MultiSourceQueryProfileFilter(router));

        // 3. Multi-source name → UUID query
        filters.add(new MultiSourceQueryUUIDsFilter(router));

        // 4. authlib-injector's AntiFeatures filter (MC telemetry, etc.)
        filters.add(new AntiFeaturesFilter());

        // 5. authlib-injector's ProfileKey filter (dummy certificates)
        filters.add(new ProfileKeyFilter());

        // 6. authlib-injector's Publickeys filter (returns keys for MC 1.21+)
        filters.add(new PublickeysFilter());

        // 7. Discovery filter (hardcoded Mojang discovery JSON, transformed locally)
        filters.add(new DiscoveryFilter());

        // 8. Everything the filters above don't recognise goes to the first source, with
        // timeouts. Must stay last: it keeps such requests away from URLProcessor's own
        // reverse proxy, which waits on the upstream without any timeout.
        filters.add(new FallbackProxyFilter(redirector, settings));

        // Add Mojang public key to YggdrasilKeyTransformUnit so PublickeysFilter
        // returns non-empty keys for MC 1.21's YggdrasilServicesKeyInfo
        try {
            YggdrasilKeyTransformUnit.PUBLIC_KEYS.add(
                KeyUtils.parseX509PublicKey(Base64.getDecoder().decode(MOJANG_PUBLIC_KEY)));
        } catch (GeneralSecurityException e) {
            log("WARNING", "Failed to parse Mojang public key: " + e.getMessage());
        }

        // Fetch public keys from all Yggdrasil sources for property signature validation
        for (BaseYggdrasilSource source : sources) {
            try {
                String apiRoot = source.getApiRoot();
                if (apiRoot == null || apiRoot.isEmpty()) continue;
                String metadataJson = httpGetString(apiRoot);
                if (metadataJson == null) {
                    log("WARNING", "Failed to fetch metadata from [" + source.getName() + "] at " + apiRoot);
                    continue;
                }
                String pemKey = extractSignaturePublicKey(metadataJson);
                if (pemKey == null) {
                    log("WARNING", "No signaturePublickey in metadata from [" + source.getName() + "]");
                    continue;
                }
                PublicKey pubKey = parsePemPublicKey(pemKey);
                if (pubKey != null) {
                    YggdrasilKeyTransformUnit.PUBLIC_KEYS.add(pubKey);
                    log("INFO", "Loaded public key from [" + source.getName() + "]");
                }
            } catch (Exception e) {
                log("WARNING", "Failed to load key from [" + source.getName() + "]: " + e.getMessage());
            }
        }

        urlProcessor = new URLProcessor(filters, redirector);

        // Build the ClassTransformer with authlib-injector's transform units
        ClassTransformer transformer = new ClassTransformer();
        transformer.setIgnores(new HashSet<>(Arrays.asList(getIgnoredPackages())));

        // URL rewriting: redirect Mojang URLs to local HTTP proxy
        transformer.units.add(new MainArgumentsTransformer());
        transformer.units.add(new ConstantURLTransformUnit(urlProcessor));
        transformer.units.add(new ConcatenateURLTransformUnit());
        transformer.units.add(new CitizensTransformer());
        // Cross-version bypass: remove the domain-validation loop inside
        // YggdrasilMinecraftSessionService.unpackTextures so that external
        // skin hosts (skin.mualliance.ltd, littleskin.cn, etc.) are never
        // rejected regardless of authlib version.
        transformer.units.add(new UnpackTexturesTransformUnit());
        // Give authlib room to wait for the local proxy (its own 5s is too tight for
        // consulting several sources); 0 in the config keeps authlib's value
        if (settings.getGameTimeoutMs() > 0) {
            transformer.units.add(new AuthlibTimeoutTransformUnit(settings.getGameTimeoutMs()));
        }

        // Yggdrasil key patching (isSignatureValid → always true for recognized keys)
        transformer.units.add(new YggdrasilKeyTransformUnit());

        // Multi-platform support
        transformer.units.add(new VelocityProfileKeyTransformUnit());
        transformer.units.add(new BungeeCordProfileKeyTransformUnit());
        // Account type transformer
        MainArgumentsTransformer.getArgumentsListeners().add(new AccountTypeTransformer()::transform);

        // Register as Java agent transformer
        classTransformer = transformer;
        instrumentation.addTransformer(classTransformer, retransformSupported);

        // Initialize authlib-injector workarounds
        ProxyParameterWorkaround.init();
        MC52974Workaround.init();
        MC52974_1710Workaround.init();

        // Bytecode rewriting by ConstantURLTransformUnit already redirects
        // Mojang URLs to our proxy in the correct format (with domain prefix).
        // Setting minecraft.api.*.host as Java system properties would override
        // the rewritten URLs with bare proxy URLs that lack the domain prefix
        // required by URLProcessor's LOCAL_URL_REGEX, causing 404 fallback.
        int port = Integer.parseInt(getProxyPort());
        log("INFO", "Proxy listening on 127.0.0.1:" + port);

        log("INFO", "MultiYggdrasil Injector initialized successfully");
    }

    private static YggdrasilConfig loadConfig() {
        Path configPath = YggdrasilConfig.getConfigPath();
        try {
            return YggdrasilConfig.load();
        } catch (IOException | IllegalArgumentException e) {
            log("ERROR", "Cannot load " + configPath + ": " + e.getMessage());
            throw new IllegalStateException("Cannot load " + configPath + ": " + e.getMessage(), e);
        }
    }

    private static String getProxyPort() {
        // Trigger NanoHTTPD start via a dummy transformURL call.
        // sessionserver.mojang.com is handled by MultiSourceSessionFilter,
        // so the result will be http://127.0.0.1:<PORT>/https/sessionserver.mojang.com/
        String result = urlProcessor.transformURL("https://sessionserver.mojang.com/")
                .orElse("http://127.0.0.1:0/");
        // Parse port from the transformed URL
        int portStart = result.indexOf(":", 7); // after "http://"
        int portEnd = result.indexOf("/", portStart + 1);
        return result.substring(portStart + 1, portEnd);
    }

    private static String[] getIgnoredPackages() {
        // Merge authlib-injector's defaults with our own
        return new String[] {
            "moe.yushi.authlibinjector.",
            "dev.whisperlyric.multiyggdrasil.injector.",
            "java.",
            "javax.",
            "jdk.",
            "com.sun.",
            "sun.",
            "net.java.",
        };
    }

    // ── Key fetching helpers ──

    private static String httpGetString(String urlStr) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URI(urlStr).toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            if (conn.getResponseCode() != 200) {
                conn.disconnect();
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[8192];
                int total = 0;
                int n;
                while ((n = in.read(buf, total, buf.length - total)) > 0) {
                    total += n;
                    if (total == buf.length) {
                        byte[] newBuf = new byte[buf.length * 2];
                        System.arraycopy(buf, 0, newBuf, 0, total);
                        buf = newBuf;
                    }
                }
                return new String(buf, 0, total, java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static String extractSignaturePublicKey(String json) {
        try {
            moe.yushi.authlibinjector.internal.org.json.simple.JSONObject obj =
                (moe.yushi.authlibinjector.internal.org.json.simple.JSONObject)
                new moe.yushi.authlibinjector.internal.org.json.simple.parser.JSONParser().parse(json);
            Object key = obj.get("signaturePublickey");
            if (key == null) key = obj.get("signaturePublicKey");
            return key == null ? null : key.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static PublicKey parsePemPublicKey(String pem) {
        try {
            // Remove PEM header/footer
            String base64 = pem
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
            byte[] keyBytes = Base64.getDecoder().decode(base64);
            X509EncodedKeySpec spec = new X509EncodedKeySpec(keyBytes);
            KeyFactory kf = KeyFactory.getInstance("RSA");
            return kf.generatePublic(spec);
        } catch (Exception e) {
            log("WARNING", "Failed to parse PEM public key: " + e.getMessage());
            return null;
        }
    }

    // Mojang public key (Base64-encoded DER)
    private static final String MOJANG_PUBLIC_KEY =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDDp2hLyNY39Xf5jFYf" +
        "ENH1W3A1gjf3c6iJ/trSVrMVyQiyOdu8JKxHybVKk52am0ArQp+vQaU" +
        "2lYQxsBjIUQAPmwFlNdGy1L8eOsd8YZvNpDLI/NQs1uVM+0vIQFXeU+" +
        "gNq1ILi0Bs33o4BIIoGASfTrqo2uSKULP+4+RHPFxaIwIDAQAB";

    // ---- Logging ----

    private static PrintWriter logWriter;

    /**
     * Set a custom log consumer to replace {@code System.err} output.
     * If set, log messages are routed here instead of stderr.
     * File output is unaffected.
     */
    public static synchronized void setCustomLogHandler(java.util.function.Consumer<String> handler) {
        customLogHandler = handler;
    }

    private static java.util.function.Consumer<String> customLogHandler;

    /**
     * Mark that we're running inside Velocity. When true, hasJoined responses
     * preserve the "name" field that Velocity needs. In standalone mode,
     * "name" is stripped for MC 1.21+ client compatibility.
     */
    public static synchronized void setVelocityMode(boolean v) {
        velocityMode = v;
    }

    public static synchronized boolean isVelocityMode() {
        return velocityMode;
    }

    private static boolean velocityMode = false;

    public static synchronized void log(String level, String message) {
        String line = "[MultiYggdrasilInjector] [" + level + "] " + message;
        if (customLogHandler != null) {
            customLogHandler.accept(line);
        } else {
            System.err.println(line);
        }
        try {
            if (logWriter == null) {
                logWriter = new PrintWriter(new FileWriter("MultiYggdrasilInjector.log", true), true);
            }
            logWriter.println(line);
        } catch (IOException ignored) {
        }
    }

    static {
        // Redirect System.err to also capture authlib-injector's log output
        // into our log file. Our own messages are handled by log() directly,
        // so we skip lines that already have our prefix.
        final PrintStream originalStderr = System.err;

        System.setErr(new PrintStream(new java.io.OutputStream() {
            private final StringBuilder lineBuffer = new StringBuilder();

            @Override
            public void write(int b) {
                originalStderr.write(b);
                if (b == '\n') {
                    String line = lineBuffer.toString();
                    lineBuffer.setLength(0);
                    if (!line.contains("[MultiYggdrasilInjector]")) {
                        try {
                            if (logWriter != null) {
                                logWriter.println(line);
                            }
                        } catch (Exception ignored) {
                        }
                    }
                } else if (b != '\r') {
                    lineBuffer.append((char) b);
                }
            }

            @Override
            public void flush() {
                originalStderr.flush();
            }
        }, true));

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (logWriter != null) {
                try {
                    logWriter.flush();
                    logWriter.close();
                } catch (Exception ignored) {
                }
            }
        }, "MultiYggdrasil-Shutdown"));
    }

}
