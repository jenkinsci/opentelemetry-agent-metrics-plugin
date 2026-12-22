package io.jenkins.plugins.onmonit.util;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.jenkins.plugins.onmonit.testing.Loopback;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class DownloadOnSlaveCallableTest {

    @TempDir
    Path tmp;

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void interruptedDownloadThrowsAndDoesNotRecreateDeletedTarget() throws Exception {
        CountDownLatch requested = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requested.countDown();
                release.await(20, TimeUnit.SECONDS);
                byte[] body = "binary-content".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            Path target = Files.createTempFile(tmp, "new", ".tmp");
            String url = Loopback.httpUrl(server.getAddress().getPort()) + "/node_exporter";
            DownloadOnSlaveCallable callable = new DownloadOnSlaveCallable(url, target.toString(), 10_000, 10_000);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread download = new Thread(() -> {
                try {
                    callable.call();
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            download.start();
            assertThat(requested.await(10, TimeUnit.SECONDS))
                    .as("download request reached server")
                    .isTrue();
            download.interrupt();
            Files.deleteIfExists(target);
            release.countDown();
            download.join(TimeUnit.SECONDS.toMillis(10));
            assertThat(download.isAlive())
                    .as("download thread finished")
                    .isFalse();
            assertThat(failure.get()).isInstanceOf(InterruptedException.class);
            assertThat(target).doesNotExist();
        } finally {
            release.countDown();
            server.stop(0);
        }
    }
}
