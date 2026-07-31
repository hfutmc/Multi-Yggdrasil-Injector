package dev.whisperlyric.multiyggdrasil.injector;

import java.lang.instrument.Instrumentation;

/**
 * Java Agent entry point.
 */
public final class Premain {
    private Premain() {}

    public static void premain(String arg, Instrumentation instrumentation) {
        System.setProperty("authlibinjector.noLogFile", "true");
        try {
            MultiYggdrasilInjector.bootstrap(instrumentation);
        } catch (Throwable e) {
            System.err.println("[MultiYggdrasilInjector] [ERROR] An exception has occurred, exiting");
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }

    public static void agentmain(String arg, Instrumentation instrumentation) {
        try {
            MultiYggdrasilInjector.bootstrap(instrumentation);
        } catch (Throwable e) {
            System.err.println("[MultiYggdrasilInjector] [ERROR] An exception has occurred");
            e.printStackTrace(System.err);
        }
    }
}