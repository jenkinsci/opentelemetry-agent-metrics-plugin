package io.jenkins.plugins.onmonit.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The {@code os.arch} values of the JVMs that agents run on. */
class RemoteComputerInfoRetrieverTest {

    @ParameterizedTest
    @ValueSource(strings = {"amd64", "x86_64", "AMD64"})
    void x86With64BitsIsAmd64(String arch) {
        assertThat(RemoteComputerInfoRetriever.isAmd64(arch)).isTrue();
        assertThat(RemoteComputerInfoRetriever.isArm64(arch)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "arm64", "AARCH64"})
    void armWith64BitsIsArm64(String arch) {
        assertThat(RemoteComputerInfoRetriever.isArm64(arch)).isTrue();
        assertThat(RemoteComputerInfoRetriever.isAmd64(arch)).isFalse();
    }

    /** A 32-bit JVM reports a 32-bit architecture even on a 64-bit OS. */
    @ParameterizedTest
    @ValueSource(strings = {"x86", "i386", "i686", "arm", "ppc64le", "ppc64", "s390x", "riscv64", "loongarch64"})
    void otherArchitecturesAreNeither(String arch) {
        assertThat(RemoteComputerInfoRetriever.isAmd64(arch)).isFalse();
        assertThat(RemoteComputerInfoRetriever.isArm64(arch)).isFalse();
    }
}
