package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RepositoryPinnedMirrorTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    // Prevents a pin the mirror never gets because its file was not read.
    @Test
    void readsEveryPinThisRepositoryHolds() throws Stop, IOException {
        final List<PinnedMirror.Pin> pins = PinnedMirror.pins(Path.of(".."));

        final Pom machines = Pom.read(Path.of("..", "machines", "pom.xml"));
        assertThat(pins)
                .extracting(PinnedMirror.Pin::what)
                .as("each pin by name")
                .containsExactly(
                        "GraalVM for Linux",
                        "GraalVM for Linux on arm64",
                        "GraalVM for Windows",
                        "GraalVM for macOS on arm64",
                        "shfmt",
                        "shfmt for arm64",
                        "the musl toolchain",
                        "zlib for musl");
        assertThat(pins.get(0).source())
                .isEqualTo(URI.create(machines.required("machines.graalvm.url")));
        assertThat(pins.get(0).sha256()).isEqualTo(machines.required("machines.graalvm.sha256"));
        assertThat(pins.get(1).source())
                .isEqualTo(URI.create(machines.required("machines.graalvm.linux-arm64.url")));
        assertThat(pins.get(1).sha256())
                .isEqualTo(machines.required("machines.graalvm.linux-arm64.sha256"));
        assertThat(pins.get(2).source())
                .isEqualTo(URI.create(machines.required("machines.graalvm.windows.url")));
        assertThat(pins.get(2).sha256())
                .isEqualTo(machines.required("machines.graalvm.windows.sha256"));
        assertThat(pins.get(3).source())
                .isEqualTo(URI.create(machines.required("machines.graalvm.macos-arm64.url")));
        assertThat(pins.get(3).sha256())
                .isEqualTo(machines.required("machines.graalvm.macos-arm64.sha256"));
        final String action =
                Files.readString(Path.of("..", ".github", "actions", "pinned-jdk", "action.yml"));
        assertThat(action)
                .as("shfmt's digest as the action pins it")
                .contains(pins.get(4).sha256())
                .contains(pins.get(5).sha256());
        assertThat(pins.get(5).source().toString()).endsWith("_linux_arm64").doesNotContain("$");
        assertThat(pins.get(4).source().toString())
                .as("the version filled in")
                .endsWith("_linux_amd64")
                .startsWith("https://github.com/mvdan/sh/releases/download/v")
                .doesNotContain("$");
        final String installer =
                Files.readString(
                        Path.of(
                                "..",
                                "machines",
                                "src",
                                "main",
                                "resources",
                                "org",
                                "fuin",
                                "porelo",
                                "machines",
                                "install-musl.sh"));
        assertThat(pins.get(6).source())
                .isEqualTo(URI.create("https://musl.cc/x86_64-linux-musl-native.tgz"));
        assertThat(installer)
                .as("each musl download's digest as the installer pins it")
                .contains("MUSL_SHA256=" + pins.get(6).sha256())
                .contains("ZLIB_SHA256=" + pins.get(7).sha256());
        assertThat(pins.get(7).source().toString())
                .as("zlib's version filled in")
                .matches("https://zlib\\.net/fossils/zlib-[0-9.]+\\.tar\\.gz");
    }

    // Prevents a task image of the machine snapshots from being left out of the mirror: the pom
    // holds their digests, which downloads.yml cannot name.
    @Test
    void collectsTheImagesTheMachinesPomPinsBesideTheFiles() throws Stop {
        final Pom machines = Pom.read(Path.of("..", "machines", "pom.xml"));

        final Downloads.Pins pins = PinnedMirror.collect(Path.of(".."));

        assertThat(pins.images())
                .extracting(Downloads.Image::reference)
                .as("each machines.image.* with its digest, by name")
                .containsExactly(
                        machines.required("machines.image.alpine")
                                + "@"
                                + machines.required("machines.image.alpine.digest"),
                        machines.required("machines.image.registry")
                                + "@"
                                + machines.required("machines.image.registry.digest"),
                        machines.required("machines.image.ubuntu")
                                + "@"
                                + machines.required("machines.image.ubuntu.digest"));
        assertThat(pins.images())
                .extracting(Downloads.Image::what)
                .allSatisfy(what -> assertThat(what).contains("machines/pom.xml"));
        assertThat(pins.files()).as("the files are still all there").hasSizeGreaterThanOrEqualTo(5);
    }

    // Prevents the command from fetching anything when it could not upload it.
    @Test
    void needsArtifactorysAddressAndTokenBeforeFetchingAnything() {
        final int code =
                Main.run(
                        new String[] {"pinned-mirror", ".."},
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8),
                        untouchable(),
                        Map.of(),
                        (tree, manifest, lockfile, work) -> lockfile);

        assertThat(code).isEqualTo(Stop.UNANSWERED);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("JF_URL");
    }

    private static Web untouchable() {
        return (address, sent) -> {
            throw new AssertionError("nothing may be read here, but " + address + " was");
        };
    }
}
