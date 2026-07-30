package dev.whisperlyric.multiyggdrasil.injector;

import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Stream;

import dev.whisperlyric.multiyggdrasil.injector.config.BaseYggdrasilSource;
import dev.whisperlyric.multiyggdrasil.injector.config.YggdrasilConfig;
import dev.whisperlyric.multiyggdrasil.injector.httpd.MultiSourceQueryProfileFilter;
import dev.whisperlyric.multiyggdrasil.injector.httpd.MultiSourceQueryUUIDsFilter;
import dev.whisperlyric.multiyggdrasil.injector.httpd.MultiSourceSessionFilter;
import dev.whisperlyric.multiyggdrasil.injector.httpd.MultiSourceURLRedirector;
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
        YggdrasilConfig config = YggdrasilConfig.load();
        List<BaseYggdrasilSource> sources = config.getSources();
        log("INFO", "Successfully loaded " + sources.size() + " sources from config");

        // Build the URLFilter chain:
        // Our multi-source filters go FIRST (they check specific paths),
        // then authlib-injector's original filters handle the rest.
        List<URLFilter> filters = new ArrayList<>();

        // 1. Multi-source session filter: hasJoined & join across all sources
        filters.add(new MultiSourceSessionFilter(sources));

        // 2. Multi-source profile query: query ALL sources, merge properties
        filters.add(new MultiSourceQueryProfileFilter(sources));

        // 3. Multi-source UUID query: query ALL sources, merge results
        filters.add(new MultiSourceQueryUUIDsFilter(sources));

        // 4. authlib-injector's AntiFeatures filter (MC telemetry, etc.)
        filters.add(new AntiFeaturesFilter());

        // 5. authlib-injector's ProfileKey filter (dummy certificates)
        filters.add(new ProfileKeyFilter());

        // 6. authlib-injector's Publickeys filter (returns keys for MC 1.21+)
        filters.add(new PublickeysFilter());

        // 7. Discovery filter (hardcoded Mojang discovery JSON, transformed locally)
        filters.add(new DiscoveryFilter());

        // Add Mojang public key to YggdrasilKeyTransformUnit so PublickeysFilter
        // returns non-empty keys for MC 1.21's YggdrasilServicesKeyInfo
        try {
            YggdrasilKeyTransformUnit.PUBLIC_KEYS.add(
                KeyUtils.parseX509PublicKey(Base64.getDecoder().decode(MOJANG_PUBLIC_KEY)));
        } catch (GeneralSecurityException e) {
            log("WARNING", "Failed to parse Mojang public key: " + e.getMessage());
        }

        // Create URL processor with our redirector (first source used for fallback)
        MultiSourceURLRedirector redirector = new MultiSourceURLRedirector(sources.get(0));
        urlProcessor = new URLProcessor(filters, redirector);

        // Build the ClassTransformer with authlib-injector's transform units
        ClassTransformer transformer = new ClassTransformer();
        transformer.setIgnores(new HashSet<>(Arrays.asList(getIgnoredPackages())));

        // URL rewriting: redirect Mojang URLs to local HTTP proxy
        transformer.units.add(new MainArgumentsTransformer());
        transformer.units.add(new ConstantURLTransformUnit(urlProcessor));
        transformer.units.add(new ConcatenateURLTransformUnit());
        transformer.units.add(new CitizensTransformer());

        // Skin whitelist — allow common skin texture hosts
        SkinWhitelistTransformUnit.getWhitelistedDomains()
                .addAll(config.getAllSkinDomains());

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

    // Mojang public key (Base64-encoded DER)
    private static final String MOJANG_PUBLIC_KEY =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDDp2hLyNY39Xf5jFYf" +
        "ENH1W3A1gjf3c6iJ/trSVrMVyQiyOdu8JKxHybVKk52am0ArQp+vQaU" +
        "2lYQxsBjIUQAPmwFlNdGy1L8eOsd8YZvNpDLI/NQs1uVM+0vIQFXeU+" +
        "gNq1ILi0Bs33o4BIIoGASfTrqo2uSKULP+4+RHPFxaIwIDAQAB";

    /**
     * Re-transforms all loaded classes to apply bytecode patches.
     */
    public static void retransformAllClasses() {
        if (!retransformSupported) {
            return;
        }
        log("INFO", "Attempt to retransform all classes");
        long t0 = System.currentTimeMillis();

        Class<?>[] classes = Stream.of(instrumentation.getAllLoadedClasses())
                .filter(MultiYggdrasilInjector::canRetransformClass)
                .toArray(Class[]::new);
        if (classes.length > 0) {
            try {
                instrumentation.retransformClasses(classes);
            } catch (Throwable e) {
                log("WARNING", "Failed to retransform: " + e.getMessage());
                return;
            }
        }

        long t1 = System.currentTimeMillis();
        log("INFO", "Retransformed " + classes.length + " classes in " + (t1 - t0) + "ms");
    }

    private static boolean canRetransformClass(Class<?> clazz) {
        if (!instrumentation.isModifiableClass(clazz)) {
            return false;
        }
        String name = clazz.getName();
        for (String prefix : getIgnoredPackages()) {
            if (name.startsWith(prefix)) {
                return false;
            }
        }
        return true;
    }

    // ---- Logging ----

    private static PrintWriter logWriter;

    public static synchronized void log(String level, String message) {
        String line = "[MultiYggdrasilInjector] [" + level + "] " + message;
        System.err.println(line);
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

    public static ClassTransformer getClassTransformer() {
        return classTransformer;
    }
}
