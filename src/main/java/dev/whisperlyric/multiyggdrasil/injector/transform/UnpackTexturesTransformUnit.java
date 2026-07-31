package dev.whisperlyric.multiyggdrasil.injector.transform;

import java.util.Optional;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;
import moe.yushi.authlibinjector.internal.org.objectweb.asm.ClassVisitor;
import moe.yushi.authlibinjector.internal.org.objectweb.asm.MethodVisitor;
import moe.yushi.authlibinjector.internal.org.objectweb.asm.Opcodes;
import moe.yushi.authlibinjector.transform.TransformContext;
import moe.yushi.authlibinjector.transform.TransformUnit;

/**
 * Cross-version transform unit that (1) makes the texture-domain check
 * always return {@code true}, and (2) adds diagnostic logging to
 * {@code unpackTextures} to trace whether and with what result it is called.
 */
public class UnpackTexturesTransformUnit implements TransformUnit {

    @Override
    public Optional<ClassVisitor> transform(
            ClassLoader classLoader,
            String className,
            ClassVisitor writer,
            TransformContext ctx) {

        if (!"com.mojang.authlib.yggdrasil.YggdrasilMinecraftSessionService".equals(className)
                && !"com.mojang.authlib.yggdrasil.TextureUrlChecker".equals(className)) {
            return Optional.empty();
        }

        return Optional.of(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String desc,
                    String signature, String[] exceptions) {

                // Patch: isAllowedTextureDomain / isWhitelistedDomain → return true
                if ((Opcodes.ACC_STATIC & access) != 0
                        && "(Ljava/lang/String;)Z".equals(desc)
                        && ("isAllowedTextureDomain".equals(name)
                            || "isWhitelistedDomain".equals(name))) {

                    ctx.markModified();
                    MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
                    mv.visitCode();
                    mv.visitInsn(Opcodes.ICONST_1);
                    mv.visitInsn(Opcodes.IRETURN);
                    mv.visitMaxs(1, 1);
                    mv.visitEnd();
                    return null;
                }

                // Inject diagnostic logging at the entry of unpackTextures
                if ("unpackTextures".equals(name)
                        && "(Lcom/mojang/authlib/properties/Property;)Lcom/mojang/authlib/minecraft/MinecraftProfileTextures;".equals(desc)) {

                    ctx.markModified();
                    MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            // Push the Property argument (local var 1, local 0 = this)
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                    "dev/whisperlyric/multiyggdrasil/injector/transform/UnpackTexturesTransformUnit",
                                    "logUnpackCalled",
                                    "(Ljava/lang/Object;)V",
                                    false);
                        }
                    };
                }

                return super.visitMethod(access, name, desc, signature, exceptions);
            }
        });
    }

    public static void logUnpackCalled(Object property) {
        try {
            if (property == null) {
                MultiYggdrasilInjector.log("DEBUG",
                        "unpackTextures called with null Property");
                return;
            }
            String value = (String) property.getClass()
                    .getMethod("getValue").invoke(property);
            boolean hasSkin = value != null && value.contains("SKIN");
            boolean hasCape = value != null && value.contains("CAPE");
            MultiYggdrasilInjector.log("DEBUG",
                    "unpackTextures called | hasSkin=" + hasSkin
                    + " hasCape=" + hasCape
                    + " valueLen=" + (value != null ? value.length() : 0));
        } catch (Exception e) {
            MultiYggdrasilInjector.log("WARNING",
                    "logUnpackCalled error: " + e.getMessage());
        }
    }

    @Override
    public String toString() {
        return "Unpack Textures Domain Bypass Transformer";
    }
}
