package dev.whisperlyric.multiyggdrasil.injector;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

/**
 * Lazy class transformer. Defers all ASM-dependent logic to
 * {@link AsmTransformerHelper} which only loads on the first
 * {@link #transform} call — by then Fabric's classpath (including
 * ASM) is available.
 */
public class InjectorClassTransformer implements ClassFileTransformer {

    private final String proxyBaseUrl;
    private volatile boolean initialized;

    public InjectorClassTransformer(String proxyBaseUrl) {
        this.proxyBaseUrl = proxyBaseUrl;
        MultiYggdrasilInjector.log("INFO", "Transformer will target " + proxyBaseUrl);
    }

    @Override
    public byte[] transform(ClassLoader loader, String internalClassName,
                             Class<?> classBeingRedefined, ProtectionDomain protectionDomain,
                             byte[] classfileBuffer) {
        if (internalClassName == null || classfileBuffer == null) {
            return null;
        }

        try {
            // lazy init — first call happens after Fabric's classpath is available
            if (!initialized) {
                synchronized (this) {
                    if (!initialized) {
                        AsmTransformerHelper.init(proxyBaseUrl);
                        initialized = true;
                    }
                }
            }

            return AsmTransformerHelper.transform(loader, internalClassName, classfileBuffer);
        } catch (Throwable e) {
            MultiYggdrasilInjector.log("WARNING",
                "transform(" + internalClassName + ") failed: " + e.getClass().getName() + ": " + e.getMessage());
            return null;
        }
    }
}
