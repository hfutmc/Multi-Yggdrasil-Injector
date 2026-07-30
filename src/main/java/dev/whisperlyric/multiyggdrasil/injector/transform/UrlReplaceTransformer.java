package dev.whisperlyric.multiyggdrasil.injector.transform;

import org.objectweb.asm.*;

import java.util.*;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;

import static org.objectweb.asm.Opcodes.*;

/**
 * Bytecode transformer that replaces Mojang/Yggdrasil URL constants with local proxy address.
 * All authlib network traffic is intercepted and rerouted through the embedded HTTP server.
 */
public class UrlReplaceTransformer implements TransformUnit {

    private static final Set<String> KNOWN_HOSTS = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList(
            "sessionserver.mojang.com",
            "api.minecraftservices.com",
            "api.mojang.com",
            "authserver.mojang.com"
        ))
    );

    private final String proxyBase;

    public UrlReplaceTransformer(String proxyBase) {
        this.proxyBase = proxyBase; // e.g. "http://127.0.0.1:12345"
    }

    // --- pre-scan: extract all String constants from a class ---

    private static Set<String> extractStrings(byte[] classBytes) {
        ClassReader reader = new ClassReader(classBytes);
        Set<String> strings = new LinkedHashSet<>();
        int count = reader.getItemCount();
        char[] buf = new char[reader.getMaxStringLength()];
        for (int i = 1; i < count; i++) {
            int offset = reader.getItem(i);
            if (offset == 0) continue;
            if (reader.readByte(offset - 1) == 8) { // CONSTANT_String
                strings.add((String) reader.readConst(i, buf));
            }
        }
        return strings;
    }

    private static boolean needsRewrite(Set<String> constants) {
        for (String s : constants) {
            if (transformOnce(s) != null) return true;
        }
        return false;
    }

    // --- URL transformation ---

    /**
     * If the string is a URL pointing to a known Mojang host, return the suffix (path + query).
     * Returns null if the host is not a known Mojang host.
     */
    static String transformOnce(String input) {
        String lower = input.toLowerCase(Locale.ROOT);
        for (String host : KNOWN_HOSTS) {
            // Match: https://HOST[/...]?  or  http://HOST[/...]?
            for (String scheme : new String[]{"https://", "http://"}) {
                String prefix = scheme + host;
                if (lower.startsWith(prefix)) {
                    // everything after the host
                    String suffix = input.substring(prefix.length());
                    return suffix.isEmpty() ? "/" : suffix;
                }
            }
        }
        return null;
    }

    /**
     * Transform a full Mojang URL into local proxy URL.
     */
    private String rewrite(String original) {
        String suffix = transformOnce(original);
        return suffix != null ? proxyBase + suffix : original;
    }

    // --- TransformUnit ---

    @Override
    public Optional<ClassVisitor> transform(ClassLoader classLoader, String className,
                                             byte[] originalClass, ClassVisitor writer) {
        Set<String> constants = extractStrings(originalClass);
        boolean matches = needsRewrite(constants);
        if (className.contains("authlib") || className.contains("yggdrasil")
            || className.contains("SessionService") || className.contains("mojang")) {
            MultiYggdrasilInjector.log("INFO",
                "Scan " + className + ": " + constants.size() + " strings, match=" + matches);
            for (String c : constants) {
                if (c.length() > 8) { // skip tiny strings
                    MultiYggdrasilInjector.log("INFO",
                        "  \"" + (c.length() > 100 ? c.substring(0, 100) + "..." : c) + "\"");
                }
            }
        }
        if (matches) {
            MultiYggdrasilInjector.log("INFO",
                "Transforming URLs in " + className + " → " + constants.size() + " strings");
        }
        if (!matches) {
            return Optional.empty();
        }
        return Optional.of(new RewritingClassVisitor(Opcodes.ASM9, writer, constants));
    }

    // --- ClassVisitor that replaces LDC and invokedynamic constants ---

    private class RewritingClassVisitor extends ClassVisitor {
        private final Set<String> candidates;

        RewritingClassVisitor(int api, ClassVisitor cv, Set<String> candidates) {
            super(api, cv);
            this.candidates = candidates;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String desc,
                                          String signature, String[] exceptions) {
            return new MethodVisitor(ASM9, super.visitMethod(access, name, desc, signature, exceptions)) {

                @Override
                public void visitLdcInsn(Object cst) {
                    if (cst instanceof String && candidates.contains(cst)) {
                        String rewritten = rewrite((String) cst);
                        if (!rewritten.equals(cst)) {
                            super.visitLdcInsn(rewritten);
                            return;
                        }
                    }
                    super.visitLdcInsn(cst);
                }

                @Override
                public void visitInvokeDynamicInsn(String name, String descriptor,
                                                    Handle bsm, Object... bsmArgs) {
                    for (int i = 0; i < bsmArgs.length; i++) {
                        if (bsmArgs[i] instanceof String && candidates.contains(bsmArgs[i])) {
                            bsmArgs[i] = rewrite((String) bsmArgs[i]);
                        }
                    }
                    super.visitInvokeDynamicInsn(name, descriptor, bsm, bsmArgs);
                }
            };
        }
    }

    @Override
    public String toString() {
        return "URL Replace Transformer → " + proxyBase;
    }
}
