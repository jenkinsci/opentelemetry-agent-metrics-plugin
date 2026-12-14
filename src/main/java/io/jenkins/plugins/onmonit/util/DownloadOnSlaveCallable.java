package io.jenkins.plugins.onmonit.util;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Serial;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Paths;
import jenkins.security.MasterToSlaveCallable;

public class DownloadOnSlaveCallable extends MasterToSlaveCallable<Void, Throwable> {

    @Serial
    private static final long serialVersionUID = 1031664907899192911L;

    private static final int BUFFER_SIZE = 8192;

    private String url;

    private String localPath;

    private int connectTimeoutMillis;

    private int readTimeoutMillis;

    public DownloadOnSlaveCallable(String url, String localPath) {
        this(url, localPath, 30_000, 300_000);
    }

    public DownloadOnSlaveCallable(String url, String localPath, int connectTimeoutMillis, int readTimeoutMillis) {
        this.url = url;
        this.localPath = localPath;
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.readTimeoutMillis = readTimeoutMillis;
    }

    @Override
    public Void call() throws Throwable {
        if (Thread.interrupted()) {
            throw new InterruptedException("Download interrupted: " + url);
        }
        URLConnection connection = new URL(url).openConnection();
        connection.setConnectTimeout(connectTimeoutMillis);
        connection.setReadTimeout(readTimeoutMillis);
        try (InputStream in = new BufferedInputStream(connection.getInputStream())) {
            if (Thread.interrupted()) {
                throw new InterruptedException("Download interrupted: " + url);
            }
            try (OutputStream out = Files.newOutputStream(Paths.get(localPath))) {
                byte[] buffer = new byte[BUFFER_SIZE];
                while (true) {
                    if (Thread.interrupted()) {
                        throw new InterruptedException("Download interrupted: " + url);
                    }
                    int read = in.read(buffer);
                    if (read == -1) {
                        break;
                    }
                    out.write(buffer, 0, read);
                }
            }
        }
        return null;
    }
}
