package dev.whisperlyric.multiyggdrasil.injector.transform;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;

import org.junit.jupiter.api.Test;

import moe.yushi.authlibinjector.transform.ClassTransformer;

class AuthlibTimeoutTransformUnitTest extends TransformUnitTest {

    private ClassTransformer withTimeout(int timeoutMs) {
        ClassTransformer transformer = new ClassTransformer();
        transformer.units.add(new AuthlibTimeoutTransformUnit(timeoutMs));
        return transformer;
    }

    private static int[] timeouts(Class<?> minecraftClient) throws Exception {
        return (int[]) minecraftClient.getMethod("timeouts").invoke(null);
    }

    @Test
    void raisesBothTimeouts() throws Exception {
        assertArrayEquals(new int[] { 5000, 5000 }, timeouts(original(AUTHLIB_MINECRAFT_CLIENT)));

        assertArrayEquals(new int[] { 12000, 12000 }, timeouts(transformed(withTimeout(12000), AUTHLIB_MINECRAFT_CLIENT)));
    }

    @Test
    void authlibsOwnValueSurvivesTheRewrite() throws Exception {
        assertArrayEquals(new int[] { 5000, 5000 }, timeouts(transformed(withTimeout(5000), AUTHLIB_MINECRAFT_CLIENT)));
    }

    @Test
    void otherClassesAreLeftAlone() throws IOException {
        assertNull(transformBytes(withTimeout(12000), TEXTURE_URL_CHECKER));
    }

    @Test
    void classesCompiledForJava25AreTransformedToo() throws IOException {
        // authlib 13 (MC 26.4) is compiled for Java 25: class file major version 69. The ASM that
        // does the rewriting (the one bundled in authlib-injector) must be able to read it: one
        // that cannot leaves every class unpatched, with nothing but a warning in the log.
        byte[] java25 = withMajorVersion(classFile(AUTHLIB_MINECRAFT_CLIENT), 69);

        byte[] result = transform(withTimeout(12000), AUTHLIB_MINECRAFT_CLIENT, java25);

        assertNotNull(result, "authlib-injector answers null when it cannot read the class");
        assertEquals(69, majorVersion(result), "the class keeps its Java 25 format");
        assertNotEquals(java25, result);
    }
}
