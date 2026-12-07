package io.jenkins.plugins.onmonit.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import hudson.FilePath;
import hudson.Launcher;
import hudson.model.TaskListener;
import hudson.remoting.Channel;
import hudson.remoting.ChannelBuilder;
import hudson.remoting.VirtualChannel;
import java.lang.ref.WeakReference;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AvailablePortRetrieverTest {

    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        executor = Executors.newCachedThreadPool();
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    /** Opens a channel to an in-process peer over a loopback socket, like an agent connection. Returns the controller's end. */
    private Channel openChannel(String name) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<Channel> agent = executor.submit(() -> {
                Socket socket = server.accept();
                return new ChannelBuilder(name + "-agent", executor)
                        .withMode(Channel.Mode.BINARY)
                        .build(socket.getInputStream(), socket.getOutputStream());
            });
            Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
            Channel controller = new ChannelBuilder(name, executor)
                    .withMode(Channel.Mode.BINARY)
                    .build(socket.getInputStream(), socket.getOutputStream());
            agent.get(30, TimeUnit.SECONDS);
            return controller;
        }
    }

    private static Launcher launcher(VirtualChannel channel) {
        return new Launcher.RemoteLauncher(TaskListener.NULL, channel, true);
    }

    @Test
    void semaphoreIsSharedWithinAChannelAndSeparateBetweenChannels() throws Exception {
        Channel one = openChannel("one");
        Channel two = openChannel("two");
        try {
            Semaphore first = AvailablePortRetriever.getSyncOjbectForLauncher(launcher(one));
            assertThat(AvailablePortRetriever.getSyncOjbectForLauncher(launcher(one))).isSameAs(first);
            assertThat(AvailablePortRetriever.getSyncOjbectForLauncher(launcher(two))).isNotSameAs(first);
            assertThat(first.availablePermits()).isEqualTo(1);
        } finally {
            one.close();
            two.close();
        }
    }

    @Test
    void controllerChannelHasOneSemaphore() {
        Semaphore first = AvailablePortRetriever.getSyncOjbectForLauncher(launcher(FilePath.localChannel));
        assertThat(AvailablePortRetriever.getSyncOjbectForLauncher(launcher(FilePath.localChannel)))
                .isSameAs(first);
    }

    @Test
    void getAvailablePortOnControllerChannel() throws Exception {
        Launcher launcher = launcher(FilePath.localChannel);
        Semaphore lock = AvailablePortRetriever.getSyncOjbectForLauncher(launcher);
        lock.acquire();
        try {
            int port = AvailablePortRetriever.getAvailablePort(launcher, 39100, 39200).getPort();
            assertThat(port).isBetween(39100, 39199);
        } finally {
            lock.release();
        }
    }

    @Test
    void missingChannelIsRejected() {
        Launcher noChannel = new Launcher.LocalLauncher(TaskListener.NULL, null);
        assertThatThrownBy(() -> AvailablePortRetriever.getSyncOjbectForLauncher(noChannel))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** A closed channel must not be kept reachable (it takes the agent's computer with it in Jenkins). */
    @Test
    void closedChannelIsNotRetained() throws Exception {
        Channel channel = openChannel("retained");
        AvailablePortRetriever.getSyncOjbectForLauncher(launcher(channel));
        AvailablePortRetriever.getSyncOjbectForLauncher(launcher(channel)).acquire();
        channel.close();
        channel.join(30_000);
        WeakReference<Channel> ref = new WeakReference<>(channel);
        channel = null;

        Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    System.gc();
                    assertThat(ref.get()).as("closed channel is still referenced").isNull();
                });
    }

    @Test
    void getAvailablePortRejectsMissingChannelWithoutWrapping() {
        Launcher noChannel = new Launcher.LocalLauncher(TaskListener.NULL, null);
        assertThatThrownBy(() -> AvailablePortRetriever.getAvailablePort(noChannel, 39100, 39200))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Callers that find no semaphore all wait for the channel's monitor (held here), so a get followed by a set
     * without a guard always interleaves, and each caller would end up with its own semaphore.
     */
    @Test
    void concurrentCallersGetTheSameSemaphore() throws Exception {
        Channel channel = openChannel("concurrent");
        try {
            Launcher launcher = launcher(channel);
            List<Thread> threads = new ArrayList<>();
            Semaphore[] got = new Semaphore[4];
            synchronized (channel) {
                for (int i = 0; i < got.length; i++) {
                    int n = i;
                    Thread t = new Thread(() -> got[n] = AvailablePortRetriever.getSyncOjbectForLauncher(launcher));
                    threads.add(t);
                    t.start();
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (threads.stream().anyMatch(t -> t.getState() != Thread.State.BLOCKED)
                        && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
            }
            for (Thread t : threads) {
                t.join(10_000);
            }
            assertThat(Arrays.stream(got).distinct().count()).isEqualTo(1);
            assertThat(got[0]).isNotNull();
        } finally {
            channel.close();
        }
    }

    /** A send stuck on one channel holds its monitor. That must not hold up the lookups on other channels. */
    @Test
    void stuckChannelDoesNotBlockOtherChannels() throws Exception {
        Channel stuck = openChannel("stuck");
        Channel other = openChannel("other");
        try {
            Future<Semaphore> stuckLookup;
            synchronized (stuck) {
                // creating the semaphore of the stuck channel waits for its monitor
                stuckLookup = executor.submit(() -> AvailablePortRetriever.getSyncOjbectForLauncher(launcher(stuck)));
                Thread.sleep(500);
                assertThat(stuckLookup.isDone()).isFalse();

                Future<Semaphore> otherLookups = executor.submit(() -> {
                    Launcher otherLauncher = launcher(other);
                    Semaphore lock = AvailablePortRetriever.getSyncOjbectForLauncher(otherLauncher);
                    lock.acquire();
                    try {
                        assertThat(AvailablePortRetriever.getAvailablePort(otherLauncher, 39100, 39200).getPort())
                                .isBetween(39100, 39199);
                    } finally {
                        lock.release();
                    }
                    // a semaphore that already exists is found without any lock
                    return AvailablePortRetriever.getSyncOjbectForLauncher(otherLauncher);
                });
                assertThat(otherLookups.get(30, TimeUnit.SECONDS)).isNotNull();
                assertThat(stuckLookup.isDone()).isFalse();
            }
            assertThat(stuckLookup.get(30, TimeUnit.SECONDS))
                    .isSameAs(AvailablePortRetriever.getSyncOjbectForLauncher(launcher(stuck)));
        } finally {
            stuck.close();
            other.close();
        }
    }
}
