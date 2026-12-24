package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import dev.whisperlyric.multiyggdrasil.injector.config.BlessingSkinYggdrasilSource;
import dev.whisperlyric.multiyggdrasil.injector.config.OfficialYggdrasilSource;

/**
 * A tiny Yggdrasil server on localhost. Its players are the names starting with the given
 * prefix ("mojangAlice" belongs to the "mojang" source).
 */
final class FakeYggdrasil implements AutoCloseable {

    enum Mode {
        HEALTHY, SLOW, HANG
    }

    volatile Mode mode = Mode.HEALTHY;
    /** only for {@link Mode#SLOW} */
    volatile long delayMs = 0;
    /** where the skins it hands out are hosted */
    volatile String skinUrl = "https://textures.minecraft.net/texture/0123456789abcdef";
    /** answers every hasJoined with "joined", not only for its own players (for same-name tests) */
    volatile boolean claimsEveryone = false;
    final AtomicInteger requests = new AtomicInteger();
    final String root;

    private final HttpServer server;
    private final String prefix;
    private final CountDownLatch release = new CountDownLatch(1);
    private static final Pattern SELECTED_PROFILE =
            Pattern.compile("\"selectedProfile\"\\s*:\\s*\\{\\s*\"id\"\\s*:\\s*\"([0-9a-fA-F-]+)\"");

    FakeYggdrasil(String prefix) throws IOException {
        this.prefix = prefix;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "fake-" + prefix);
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/", this::handle);
        server.start();
        root = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    OfficialYggdrasilSource official(String name, int ordinal) {
        return new OfficialYggdrasilSource(name, root, root, root, ordinal);
    }

    BlessingSkinYggdrasilSource blessingSkin(String name, int ordinal) {
        return new BlessingSkinYggdrasilSource(name, root + "/api/yggdrasil/", ordinal);
    }

    boolean owns(String ident) {
        return ident.startsWith(prefix) || ident.startsWith(uuidOf(prefix, "").substring(0, 8));
    }

    /** The UUID this fake hands out for a player; the first 8 hex digits tag it as the fake's. */
    static String uuidOf(String prefix, String name) {
        String hash = UUID.nameUUIDFromBytes((prefix + ":" + name).getBytes(UTF_8)).toString().replace("-", "");
        return String.format("%08x", prefix.hashCode() & 0xffffffff) + hash.substring(8);
    }

    private void handle(HttpExchange exchange) {
        requests.incrementAndGet();
        try {
            if (mode == Mode.HANG) {
                readAll(exchange.getRequestBody());
                // accept the request, never answer
                release.await();
                return;
            }
            if (mode == Mode.SLOW) {
                Thread.sleep(delayMs);
            }
            respond(exchange);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // the client gave up; that is what some of the tests are about
        } finally {
            exchange.close();
        }
    }

    private void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        Map<String, String> query = new LinkedHashMap<>();
        if (exchange.getRequestURI().getQuery() != null) {
            for (String pair : exchange.getRequestURI().getQuery().split("&")) {
                int i = pair.indexOf('=');
                query.put(i < 0 ? pair : pair.substring(0, i), i < 0 ? "" : pair.substring(i + 1));
            }
        }
        String body = new String(readAll(exchange.getRequestBody()), UTF_8);

        if (path.endsWith("/session/minecraft/join")) {
            // as a real source does: a join only succeeds for one of its own players
            send(exchange, owns(selectedProfile(body)) ? 204 : 403, null);
        } else if (path.endsWith("/session/minecraft/hasJoined")) {
            String user = query.getOrDefault("username", "");
            boolean owned = owns(user) || claimsEveryone;
            send(exchange, owned ? 200 : 204, owned ? profileJson(user) : null);
        } else if (path.contains("/session/minecraft/profile/")) {
            String uuid = path.substring(path.lastIndexOf('/') + 1);
            send(exchange, owns(uuid) ? 200 : 204, owns(uuid) ? profileJson(nameOf(uuid)) : null);
        } else if (path.equals("/profiles/minecraft") || path.equals("/api/yggdrasil/api/profiles/minecraft")) {
            // the name lookup where Mojang serves it, and where the Yggdrasil spec (and LittleSkin) do
            StringBuilder out = new StringBuilder("[");
            for (String name : body.replace("[", "").replace("]", "").replace("\"", "").split(",")) {
                if (name.isEmpty() || !owns(name)) {
                    continue;
                }
                if (out.length() > 1) {
                    out.append(',');
                }
                out.append("{\"id\":\"").append(uuidOf(prefix, name)).append("\",\"name\":\"").append(name).append("\"}");
            }
            send(exchange, 200, out.append(']').toString());
        } else if (path.contains("/users/profiles/minecraft/")) {
            String name = path.substring(path.lastIndexOf('/') + 1);
            send(exchange, owns(name) ? 200 : 204,
                    owns(name) ? "{\"id\":\"" + uuidOf(prefix, name) + "\",\"name\":\"" + name + "\"}" : null);
        } else {
            send(exchange, 404, "{\"error\":\"NotFound\"}");
        }
    }

    /** The "selectedProfile.id" of a join request body, or "" if there is none. */
    private static String selectedProfile(String body) {
        Matcher matcher = SELECTED_PROFILE.matcher(body);
        return matcher.find() ? matcher.group(1) : "";
    }

    /** The fake only derives names from UUIDs it handed out itself; anything else is nobody. */
    private String nameOf(String uuid) {
        for (String candidate : new String[] { "Alice", "Bob", "Carl", "Dave" }) {
            if (uuidOf(prefix, candidate).equals(uuid)) {
                return prefix + candidate;
            }
        }
        return "";
    }

    String profileJson(String name) {
        String uuid = uuidOf(prefix, name);
        String payload = "{\"timestamp\":1700000000000,\"profileId\":\"" + uuid + "\",\"profileName\":\"" + name
                + "\",\"textures\":{\"SKIN\":{\"url\":\"" + skinUrl + "\"}}}";
        String value = Base64.getEncoder().encodeToString(payload.getBytes(UTF_8));
        return "{\"id\":\"" + uuid + "\",\"name\":\"" + name + "\",\"properties\":[{\"name\":\"textures\",\"value\":\""
                + value + "\",\"signature\":\"c2ln\"}]}";
    }

    private static void send(HttpExchange exchange, int status, String json) throws IOException {
        if (json == null) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        byte[] bytes = json.getBytes(UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    @Override
    public void close() {
        release.countDown();
        server.stop(0);
    }
}
