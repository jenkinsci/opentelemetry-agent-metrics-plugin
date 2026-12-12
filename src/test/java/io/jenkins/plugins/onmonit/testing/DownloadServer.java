package io.jenkins.plugins.onmonit.testing;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** A localhost HTTP server serving fixtures by path; every other path gets 404. */
public final class DownloadServer implements AutoCloseable {

    private final HttpServer server;
    private final List<String> requested = new CopyOnWriteArrayList<>();

    private DownloadServer(HttpServer server) {
        this.server = server;
    }

    /** Starts a server on a free port; keys of {@code files} are request paths such as {@code /name}. */
    public static DownloadServer start(Map<String, byte[]> files) throws IOException {
        Map<String, Response> responses = new HashMap<>();
        files.forEach((path, body) -> responses.put(path, new Response(body.length, out -> out.write(body))));
        return startResponses(responses);
    }

    /** Streams large fixtures from disk instead of holding them in the test JVM's heap. */
    public static DownloadServer startFiles(Map<String, Path> files) throws IOException {
        Map<String, Response> responses = new HashMap<>();
        for (var entry : files.entrySet()) {
            Path file = entry.getValue();
            responses.put(entry.getKey(), new Response(Files.size(file), out -> Files.copy(file, out)));
        }
        return startResponses(responses);
    }

    private record Response(long length, Body body) {}

    @FunctionalInterface
    private interface Body {
        void writeTo(OutputStream output) throws IOException;
    }

    private static DownloadServer startResponses(Map<String, Response> files) throws IOException {
        HttpServer http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        DownloadServer result = new DownloadServer(http);
        http.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            result.requested.add(path);
            Response response = files.get(path);
            try (exchange) {
                if (response == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    exchange.sendResponseHeaders(200, response.length());
                    try (OutputStream out = exchange.getResponseBody()) {
                        response.body().writeTo(out);
                    }
                }
            }
        });
        http.start();
        return result;
    }

    public String baseUrl() {
        return Loopback.httpUrl(server.getAddress().getPort());
    }

    /** Paths requested so far, in arrival order. */
    public List<String> requestedPaths() {
        return List.copyOf(requested);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
