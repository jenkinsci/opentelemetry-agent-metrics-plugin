package io.jenkins.plugins.onmonit.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import hudson.Launcher;
import hudson.Proc;
import hudson.model.TaskListener;
import hudson.util.StreamTaskListener;
import io.jenkins.plugins.onmonit.util.ComputerInfo;
import io.jenkins.plugins.onmonit.util.RemoteComputerInfoRetriever;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The PATH factories' version probe when the build is aborted meanwhile: the abort has to end the search for a
 * provider, rather than read as the binary missing from PATH, after which the start-up would try the next source.
 */
class ExecRemoteProcessFactoryTest {

    private final ByteArrayOutputStream log = new ByteArrayOutputStream();

    private final TaskListener listener = new StreamTaskListener(log, StandardCharsets.UTF_8);

    @ParameterizedTest
    @EnumSource(Interrupt.class)
    void nodeExporterProbePassesOnInterrupt(Interrupt interrupt) throws Throwable {
        ExecRemoteNodeExporterProcessFactory factory = new ExecRemoteNodeExporterProcessFactory();
        ComputerInfo info = localInfo();
        assertThatThrownBy(() -> factory.isSupported(interrupt.launcher(listener), listener, info))
                .isInstanceOf(InterruptedException.class);
        assertThat(log()).doesNotContain("Could not find");
    }

    @ParameterizedTest
    @EnumSource(Interrupt.class)
    void otelContribProbePassesOnInterrupt(Interrupt interrupt) throws Throwable {
        ExecRemoteOtelContribProcessFactory factory = new ExecRemoteOtelContribProcessFactory();
        ComputerInfo info = localInfo();
        assertThatThrownBy(() -> factory.isSupported(interrupt.launcher(listener), listener, info))
                .isInstanceOf(InterruptedException.class);
        assertThat(log()).doesNotContain("Could not find");
    }

    private static ComputerInfo localInfo() throws Throwable {
        return new RemoteComputerInfoRetriever.InfoCallable().call();
    }

    private String log() {
        return log.toString(StandardCharsets.UTF_8);
    }

    /** When the abort's interrupt reaches the probe, and how a launch on an agent reports it then. */
    enum Interrupt {
        /** While waiting for the probe to end: {@link Proc#join()} throws it. */
        JOIN {
            @Override
            Proc launch() {
                return new Proc() {
                    @Override
                    public boolean isAlive() {
                        return true;
                    }

                    @Override
                    public void kill() {}

                    @Override
                    public int join() throws InterruptedException {
                        throw new InterruptedException();
                    }

                    @Override
                    public InputStream getStdout() {
                        return null;
                    }

                    @Override
                    public InputStream getStderr() {
                        return null;
                    }

                    @Override
                    public OutputStream getStdin() {
                        return null;
                    }
                };
            }
        },
        /** While the agent launches the probe: the launch wraps it in an {@link InterruptedIOException}. */
        LAUNCH {
            @Override
            Proc launch() throws IOException {
                throw (IOException) new InterruptedIOException().initCause(new InterruptedException());
            }
        },
        /**
         * While the launch fetches the probe's streams from the agent: remoting wraps it in a {@code
         * RemotingSystemException}, which is not public.
         */
        STREAMS {
            @Override
            Proc launch() {
                throw new RuntimeException(new InterruptedException());
            }
        };

        abstract Proc launch() throws IOException;

        /** A launcher whose processes are interrupted like this. */
        Launcher launcher(TaskListener listener) {
            return new Launcher.DecoratedLauncher(new Launcher.LocalLauncher(listener)) {
                @Override
                public Proc launch(ProcStarter starter) throws IOException {
                    return Interrupt.this.launch();
                }
            };
        }
    }
}
