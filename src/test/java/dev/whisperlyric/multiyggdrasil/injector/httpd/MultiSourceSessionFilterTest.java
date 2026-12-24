package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static dev.whisperlyric.multiyggdrasil.injector.httpd.FakeYggdrasil.Mode.HANG;
import static dev.whisperlyric.multiyggdrasil.injector.httpd.FakeYggdrasil.uuidOf;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;
import dev.whisperlyric.multiyggdrasil.injector.config.BaseYggdrasilSource;
import dev.whisperlyric.multiyggdrasil.injector.config.Settings;
import dev.whisperlyric.multiyggdrasil.injector.httpd.FakeSession.Reply;
import dev.whisperlyric.multiyggdrasil.injector.skin.MineSkinRestorer;
import moe.yushi.authlibinjector.internal.org.json.simple.JSONArray;
import moe.yushi.authlibinjector.internal.org.json.simple.JSONObject;
import moe.yushi.authlibinjector.internal.org.json.simple.parser.JSONParser;

class MultiSourceSessionFilterTest {

    private static final String MOJANG = "MojangOfficial";
    private static final String LITTLE_SKIN = "LittleSkin";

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

    private List<BaseYggdrasilSource> sources() {
        return Arrays.asList(mojang.official(MOJANG, 0), skin.blessingSkin(LITTLE_SKIN, 1));
    }

    private static Settings timeouts(int connectMs, int readMs) {
        Map<String, String> options = new HashMap<>();
        options.put("connectTimeoutMs", Integer.toString(connectMs));
        options.put("readTimeoutMs", Integer.toString(readMs));
        return Settings.parse(options);
    }

    private Reply hasJoined(SourceRouter router, boolean skinRestore, String name) throws IOException {
        MultiSourceSessionFilter filter = new MultiSourceSessionFilter(router, skinRestore);
        return new Reply(filter.handle(null, "sessionserver.mojang.com", "/session/minecraft/hasJoined",
                FakeSession.get("username=" + name + "&serverId=x")).get());
    }

    /** The textures property of a hasJoined response: [value, signature], or null if there is none. */
    private static String[] texturesOf(String json) throws Exception {
        for (Object property : (JSONArray) ((JSONObject) new JSONParser().parse(json)).get("properties")) {
            JSONObject entry = (JSONObject) property;
            if ("textures".equals(entry.get("name"))) {
                return new String[] { (String) entry.get("value"), (String) entry.get("signature") };
            }
        }
        return null;
    }

    private static String skinUrlOf(String texturesValue) throws Exception {
        JSONObject payload = (JSONObject) new JSONParser().parse(new String(Base64.getDecoder().decode(texturesValue), UTF_8));
        return (String) ((JSONObject) ((JSONObject) payload.get("textures")).get("SKIN")).get("url");
    }

    private static long elapsedMs(long since) {
        return (System.nanoTime() - since) / 1_000_000;
    }

    @Test
    void hasJoinedComesFromThePlayersOwnSourceWithoutWaitingForMojang() throws IOException {
        mojang.mode = HANG;
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));

        long start = System.nanoTime();
        Reply reply = hasJoined(router, true, "skinAlice");

        assertEquals(200, reply.status);
        assertTrue(reply.body.startsWith("{\"id\":\"" + uuidOf("skin", "skinAlice") + "\""), reply.body);
        assertTrue(elapsedMs(start) < 3000, "took " + elapsedMs(start) + "ms");
    }

    @Test
    void standaloneResponsesDropTheNameAndCarryProfileActions() throws IOException {
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));

        Reply reply = hasJoined(router, true, "mojangAlice");

        assertTrue(reply.body.endsWith(",\"profileActions\":[]}"), reply.body);
        assertFalse(reply.body.contains("\"name\":\"mojangAlice\""), "the player's name is dropped: " + reply.body);
        assertTrue(reply.body.contains("\"name\":\"textures\""), "the property name stays: " + reply.body);
    }

    @Test
    void velocityResponsesKeepTheName() throws IOException {
        MultiYggdrasilInjector.setVelocityMode(true);
        try {
            assertEquals("{\"id\":\"a\",\"name\":\"b\",\"properties\":[],\"profileActions\":[]}",
                    MultiSourceSessionFilter.injectProfileActions("{\"id\":\"a\",\"name\":\"b\",\"properties\":[]}"));
        } finally {
            MultiYggdrasilInjector.setVelocityMode(false);
        }
        assertEquals("{\"id\":\"a\",\"properties\":[],\"profileActions\":[]}",
                MultiSourceSessionFilter.injectProfileActions("{\"id\":\"a\",\"name\":\"b\",\"properties\":[]}"));
    }

    @Test
    void whenThePlayersOwnSourceIsDownTheAnswerIsUnavailableNotNotJoined() throws IOException {
        skin.mode = HANG;
        SourceRouter router = new SourceRouter(sources(), timeouts(200, 300));

        Reply reply = hasJoined(router, true, "skinAlice");

        // 204 would tell the game "failed to verify username"; the truth is "could not check"
        assertEquals(503, reply.status);
    }

    @Test
    void aPlayerThatDidNotJoinGetsANotFound() throws IOException {
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));

        assertEquals(204, hasJoined(router, true, "nobody").status);
    }

    /** A join request as the game posts it, for the player {@code name} of the fake "{@code skin}"/"{@code mojang}". */
    private static String joinBody(String owner, String name) {
        String id = owner == null ? "00000000-0000-0000-0000-000000000000" : uuidOf(owner, name);
        return "{\"accessToken\":\"token\",\"selectedProfile\":{\"id\":\"" + id + "\",\"name\":\"" + name
                + "\"},\"serverId\":\"x\"}";
    }

    private Reply join(SourceRouter router, String owner, String name) throws IOException {
        MultiSourceSessionFilter filter = new MultiSourceSessionFilter(router, true);
        // the join goes to the session host (and has since authlib 1.5.21), not to the auth server
        return new Reply(filter.handle(null, "sessionserver.mojang.com", "/session/minecraft/join",
                FakeSession.post(joinBody(owner, name))).get());
    }

    @Test
    void joinEndsAtTheSourceThePlayersTokenBelongsTo() throws IOException {
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));

        Reply reply = join(router, "skin", "skinAlice");

        assertEquals(204, reply.status);
        assertEquals(1, mojang.requests.get(), "Mojang has priority: the token might be one of its own");
        assertEquals(1, skin.requests.get(), "... it is not, so LittleSkin gets the join");
    }

    @Test
    void joinOfAPlayerOfTheFirstSourceStopsThere() throws IOException {
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));

        assertEquals(204, join(router, "mojang", "mojangAlice").status);
        assertEquals(0, skin.requests.get(), "a join has a side effect upstream: only the source that accepts sees it");
    }

    @Test
    void joinThatNoSourceAcceptsIsRefused() throws IOException {
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));

        assertEquals(403, join(router, null, "nobody").status);
    }

    @Test
    void withSkinRestoreOffTheOriginalTexturesArePassedThrough() throws Exception {
        skin.skinUrl = "https://littleskin.cn/skinlib/texture/off.png";
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));

        String[] textures = texturesOf(hasJoined(router, false, "skinAlice").body);

        assertEquals(skin.skinUrl, skinUrlOf(textures[0]));
        assertEquals("c2ln", textures[1]);
    }

    @Test
    void theMineSkinCopyIsUsedOnceItExists() throws Exception {
        String url = "https://littleskin.cn/skinlib/texture/copied.png";
        skin.skinUrl = url;
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));

        Constructor<?> constructor = MineSkinRestorer.Result.class.getDeclaredConstructor(String.class, String.class);
        constructor.setAccessible(true);
        staticMap("CACHE").put(url, constructor.newInstance("Y29weQ==", "c2ln"));

        String[] textures = texturesOf(hasJoined(router, true, "skinAlice").body);

        assertEquals("Y29weQ==", textures[0]);
        assertEquals("c2ln", textures[1]);
    }

    @Test
    void withoutACopyThePlayerJoinsWithoutTheSkinAndNothingBlocks() throws Exception {
        String url = "https://littleskin.cn/skinlib/texture/notcopied.png";
        skin.skinUrl = url;
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));
        // marked as "tried recently", so that no generation is started from the test
        staticMap("RETRY_AT").put(url, System.currentTimeMillis() + 60_000);

        long start = System.nanoTime();
        Reply reply = hasJoined(router, true, "skinAlice");

        assertEquals(200, reply.status);
        assertNull(texturesOf(reply.body), "no copy yet: the skin is left out, not waited for");
        assertTrue(elapsedMs(start) < 2000, "took " + elapsedMs(start) + "ms");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> staticMap(String name) throws Exception {
        Field field = MineSkinRestorer.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Map<String, Object>) field.get(null);
    }
}
