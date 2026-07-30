package dev.whisperlyric.multiyggdrasil.injector.transform;

import org.objectweb.asm.ClassVisitor;

import java.util.Optional;

public interface TransformUnit {
    Optional<ClassVisitor> transform(ClassLoader classLoader, String className,
                                      byte[] originalClass, ClassVisitor writer);
}
