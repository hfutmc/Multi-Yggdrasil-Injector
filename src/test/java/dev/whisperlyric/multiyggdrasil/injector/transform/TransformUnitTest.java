package dev.whisperlyric.multiyggdrasil.injector.transform;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.IllegalClassFormatException;

import moe.yushi.authlibinjector.transform.ClassTransformer;

/**
 * Runs a transformer over the bytes of a stand-in class (see the {@code com.mojang.authlib}
 * packages of the test sources) and loads the result in its own class loader, so the test sees
 * exactly what the game would load.
 */
abstract class TransformUnitTest {

    static final String AUTHLIB_MINECRAFT_CLIENT = "com.mojang.authlib.minecraft.client.MinecraftClient";
    static final String TEXTURE_URL_CHECKER = "com.mojang.authlib.yggdrasil.TextureUrlChecker";
    static final String DISCOVERY_SERVICE = "com.mojang.authlib.services.MinecraftServicesDiscoveryService";

    /** Loads classes that only need the JDK, without asking the application class path. */
    private static final class IsolatedClassLoader extends ClassLoader {
        IsolatedClassLoader() {
            super(ClassLoader.getPlatformClassLoader());
        }

        Class<?> define(byte[] bytes) {
            return defineClass(null, bytes, 0, bytes.length);
        }
    }

    /** The class as compiled, i.e. what the game ships. */
    Class<?> original(String className) throws IOException {
        return new IsolatedClassLoader().define(classFile(className));
    }

    /** The class after the transformer saw it. */
    Class<?> transformed(ClassTransformer transformer, String className) throws IOException {
        byte[] result = transformBytes(transformer, className);
        return new IsolatedClassLoader().define(result == null ? classFile(className) : result);
    }

    /** The bytes the transformer returns: null when it did not touch the class. */
    byte[] transformBytes(ClassTransformer transformer, String className) throws IOException {
        return transform(transformer, className, classFile(className));
    }

    /**
     * The bytes the transformer returns for the given class file: null when it did not touch it,
     * which is also what authlib-injector answers when it cannot read the class at all.
     */
    byte[] transform(ClassTransformer transformer, String className, byte[] bytes) throws IOException {
        try {
            return transformer.transform(null, className.replace('.', '/'), null, null, bytes);
        } catch (IllegalClassFormatException e) {
            // ClassFileTransformer's signature; ClassTransformer swallows failures itself
            throw new IllegalStateException(e);
        }
    }

    /** The class as compiled, but with the given class file major version (65 = Java 21, 69 = Java 25). */
    static byte[] withMajorVersion(byte[] classFile, int majorVersion) {
        byte[] bytes = classFile.clone();
        // unsigned short at offset 6, after the magic number and the minor version
        bytes[6] = (byte) (majorVersion >>> 8);
        bytes[7] = (byte) majorVersion;
        return bytes;
    }

    static int majorVersion(byte[] classFile) {
        return ((classFile[6] & 0xff) << 8) | (classFile[7] & 0xff);
    }

    /** The bytes of the stand-in class as compiled. */
    static byte[] classFile(String className) throws IOException {
        try (InputStream in = TransformUnitTest.class.getResourceAsStream("/" + className.replace('.', '/') + ".class")) {
            if (in == null) {
                throw new IOException("stand-in class not found: " + className);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
}
