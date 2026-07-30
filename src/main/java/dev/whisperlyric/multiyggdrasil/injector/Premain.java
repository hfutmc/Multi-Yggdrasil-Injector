package dev.whisperlyric.multiyggdrasil.injector;

import java.lang.instrument.Instrumentation;

/**
 * Java Agent 入口点
 */
public final class Premain {
    private Premain() {}

    /**
     * JVM 启动时调用的入口方法
     * @param arg 命令行参数（我们不需要使用）
     * @param instrumentation 字节码转换工具
     */
    public static void premain(String arg, Instrumentation instrumentation) {
        try {
            initInjector(arg, instrumentation, false);
        } catch (InitializationException e) {
            log("ERROR", "A known exception has occurred", e);
            System.exit(1);
        } catch (Throwable e) {
            log("ERROR", "An exception has occurred, exiting", e);
            System.exit(1);
        }
    }

    /**
     * 运行时附加时调用的入口方法
     * @param arg 命令行参数
     * @param instrumentation 字节码转换工具
     */
    public static void agentmain(String arg, Instrumentation instrumentation) {
        try {
            log("INFO", "Launched from agentmain");
            initInjector(arg, instrumentation, true);
        } catch (InitializationException e) {
            log("DEBUG", "A known exception has occurred", e);
        } catch (Throwable e) {
            log("ERROR", "An exception has occurred", e);
        }
    }

    /**
     * 初始化注入器
     * @param arg 参数
     * @param instrumentation 字节码转换工具
     * @param retransform 是否重新转换已加载的类
     */
    private static void initInjector(String arg, Instrumentation instrumentation, boolean retransform)
            throws InitializationException {
        MultiYggdrasilInjector.bootstrap(instrumentation);

        if (retransform) {
            MultiYggdrasilInjector.retransformAllClasses();
        }
    }

    /**
     * 简单的日志方法
     * @param level 日志级别
     * @param message 消息
     */
    private static void log(String level, String message) {
        System.err.println("[MultiYggdrasilInjector] [" + level + "] " + message);
    }

    /**
     * 简单的日志方法（带异常）
     * @param level 日志级别
     * @param message 消息
     * @param e 异常
     */
    private static void log(String level, String message, Throwable e) {
        System.err.println("[MultiYggdrasilInjector] [" + level + "] " + message);
        e.printStackTrace(System.err);
    }
}