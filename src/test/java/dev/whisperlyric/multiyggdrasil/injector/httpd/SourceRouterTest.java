package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static dev.whisperlyric.multiyggdrasil.injector.httpd.FakeYggdrasil.Mode.HANG;
import static dev.whisperlyric.multiyggdrasil.injector.httpd.FakeYggdrasil.Mode.HEALTHY;
import static dev.whisperlyric.multiyggdrasil.injector.httpd.FakeYggdrasil.Mode.SLOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.whisperlyric.multiyggdrasil.injector.config.BaseYggdrasilSource;
import dev.whisperlyric.multiyggdrasil.injector.config.Settings;

class SourceRouterTest {

    private static final String MOJANG = "MojangOfficial";
    private static final String LITTLE_SKIN = "LittleSkin";

    private FakeYggdrasil mojang;
    private FakeYggdrasil skin;
    // the same instances for the whole test: the router tracks health per source object
    private BaseYggdrasilSource mojangSource;
    private BaseYggdrasilSource littleSkinSource;

    @BeforeEach
    void startUpstreams() throws IOException {
        mojang = new FakeYggdrasil("mojang");
        skin = new FakeYggdrasil("skin");
        mojangSource = mojang.official(MOJANG, 0);
        littleSkinSource = skin.blessingSkin(LITTLE_SKIN, 1);
    }

    @AfterEach
    void stopUpstreams() {
        mojang.close();
        skin.close();
    }

    /** Mojang first (ordinal 0), as in the default config. */
    private List<BaseYggdrasilSource> sources() {
        return Arrays.asList(mojangSource, littleSkinSource);
    }

    private static Settings timeouts(int connectMs, int readMs) {
        Map<String, String> options = new HashMap<>();
        options.put("connectTimeoutMs", Integer.toString(connectMs));
        options.put("readTimeoutMs", Integer.toString(readMs));
        return Settings.parse(options);
    }

    /** Asks a source whether the player has joined, the way the session filter does. */
    private static SourceRouter.Lookup<String> hasJoined(SourceRouter router, String name) {
        return source -> {
            UpstreamClient.Result response = router.getHttp().get(
                    source.getSessionRoot() + "/session/minecraft/hasJoined?username=" + name + "&serverId=x");
            if (response.status == 200) {
                return SourceRouter.Answer.found(source.getName());
            }
            return response.status == 204 ? SourceRouter.Answer.notFound() : SourceRouter.Answer.invalid();
        };
    }

    private static long elapsedMs(long since) {
        return (System.nanoTime() - since) / 1_000_000;
    }

    @Test
    void doesNotWaitForAHungHigherPrioritySource() {
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));
        mojang.mode = HANG;

        long start = System.nanoTime();
        SourceRouter.Result<String> result = router.lookup(SourceRouter.nameKey("skinAlice"), false, hasJoined(router, "skinAlice"));

        assertTrue(result.value().isPresent(), "the player joined on LittleSkin, which is up");
        assertEquals(LITTLE_SKIN, result.source().get().getName());
        // a player of the second source must not pay for the first source's 5s read timeout
        assertTrue(elapsedMs(start) < 3000, "took " + elapsedMs(start) + "ms");
    }

    @Test
    void asksOnlyTheRememberedSourceTheNextTime() {
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));

        router.lookup(SourceRouter.nameKey("skinAlice"), false, hasJoined(router, "skinAlice"));
        int mojangBefore = mojang.requests.get();
        int skinBefore = skin.requests.get();

        SourceRouter.Result<String> result = router.lookup(SourceRouter.nameKey("skinAlice"), false, hasJoined(router, "skinAlice"));

        assertTrue(result.value().isPresent());
        assertEquals(mojangBefore, mojang.requests.get(), "Mojang should not be asked again");
        assertEquals(skinBefore + 1, skin.requests.get(), "LittleSkin is the only one asked");
    }

    @Test
    void movesAPlayerToTheSourceThatAnswersForThemNow() {
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));
        // last time, Mojang answered for this name (it can be registered on both sources)
        router.remember(SourceRouter.nameKey("skinDave"), mojangSource);

        // now Mojang says "not mine" (204) and LittleSkin's player with the same name logs in
        assertEquals(LITTLE_SKIN, router.lookup(SourceRouter.nameKey("skinDave"), false, hasJoined(router, "skinDave"))
                .source().get().getName());
        // ... and is remembered there: Mojang is not asked any more
        int mojangBefore = mojang.requests.get();
        assertEquals(LITTLE_SKIN, router.lookup(SourceRouter.nameKey("skinDave"), false, hasJoined(router, "skinDave"))
                .source().get().getName());
        assertEquals(mojangBefore, mojang.requests.get());
    }

    @Test
    void nameLookupsWaitForHigherPrioritySources() {
        // Mojang is slow and says "not mine"; LittleSkin answers at once
        mojang.mode = SLOW;
        mojang.delayMs = 1200;
        SourceRouter plain = new SourceRouter(sources(), timeouts(300, 5000));
        // warm up the HTTP stacks before measuring anything
        plain.lookup(SourceRouter.nameKey("skinAlice"), false, hasJoined(plain, "skinAlice"));

        long start = System.nanoTime();
        SourceRouter.Result<String> fast = plain.lookup(SourceRouter.nameKey("skinBob"), false, hasJoined(plain, "skinBob"));
        assertEquals(LITTLE_SKIN, fast.source().get().getName());
        assertTrue(elapsedMs(start) < 1000, "a plain lookup takes the first match, took " + elapsedMs(start) + "ms");

        // a name lookup waits: Mojang might have a player with the same name, and it has priority
        SourceRouter byPriority = new SourceRouter(sources(), timeouts(300, 5000));
        start = System.nanoTime();
        SourceRouter.Result<String> slow = byPriority.lookupName("skinBob", hasJoined(byPriority, "skinBob"));
        assertEquals(LITTLE_SKIN, slow.source().get().getName());
        assertTrue(elapsedMs(start) >= 1100, "should have waited for Mojang, took " + elapsedMs(start) + "ms");
    }

    @Test
    void nameLookupLetsTheHigherPrioritySourceWinWhenBothHaveTheName() {
        mojang.mode = SLOW;
        mojang.delayMs = 2500;
        mojang.claimsEveryone = true;
        skin.claimsEveryone = true;

        // the first match is LittleSkin's, and no other source can own a joined session
        SourceRouter plain = new SourceRouter(sources(), timeouts(300, 5000));
        assertEquals(LITTLE_SKIN, plain.lookup(SourceRouter.nameKey("anyone"), false, hasJoined(plain, "anyone"))
                .source().get().getName());

        // for a name, Mojang's answer outranks the earlier one
        SourceRouter byPriority = new SourceRouter(sources(), timeouts(300, 5000));
        assertEquals(MOJANG, byPriority.lookupName("anyone", hasJoined(byPriority, "anyone")).source().get().getName());
    }

    @Test
    void pausesASourceThatKeepsFailingAndProbesItOnceThePauseIsOver() {
        SourceRouter router = new SourceRouter(sources(), timeouts(200, 300), 400, 2000, 100);
        skin.mode = HANG;

        for (int i = 0; i < 3; i++) {
            assertFalse(router.lookup(SourceRouter.nameKey("skinCarl"), false, hasJoined(router, "skinCarl")).isComplete());
        }
        assertTrue(router.isPaused(littleSkinSource), "three failures in a row should pause the source");

        // while it is paused, nobody waits for it
        int asked = skin.requests.get();
        long start = System.nanoTime();
        SourceRouter.Result<String> paused = router.lookup(SourceRouter.nameKey("skinCarl"), false, hasJoined(router, "skinCarl"));
        assertFalse(paused.value().isPresent());
        assertFalse(paused.isComplete(), "\"nobody has it\" is not ours to claim while a source is paused");
        assertTrue(elapsedMs(start) < 250, "took " + elapsedMs(start) + "ms");
        assertEquals(asked, skin.requests.get(), "a paused source is not asked");

        // it comes back: the first request after the pause is a probe, and finds the player again
        skin.mode = HEALTHY;
        try {
            Thread.sleep(450);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertEquals(LITTLE_SKIN, router.lookup(SourceRouter.nameKey("skinCarl"), false, hasJoined(router, "skinCarl"))
                .source().get().getName());
        assertFalse(router.isPaused(littleSkinSource));
    }

    @Test
    void notFoundIsOnlyFinalWhenEverySourceAnswered() {
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));

        SourceRouter.Result<String> nobody = router.lookup(SourceRouter.nameKey("nobody"), false, hasJoined(router, "nobody"));

        assertFalse(nobody.value().isPresent());
        assertTrue(nobody.isComplete(), "both sources were asked and both said no");
    }

    @Test
    void withASingleSourceNotJoinedIsFinal() {
        List<BaseYggdrasilSource> only = Collections.singletonList(mojangSource);
        SourceRouter router = new SourceRouter(only, timeouts(300, 5000));
        router.remember(SourceRouter.nameKey("mojangAlice"), mojangSource);

        // the remembered source is also the only one; when it says "not joined" nobody is left to ask
        SourceRouter.Result<String> result = router.lookup(SourceRouter.nameKey("mojangAlice"), false, hasJoined(router, "nobody"));

        assertFalse(result.value().isPresent());
        assertTrue(result.isComplete(), "an outage would be wrong: the one source there is answered");
    }

    @Test
    void aMatchThatArrivesWhileTheRequestsAreCheckedIsNotOverlooked() {
        // Both sources answer at once. Whether their answers land before, between or after the
        // router's checks must not matter: the answer is the match, never "nobody has it".
        // (Seen about once in 50 attempts before the checks read the requests only once.)
        for (int attempt = 0; attempt < 300; attempt++) {
            SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));

            SourceRouter.Result<String> result = router.lookup(SourceRouter.nameKey("skinAlice"), false,
                    hasJoined(router, "skinAlice"));

            assertTrue(result.value().isPresent(),
                    "attempt " + attempt + ": the match was reported as " + (result.isComplete() ? "not joined" : "unavailable"));
        }
    }

    @Test
    void firstMatchStopsAtTheSourceThatAccepts() {
        SourceRouter router = new SourceRouter(sources(), timeouts(300, 5000));
        mojang.claimsEveryone = true;

        // join requests have a side effect upstream, so no source after the one that accepts may see it
        SourceRouter.Result<String> joined = router.firstMatch(hasJoined(router, "mojangAlice"));
        assertTrue(joined.value().isPresent());
        assertEquals(1, mojang.requests.get());
        assertEquals(0, skin.requests.get(), "Mojang accepted, LittleSkin must not be asked");

        SourceRouter.Result<Boolean> refused = router.firstMatch(source -> SourceRouter.Answer.notFound());
        assertFalse(refused.value().isPresent());
        assertTrue(refused.isComplete(), "every source answered: a refusal, not an outage");

        SourceRouter.Result<Boolean> unreachable = router.firstMatch(source -> {
            throw new IOException("connection reset");
        });
        assertFalse(unreachable.value().isPresent());
        assertFalse(unreachable.isComplete(), "no source answered: not a refusal");
    }
}
