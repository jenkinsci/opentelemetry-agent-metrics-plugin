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
import java.util.List;
import java.util.concurrent.CyclicBarrier;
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
    void concurrentCallersGetTheSameSemaphore() throws Exception {
        Channel channel = openChannel("concurrent");
        try {
            Launcher launcher = launcher(channel);
            int callers = 8;
            CyclicBarrier start = new CyclicBarrier(callers);
            List<Future<Semaphore>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                results.add(executor.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return AvailablePortRetriever.getSyncOjbectForLauncher(launcher);
                }));
            }
            Semaphore expected = results.get(0).get(30, TimeUnit.SECONDS);
            for (Future<Semaphore> result : results) {
                assertThat(result.get(30, TimeUnit.SECONDS)).isSameAs(expected);
            }
        } finally {
            channel.close();
        }
    }
}
