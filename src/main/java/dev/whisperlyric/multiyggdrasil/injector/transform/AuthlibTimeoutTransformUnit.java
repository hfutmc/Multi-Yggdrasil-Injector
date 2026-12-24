package dev.whisperlyric.multiyggdrasil.injector.transform;

import java.util.Optional;

import moe.yushi.authlibinjector.internal.org.objectweb.asm.ClassVisitor;
import moe.yushi.authlibinjector.internal.org.objectweb.asm.MethodVisitor;
import moe.yushi.authlibinjector.internal.org.objectweb.asm.Opcodes;
import moe.yushi.authlibinjector.transform.TransformContext;
import moe.yushi.authlibinjector.transform.TransformUnit;

/**
 * Rewrites the timeout authlib allows for its HTTP requests.
 * <p>
 * {@code com.mojang.authlib.minecraft.client.MinecraftClient} talks to this injector's local
 * proxy with a hard-coded 5000ms connect/read timeout. {@code CONNECT_TIMEOUT_MS} and
 * {@code READ_TIMEOUT_MS} are compile-time constants inlined into {@code createUrlConnection},
 * so nothing short of rewriting the method can change them. Everything the injector does
 * upstream has to finish inside that budget, which is too tight for consulting several
 * Yggdrasil sources.
 */
public class AuthlibTimeoutTransformUnit implements TransformUnit {

    /** the value authlib compiles into MinecraftClient.createUrlConnection */
    public static final int AUTHLIB_TIMEOUT_MS = 5000;

    private final int timeoutMs;

    public AuthlibTimeoutTransformUnit(int timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    @Override
    public Optional<ClassVisitor> transform(
            ClassLoader classLoader,
            String className,
            ClassVisitor writer,
            TransformContext ctx) {

        if (!"com.mojang.authlib.minecraft.client.MinecraftClient".equals(className)) {
            return Optional.empty();
        }

        return Optional.of(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String desc,
                    String signature, String[] exceptions) {

                MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
                if (!"createUrlConnection".equals(name)
                        || !"(Ljava/net/URL;)Ljava/net/HttpURLConnection;".equals(desc)) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitIntInsn(int opcode, int operand) {
                        if ((opcode == Opcodes.SIPUSH || opcode == Opcodes.BIPUSH)
                                && operand == AUTHLIB_TIMEOUT_MS) {
                            emitTimeout();
                            return;
                        }
                        super.visitIntInsn(opcode, operand);
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        if (value instanceof Integer && ((Integer) value).intValue() == AUTHLIB_TIMEOUT_MS) {
                            emitTimeout();
                            return;
                        }
                        super.visitLdcInsn(value);
                    }

                    private void emitTimeout() {
                        // the only integers in this method are the two timeouts
                        ctx.markModified();
                        super.visitLdcInsn(Integer.valueOf(timeoutMs));
                    }
                };
            }
        });
    }

    @Override
    public String toString() {
        return "Authlib HTTP Timeout Transformer";
    }
}
