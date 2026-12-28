package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.pinned.PinnedRetry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link PinnedJdk} and the {@code jdk} command: a JDK installed only when it is the
 * pinned one.
 */
class PinnedJdkTest {

    private static final String ARM64_URL =
            "https://github.example/graalvm-community-jdk_linux-aarch64_bin.tar.gz";

    private static final String WINDOWS_URL =
            "https://github.example/graalvm-community-jdk_windows-x64_bin.zip";

    private static final String MACOS_URL =
            "https://github.example/graalvm-community-jdk_macos-aarch64_bin.tar.gz";

    private static final String URL =
            "https://github.example/graalvm-community-jdk_linux-x64_bin.tar.gz";

    @TempDir Path dir;

    @Tag("integration")
    @Test
    void installsThePinnedWindowsZipOfTheSameReleaseOnWindows() throws IOException {
        final byte[] zip =
                ArchiveUnpackerTest.zip(
                        "graalvm-community/bin/java.exe", "graalvm-community/lib/modules");
        final java.util.List<URI> asked = new java.util.ArrayList<>();
        final byte[] full =
                ArchiveUnpackerTest.zip(
                        "graalvm-community/bin/java.exe",
                        "graalvm-community/bin/native-image.cmd",
                        "graalvm-community/lib/modules");

        final PinnedJdk.Installed installed =
                PinnedJdk.install(
                        windows(sha256(full), sha256(zip)),
                        PinnedJdk.Platform.WINDOWS_X64,
                        dir.resolve("jdk"),
                        (address, into) -> {
                            asked.add(address);
                            into.write(full);
                        },
                        dir.resolve("cache"),
                        time -> {},
                        line -> {});

        assertThat(asked).as("the Windows zip is fetched").containsExactly(URI.create(WINDOWS_URL));
        assertThat(installed.home().resolve("bin/java.exe"))
                .as("unpacked without its top directory")
                .isRegularFile();
        assertThat(installed.home().resolve("lib/modules")).isRegularFile();
        assertThat(dir.resolve("cache").resolve(sha256(full) + ".zip"))
                .as("kept by its digest as a zip")
                .isRegularFile();
    }

    @Tag("integration")
    @Test
    void installRefusesAZipWhoseMatchingDigestHoldsAnEntryThatLeavesTheDirectory()
            throws IOException {
        final byte[] evil =
                ArchiveUnpackerTest.zip(
                        "graalvm-community/bin/java.exe",
                        "graalvm-community/../../outside",
                        "graalvm-community/bin/native-image.cmd");

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        windows(sha256(evil), sha256(evil)),
                                        PinnedJdk.Platform.WINDOWS_X64,
                                        dir.resolve("home/jdk"),
                                        (address, into) -> into.write(evil),
                                        null,
                                        time -> {},
                                        line -> {}))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("which leaves");
        assertThat(dir.resolve("outside")).as("nothing written outside").doesNotExist();
        assertThat(dir.resolve("home/outside")).as("nothing written outside").doesNotExist();
        assertThat(dir.resolve("home/jdk/bin/java.exe"))
                .as("judged whole before the first entry is written")
                .doesNotExist();
    }

    @Tag("integration")
    @Test
    void aWindowsZipWhoseDigestDiffersInstallsNothing() throws IOException {
        final byte[] full =
                ArchiveUnpackerTest.zip(
                        "graalvm-community/bin/java.exe", "graalvm-community/bin/native-image.cmd");

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        windows("0".repeat(64), sha256(full)),
                                        PinnedJdk.Platform.WINDOWS_X64,
                                        dir.resolve("jdk"),
                                        (address, into) -> into.write(full),
                                        null,
                                        time -> {},
                                        line -> {}))
                .as("the Linux digest does not pass the Windows zip")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("not the pinned " + "0".repeat(64));
        try (var left = Files.list(dir.resolve("jdk"))) {
            assertThat(left).as("nothing unpacked").isEmpty();
        }
    }

    @Test
    void theCommandPrintsTheWindowsZipsDigestOnWindows() throws IOException {
        final java.io.PrintStream before = System.out;
        final ByteArrayOutputStream printed = new ByteArrayOutputStream();
        System.setOut(new java.io.PrintStream(printed, true, StandardCharsets.UTF_8));
        final int code;
        try {
            code =
                    JdkCommand.run(
                            new String[] {"jdk", "--print-sha256"},
                            message -> {
                                throw new AssertionError(message);
                            },
                            Map.of(),
                            (address, into) -> {
                                throw new AssertionError("printing the digest fetches nothing");
                            },
                            PinnedJdk.Platform.WINDOWS_X64);
        } finally {
            System.setOut(before);
        }

        assertThat(code).isZero();
        assertThat(printed.toString(StandardCharsets.UTF_8).strip())
                .as("a cache key on Windows names the zip, not the Linux archive")
                .isEqualTo(SnapshotRecipe.Contents.pinned().graalvmWindowsSha256())
                .isNotEqualTo(SnapshotRecipe.Contents.pinned().graalvmSha256());
    }

    @Test
    void aWindowsZipWithoutNativeImageIsNoJdk() throws IOException {
        final byte[] zip = ArchiveUnpackerTest.zip("graalvm-community/bin/java.exe");

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        windows(sha256(zip), sha256(zip)),
                                        PinnedJdk.Platform.WINDOWS_X64,
                                        dir.resolve("jdk"),
                                        (address, into) -> into.write(zip),
                                        null,
                                        time -> {},
                                        line -> {}))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("no bin/native-image.cmd");
    }

    @Tag("integration")
    @Test
    void theRunningSystemPicksTheArchiveAndAnyOtherIsRefused() throws IOException {
        assertThat(PinnedJdk.Platform.of("Linux", "amd64")).isEqualTo(PinnedJdk.Platform.LINUX_X64);
        assertThat(PinnedJdk.Platform.of("Linux", "aarch64"))
                .isEqualTo(PinnedJdk.Platform.LINUX_ARM64);
        assertThat(PinnedJdk.Platform.of("Windows Server 2025", "amd64"))
                .isEqualTo(PinnedJdk.Platform.WINDOWS_X64);
        assertThat(PinnedJdk.Platform.of("Mac OS X", "aarch64"))
                .isEqualTo(PinnedJdk.Platform.MACOS_ARM64);
        for (final String[] other :
                new String[][] {
                    {"Linux", "riscv64"}, {"Mac OS X", "x86_64"}, {"Windows 11", "aarch64"}
                }) {
            assertThatThrownBy(() -> PinnedJdk.Platform.of(other[0], other[1]))
                    .as("%s on %s gets no JDK it cannot run", other[0], other[1])
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("no GraalVM is pinned for")
                    .hasMessageContaining("for macOS on arm64");
        }
    }

    // Prevents a job on a Mac from getting a JAVA_HOME without bin/java: the archive is a bundle
    // around the JDK.
    @Tag("integration")
    @Test
    void installsTheMacsArchiveByItsOwnDigestAndTellsTheHomeInsideItsBundle() throws IOException {
        final byte[] archive = archiveIn("Contents/Home/bin", "java", "native-image");
        final java.util.List<URI> asked = new java.util.ArrayList<>();
        final Path env = dir.resolve("env");
        final Path path = dir.resolve("path");

        final PinnedJdk.Installed installed =
                PinnedJdk.install(
                        macos(sha256(archive)),
                        PinnedJdk.Platform.MACOS_ARM64,
                        dir.resolve("jdk"),
                        (address, into) -> {
                            asked.add(address);
                            into.write(archive);
                        },
                        null,
                        time -> {},
                        line -> {});
        PinnedJdk.exportTo(installed, env, path);

        final Path home = dir.resolve("jdk/Contents/Home");
        final byte[] flat = archive("java", "native-image");
        assertThat(asked).containsExactly(URI.create(MACOS_URL));
        assertThat(installed.home()).isEqualTo(home);
        assertThat(home.resolve("bin/java")).isExecutable();
        assertThat(env).hasContent("JAVA_HOME=" + home + "\nGRAALVM_HOME=" + home + "\n");
        assertThat(path).hasContent(home.resolve("bin") + "\n");
        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        macos(sha256(flat)),
                                        PinnedJdk.Platform.MACOS_ARM64,
                                        dir.resolve("flat"),
                                        (address, into) -> into.write(flat),
                                        null,
                                        time -> {},
                                        line -> {}))
                .as("an archive without the bundle holds no JDK where a Mac's lies")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("unpacked to no bin/java");
    }

    // Prevents an arm64 runner from getting the x86-64 archive, or its own one unchecked.
    @Tag("integration")
    @Test
    void installsTheArm64ArchiveByItsOwnDigestOnArm64() throws IOException {
        final byte[] archive = archive("java", "native-image");
        final java.util.List<URI> asked = new java.util.ArrayList<>();

        final PinnedJdk.Installed installed =
                PinnedJdk.install(
                        arm64(sha256(archive)),
                        PinnedJdk.Platform.LINUX_ARM64,
                        dir.resolve("jdk"),
                        (address, into) -> {
                            asked.add(address);
                            into.write(archive);
                        },
                        null,
                        time -> {},
                        line -> {});

        assertThat(asked).containsExactly(URI.create(ARM64_URL));
        assertThat(installed.home().resolve("bin/java")).isExecutable();
        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        arm64("0".repeat(64)),
                                        PinnedJdk.Platform.LINUX_ARM64,
                                        dir.resolve("other"),
                                        (address, into) -> into.write(archive),
                                        null,
                                        time -> {},
                                        line -> {}))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("not the pinned")
                .hasMessageContaining("nothing was installed");
        assertThat(dir.resolve("other/bin")).doesNotExist();
    }

    @Tag("integration")
    @Test
    void installsThePinnedArchiveWhenItsDigestMatches() throws IOException {
        final byte[] archive = archive("java", "native-image");

        final PinnedJdk.Installed installed =
                PinnedJdk.install(
                        contents(sha256(archive)),
                        dir.resolve("jdk"),
                        (address, into) -> into.write(archive));

        assertThat(installed.home().resolve("bin/java")).isExecutable();
        assertThat(installed.version()).isEqualTo("25.4.4.1.1");
        // The archive is gone; only the JDK stays.
        try (var left = Files.list(dir)) {
            assertThat(left).containsExactly(dir.resolve("jdk"));
        }
    }

    @Tag("integration")
    @Test
    void installsNothingWhenTheDigestDiffers() throws IOException {
        final byte[] archive = archive("java", "native-image");

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        contents("0".repeat(64)),
                                        dir.resolve("jdk"),
                                        (address, into) -> into.write(archive)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("not the pinned")
                .hasMessageContaining("nothing was installed");
        assertThat(dir.resolve("jdk/bin")).doesNotExist();
    }

    @Test
    void refusesToInstallOverAnotherJdk() throws IOException {
        Files.createDirectories(dir.resolve("jdk/bin"));

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        contents("0".repeat(64)),
                                        dir.resolve("jdk"),
                                        (address, into) -> {
                                            throw new AssertionError(
                                                    "nothing may be fetched for a directory that is not empty");
                                        }))
                .hasMessageContaining("is not empty");
    }

    @Tag("integration")
    @Test
    void refusesAnArchiveThatIsNoGraalvmWithNativeImage() throws IOException {
        final byte[] archive = archive("java");

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        contents(sha256(archive)),
                                        dir.resolve("jdk"),
                                        (address, into) -> into.write(archive)))
                .hasMessageContaining("no bin/native-image");
    }

    @Test
    void makesItTheJdkOfEveryLaterStep() throws IOException {
        final Path env = dir.resolve("github-env");
        final Path path = dir.resolve("github-path");
        Files.writeString(env, "EARLIER=kept\n");

        PinnedJdk.exportTo(
                new PinnedJdk.Installed(dir.resolve("jdk"), "25.4.4.1.1", URL), env, path);

        assertThat(Files.readString(env))
                .isEqualTo(
                        "EARLIER=kept\nJAVA_HOME="
                                + dir.resolve("jdk")
                                + "\nGRAALVM_HOME="
                                + dir.resolve("jdk")
                                + "\n");
        assertThat(Files.readString(path)).isEqualTo(dir.resolve("jdk/bin") + "\n");
    }

    @Test
    void refusesToExportWhereNoGithubJobIsBeforeDownloadingAnything() throws IOException {
        final List<String> said = new ArrayList<>();

        assertThat(
                        JdkCommand.run(
                                new String[] {
                                    "jdk", "--github", "--into", dir.resolve("jdk").toString()
                                },
                                said::add,
                                Map.of(),
                                (address, into) -> {
                                    throw new AssertionError(
                                            "nothing may be fetched that could not be exported");
                                }))
                .isEqualTo(2);
        assertThat(said).singleElement().asString().contains("GITHUB_ENV");
    }

    @Test
    void needsADirectoryOutsideAGithubJob() throws IOException {
        final List<String> said = new ArrayList<>();

        assertThat(
                        JdkCommand.run(
                                new String[] {"jdk"},
                                said::add,
                                Map.of(),
                                (address, into) -> {
                                    throw new AssertionError(
                                            "nothing may be fetched without a place to put it");
                                }))
                .isEqualTo(2);
        assertThat(said).singleElement().asString().contains("--into");
    }

    @Tag("integration")
    @Test
    void triesAgainWhenTheServerCannotAnswerAndChecksOnlyTheLastAttempt() throws IOException {
        final byte[] archive = archive("java", "native-image");
        final AtomicInteger attempts = new AtomicInteger();
        final List<String> said = new ArrayList<>();

        final PinnedJdk.Installed installed =
                PinnedJdk.install(
                        contents(sha256(archive)),
                        dir.resolve("jdk"),
                        (address, into) -> {
                            if (attempts.incrementAndGet() < 3) {
                                // What broke off midway must not stay in the file or the digest.
                                into.write(archive, 0, 10);
                                throw new PinnedDownload.Unavailable("HTTP 504");
                            }
                            into.write(archive);
                        },
                        null,
                        time -> {},
                        said::add);

        assertThat(installed.home().resolve("bin/java")).isExecutable();
        assertThat(attempts).hasValue(3);
        assertThat(said).hasSize(2);
        assertThat(said.get(0)).contains("HTTP 504").contains("attempt 1 of 8");
    }

    @Test
    void givesUpAfterItsAttemptsAndLeavesNothing() throws IOException {
        final AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        contents("0".repeat(64)),
                                        dir.resolve("jdk"),
                                        (address, into) -> {
                                            attempts.incrementAndGet();
                                            throw new PinnedDownload.Unavailable("HTTP 504");
                                        },
                                        null,
                                        time -> {},
                                        message -> {}))
                .isInstanceOf(PinnedDownload.Unavailable.class)
                .hasMessageContaining("HTTP 504");
        assertThat(attempts).hasValue(8);
        assertThat(dir.resolve("jdk/bin")).doesNotExist();
        try (var left = Files.list(dir)) {
            assertThat(left).containsExactly(dir.resolve("jdk"));
        }
    }

    @Test
    void startsNoAttemptAfterFifteenMinutesWithTheAttemptsTimeCounted() throws IOException {
        // Each attempt hangs two minutes before it fails, as GitHub's did on 2026-11-08.
        final Instant[] clock = {Instant.parse("2026-11-08T11:10:00Z")};
        final Instant first = clock[0];
        final List<Instant> started = new ArrayList<>();
        final List<Duration> waited = new ArrayList<>();
        final PinnedJdk.Pause pause =
                new PinnedJdk.Pause() {
                    @Override
                    public void of(Duration time) {
                        waited.add(time);
                        clock[0] = clock[0].plus(time);
                    }

                    @Override
                    public Instant now() {
                        return clock[0];
                    }
                };

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        contents("0".repeat(64)),
                                        dir.resolve("jdk"),
                                        (address, into) -> {
                                            started.add(clock[0]);
                                            clock[0] = clock[0].plus(Duration.ofMinutes(2));
                                            throw new PinnedDownload.Unavailable("HTTP 504");
                                        },
                                        null,
                                        pause,
                                        message -> {}))
                .isInstanceOf(PinnedDownload.Unavailable.class)
                .hasMessageContaining("HTTP 504")
                .hasMessageContaining("given up after 6 of at most 8 attempts in 1020 s");

        // Five attempts of 2 min and pauses of 15, 30, 60 and 120 s end at 13 min 45 s; the pause
        // of
        // 240 s is cut to 75 s, so the sixth starts at the deadline, and none after it.
        assertThat(started)
                .as("six attempts, none after the deadline")
                .hasSize(6)
                .allSatisfy(at -> assertThat(at).isBeforeOrEqualTo(first.plus(PinnedRetry.BUDGET)));
        assertThat(started.get(5))
                .as("the last at the deadline")
                .isEqualTo(first.plus(PinnedRetry.BUDGET));
        assertThat(waited)
                .as("the rule's pauses, the last cut")
                .containsExactly(
                        Duration.ofSeconds(15),
                        Duration.ofSeconds(30),
                        Duration.ofSeconds(60),
                        Duration.ofSeconds(120),
                        Duration.ofSeconds(75));
    }

    @Test
    void keepsTheDeadlineOnAClockThatCountsUp() throws InterruptedException {
        final PinnedJdk.Pause pause = time -> {};

        final Instant before = pause.now();
        Thread.sleep(20);

        assertThat(Duration.between(before, pause.now()))
                .as("the default clock moves, or the deadline would never come")
                .isGreaterThanOrEqualTo(Duration.ofMillis(20));
    }

    @Test
    void cutsThePauseSoTheNextAttemptStartsByTheDeadline() throws IOException {
        final Instant[] clock = {Instant.parse("2026-11-08T11:10:00Z")};
        final List<Duration> waited = new ArrayList<>();
        final AtomicInteger attempts = new AtomicInteger();
        final PinnedJdk.Pause pause =
                new PinnedJdk.Pause() {
                    @Override
                    public void of(Duration time) {
                        waited.add(time);
                        clock[0] = clock[0].plus(time);
                    }

                    @Override
                    public Instant now() {
                        return clock[0];
                    }
                };

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        contents("0".repeat(64)),
                                        dir.resolve("jdk"),
                                        (address, into) -> {
                                            // The first hangs 14 min 50 s.
                                            if (attempts.incrementAndGet() == 1) {
                                                clock[0] = clock[0].plus(Duration.ofSeconds(890));
                                            }
                                            throw new PinnedDownload.Unavailable("HTTP 504");
                                        },
                                        null,
                                        pause,
                                        message -> {}))
                .isInstanceOf(PinnedDownload.Unavailable.class);

        assertThat(waited)
                .as("the pause cut to what is left")
                .containsExactly(Duration.ofSeconds(10));
        assertThat(attempts).as("one more attempt, at the deadline").hasValue(2);
    }

    @Test
    void waitsLongerBeforeEachAttempt() throws IOException {
        final List<Duration> waited = new ArrayList<>();

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        contents("0".repeat(64)),
                                        dir.resolve("jdk"),
                                        (address, into) -> {
                                            throw new PinnedDownload.Unavailable("HTTP 504");
                                        },
                                        null,
                                        waited::add,
                                        message -> {}))
                .isInstanceOf(PinnedDownload.Unavailable.class);

        // The one rule of every pinned download: GitHub's 504s on 2026-11-08 lasted over ten
        // minutes.
        assertThat(waited).isEqualTo(PinnedRetry.pauses());
    }

    private static final URI MIRROR = URI.create("https://mirror.example/files");

    /** A clock that only the attempts and the pauses move. */
    private static final class Clock implements PinnedJdk.Pause {

        Instant now = Instant.parse("2026-11-08T11:10:00Z");

        final Instant first = now;

        @Override
        public void of(Duration time) {
            now = now.plus(time);
        }

        @Override
        public Instant now() {
            return now;
        }
    }

    // Prevents a Build that goes red while the organization's Artifactory holds the archive: the
    // pinned address gives way after three attempts, and the mirror's archive is taken once it
    // matches.
    @Tag("integration")
    @Test
    void takesTheArchiveFromTheMirrorWhenThePinnedAddressAnswers503ThreeTimes() throws IOException {
        final byte[] archive = archive("java", "native-image");
        final Clock clock = new Clock();
        final List<Instant> started = new ArrayList<>();
        final List<URI> mirrored = new ArrayList<>();
        final List<String> said = new ArrayList<>();

        final PinnedJdk.Installed installed =
                PinnedJdk.install(
                        contents(sha256(archive)),
                        PinnedJdk.Platform.LINUX_X64,
                        dir.resolve("jdk"),
                        (address, into) -> {
                            started.add(clock.now);
                            clock.now = clock.now.plus(Duration.ofMinutes(2));
                            throw new PinnedDownload.Unavailable(address + " answered HTTP 503");
                        },
                        new PinnedJdk.Mirror(
                                MIRROR,
                                (address, into) -> {
                                    mirrored.add(address);
                                    into.write(archive);
                                }),
                        null,
                        clock,
                        said::add);

        assertThat(installed.home().resolve("bin/java")).isExecutable();
        assertThat(started)
                .as("three attempts at the pinned address, then the mirror")
                .containsExactly(
                        clock.first, clock.first.plusSeconds(135), clock.first.plusSeconds(285));
        final URI expected =
                URI.create(
                        MIRROR
                                + "/pinned/"
                                + sha256(archive)
                                + "/graalvm-community-jdk_linux-x64_bin.tar.gz");
        assertThat(mirrored)
                .as("the mirror by digest and file name, once")
                .containsExactly(expected);
        assertThat(installed.source())
                .as("the source that answered")
                .isEqualTo(expected.toString());
        assertThat(String.join("\n", said)).as("the switch is told").contains(expected.toString());
    }

    // Prevents a mirror that serves something else from being installed as the pinned JDK.
    @Test
    void refusesAnArchiveFromTheMirrorThatDoesNotMatch() throws IOException {
        final AtomicInteger mirrored = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        contents("0".repeat(64)),
                                        PinnedJdk.Platform.LINUX_X64,
                                        dir.resolve("jdk"),
                                        (address, into) -> {
                                            // A moved release asset.
                                            throw new IOException(address + " answered HTTP 404");
                                        },
                                        new PinnedJdk.Mirror(
                                                MIRROR,
                                                (address, into) -> {
                                                    mirrored.incrementAndGet();
                                                    into.write(1);
                                                }),
                                        null,
                                        new Clock(),
                                        message -> {}))
                .hasMessageContaining(MIRROR + "/pinned/" + "0".repeat(64))
                .hasMessageContaining("not the pinned");
        assertThat(mirrored).as("asked once").hasValue(1);
        assertThat(dir.resolve("jdk/bin")).doesNotExist();
        try (var left = Files.list(dir)) {
            assertThat(left).as("nothing left beside it").containsExactly(dir.resolve("jdk"));
        }
    }

    // Prevents a Build that goes red while the mirror holds the archive when the pinned address
    // serves another file; the mirror's archive is taken only by the pinned digest.
    @Test
    void takesTheMirrorsArchiveAtOnceOnAWrongDigestFromThePinnedAddress() throws IOException {
        final byte[] archive = archive("java", "native-image");
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger mirrored = new AtomicInteger();

        final PinnedJdk.Installed installed =
                PinnedJdk.install(
                        contents(sha256(archive)),
                        PinnedJdk.Platform.LINUX_X64,
                        dir.resolve("jdk"),
                        (address, into) -> {
                            attempts.incrementAndGet();
                            into.write(1);
                        },
                        new PinnedJdk.Mirror(
                                MIRROR,
                                (address, into) -> {
                                    mirrored.incrementAndGet();
                                    into.write(archive);
                                }),
                        null,
                        new Clock(),
                        message -> {});

        assertThat(installed.home().resolve("bin/java")).isExecutable();
        assertThat(installed.source()).as("the mirror answered").startsWith(MIRROR.toString());
        assertThat(attempts).as("one attempt at the pinned address").hasValue(1);
        assertThat(mirrored).as("the mirror once").hasValue(1);
    }

    // Prevents an archive whose version holds a tilde from having no second source.
    @Test
    void theMirrorHoldsANameWithATildeInsideAndNoneThatStartsWithOne() {
        final PinnedJdk.Mirror mirror =
                new PinnedJdk.Mirror(
                        MIRROR,
                        (address, file) -> {
                            throw new AssertionError(address);
                        });

        assertThat(mirror.of("a".repeat(64), URI.create("https://example.org/jdk-1~ea.2.zip")))
                .isEqualTo(URI.create(MIRROR + "/pinned/" + "a".repeat(64) + "/jdk-1~ea.2.zip"));
        assertThat(mirror.of("a".repeat(64), URI.create("https://example.org/~jdk.zip"))).isNull();
    }

    // Prevents the mirror from being asked for another name than the one its upload read from the
    // same address.
    @Test
    void theMirrorIsNotAskedForANameTheAddressEscapes() {
        final PinnedJdk.Mirror mirror =
                new PinnedJdk.Mirror(
                        MIRROR,
                        (address, file) -> {
                            throw new AssertionError(address);
                        });

        assertThat(mirror.of("a".repeat(64), URI.create("https://example.org/jdk-1%7Eea.zip")))
                .isNull();
        assertThat(mirror.of("a".repeat(64), URI.create("https://example.org/jdk%2Fea.zip")))
                .isNull();
    }

    // Prevents a mirror set to anything but an https address from being asked, and one turned off
    // from being asked all the same.
    @Test
    void theMirrorIsTheOrganizationsArtifactoryUnlessTheEnvironmentNamesAnotherOrNone()
            throws IOException {
        assertThat(PinnedJdk.mirror(Map.of())).as("unset").isEqualTo(PinnedJdk.MIRROR);
        assertThat(PinnedJdk.mirror(Map.of(PinnedJdk.MIRROR_VARIABLE, ""))).as("empty").isNull();
        assertThat(PinnedJdk.mirror(Map.of(PinnedJdk.MIRROR_VARIABLE, MIRROR.toString())))
                .as("another")
                .isEqualTo(MIRROR);
        for (final String wrong :
                List.of(
                        "http://mirror.example/files",
                        "https://mirror.example/a b",
                        "https://user:secret@mirror.example/files",
                        "https://mirror.example/files?token=secret",
                        "https://mirror.example/files#secret",
                        "mirror.example")) {
            assertThatThrownBy(() -> PinnedJdk.mirror(Map.of(PinnedJdk.MIRROR_VARIABLE, wrong)))
                    .as(wrong)
                    .hasMessageContaining(PinnedJdk.MIRROR_VARIABLE)
                    .hasMessageNotContaining("secret");
        }
    }

    @Tag("integration")
    @Test
    void keepsTheCheckedArchiveInTheCacheByItsDigest() throws IOException {
        final byte[] archive = archive("java", "native-image");
        final Path cache = dir.resolve("cache");

        PinnedJdk.install(
                contents(sha256(archive)),
                dir.resolve("jdk"),
                (address, into) -> into.write(archive),
                cache,
                time -> {},
                message -> {});

        try (var kept = Files.list(cache)) {
            assertThat(kept).containsExactly(cache.resolve(sha256(archive) + ".tar.gz"));
        }
        assertThat(cache.resolve(sha256(archive) + ".tar.gz")).hasBinaryContent(archive);
    }

    @Tag("integration")
    @Test
    void takesTheCachedArchiveWithoutFetchingWhenItsDigestMatches() throws IOException {
        final byte[] archive = archive("java", "native-image");
        final Path cache = Files.createDirectories(dir.resolve("cache"));
        Files.write(cache.resolve(sha256(archive) + ".tar.gz"), archive);
        final List<String> said = new ArrayList<>();

        final PinnedJdk.Installed installed =
                PinnedJdk.install(
                        contents(sha256(archive)),
                        dir.resolve("jdk"),
                        (address, into) -> {
                            throw new AssertionError(
                                    "a cached archive that matches is not fetched");
                        },
                        cache,
                        time -> {},
                        said::add);

        assertThat(installed.home().resolve("bin/native-image")).isExecutable();
        assertThat(said).singleElement().asString().contains("from the cache");
    }

    @Tag("integration")
    @Test
    void fetchesAgainWhenTheCachedArchiveDoesNotMatchAndNeverUnpacksIt() throws IOException {
        final byte[] archive = archive("java", "native-image");
        final Path cache = Files.createDirectories(dir.resolve("cache"));
        final Path cached = cache.resolve(sha256(archive) + ".tar.gz");
        // Its own file would show in the JDK if it were unpacked before or despite its digest.
        Files.write(cached, archive("planted-by-the-cache"));
        final AtomicInteger attempts = new AtomicInteger();
        final List<String> said = new ArrayList<>();

        final PinnedJdk.Installed installed =
                PinnedJdk.install(
                        contents(sha256(archive)),
                        dir.resolve("jdk"),
                        (address, into) -> {
                            attempts.incrementAndGet();
                            into.write(archive);
                        },
                        cache,
                        time -> {},
                        said::add);

        assertThat(attempts).hasValue(1);
        assertThat(installed.home().resolve("bin/native-image")).isExecutable();
        assertThat(installed.home().resolve("bin/planted-by-the-cache")).doesNotExist();
        assertThat(cached).hasBinaryContent(archive);
        assertThat(said).anySatisfy(line -> assertThat(line).contains("did not match"));
    }

    @Test
    void putsNothingInTheCacheThatDoesNotMatch() throws IOException {
        final Path cache = dir.resolve("cache");

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        contents("0".repeat(64)),
                                        dir.resolve("jdk"),
                                        (address, into) -> into.write(1),
                                        cache,
                                        time -> {},
                                        message -> {}))
                .hasMessageContaining("not the pinned");
        try (var kept = Files.list(cache)) {
            assertThat(kept).isEmpty();
        }
    }

    @Test
    void printsThePinnedDigestAloneForACacheKey() throws IOException {
        final java.io.PrintStream before = System.out;
        final ByteArrayOutputStream printed = new ByteArrayOutputStream();
        System.setOut(new java.io.PrintStream(printed, true, StandardCharsets.UTF_8));
        final int code;
        try {
            code =
                    JdkCommand.run(
                            new String[] {"jdk", "--print-sha256"},
                            message -> {
                                throw new AssertionError(message);
                            },
                            Map.of(),
                            (address, into) -> {
                                throw new AssertionError("printing the digest fetches nothing");
                            });
        } finally {
            System.setOut(before);
        }

        assertThat(code).isZero();
        assertThat(printed.toString(StandardCharsets.UTF_8)).isEqualTo(digestHere() + "\n");
    }

    /** The digest pinned for the system this test runs on. */
    private static String digestHere() {
        final SnapshotRecipe.Contents pinned = SnapshotRecipe.Contents.pinned();
        if (System.getProperty("os.name").startsWith("Mac")) {
            return pinned.graalvmMacosArm64Sha256();
        }
        return System.getProperty("os.arch").equals("aarch64")
                ? pinned.graalvmArm64Sha256()
                : pinned.graalvmSha256();
    }

    @Test
    void consultsTheCacheItIsGiven() throws IOException {
        final Path cache = Files.createDirectories(dir.resolve("cache"));
        final Path cached = cache.resolve(digestHere() + ".tar.gz");
        Files.writeString(cached, "not the pinned archive");
        final AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                JdkCommand.run(
                                        new String[] {
                                            "jdk",
                                            "--into",
                                            dir.resolve("jdk").toString(),
                                            "--cache",
                                            cache.toString()
                                        },
                                        message -> {},
                                        Map.of(PinnedJdk.MIRROR_VARIABLE, ""),
                                        (address, into) -> {
                                            attempts.incrementAndGet();
                                            throw new IOException("HTTP 404");
                                        }))
                .hasMessageContaining("HTTP 404");
        assertThat(attempts).hasValue(1);
        assertThat(cached).doesNotExist();
    }

    @Test
    void refusesAnEmptyCacheDirectory() throws IOException {
        final List<String> said = new ArrayList<>();

        assertThat(
                        JdkCommand.run(
                                new String[] {
                                    "jdk", "--into", dir.resolve("jdk").toString(), "--cache", " "
                                },
                                said::add,
                                Map.of(),
                                (address, into) -> {
                                    throw new AssertionError(
                                            "nothing is fetched for a refused call");
                                }))
                .isEqualTo(2);
        assertThat(said).singleElement().asString().contains("--cache");
    }

    @Test
    void refusesACacheOptionWithoutADirectory() throws IOException {
        final List<String> said = new ArrayList<>();

        assertThat(
                        JdkCommand.run(
                                new String[] {
                                    "jdk", "--into", dir.resolve("jdk").toString(), "--cache"
                                },
                                said::add,
                                Map.of(),
                                (address, into) -> {
                                    throw new AssertionError(
                                            "nothing is fetched for a refused call");
                                }))
                .isEqualTo(2);
        assertThat(said).singleElement().asString().contains("--cache");
    }

    @Test
    void doesNotTryAgainForADownloadThatIsRefused() throws IOException {
        final AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        contents("0".repeat(64)),
                                        dir.resolve("jdk"),
                                        (address, into) -> {
                                            attempts.incrementAndGet();
                                            throw new IOException("HTTP 404");
                                        },
                                        null,
                                        time -> {},
                                        message -> {}))
                .hasMessageContaining("HTTP 404");
        assertThat(attempts).hasValue(1);
    }

    @Test
    void doesNotTryAgainForAWrongDigest() throws IOException {
        final AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                PinnedJdk.install(
                                        contents("0".repeat(64)),
                                        dir.resolve("jdk"),
                                        (address, into) -> {
                                            attempts.incrementAndGet();
                                            into.write(1);
                                        },
                                        null,
                                        time -> {},
                                        message -> {}))
                .hasMessageContaining("not the pinned");
        assertThat(attempts).hasValue(1);
    }

    @Tag("integration")
    @Test
    void startsEachAttemptWithAnEmptyFile() throws IOException {
        final byte[] archive = archive("java", "native-image");
        final AtomicInteger attempts = new AtomicInteger();

        PinnedJdk.install(
                contents(sha256(archive)),
                dir.resolve("jdk"),
                (address, into) -> {
                    if (attempts.incrementAndGet() == 1) {
                        into.write(archive);
                        throw new PinnedDownload.Unavailable("broke off");
                    }
                    // Longer than what follows, this attempt's rest would stay behind its end.
                    try (var files = Files.list(dir)) {
                        assertThat(
                                        files.filter(
                                                        file ->
                                                                file.getFileName()
                                                                        .toString()
                                                                        .startsWith("graalvm-"))
                                                .findFirst()
                                                .orElseThrow())
                                .isEmptyFile();
                    }
                    into.write(archive);
                },
                null,
                time -> {},
                message -> {});

        assertThat(attempts).hasValue(2);
    }

    // More pairs than Map.of takes.
    private static Map<String, String> pairs(String... pairs) {
        final Map<String, String> map = new java.util.LinkedHashMap<>();
        for (int at = 0; at < pairs.length; at += 2) {
            map.put(pairs[at], pairs[at + 1]);
        }
        return Map.copyOf(map);
    }

    // The Windows zip pinned with one digest, the Linux archive with another.
    private static SnapshotRecipe.Contents windows(String windows, String linux) {
        return each(linux, "a".repeat(64), windows, "a".repeat(64));
    }

    // The arm64 archive pinned with one digest, the others with another.
    private static SnapshotRecipe.Contents arm64(String arm64) {
        return each("a".repeat(64), arm64, "a".repeat(64), "a".repeat(64));
    }

    // The Mac's archive pinned with one digest, the others with another.
    private static SnapshotRecipe.Contents macos(String macos) {
        return each("a".repeat(64), "a".repeat(64), "a".repeat(64), macos);
    }

    private static SnapshotRecipe.Contents each(
            String linux, String arm64, String windows, String macos) {
        final Map<String, String> values = new java.util.HashMap<>();
        for (final String key :
                new String[] {
                    "graalvm.version",
                    "graalvm.url",
                    "graalvm.linux-arm64.url",
                    "graalvm.windows.url",
                    "graalvm.macos-arm64.url",
                    "image.ubuntu",
                    "image.ubuntu.digest",
                    "image.alpine",
                    "image.alpine.digest",
                    "image.registry",
                    "image.registry.digest"
                }) {
            values.put(key, contentsValue(key));
        }
        values.put("graalvm.sha256", linux);
        values.put("graalvm.linux-arm64.sha256", arm64);
        values.put("graalvm.windows.sha256", windows);
        values.put("graalvm.macos-arm64.sha256", macos);
        return SnapshotRecipe.Contents.of(values::get);
    }

    private static String contentsValue(String key) {
        return switch (key) {
            case "graalvm.version" -> "25.4.4.1.1";
            case "graalvm.url" -> URL;
            case "graalvm.linux-arm64.url" -> ARM64_URL;
            case "graalvm.windows.url" -> WINDOWS_URL;
            case "graalvm.macos-arm64.url" -> MACOS_URL;
            case "image.ubuntu" -> "docker.io/library/ubuntu:24.04";
            case "image.ubuntu.digest" -> "sha256:" + "c".repeat(64);
            case "image.alpine" -> "docker.io/library/alpine:3.20";
            case "image.alpine.digest" -> "sha256:" + "d".repeat(64);
            case "image.registry" -> "docker.io/library/registry:2";
            case "image.registry.digest" -> "sha256:" + "e".repeat(64);
            default -> throw new IllegalArgumentException(key);
        };
    }

    private static SnapshotRecipe.Contents contents(String sha256) {
        return SnapshotRecipe.Contents.of(
                pairs(
                                "graalvm.version",
                                "25.4.4.1.1",
                                "graalvm.url",
                                URL,
                                "graalvm.sha256",
                                sha256,
                                "graalvm.linux-arm64.url",
                                ARM64_URL,
                                "graalvm.linux-arm64.sha256",
                                sha256,
                                "graalvm.windows.url",
                                WINDOWS_URL,
                                "graalvm.windows.sha256",
                                sha256,
                                "graalvm.macos-arm64.url",
                                MACOS_URL,
                                "graalvm.macos-arm64.sha256",
                                sha256,
                                "image.ubuntu",
                                "docker.io/library/ubuntu:24.04",
                                "image.ubuntu.digest",
                                "sha256:" + "c".repeat(64),
                                "image.alpine",
                                "docker.io/library/alpine:3.20",
                                "image.alpine.digest",
                                "sha256:" + "d".repeat(64),
                                "image.registry",
                                "docker.io/library/registry:2",
                                "image.registry.digest",
                                "sha256:" + "e".repeat(64))
                        ::get);
    }

    /** A tarball shaped like GraalVM's: one top directory, the tools under bin/. */
    private byte[] archive(String... tools) throws IOException {
        return archiveIn("bin", tools);
    }

    private byte[] archiveIn(String folder, String... tools) throws IOException {
        final Path source = dir.resolve("source");
        final Path bin =
                Files.createDirectories(source.resolve("graalvm-community").resolve(folder));
        for (final String tool : tools) {
            Files.writeString(bin.resolve(tool), "#!/bin/sh\n", StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(
                    bin.resolve(tool), PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        final Path archive = dir.resolve("graalvm.tar.gz");
        try {
            final Process tar =
                    new ProcessBuilder(
                                    "tar",
                                    "-czf",
                                    archive.toString(),
                                    "-C",
                                    source.toString(),
                                    "graalvm-community")
                            .inheritIO()
                            .start();
            assertThat(tar.waitFor()).isZero();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException(ex);
        }
        final byte[] bytes = Files.readAllBytes(archive);
        Files.delete(archive);
        deleteTree(source);
        return bytes;
    }

    private static void deleteTree(Path root) throws IOException {
        try (var walk = Files.walk(root)) {
            for (final Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
