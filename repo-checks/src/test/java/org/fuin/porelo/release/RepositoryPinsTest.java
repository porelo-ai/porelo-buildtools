package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class RepositoryPinsTest {

    @Test
    void theMachinesPinsInThisRepositoryAreReadAsTheToolReadsThem() throws Stop, IOException {
        // The pins the machines workflow moves: a pin the tool cannot read would leave the job red
        // every day.
        final Pom machines = Pom.read(Path.of("../machines/pom.xml"));

        assertThat(Pin.of(machines, "graalvm").pinned()).matches("\\d+(\\.\\d+)+");
        assertThat(Pin.of(machines, "graalvm").url()).isEqualTo("machines.graalvm.url");
        assertThat(Pin.of(machines, "graalvm").also())
                .as("every other system's archive moves with the x86-64 one")
                .extracting(Pin.Also::key, Pin.Also::sha256, Pin.Also::url)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "linux-arm64",
                                "machines.graalvm.linux-arm64.sha256",
                                "machines.graalvm.linux-arm64.url"),
                        org.assertj.core.groups.Tuple.tuple(
                                "windows",
                                "machines.graalvm.windows.sha256",
                                "machines.graalvm.windows.url"),
                        org.assertj.core.groups.Tuple.tuple(
                                "macos-arm64",
                                "machines.graalvm.macos-arm64.sha256",
                                "machines.graalvm.macos-arm64.url"));
        assertThat(Pin.of(machines, "graalvm").floor())
                .as("no GraalVM open to the Base64 decoder overflow of 25.1 to 25.5 is pinned")
                .isEqualTo("25.6");
        assertThat(Versions.compare(Pin.of(machines, "graalvm").pinned(), "25.6"))
                .isGreaterThanOrEqualTo(0);
        assertThat(Pin.of(machines, "ubuntu-image").pinned()).startsWith("sha256:");
        final String url = machines.required("machines.graalvm.url");
        assertThat(Files.readString(Path.of("../porelo.yml")))
                .as("the task image installs the archive the pom pins, by the same digest")
                .contains(url.substring(0, url.lastIndexOf('/')))
                .contains(url.substring(url.lastIndexOf('/') + 1))
                .contains(machines.required("machines.graalvm.sha256") + "  /tmp/graalvm.tar.gz");
        assertThat(Pin.of(machines, "alpine-image").pinned()).startsWith("sha256:");
        assertThat(Pin.of(machines, "registry-image").pinned()).startsWith("sha256:");
        assertThat(machines.optional(Release.PREFIX + "min-age")).isEqualTo("3d");
    }
}
