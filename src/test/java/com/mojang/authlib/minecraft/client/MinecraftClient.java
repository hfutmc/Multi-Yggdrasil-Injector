package com.mojang.authlib.minecraft.client;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;

/**
 * Stand-in for authlib's class of the same name, for the transform tests: same name, and the
 * same shape as createUrlConnection from authlib 4 to 13 (compile-time constants, inlined).
 * Not referenced directly; its class bytes are transformed and loaded in isolation.
 */
public class MinecraftClient {
    public static final int CONNECT_TIMEOUT_MS = 5000;
    public static final int READ_TIMEOUT_MS = 5000;

    private HttpURLConnection createUrlConnection(final URL url) throws IOException {
        final HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setUseCaches(false);
        return connection;
    }

    public static int[] timeouts() throws IOException {
        HttpURLConnection connection = new MinecraftClient().createUrlConnection(URI.create("http://127.0.0.1:1/").toURL());
        return new int[] { connection.getConnectTimeout(), connection.getReadTimeout() };
    }
}
