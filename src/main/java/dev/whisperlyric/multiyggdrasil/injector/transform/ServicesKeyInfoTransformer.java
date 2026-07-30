package dev.whisperlyric.multiyggdrasil.injector.transform;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;
import org.objectweb.asm.*;

import java.util.Optional;

import static org.objectweb.asm.Opcodes.*;

/**
 * Patches Yggdrasil key verification to always pass, matching the approach
 * used by authlib-injector.
 *
 * <p>Targeted classes and methods:
 * <ul>
 *   <li>{@code YggdrasilServicesKeyInfo.signature()} — returns dummy Signature</li>
 *   <li>{@code YggdrasilServicesKeyInfo.validateProperty(Property)} — returns true</li>
 *   <li>{@code Property.isSignatureValid(PublicKey)} — returns true</li>
 * </ul>
 */
public class ServicesKeyInfoTransformer implements TransformUnit {

    private static final String YGG_KEY_INFO = "com.mojang.authlib.yggdrasil.YggdrasilServicesKeyInfo";
    private static final String MC_KEY_INFO = "com.mojang.authlib.services.MinecraftServicesKeyInfo";
    private static final String PROPERTY_CLASS = "com.mojang.authlib.properties.Property";

    private static final String PATCH_OWNER =
        "dev/whisperlyric/multiyggdrasil/injector/transform/ServicesKeyInfoPatch";

    @Override
    public Optional<ClassVisitor> transform(ClassLoader classLoader, String className,
                                             byte[] originalClass, ClassVisitor writer) {
        if (YGG_KEY_INFO.equals(className) || MC_KEY_INFO.equals(className)) {
            return Optional.of(new YggKeyInfoVisitor(ASM9, writer, className));
        }
        if (PROPERTY_CLASS.equals(className)) {
            return Optional.of(new PropertyVisitor(ASM9, writer, className));
        }
        return Optional.empty();
    }

    // --- YggdrasilServicesKeyInfo ---

    private static class YggKeyInfoVisitor extends ClassVisitor {
        private final String className;
        boolean modified;

        YggKeyInfoVisitor(int api, ClassVisitor cv, String className) {
            super(api, cv);
            this.className = className;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String desc,
                                          String signature, String[] exceptions) {
            MultiYggdrasilInjector.log("INFO",
                "  [YKI] " + className + "." + name + desc);

            if ("signature".equals(name) && "()Ljava/security/Signature;".equals(desc)) {
                MultiYggdrasilInjector.log("INFO", "Patching " + className + "." + name + desc);
                modified = true;
                MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
                mv.visitCode();
                mv.visitMethodInsn(INVOKESTATIC, PATCH_OWNER,
                    "createDummySignature", "()Ljava/security/Signature;", false);
                mv.visitInsn(ARETURN);
                mv.visitMaxs(1, 0);
                mv.visitEnd();
                return null;
            }

            if ("validateProperty".equals(name)
                && "(Lcom/mojang/authlib/properties/Property;)Z".equals(desc)) {
                MultiYggdrasilInjector.log("INFO", "Patching " + className + "." + name + desc);
                modified = true;
                MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
                mv.visitCode();
                mv.visitVarInsn(ALOAD, 1);
                mv.visitMethodInsn(INVOKESTATIC, PATCH_OWNER,
                    "validatePropertyAlwaysTrue", "(Ljava/lang/Object;)Z", false);
                mv.visitInsn(IRETURN);
                mv.visitMaxs(1, 0);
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

    // --- Property ---

    private static class PropertyVisitor extends ClassVisitor {
        private final String className;
        boolean modified;

        PropertyVisitor(int api, ClassVisitor cv, String className) {
            super(api, cv);
            this.className = className;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String desc,
                                          String signature, String[] exceptions) {
            // isSignatureValid(PublicKey)Z — called by MC 1.21+ for property validation
            if ("isSignatureValid".equals(name) && "(Ljava/security/PublicKey;)Z".equals(desc)) {
                MultiYggdrasilInjector.log("INFO", "Patching " + className + "." + name + desc);
                modified = true;
                // isSignatureValid is an instance method, so 'this' is at slot 0,
                // the PublicKey is at slot 1 (but we ignore it)
                MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
                mv.visitCode();
                mv.visitVarInsn(ALOAD, 0); // load 'this' Property
                mv.visitMethodInsn(INVOKESTATIC, PATCH_OWNER,
                    "validatePropertyAlwaysTrue", "(Ljava/lang/Object;)Z", false);
                mv.visitInsn(IRETURN);
                mv.visitMaxs(1, 0);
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
