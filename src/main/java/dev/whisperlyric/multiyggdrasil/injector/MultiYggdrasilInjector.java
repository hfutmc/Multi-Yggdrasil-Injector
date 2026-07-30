package dev.whisperlyric.multiyggdrasil.injector;

import dev.whisperlyric.multiyggdrasil.injector.config.YggdrasilConfig;
import dev.whisperlyric.multiyggdrasil.injector.httpd.LocalHttpServer;

import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.util.stream.Stream;

/**
 * MultiYggdrasil Injector 核心类
 */
public final class MultiYggdrasilInjector {
    private MultiYggdrasilInjector() {}

    private static boolean booted = false;
    private static Instrumentation instrumentation;
    private static boolean retransformSupported;
    private static InjectorClassTransformer classTransformer;
    private static LocalHttpServer httpServer;

    /**
     * 启动注入器
     * @param inst Instrumentation 实例
     */
    public static synchronized void bootstrap(Instrumentation inst) throws InitializationException {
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

        log("INFO", "MultiYggdrasil Injector starting...");

        // 加载配置文件
        YggdrasilConfig config = YggdrasilConfig.load();
        log("INFO", "Loaded " + config.getSources().size() + " Yggdrasil sources");

        // 启动本地 HTTP 代理服务器
        try {
            httpServer = new LocalHttpServer(config);
            httpServer.start();
        } catch (Exception e) {
            log("ERROR", "Failed to start HTTP proxy server");
            throw new InitializationException("Failed to start HTTP proxy server", e);
        }

        // 创建字节码转换器（将 authlib URL 替换为本地代理地址）
        classTransformer = new InjectorClassTransformer(httpServer.getBaseUrl());
        instrumentation.addTransformer(classTransformer, retransformSupported);

        log("INFO", "MultiYggdrasil Injector initialized successfully");
    }

    /**
     * 重新转换所有已加载的类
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

    /**
     * 检查是否可以重新转换该类
     * @param clazz 类
     * @return 是否可以转换
     */
    private static boolean canRetransformClass(Class<?> clazz) {
        if (!instrumentation.isModifiableClass(clazz)) {
            return false;
        }
        String name = clazz.getName();
        // 跳过一些不应该转换的包
        for (String prefix : getIgnoredPackages()) {
            if (name.startsWith(prefix)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 获取忽略的包列表
     * @return 包名前缀列表
     */
    private static String[] getIgnoredPackages() {
        return new String[] {
            "java.",
            "javax.",
            "sun.",
            "com.sun.",
            "org.objectweb.asm.",
            "dev.whisperlyric.multiyggdrasil.injector."
        };
    }

    private static PrintWriter logWriter;

    /**
     * 日志方法
     * @param level 级别
     * @param message 消息
     */
    public static void log(String level, String message) {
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

    /**
     * 获取类转换器
     * @return 类转换器
     */
    public static InjectorClassTransformer getClassTransformer() {
        return classTransformer;
    }
}