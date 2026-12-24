package dev.whisperlyric.multiyggdrasil.injector.transform;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

import moe.yushi.authlibinjector.internal.org.objectweb.asm.ClassVisitor;
import moe.yushi.authlibinjector.internal.org.objectweb.asm.MethodVisitor;
import moe.yushi.authlibinjector.internal.org.objectweb.asm.Opcodes;
import moe.yushi.authlibinjector.transform.TransformContext;
import moe.yushi.authlibinjector.transform.TransformUnit;

/**
 * Cross-version transform unit that makes authlib's texture-domain check always return
 * {@code true}, so that external skin hosts are never rejected, whatever authlib version
 * is in use. The check moved between authlib versions:
 * <ul>
 * <li>before authlib 10: a static method on YggdrasilMinecraftSessionService / TextureUrlChecker;</li>
 * <li>authlib 10 and later: an instance method on MinecraftServicesDiscoveryService.</li>
 * </ul>
 */
public class UnpackTexturesTransformUnit implements TransformUnit {

    private static final Set<String> TARGET_CLASSES = new HashSet<>(Arrays.asList(
            "com.mojang.authlib.yggdrasil.YggdrasilMinecraftSessionService",
            "com.mojang.authlib.yggdrasil.TextureUrlChecker",
            "com.mojang.authlib.services.MinecraftServicesDiscoveryService"));

    @Override
    public Optional<ClassVisitor> transform(
            ClassLoader classLoader,
            String className,
            ClassVisitor writer,
            TransformContext ctx) {

        if (!TARGET_CLASSES.contains(className)) {
            return Optional.empty();
        }

        return Optional.of(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String desc,
                    String signature, String[] exceptions) {

                // Patch: isAllowedTextureDomain / isWhitelistedDomain → return true.
                // Static in older authlib, an instance method in newer; the argument is ignored either way.
                if (("isAllowedTextureDomain".equals(name) || "isWhitelistedDomain".equals(name))
                        && "(Ljava/lang/String;)Z".equals(desc)) {
                    ctx.markModified();
                    MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
                    mv.visitCode();
                    mv.visitInsn(Opcodes.ICONST_1);
                    mv.visitInsn(Opcodes.IRETURN);
                    mv.visitMaxs(-1, -1);
                    mv.visitEnd();
                    return null;
                }

                return super.visitMethod(access, name, desc, signature, exceptions);
            }
        });
    }

    @Override
    public String toString() {
        return "Unpack Textures Domain Bypass Transformer";
    }
}
