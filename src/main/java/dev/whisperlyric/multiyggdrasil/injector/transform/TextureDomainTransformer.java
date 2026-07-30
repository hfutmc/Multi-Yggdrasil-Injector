package dev.whisperlyric.multiyggdrasil.injector.transform;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;
import org.objectweb.asm.*;

import java.util.Optional;

import static org.objectweb.asm.Opcodes.*;

/**
 * Patches {@code isAllowedTextureDomain} / {@code isWhitelistedDomain}
 * to always return {@code true}, matching the approach used by authlib-injector.
 *
 * <p>MC 1.21+ blocks skin/texture URLs from non-Mojang domains. This patch
 * allows skins from custom Yggdrasil sources to load correctly.
 *
 * <p>Targeted classes:
 * <ul>
 *   <li>{@code YggdrasilMinecraftSessionService}</li>
 *   <li>{@code MinecraftServicesDiscoveryService} (authlib 10+)</li>
 * </ul>
 */
public class TextureDomainTransformer implements TransformUnit {

    private static final String YGG_SESSION = "com.mojang.authlib.yggdrasil.YggdrasilMinecraftSessionService";
    private static final String DISCOVERY = "com.mojang.authlib.services.MinecraftServicesDiscoveryService";
    private static final String TEXTURE_CHECKER = "com.mojang.authlib.yggdrasil.TextureUrlChecker";

    @Override
    public Optional<ClassVisitor> transform(ClassLoader classLoader, String className,
                                             byte[] originalClass, ClassVisitor writer) {
        if (YGG_SESSION.equals(className)) {
            return Optional.of(new DomainPatcher(ASM9, writer, className, false));
        }
        if (DISCOVERY.equals(className) || TEXTURE_CHECKER.equals(className)) {
            // MinecraftServicesDiscoveryService's isAllowedTextureDomain is static;
            // TextureUrlChecker's isAllowedTextureDomain is also static
            return Optional.of(new DomainPatcher(ASM9, writer, className, true));
        }
        return Optional.empty();
    }

    private static class DomainPatcher extends ClassVisitor {
        private final String className;
        private final boolean isStatic;
        boolean modified;

        DomainPatcher(int api, ClassVisitor cv, String className, boolean isStatic) {
            super(api, cv);
            this.className = className;
            this.isStatic = isStatic;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String desc,
                                          String signature, String[] exceptions) {
            // Both method names are used across different authlib versions
            if (("isAllowedTextureDomain".equals(name) || "isWhitelistedDomain".equals(name))
                && "(Ljava/lang/String;)Z".equals(desc)) {
                MultiYggdrasilInjector.log("INFO",
                    "Patching " + className + "." + name + desc + " -> always true");
                modified = true;
                MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
                mv.visitCode();
                mv.visitInsn(ICONST_1);
                mv.visitInsn(IRETURN);
                mv.visitMaxs(1, 1);
                mv.visitEnd();
                return null;
            }
            return super.visitMethod(access, name, desc, signature, exceptions);
        }

        @Override
        public void visitEnd() {
            if (modified) {
                MultiYggdrasilInjector.log("INFO", "Patched " + className);
            }
            super.visitEnd();
        }
    }
}
