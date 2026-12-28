package org.fuin.porelo.machines;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.fuin.porelo.pinned.PinnedRetry;
import org.jspecify.annotations.Nullable;

/**
 * Installs the GraalVM the CI snapshots pin, on a machine that is not one of them - a GitHub
 * runner.
 *
 * <p><strong>Why a build job needs it.</strong> A job that compiles what is published used to
 * install its JDK by a moving name ({@code '25'}), the newest release of that line, and nothing
 * checked what it downloaded. The snapshots a leg boots from already pin one GraalVM by address and
 * digest, moved under the release tooling's age rule. Installing that same one here makes the
 * build's JDK and the leg's the same by construction: one pin, one mover, one digest, for every
 * repository.
 *
 * <p><strong>Checked before anything is unpacked.</strong> The archive is hashed as it is written
 * and compared with the pinned digest; a mismatch leaves nothing installed. Nothing is installed
 * over an existing directory either, so a second run cannot mix two JDKs.
 *
 * <p><strong>Tried again when the server could not answer.</strong> A release download answers a
 * 504 now and then, and one such answer must not turn a whole Build red. Only that is tried again,
 * a 5xx or a connection that failed or broke off, by {@link PinnedRetry}'s pauses: each attempt
 * starts over with an empty file and a new digest. A 4xx and a wrong digest will not get better by
 * waiting and fail at once.
 *
 * <p><strong>From the mirror when the pinned address fails.</strong> The organization's Artifactory
 * keeps each pinned archive as {@code pinned/<sha256>/<file name>}, read without a token. When the
 * pinned address has not served the archive in three attempts within the first ten minutes - a 5xx
 * or no answer that lasts, a 4xx, a wrong digest - the mirror is asked at once, by the same pauses
 * until fifteen minutes from the first attempt are spent, and its archive is taken only when its
 * digest matches.
 *
 * <p><strong>Kept in a cache by its digest.</strong> Given a cache directory, the archive that
 * matched is kept there as {@code <sha256>.tar.gz}, where a CI cache keyed by the same digest
 * brings it back. A cached archive is hashed again before it is used; one that does not match is
 * deleted and fetched anew, never unpacked.
 *
 * <p><strong>Linux on x86-64 and arm64, Windows on x86-64, macOS on arm64.</strong> The running
 * system picks the archive: the tar.gz of its processor on Linux and macOS, unpacked by {@code
 * tar}, and the zip of the same release on Windows, unpacked by {@link ArchiveUnpacker}, where an
 * entry that would land outside the JDK's directory is refused. On macOS the JDK lies in {@code
 * Contents/Home} of what was unpacked, and that is the home told. Any other system or architecture
 * is refused rather than handed a JDK it cannot run.
 *
 * <p><strong>With the job's token, to github.com alone.</strong> On GitHub, a download from {@code
 * https://github.com} goes with the job's token, so GitHub counts it against the job's own limit
 * rather than the shared runner's address. The token goes to the address asked for, and only when
 * that is on {@code https://github.com}. The download itself, its redirects and where the token
 * goes are {@link PinnedDownload}'s.
 */
final class PinnedJdk {

    private static final int BUFFER = 64 * 1024;

    /**
     * The organization's Artifactory, which keeps each pinned file under {@code
     * pinned/<sha256>/<file name>}, read without a token.
     */
    static final URI MIRROR = URI.create("https://fuinorg.jfrog.io/artifactory/porelo-files");

    /** Where the environment names another mirror, or none when it is empty. */
    static final String MIRROR_VARIABLE = "PORELO_PINNED_MIRROR";

    /**
     * Where a pinned archive is fetched from when its own address fails, and how.
     *
     * @param base the mirror's address, under which {@code pinned/<sha256>/<file name>} lies
     * @param download how it is fetched, never with the job's token
     */
    record Mirror(URI base, PinnedDownload.Download download) {

        /**
         * Where the mirror keeps a file.
         *
         * @param sha256 its pinned digest
         * @param source the address it is pinned at, whose last path segment names it
         * @return the address, or null when that segment is no file name the mirror can hold
         */
        @Nullable URI of(String sha256, URI source) {
            final String path = String.valueOf(source.getRawPath());
            final String name = path.substring(path.lastIndexOf('/') + 1);
            if (!name.matches("[A-Za-z0-9][A-Za-z0-9._~+-]*")) {
                return null;
            }
            final String text = base.toString();
            return URI.create(
                    (text.endsWith("/") ? text.substring(0, text.length() - 1) : text)
                            + "/pinned/"
                            + sha256
                            + "/"
                            + name);
        }
    }

    /**
     * The mirror the environment names: the organization's Artifactory unless {@value
     * #MIRROR_VARIABLE} names another, and none when it is set empty.
     *
     * @param env the job's environment
     * @return the mirror's address, or null for none
     * @throws IOException when it is set to anything but an https address
     */
    static @Nullable URI mirror(Map<String, String> env) throws IOException {
        final String set = env.get(MIRROR_VARIABLE);
        if (set == null) {
            return MIRROR;
        }
        if (set.isEmpty()) {
            return null;
        }
        // Not repeated: a user or a query in the address could carry a secret into the log.
        if (!set.matches("https://[^\\s@?#\\[\\]]+")) {
            throw new IOException(
                    MIRROR_VARIABLE
                            + " is no https:// address without whitespace, a user, a query or a"
                            + " fragment");
        }
        try {
            return new URI(set);
        } catch (java.net.URISyntaxException ex) {
            throw new IOException(MIRROR_VARIABLE + " is no address", ex);
        }
    }

    /** How a wait between attempts is spent. */
    interface Pause {

        /**
         * Waits.
         *
         * @param time how long
         * @throws InterruptedException if interrupted
         */
        void of(Duration time) throws InterruptedException;

        /**
         * The time now, by which the rule's deadline is kept: a clock that only counts up, which no
         * step of the system's clock moves, unless a test keeps its own.
         *
         * @return a point on that clock; only the time between two of them counts
         */
        default Instant now() {
            return Instant.EPOCH.plusNanos(System.nanoTime());
        }
    }

    /** The systems a pinned archive exists for. */
    enum Platform {

        /** Linux on x86-64: the tar.gz. */
        LINUX_X64(".tar.gz", List.of("java", "native-image")),

        /** Linux on arm64: the tar.gz of the same release. */
        LINUX_ARM64(".tar.gz", List.of("java", "native-image")),

        /** Windows on x86-64: the zip of the same release. */
        WINDOWS_X64(".zip", List.of("java.exe", "native-image.cmd")),

        /** macOS on Apple silicon: the tar.gz of the same release, a bundle around the JDK. */
        MACOS_ARM64(".tar.gz", List.of("java", "native-image"));

        private final String suffix;

        private final List<String> tools;

        Platform(String suffix, List<String> tools) {
            this.suffix = suffix;
            this.tools = tools;
        }

        /**
         * The system this runs on.
         *
         * @return its platform
         * @throws IOException when no archive is pinned for it
         */
        static Platform running() throws IOException {
            return of(System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
        }

        /**
         * The platform of a system, as Java names it.
         *
         * @param os the system's name, {@code os.name}
         * @param arch its architecture, {@code os.arch}
         * @return its platform
         * @throws IOException when no archive is pinned for it
         */
        static Platform of(String os, String arch) throws IOException {
            final boolean x64 = "amd64".equals(arch) || "x86_64".equals(arch);
            if (x64 && "Linux".equals(os)) {
                return LINUX_X64;
            }
            if ("aarch64".equals(arch) && "Linux".equals(os)) {
                return LINUX_ARM64;
            }
            if (x64 && os.startsWith("Windows")) {
                return WINDOWS_X64;
            }
            if ("aarch64".equals(arch) && "Mac OS X".equals(os)) {
                return MACOS_ARM64;
            }
            throw new IOException(
                    "no GraalVM is pinned for "
                            + os
                            + " on "
                            + arch
                            + "; there is one for Linux on x86-64 and arm64, for Windows on x86-64,"
                            + " and for macOS on arm64 (Apple silicon)");
        }

        /** Where the JDK lies in what was unpacked. */
        Path home(Path unpacked) {
            return this == MACOS_ARM64 ? unpacked.resolve("Contents").resolve("Home") : unpacked;
        }

        String url(SnapshotRecipe.Contents contents) {
            return switch (this) {
                case LINUX_X64 -> contents.graalvmUrl();
                case LINUX_ARM64 -> contents.graalvmArm64Url();
                case WINDOWS_X64 -> contents.graalvmWindowsUrl();
                case MACOS_ARM64 -> contents.graalvmMacosArm64Url();
            };
        }

        String sha256(SnapshotRecipe.Contents contents) {
            return switch (this) {
                case LINUX_X64 -> contents.graalvmSha256();
                case LINUX_ARM64 -> contents.graalvmArm64Sha256();
                case WINDOWS_X64 -> contents.graalvmWindowsSha256();
                case MACOS_ARM64 -> contents.graalvmMacosArm64Sha256();
            };
        }
    }

    /**
     * What was installed.
     *
     * @param home the JDK's home directory
     * @param version the pinned version
     * @param source where the archive came from: its pinned address, the mirror's, or the cache
     */
    record Installed(Path home, String version, String source) {}

    private PinnedJdk() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Downloads, checks and unpacks the pinned GraalVM.
     *
     * @param contents what the pom pins
     * @param home where the JDK goes; it must not exist yet, or be empty
     * @param download where the archive is fetched from
     * @return what was installed
     * @throws IOException if it cannot be fetched, does not match its digest, or does not unpack to
     *     a JDK
     */
    static Installed install(
            SnapshotRecipe.Contents contents, Path home, PinnedDownload.Download download)
            throws IOException {
        return install(
                contents,
                Platform.LINUX_X64,
                home,
                download,
                null,
                Thread::sleep,
                System.err::println);
    }

    /**
     * Downloads, checks and unpacks the pinned Linux GraalVM, waiting as told between attempts.
     *
     * @param contents what the pom pins
     * @param home where the JDK goes; it must not exist yet, or be empty
     * @param download where the archive is fetched from
     * @param cache where the checked archive is kept by its digest, or null to keep none
     * @param pause how a wait is spent
     * @param say where an attempt that failed is told
     * @return what was installed
     * @throws IOException if it cannot be fetched, does not match its digest, or does not unpack to
     *     a JDK
     */
    static Installed install(
            SnapshotRecipe.Contents contents,
            Path home,
            PinnedDownload.Download download,
            @Nullable Path cache,
            Pause pause,
            Consumer<String> say)
            throws IOException {
        return install(contents, Platform.LINUX_X64, home, download, cache, pause, say);
    }

    /**
     * Downloads, checks and unpacks the pinned GraalVM, waiting as told between attempts.
     *
     * @param contents what the pom pins
     * @param platform the system whose archive is installed
     * @param home where the JDK goes; it must not exist yet, or be empty
     * @param download where the archive is fetched from
     * @param cache where the checked archive is kept by its digest, or null to keep none
     * @param pause how a wait is spent
     * @param say where an attempt that failed is told
     * @return what was installed
     * @throws IOException if it cannot be fetched, does not match its digest, or does not unpack to
     *     a JDK
     */
    static Installed install(
            SnapshotRecipe.Contents contents,
            Platform platform,
            Path home,
            PinnedDownload.Download download,
            @Nullable Path cache,
            Pause pause,
            Consumer<String> say)
            throws IOException {
        return install(contents, platform, home, download, null, cache, pause, say);
    }

    /**
     * Downloads, checks and unpacks the pinned GraalVM, from the mirror when its pinned address
     * fails.
     *
     * @param contents what the pom pins
     * @param platform the system whose archive is installed
     * @param home where the JDK goes; it must not exist yet, or be empty
     * @param download where the archive is fetched from
     * @param mirror where it is fetched from when its pinned address fails, or null for nowhere
     * @param cache where the checked archive is kept by its digest, or null to keep none
     * @param pause how a wait is spent
     * @param say where an attempt that failed is told
     * @return what was installed
     * @throws IOException if it cannot be fetched, does not match its digest, or does not unpack to
     *     a JDK
     */
    static Installed install(
            SnapshotRecipe.Contents contents,
            Platform platform,
            Path home,
            PinnedDownload.Download download,
            @Nullable Mirror mirror,
            @Nullable Path cache,
            Pause pause,
            Consumer<String> say)
            throws IOException {
        if (Files.isDirectory(home)) {
            try (var entries = Files.list(home)) {
                if (entries.findAny().isPresent()) {
                    throw new IOException(home + " is not empty; nothing was installed over it");
                }
            }
        }
        Files.createDirectories(home);
        final String pinned = platform.sha256(contents);
        final String url = platform.url(contents);
        final Path cached = cache == null ? null : cache.resolve(pinned + platform.suffix);
        if (cached != null && Files.isRegularFile(cached, LinkOption.NOFOLLOW_LINKS)) {
            if (digestOf(cached).equals(pinned)) {
                say.accept(url + " taken from the cache, checked against " + pinned);
                unpack(platform, cached, home);
                return checked(contents, platform, home, cached.toString());
            }
            say.accept(cached + " did not match the pinned " + pinned + "; fetching it again");
            Files.delete(cached);
        }
        // Beside the cached file, so that a checked archive moves into it whole.
        final Path folder =
                cache != null ? Files.createDirectories(cache) : home.toAbsolutePath().getParent();
        final Path archive = Files.createTempFile(folder, "graalvm-", platform.suffix);
        final String source;
        try {
            source = fetched(URI.create(url), pinned, archive, download, mirror, pause, say);
            if (cached != null) {
                Files.move(archive, cached, StandardCopyOption.ATOMIC_MOVE);
                unpack(platform, cached, home);
            } else {
                unpack(platform, archive, home);
            }
        } finally {
            Files.deleteIfExists(archive);
        }
        return checked(contents, platform, home, source);
    }

    /**
     * Fetches the archive from its pinned address for the first source's attempts, then from the
     * mirror until the whole budget is spent; a wrong digest from the pinned address asks the
     * mirror too, whose archive is checked by the same digest.
     *
     * @return the address whose archive matched
     */
    private static String fetched(
            URI address,
            String pinned,
            Path archive,
            PinnedDownload.Download download,
            @Nullable Mirror mirror,
            Pause pause,
            Consumer<String> say)
            throws IOException {
        final Instant start = pause.now();
        final URI second = mirror == null ? null : mirror.of(pinned, address);
        if (mirror != null && second == null) {
            say.accept(address + " names no file the mirror can hold; it is not asked");
        }
        if (mirror == null || second == null) {
            matches(
                    address,
                    fetchedDigest(
                            address,
                            archive,
                            download,
                            pause,
                            say,
                            start,
                            PinnedRetry.BUDGET,
                            PinnedRetry.attempts()),
                    pinned);
            return address.toString();
        }
        try {
            matches(
                    address,
                    fetchedDigest(
                            address,
                            archive,
                            download,
                            pause,
                            say,
                            start,
                            PinnedRetry.FIRST_SOURCE,
                            PinnedRetry.FIRST_SOURCE_ATTEMPTS),
                    pinned);
        } catch (IOException failed) {
            if (Thread.currentThread().isInterrupted()) {
                throw failed;
            }
            say.accept(failed.getMessage() + "; asking the mirror, " + second);
            final String again;
            try {
                again =
                        fetchedDigest(
                                second,
                                archive,
                                mirror.download(),
                                pause,
                                say,
                                start,
                                PinnedRetry.BUDGET,
                                PinnedRetry.attempts());
            } catch (IOException alsoFailed) {
                alsoFailed.addSuppressed(failed);
                throw alsoFailed;
            }
            matches(second, again, pinned);
            return second.toString();
        }
        return address.toString();
    }

    private static void matches(URI address, String got, String pinned) throws IOException {
        if (!got.equals(pinned)) {
            throw new IOException(
                    address
                            + " has the digest "
                            + got
                            + ", not the pinned "
                            + pinned
                            + "; nothing was installed");
        }
    }

    // Windows keeps no executable bit, so there a tool is a regular file.
    private static Installed checked(
            SnapshotRecipe.Contents contents, Platform platform, Path unpacked, String source)
            throws IOException {
        final Path home = platform.home(unpacked);
        for (final String tool : platform.tools) {
            final Path file = home.resolve("bin").resolve(tool);
            if (!Files.isRegularFile(file)
                    || (platform != Platform.WINDOWS_X64 && !Files.isExecutable(file))) {
                throw new IOException(
                        platform.url(contents) + " unpacked to no bin/" + tool + " in " + home);
            }
        }
        return new Installed(home, contents.graalvmVersion(), source);
    }

    private static String fetchedDigest(
            URI address,
            Path archive,
            PinnedDownload.Download download,
            Pause pause,
            Consumer<String> say,
            Instant start,
            Duration deadline,
            int attempts)
            throws IOException {
        for (int attempt = 1; ; attempt++) {
            final MessageDigest sha256 = sha256();
            try (OutputStream out =
                            Files.newOutputStream(archive, StandardOpenOption.TRUNCATE_EXISTING);
                    OutputStream hashed = new java.security.DigestOutputStream(out, sha256)) {
                download.to(address, hashed);
                return HexFormat.of().formatHex(sha256.digest());
            } catch (PinnedDownload.Unavailable ex) {
                final Duration elapsed = Duration.between(start, pause.now());
                final Optional<Duration> after =
                        attempt >= attempts
                                ? Optional.empty()
                                : PinnedRetry.pauseAfter(attempt, elapsed, deadline);
                if (after.isEmpty()) {
                    throw new PinnedDownload.Unavailable(
                            ex.getMessage()
                                    + "; given up after "
                                    + attempt
                                    + " of at most "
                                    + attempts
                                    + " attempts in "
                                    + Math.max(0, elapsed.toSeconds())
                                    + " s",
                            ex);
                }
                final Duration next = after.get();
                say.accept(
                        ex.getMessage()
                                + " on attempt "
                                + attempt
                                + " of "
                                + attempts
                                + "; trying again in "
                                + next.toSeconds()
                                + " s");
                try {
                    pause.of(next);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted while waiting for " + address, interrupted);
                }
            }
        }
    }

    /**
     * Makes the installed JDK the one every later step of a GitHub job uses.
     *
     * <p>Through the files GitHub reads between steps, never by printing a command a log would
     * carry.
     *
     * @param installed what was installed
     * @param env the file {@code GITHUB_ENV} names
     * @param path the file {@code GITHUB_PATH} names
     * @throws IOException if either cannot be written
     */
    static void exportTo(Installed installed, Path env, Path path) throws IOException {
        final String home = installed.home().toAbsolutePath().toString();
        Files.writeString(
                env,
                "JAVA_HOME=" + home + "\nGRAALVM_HOME=" + home + "\n",
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
        Files.writeString(
                path,
                installed.home().toAbsolutePath().resolve("bin") + "\n",
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
    }

    private static void unpack(Platform platform, Path archive, Path home) throws IOException {
        if (platform == Platform.WINDOWS_X64) {
            ArchiveUnpacker.unzip(archive, home);
        } else {
            ArchiveUnpacker.untar(archive, home);
        }
    }

    private static String digestOf(Path file) throws IOException {
        final MessageDigest sha256 = sha256();
        try (InputStream in = Files.newInputStream(file)) {
            final byte[] buffer = new byte[BUFFER];
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                sha256.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(sha256.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("every Java has SHA-256", ex);
        }
    }
}
