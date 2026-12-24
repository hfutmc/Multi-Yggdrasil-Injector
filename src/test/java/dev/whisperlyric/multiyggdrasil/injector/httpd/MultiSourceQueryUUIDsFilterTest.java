package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static dev.whisperlyric.multiyggdrasil.injector.httpd.FakeYggdrasil.Mode.HANG;
import static dev.whisperlyric.multiyggdrasil.injector.httpd.FakeYggdrasil.uuidOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Arrays;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.whisperlyric.multiyggdrasil.injector.config.BaseYggdrasilSource;
import dev.whisperlyric.multiyggdrasil.injector.config.BlessingSkinYggdrasilSource;
import dev.whisperlyric.multiyggdrasil.injector.config.Settings;
import dev.whisperlyric.multiyggdrasil.injector.httpd.FakeSession.Reply;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.Response;

class MultiSourceQueryUUIDsFilterTest {

    private static final String MOJANG_ALICE = uuidOf("mojang", "mojangAlice");
    private static final String SKIN_BOB = uuidOf("skin", "skinBob");

    private FakeYggdrasil mojang;
    private FakeYggdrasil skin;
    private MultiSourceQueryUUIDsFilter filter;

    @BeforeEach
    void startUpstreams() throws IOException {
        mojang = new FakeYggdrasil("mojang");
        skin = new FakeYggdrasil("skin");
        filter = new MultiSourceQueryUUIDsFilter(new SourceRouter(sources(), timeouts(300, 5000)));
    }

    @AfterEach
    void stopUpstreams() {
        mojang.close();
        skin.close();
    }

    private java.util.List<BaseYggdrasilSource> sources() {
        return Arrays.asList(mojang.official("MojangOfficial", 0), skin.blessingSkin("LittleSkin", 1));
    }

    private static Settings timeouts(int connectMs, int readMs) {
        java.util.Map<String, String> options = new java.util.HashMap<>();
        options.put("connectTimeoutMs", Integer.toString(connectMs));
        options.put("readTimeoutMs", Integer.toString(readMs));
        return Settings.parse(options);
    }

    private Reply handle(String domain, String path, FakeSession session) throws IOException {
        Optional<Response> response = filter.handle(null, domain, path, session);
        assertTrue(response.isPresent(), domain + path + " should be handled");
        return new Reply(response.get());
    }

    @Test
    void officialNamesResolveThroughTheirOwnProfilesEndpoint() throws IOException {
        // used to POST api.mojang.com/minecraft (the "/profiles" part was missing), so official
        // players were never found and each lookup paid for a failed request
        Reply reply = handle("api.mojang.com", "/profiles/minecraft", FakeSession.post("[\"mojangAlice\"]"));

        assertEquals(200, reply.status);
        assertEquals("[{\"id\":\"" + MOJANG_ALICE + "\",\"name\":\"mojangAlice\"}]", reply.body);
        assertEquals(1, mojang.requests.get(), "one request, to the right endpoint");
    }

    @Test
    void blessingSkinNamesResolve() throws IOException {
        // {apiRoot}/api/profiles/minecraft is where the Yggdrasil spec (and LittleSkin) serve the
        // lookup; at {apiRoot}/profiles/profiles/minecraft, where it used to be asked, nobody is
        Reply reply = handle("api.mojang.com", "/profiles/minecraft", FakeSession.post("[\"skinBob\"]"));

        assertEquals(200, reply.status);
        assertEquals("[{\"id\":\"" + SKIN_BOB + "\",\"name\":\"skinBob\"}]", reply.body);
        assertEquals(1, mojang.requests.get(), "Mojang, which doesn't have him, is asked once");
        assertEquals(1, skin.requests.get(), "and so is LittleSkin, at the right endpoint");
    }

    @Test
    void aSourceWithoutTheLookupEndpointIsNotReadAsKnowingNobody() throws IOException {
        // a 404 means the endpoint is not there. "Unknown player" is cached by the game for hours;
        // "unavailable" has it asked again next time, with a warning that names the endpoint
        BaseYggdrasilSource misplaced = new BlessingSkinYggdrasilSource("Misplaced", skin.root + "/wrong/", 0);
        MultiSourceQueryUUIDsFilter only = new MultiSourceQueryUUIDsFilter(new SourceRouter(
                java.util.Collections.singletonList(misplaced), timeouts(300, 5000)));

        Optional<Response> response = only.handle(null, "api.mojang.com", "/profiles/minecraft",
                FakeSession.post("[\"skinBob\"]"));

        assertEquals(503, new Reply(response.get()).status);
    }

    @Test
    void unknownNamesComeBackAsAnEmptyList() throws IOException {
        Reply reply = handle("api.mojang.com", "/profiles/minecraft", FakeSession.post("[\"nobody\"]"));

        assertEquals(200, reply.status);
        assertEquals("[]", reply.body);
    }

    @Test
    void servicesBulkLookupAnswersWithDashedUuids() throws IOException {
        Reply reply = handle("api.minecraftservices.com", "/minecraft/profile/lookup/bulk/byname",
                FakeSession.post("[\"mojangAlice\",\"skinBob\"]"));

        assertEquals(200, reply.status);
        assertEquals("[{\"id\":\"" + dashed(MOJANG_ALICE) + "\",\"name\":\"mojangAlice\"},"
                + "{\"id\":\"" + dashed(SKIN_BOB) + "\",\"name\":\"skinBob\"}]", reply.body);
    }

    @Test
    void singleLookupsAnswerInTheirOwnFormat() throws IOException {
        Reply legacy = handle("api.mojang.com", "/users/profiles/minecraft/mojangAlice", FakeSession.get(null));
        assertEquals(200, legacy.status);
        assertEquals("{\"id\":\"" + MOJANG_ALICE + "\",\"name\":\"mojangAlice\"}", legacy.body);

        Reply services = handle("api.minecraftservices.com", "/minecraft/profile/lookup/name/skinBob", FakeSession.get(null));
        assertEquals(200, services.status);
        assertEquals("{\"id\":\"" + dashed(SKIN_BOB) + "\",\"name\":\"skinBob\"}", services.body);

        Reply unknown = handle("api.mojang.com", "/users/profiles/minecraft/nobody", FakeSession.get(null));
        assertEquals(204, unknown.status);
    }

    @Test
    void aNameNoSourceAnswersForIsUnavailableRatherThanUnknown() throws IOException {
        mojang.mode = HANG;
        skin.mode = HANG;
        MultiSourceQueryUUIDsFilter shortTimeouts =
                new MultiSourceQueryUUIDsFilter(new SourceRouter(sources(), timeouts(200, 300)));

        Optional<Response> response = shortTimeouts.handle(null, "api.mojang.com", "/profiles/minecraft",
                FakeSession.post("[\"mojangAlice\"]"));

        // "unknown" would be cached by the game as a fact; an error makes authlib retry instead
        assertEquals(503, new Reply(response.get()).status);
    }

    private static String dashed(String uuid) {
        return uuid.substring(0, 8) + "-" + uuid.substring(8, 12) + "-" + uuid.substring(12, 16)
                + "-" + uuid.substring(16, 20) + "-" + uuid.substring(20);
    }
}
