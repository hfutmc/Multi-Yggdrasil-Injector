package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static dev.whisperlyric.multiyggdrasil.injector.httpd.FakeYggdrasil.Mode.HANG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;

import org.junit.jupiter.api.Test;

class UpstreamClientTest {

    private static long elapsedMs(long since) {
        return (System.nanoTime() - since) / 1_000_000;
    }

    @Test
    void aSourceThatNeverAnswersHitsTheReadTimeout() throws IOException {
        try (FakeYggdrasil hanging = new FakeYggdrasil("hang")) {
            hanging.mode = HANG;

            long start = System.nanoTime();
            assertThrows(IOException.class, () -> new UpstreamClient(200, 300).get(hanging.root + "/anything"));

            long elapsed = elapsedMs(start);
            assertTrue(elapsed >= 250, "gave up too early: " + elapsed + "ms");
            assertTrue(elapsed < 2500, "did not time out: " + elapsed + "ms");
        }
    }

    @Test
    void aRefusedConnectionIsAnIOException() throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }

        assertThrows(IOException.class, () -> new UpstreamClient(200, 2000).get("http://127.0.0.1:" + port + "/"));
    }

    @Test
    void errorStatusesAreReturnedNotThrown() throws IOException {
        try (FakeYggdrasil upstream = new FakeYggdrasil("upstream")) {
            UpstreamClient.Result result = new UpstreamClient(200, 2000).get(upstream.root + "/nothing/here");

            assertEquals(404, result.status);
            assertEquals("{\"error\":\"NotFound\"}", result.body);
        }
    }

    @Test
    void aBodyLargerThanTheLimitIsRejected() throws IOException {
        try (FakeYggdrasil upstream = new FakeYggdrasil("upstream")) {
            UpstreamClient client = new UpstreamClient(200, 2000, 16);

            assertThrows(IOException.class, () -> client.get(upstream.root + "/nothing/here"));
        }
    }
}
