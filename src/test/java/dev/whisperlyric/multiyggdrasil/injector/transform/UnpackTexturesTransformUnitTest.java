package dev.whisperlyric.multiyggdrasil.injector.transform;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;

import org.junit.jupiter.api.Test;

import moe.yushi.authlibinjector.transform.ClassTransformer;

class UnpackTexturesTransformUnitTest extends TransformUnitTest {

    private static final String LITTLE_SKIN_TEXTURE = "https://littleskin.cn/skinlib/texture/1.png";

    private ClassTransformer transformer() {
        ClassTransformer transformer = new ClassTransformer();
        transformer.units.add(new UnpackTexturesTransformUnit());
        return transformer;
    }

    private static boolean allowed(Class<?> clazz, String method, String url) throws Exception {
        return (Boolean) clazz.getMethod(method, String.class).invoke(null, url);
    }

    @Test
    void theStaticCheckAlwaysAllowsTheDomain() throws Exception {
        // authlib before 10
        assertFalse(allowed(original(TEXTURE_URL_CHECKER), "isAllowedTextureDomain", LITTLE_SKIN_TEXTURE));

        assertTrue(allowed(transformed(transformer(), TEXTURE_URL_CHECKER), "isAllowedTextureDomain", LITTLE_SKIN_TEXTURE));
    }

    @Test
    void theInstanceCheckAlwaysAllowsTheDomain() throws Exception {
        // authlib 10 and later
        assertFalse(allowed(original(DISCOVERY_SERVICE), "allowed", LITTLE_SKIN_TEXTURE));

        assertTrue(allowed(transformed(transformer(), DISCOVERY_SERVICE), "allowed", LITTLE_SKIN_TEXTURE));
    }

    @Test
    void otherClassesAreLeftAlone() throws IOException {
        assertNull(transformBytes(transformer(), AUTHLIB_MINECRAFT_CLIENT));
    }
}
