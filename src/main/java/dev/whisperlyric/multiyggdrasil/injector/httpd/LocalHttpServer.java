package dev.whisperlyric.multiyggdrasil.injector.httpd;

import com.sun.net.httpserver.HttpServer;
import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;
import dev.whisperlyric.multiyggdrasil.injector.config.YggdrasilConfig;

import java.io.IOException;
import java.net.InetSocketAddress;

/**
 * Embedded HTTP server that acts as a Yggdrasil proxy.
 * All authlib network requests are redirected here via bytecode transformation,
 * then this server forwards them to the configured Yggdrasil sources.
 */
public class LocalHttpServer {

    private final HttpServer server;
    private final int port;

    public LocalHttpServer(YggdrasilConfig config) throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.port = server.getAddress().getPort();

        server.createContext("/", new YggdrasilProxyHandler(config));
        server.setExecutor(null); // use default executor
    }

    public void start() {
        server.start();
        MultiYggdrasilInjector.log("INFO", "HTTP proxy started on http://127.0.0.1:" + port);
    }

    public void stop() {
        server.stop(0);
    }

    public int getPort() {
        return port;
    }

    public String getBaseUrl() {
        return "http://127.0.0.1:" + port;
    }
}
