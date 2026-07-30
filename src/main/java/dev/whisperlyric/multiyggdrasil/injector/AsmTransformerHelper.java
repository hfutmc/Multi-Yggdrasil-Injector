package dev.whisperlyric.multiyggdrasil.injector;

import dev.whisperlyric.multiyggdrasil.injector.transform.ServicesKeyInfoTransformer;
import dev.whisperlyric.multiyggdrasil.injector.transform.TextureDomainTransformer;
import dev.whisperlyric.multiyggdrasil.injector.transform.TransformUnit;
import dev.whisperlyric.multiyggdrasil.injector.transform.UrlReplaceTransformer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;

import java.util.Optional;

/**
 * Holds all ASM-dependent logic so that {@link InjectorClassTransformer}
 * has zero ASM references in its own bytecode.
 * Loaded lazily on the first {@code transform()} call — by then
 * the server's classpath (including ASM) is available.
 */
final class AsmTransformerHelper {

    private static volatile UrlReplaceTransformer urlTransformer;
    private static volatile ServicesKeyInfoTransformer keyInfoTransformer;
    private static volatile TextureDomainTransformer textureDomainTransformer;
    private static int callCount;

    private AsmTransformerHelper() {}

    static void init(String proxyBaseUrl) {
        urlTransformer = new UrlReplaceTransformer(proxyBaseUrl);
        keyInfoTransformer = new ServicesKeyInfoTransformer();
        textureDomainTransformer = new TextureDomainTransformer();
        MultiYggdrasilInjector.log("INFO", "ASM transformer initialized lazily");
    }

    static byte[] transform(ClassLoader loader, String internalClassName, byte[] classfileBuffer) {
        String className = internalClassName.replace('/', '.');

        if (className.startsWith("dev.whisperlyric.multiyggdrasil.injector.")) {
            return null;
        }

        callCount++;
        if (className.contains("authlib") || className.contains("yggdrasil")
            || className.contains("SessionService") || className.contains("mojang")) {
            MultiYggdrasilInjector.log("INFO",
                "[" + callCount + "] transform " + className);
        }

        try {
            // Chain transformers: apply each in order, keeping the modified result
            byte[] current = classfileBuffer;
            byte[] r;

            r = applyTransformer(loader, className, current, urlTransformer);
            if (r != null) current = r;

            r = applyTransformer(loader, className, current, keyInfoTransformer);
            if (r != null) current = r;

            r = applyTransformer(loader, className, current, textureDomainTransformer);
            if (r != null) current = r;

            return current != classfileBuffer ? current : null;

        } catch (Throwable e) {
            if (className.contains("authlib") || className.contains("Yggdrasil")) {
                MultiYggdrasilInjector.log("WARNING",
                    "Failed to transform " + className + ": " + e.getMessage());
            }
            return null;
        }
    }

    private static byte[] applyTransformer(ClassLoader loader, String className,
                                           byte[] input, TransformUnit unit) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        Optional<ClassVisitor> visitor =
            unit.transform(loader, className, input, writer);

        if (visitor.isPresent()) {
            ClassReader reader = new ClassReader(input);
            reader.accept(visitor.get(), 0);
            return writer.toByteArray();
        }
        return null;
    }
}
