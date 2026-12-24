package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static dev.whisperlyric.multiyggdrasil.injector.httpd.FakeYggdrasil.Mode.HANG;
import static dev.whisperlyric.multiyggdrasil.injector.httpd.FakeYggdrasil.uuidOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.whisperlyric.multiyggdrasil.injector.config.Settings;
import dev.whisperlyric.multiyggdrasil.injector.httpd.FakeSession.Reply;

class FallbackProxyFilterTest {

    private FakeYggdrasil mojang;
    private FakeYggdrasil skin;

    @BeforeEach
    void startUpstreams() throws IOException {
        mojang = new FakeYggdrasil("mojang");
        skin = new FakeYggdrasil("skin");
    }

    @AfterEach
    void stopUpstreams() {
        mojang.close();
        skin.close();
    }

    private static Settings timeouts(int connectMs, int readMs) {
        Map<String, String> options = new HashMap<>();
        options.put("connectTimeoutMs", Integer.toString(connectMs));
        options.put("readTimeoutMs", Integer.toString(readMs));
        return Settings.parse(options);
    }

    private FallbackProxyFilter filter(Settings settings) {
        return new FallbackProxyFilter(new MultiSourceURLRedirector(mojang.official("MojangOfficial", 0)), settings);
    }

    @Test
    void claimsTheDomainsMappedToASource() {
        FallbackProxyFilter filter = filter(timeouts(300, 5000));

        assertTrue(filter.canHandle("api.mojang.com"));
        assertTrue(filter.canHandle("sessionserver.mojang.com"));
        assertTrue(filter.canHandle("api.minecraftservices.com"));
        assertFalse(filter.canHandle("skins.minecraft.net"), "not mapped to a source: must stay direct");
        assertFalse(filter.canHandle("textures.minecraft.net"));
        assertEquals(0, mojang.requests.get() + skin.requests.get());
    }

    @Test
    void passesStatusBodyAndContentTypeThrough() throws IOException {
        FallbackProxyFilter filter = filter(timeouts(300, 5000));

        Reply join = new Reply(filter.handle(null, "authserver.mojang.com", "/session/minecraft/join",
                FakeSession.post("{\"accessToken\":\"x\",\"selectedProfile\":{\"id\":\"" + uuidOf("mojang", "mojangAlice")
                        + "\",\"name\":\"mojangAlice\"}}")).get());
        assertEquals(204, join.status);

        Reply unknown = new Reply(filter.handle(null, "api.mojang.com", "/nothing/here", FakeSession.get(null)).get());
        assertEquals(404, unknown.status);
        assertEquals("{\"error\":\"NotFound\"}", unknown.body);
        assertEquals("application/json", unknown.headers.get("Content-Type"));
        assertEquals(2, mojang.requests.get(), "everything goes to the first source");
        assertEquals(0, skin.requests.get());
    }

    @Test
    void keepsTheQueryString() throws IOException {
        Reply reply = new Reply(filter(timeouts(300, 5000)).handle(null, "api.mojang.com",
                "/users/profiles/minecraft/mojangAlice", FakeSession.get("at=1700000000000")).get());

        assertEquals(200, reply.status);
        assertTrue(reply.body.contains("\"name\":\"mojangAlice\""), reply.body);
    }

    @Test
    void givesUpWhenTheUpstreamNeverAnswers() throws IOException {
        mojang.mode = HANG;
        long start = System.nanoTime();

        Reply reply = new Reply(filter(timeouts(200, 300)).handle(null, "api.mojang.com", "/nothing/here",
                FakeSession.get(null)).get());

        // URLProcessor's own reverse proxy would wait on this forever
        assertEquals(502, reply.status);
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsed >= 250, "should have waited for the read timeout, took " + elapsed + "ms");
        assertTrue(elapsed < 2500, "should have given up at the read timeout, took " + elapsed + "ms");
    }
}
