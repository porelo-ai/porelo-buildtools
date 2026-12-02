package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@code .github/actions/porelo-fetch/porelo-image.sh}: a pinned image fetched as an OCI
 * archive from the registry or its second source, checked against its digest, and loaded.
 *
 * <p>skopeo is a stand-in on the PATH that copies a prepared archive, so what is observed is the
 * script's own choices: which source, how often, what it keeps. The load of an archive into podman
 * runs the real podman where it is installed, on a layout the test builds itself.
 */
@Tag("documents")
@Tag("integration")
class PinnedImageTest {

    private static final Path SCRIPT = Path.of("../.github/actions/porelo-fetch/porelo-image.sh");

    private static final String MIRROR = "mirror.test/porelo-images";

    @TempDir Path dir;

    // Prevents a tag alone from being taken for the pinned bytes: it names whatever the registry
    // says that day.
    @Test
    void refusesAReferenceThatIsNotFullyADigestBeforeAnythingIsRun() throws Exception {
        final String hex = "a".repeat(64);
        for (final String reference :
                List.of(
                        "docker.io/library/ubuntu:24.04",
                        "docker.io/library/ubuntu",
                        "docker.io/library/ubuntu@sha256:" + "a".repeat(63),
                        "docker.io/library/ubuntu@sha256:" + "A".repeat(64),
                        "docker.io/library/ubuntu@sha512:" + hex,
                        "library/ubuntu@sha256:" + hex,
                        "ubuntu@sha256:" + hex,
                        "docker.io/Library/ubuntu@sha256:" + hex,
                        "docker.io/library/ubuntu@sha256:" + hex + "x",
                        "-docker.io/library/ubuntu@sha256:" + hex,
                        "docker.io/library/ubuntu@sha256:" + hex + ";echo marker")) {
            final Ran ran = run(Map.of(), "fetch", reference, dir.resolve("images").toString());

            assertThat(ran.exit()).as(reference + "\n" + ran.out()).isNotZero();
            assertThat(ran.out()).as(reference).contains("is no <registry>/<path>@sha256");
            assertThat(calls()).as("nothing was asked of skopeo for " + reference).isEmpty();
            assertThat(dir.resolve("images"))
                    .as("nothing was made for " + reference)
                    .doesNotExist();
        }
    }

    @Test
    void takesTheRegistryFirstAndDropsTheTagForTheFetch() throws Exception {
        final Image image = image("one");
        skopeo(image, null, "docker.io/ good");

        final Ran ran = run(Map.of(), "fetch", image.tagged(), dir.resolve("images").toString());

        assertThat(ran.exit()).as(ran.out()).isZero();
        assertThat(calls())
                .hasSize(2)
                .allSatisfy(
                        call ->
                                assertThat(call)
                                        .contains(
                                                "docker://docker.io/library/ubuntu@sha256:"
                                                        + image.hex())
                                        .doesNotContain("24.04"));
        assertThat(calls().get(0)).startsWith("inspect --raw --no-creds ");
        assertThat(calls().get(1))
                .startsWith("copy --quiet --preserve-digests --src-no-creds ")
                .doesNotContain("--all");
        assertThat(entries(dir.resolve("images/" + image.hex() + ".tar")))
                .containsKeys("oci-layout", "index.json")
                .containsEntry("blobs/sha256/" + image.hex(), image.hex());
        assertThat(left(dir.resolve("images"))).containsExactly(image.hex() + ".tar");
    }

    // Prevents a second run from reaching the network at all: skopeo is not even on the PATH.
    @Test
    void keepsAnArchiveThatChecksAndReachesNothing() throws Exception {
        final Image image = image("two");
        Files.createDirectories(dir.resolve("images"));
        Files.copy(image.archive(), dir.resolve("images/" + image.hex() + ".tar"));

        final Ran ran = run(Map.of(), "fetch", image.reference(), dir.resolve("images").toString());

        assertThat(ran.exit()).as(ran.out()).isZero();
        assertThat(ran.out())
                .contains("taken from the cache, checked against sha256:" + image.hex());
        assertThat(calls()).isEmpty();
    }

    @Test
    void doesNotKeepAnArchiveThatHoldsAnotherDigest() throws Exception {
        final Image image = image("three");
        final Image other = image("other");
        Files.createDirectories(dir.resolve("images"));
        Files.copy(other.archive(), dir.resolve("images/" + image.hex() + ".tar"));
        skopeo(image, null, "docker.io/ good");

        final Ran ran = run(Map.of(), "fetch", image.reference(), dir.resolve("images").toString());

        assertThat(ran.exit()).as(ran.out()).isZero();
        assertThat(sources()).hasSize(1);
        assertThat(entries(dir.resolve("images/" + image.hex() + ".tar")))
                .containsEntry("blobs/sha256/" + image.hex(), image.hex());
    }

    // Prevents a planted link from handing over what it points at, or from being written through.
    @Test
    void replacesALinkInPlaceOfTheArchiveAndLeavesWhatItPointedAt() throws Exception {
        final Image image = image("four");
        final Path elsewhere = Files.copy(image.archive(), dir.resolve("elsewhere.tar"));
        Files.createDirectories(dir.resolve("images"));
        Files.createSymbolicLink(dir.resolve("images/" + image.hex() + ".tar"), elsewhere);
        skopeo(image, null, "docker.io/ good");

        final Ran ran = run(Map.of(), "fetch", image.reference(), dir.resolve("images").toString());

        assertThat(ran.exit()).as(ran.out()).isZero();
        assertThat(sources()).as("the link was not taken for a cached archive").hasSize(1);
        assertThat(dir.resolve("images/" + image.hex() + ".tar"))
                .isRegularFile()
                .satisfies(path -> assertThat(Files.isSymbolicLink(path)).isFalse());
        assertThat(sha(elsewhere)).isEqualTo(sha(image.archive()));
    }

    @Test
    void takesTheSecondSourceAfterThreeAttemptsAtTheRegistry() throws Exception {
        final Image image = image("five");
        skopeo(image, null, "docker.io/ fail\n" + MIRROR + "/ good");

        final Ran ran =
                run(
                        Map.of("PORELO_IMAGE_MIRROR", MIRROR),
                        "fetch",
                        image.reference(),
                        dir.resolve("images").toString());

        assertThat(ran.exit()).as(ran.out()).isZero();
        assertThat(sources())
                .containsExactly(
                        "docker.io/library/ubuntu@sha256:" + image.hex(),
                        "docker.io/library/ubuntu@sha256:" + image.hex(),
                        "docker.io/library/ubuntu@sha256:" + image.hex(),
                        MIRROR + "/docker.io/library/ubuntu@sha256:" + image.hex());
        assertThat(entries(dir.resolve("images/" + image.hex() + ".tar")))
                .containsEntry("blobs/sha256/" + image.hex(), image.hex());
    }

    // Prevents skopeo's word from being enough: a registry that answers with other bytes is no
    // source, and is not asked again.
    @Test
    void goesToTheSecondSourceAtOnceWhenTheRegistryServesAnotherDigest() throws Exception {
        final Image image = image("six");
        skopeo(image, image("wrong"), "docker.io/ wrong\n" + MIRROR + "/ good");

        final Ran ran =
                run(
                        Map.of("PORELO_IMAGE_MIRROR", MIRROR),
                        "fetch",
                        image.reference(),
                        dir.resolve("images").toString());

        assertThat(ran.exit()).as(ran.out()).isZero();
        assertThat(sources())
                .containsExactly(
                        "docker.io/library/ubuntu@sha256:" + image.hex(),
                        MIRROR + "/docker.io/library/ubuntu@sha256:" + image.hex());
        assertThat(entries(dir.resolve("images/" + image.hex() + ".tar")))
                .containsEntry("blobs/sha256/" + image.hex(), image.hex());
    }

    @Test
    void failsNamingTheImageAndBothSourcesAndKeepsNothingWhenBothAreRefused() throws Exception {
        final Image image = image("seven");
        skopeo(image, null, "docker.io/ fail\n" + MIRROR + "/ fail");

        final Ran ran =
                run(
                        Map.of("PORELO_IMAGE_MIRROR", MIRROR),
                        "fetch",
                        image.reference(),
                        dir.resolve("images").toString());

        assertThat(ran.exit()).as(ran.out()).isNotZero();
        assertThat(ran.out())
                .contains(
                        "docker.io/library/ubuntu@sha256:"
                                + image.hex()
                                + " is served by neither docker.io/library/ubuntu@sha256:"
                                + image.hex()
                                + " nor "
                                + MIRROR
                                + "/docker.io/library/ubuntu@sha256:"
                                + image.hex());
        assertThat(sources().stream().filter(source -> source.startsWith("docker.io/")).count())
                .as("the registry's attempts")
                .isEqualTo(3);
        assertThat(sources().stream().filter(source -> source.startsWith(MIRROR)).count())
                .as("the second source's attempts")
                .isEqualTo(8);
        assertThat(left(dir.resolve("images"))).isEmpty();
    }

    @Test
    void failsWhenBothSourcesServeAnotherDigest() throws Exception {
        final Image image = image("eight");
        skopeo(image, image("wrong"), "docker.io/ wrong\n" + MIRROR + "/ wrong");

        final Ran ran =
                run(
                        Map.of("PORELO_IMAGE_MIRROR", MIRROR),
                        "fetch",
                        image.reference(),
                        dir.resolve("images").toString());

        assertThat(ran.exit()).as(ran.out()).isNotZero();
        assertThat(sources()).hasSize(2);
        assertThat(left(dir.resolve("images"))).isEmpty();
    }

    // Prevents an index skopeo would rewrite, as one with zstd layers, from failing on every
    // attempt: the index stays the registry's bytes and each image it lists comes by its digest.
    @Test
    void keepsAListWhoseImagesAreCopiedOneByOne() throws Exception {
        final Image list = list("ten-list", false);
        skopeo(list, null, "docker.io/ good");

        final Ran ran = run(Map.of(), "fetch", list.reference(), dir.resolve("images").toString());

        assertThat(ran.exit()).as(ran.out()).isZero();
        assertThat(calls().stream().filter(call -> call.startsWith("copy ")).count()).isEqualTo(2);
        assertThat(entries(dir.resolve("images/" + list.hex() + ".tar")))
                .as("the index, two images and their layers, each under its own digest")
                .hasSize(2 + 1 + 2 + 2)
                .allSatisfy(
                        (name, hex) -> {
                            if (name.startsWith("blobs/")) {
                                assertThat(name).isEqualTo("blobs/sha256/" + hex);
                            }
                        });
    }

    // Prevents a layer with other bytes from being kept under its digest's name.
    @Test
    void refusesALayerThatIsNotItsDigest() throws Exception {
        final Image list = list("eleven-list", true);
        skopeo(list, null, "docker.io/ good");

        final Ran ran = run(Map.of(), "fetch", list.reference(), dir.resolve("images").toString());

        assertThat(ran.exit()).as(ran.out()).isNotZero();
        assertThat(ran.out()).contains("a blob asked for as sha256:");
        assertThat(left(dir.resolve("images"))).isEmpty();
    }

    @Test
    void refusesAMirrorThatIsNoHostWithAPathBeforeAnythingIsRun() throws Exception {
        final Image image = image("ten");
        skopeo(image, null, "docker.io/ good");

        final Ran ran =
                run(
                        Map.of("PORELO_IMAGE_MIRROR", "https://user:x@mirror.test/a b"),
                        "fetch",
                        image.reference(),
                        dir.resolve("images").toString());

        assertThat(ran.exit()).isNotZero();
        assertThat(ran.out()).contains("PORELO_IMAGE_MIRROR is no host[:port][/path]");
        assertThat(ran.out()).doesNotContain("user:x");
        assertThat(calls()).isEmpty();
    }

    // Prevents a tampered archive from reaching the container runtime.
    @Test
    void loadRefusesAnArchiveThatDoesNotHoldTheDigestWithoutCallingTheRuntime() throws Exception {
        final Image image = image("eleven");
        final Image other = image("other");
        Files.createDirectories(dir.resolve("images"));
        Files.copy(other.archive(), dir.resolve("images/" + image.hex() + ".tar"));
        program(
                "podman",
                "echo \"$*\" >> " + dir.resolve("calls") + "\necho 'Loaded image: sha256:aa'");

        final Ran ran = run(Map.of(), "load", image.reference(), dir.resolve("images").toString());

        assertThat(ran.exit()).as(ran.out()).isNotZero();
        assertThat(ran.out()).contains("is not an archive of sha256:" + image.hex());
        assertThat(calls()).isEmpty();
    }

    @Test
    void loadRefusesAnArchiveThatIsALink() throws Exception {
        final Image image = image("twelve");
        Files.createDirectories(dir.resolve("images"));
        Files.createSymbolicLink(
                dir.resolve("images/" + image.hex() + ".tar"),
                Files.copy(image.archive(), dir.resolve("elsewhere.tar")));
        program(
                "podman",
                "echo \"$*\" >> " + dir.resolve("calls") + "\necho 'Loaded image: sha256:aa'");

        final Ran ran = run(Map.of(), "load", image.reference(), dir.resolve("images").toString());

        assertThat(ran.exit()).as(ran.out()).isNotZero();
        assertThat(calls()).isEmpty();
    }

    // The real podman, rootless, on a layout built here and never pulled: what podman does with an
    // index is what the doc says.
    @Test
    void loadKeepsTheIndexDigestSoTheDigestReferenceAnswersInPodman() throws Exception {
        assumeThat(onPath("podman")).as("podman is installed").isTrue();
        final String unique = "porelo-imgtest-" + UUID.randomUUID().toString().substring(0, 8);
        final String base = "localhost/" + unique + "/base:one";
        final String list = "localhost/" + unique + "/list:one";
        final String named = "localhost/" + unique + "/named:one";
        Files.writeString(dir.resolve("f"), "hello");
        Files.writeString(dir.resolve("Containerfile"), "FROM scratch\nCOPY f /f\n");
        final Path archive = dir.resolve("built.tar");
        String id = "";
        try {
            id = podman(dir, "build", "-q", "--no-cache", "-t", base, ".").strip();
            podman(dir, "manifest", "create", list);
            podman(dir, "manifest", "add", list, base);
            podman(dir, "manifest", "push", "--all", list, "oci-archive:" + archive);
            final String hex = indexDigest(archive);
            podman(dir, "rmi", list);
            podmanQuietly(dir, "rmi", base);
            Files.createDirectories(dir.resolve("images"));
            Files.copy(archive, dir.resolve("images/" + hex + ".tar"));
            final String reference = "localhost/" + unique + "/named@sha256:" + hex;
            final String kept = "localhost/" + unique + "/alone";

            final Ran alone =
                    run(
                            Map.of(),
                            "load",
                            kept + "@sha256:" + hex,
                            dir.resolve("images").toString());
            podmanQuietly(dir, "rmi", kept + ":porelo-" + hex.substring(0, 12));

            assertThat(alone.exit())
                    .as("a reference without a tag answers too: " + alone.out())
                    .isZero();

            final Ran ran =
                    run(
                            Map.of(),
                            "load",
                            reference,
                            dir.resolve("images").toString(),
                            "--tag",
                            named);

            assertThat(ran.exit()).as(ran.out()).isZero();
            assertThat(
                            podman(dir, "image", "inspect", "--format", "{{.Digest}}", reference)
                                    .strip())
                    .as("the digest reference answers with the index's digest")
                    .isEqualTo("sha256:" + hex);
        } finally {
            // Exact names only: the tag, the layout's manifest list and base, then the image by id.
            for (final String name : new String[] {named, list, base}) {
                podmanQuietly(dir, "rmi", name);
            }
            if (!id.isEmpty()) {
                podmanQuietly(dir, "rmi", id);
            }
        }
    }

    // --- fixtures ---

    private record Image(String hex, Path archive) {
        String reference() {
            return "docker.io/library/ubuntu@sha256:" + hex;
        }

        String tagged() {
            return "docker.io/library/ubuntu:24.04@sha256:" + hex;
        }
    }

    /** An OCI archive whose index lists one manifest, the blob named by its own sha256. */
    private Image image(String seed) throws IOException, InterruptedException {
        final Path layout = Files.createDirectories(dir.resolve("layout-" + seed));
        final byte[] blob =
                ("{\"schemaVersion\":2,\"seed\":\"" + seed + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
        final String hex = sha(blob);
        Files.createDirectories(layout.resolve("blobs/sha256"));
        Files.write(layout.resolve("blobs/sha256/" + hex), blob);
        Files.writeString(layout.resolve("oci-layout"), "{\"imageLayoutVersion\":\"1.0.0\"}");
        Files.writeString(
                layout.resolve("index.json"),
                "{\"schemaVersion\":2,\"manifests\":[{\"mediaType\":\"application/vnd.oci.image.index.v1+json\","
                        + "\"digest\":\"sha256:"
                        + hex
                        + "\",\"size\":"
                        + blob.length
                        + "}]}");
        final Path archive = dir.resolve(seed + "-source.tar");
        final Process tar =
                new ProcessBuilder(
                                "tar",
                                "-cf",
                                archive.toString(),
                                "-C",
                                layout.toString(),
                                "blobs",
                                "index.json",
                                "oci-layout")
                        .redirectErrorStream(true)
                        .start();
        tar.getInputStream().readAllBytes();
        assertThat(tar.waitFor()).isZero();
        return new Image(hex, archive);
    }

    /** A list of two images with one layer each, the last layer's bytes not its digest's if so. */
    private Image list(String seed, boolean tampered) throws IOException {
        final Path blobs = Files.createDirectories(dir.resolve("layout-" + seed + "/blobs/sha256"));
        final StringBuilder manifests = new StringBuilder();
        for (final String part : List.of("a", "b")) {
            final byte[] layer = (seed + part).getBytes(StandardCharsets.UTF_8);
            final boolean other = tampered && part.equals("b");
            Files.write(
                    blobs.resolve(sha(layer)),
                    other ? "other bytes".getBytes(StandardCharsets.UTF_8) : layer);
            final byte[] manifest =
                    ("{\"schemaVersion\":2,\"layer\":\"" + sha(layer) + "\"}")
                            .getBytes(StandardCharsets.UTF_8);
            Files.write(blobs.resolve(sha(manifest)), manifest);
            manifests
                    .append(manifests.isEmpty() ? "" : ",")
                    .append("{\"digest\":\"sha256:")
                    .append(sha(manifest))
                    .append("\"}");
        }
        final byte[] index =
                ("{\"schemaVersion\":2,\"manifests\":[" + manifests + "]}")
                        .getBytes(StandardCharsets.UTF_8);
        Files.write(blobs.resolve(sha(index)), index);
        return new Image(sha(index), dir.resolve(seed + "-source.tar"));
    }

    /**
     * A stand-in skopeo that logs each call and answers by the start of its source, one line of the
     * plan each: the prefix and what it does - fail, wrong (another image's bytes) or good. It
     * answers {@code inspect --raw} and {@code copy} of one image to a folder as skopeo does, and
     * refuses a copy of a whole list as skopeo refuses one whose layers are zstd.
     */
    private void skopeo(Image good, Image wrong, String plan) throws IOException {
        final Path goodLayout = layout(good);
        final Path wrongLayout = wrong == null ? goodLayout : layout(wrong);
        program(
                "skopeo",
                """
                echo "$*" >> @D@/calls
                for a in "$@"; do case $a in
                    docker://*) source=${a#docker://} ;;
                    dir:*) into=${a#dir:} ;;
                    --all) echo 'Manifest list must be converted' >&2; exit 1 ;;
                esac; done
                action=fail
                while read -r prefix action; do case "$source" in "$prefix"*) break ;; esac; done <<'PLAN'
                @PLAN@
                PLAN
                case $action in
                    good) layout=@GOOD@ ;;
                    wrong) layout=@WRONG@ ;;
                    *) echo 'connection refused' >&2; exit 1 ;;
                esac
                hex=${source##*:}
                [ "$action" = good ] || hex=@WRONGHEX@
                manifest=$layout/blobs/sha256/$hex
                if [ "$1" = inspect ]; then cat "$manifest"; exit; fi
                mkdir -p "$into" && cp "$manifest" "$into/manifest.json" && echo x > "$into/version"
                for blob in $(sed -n 's/.*"layer":"\\([0-9a-f]*\\)".*/\\1/p' "$manifest"); do
                    cp "$layout/blobs/sha256/$blob" "$into/$blob"
                done
                """
                        .replace("@D@", dir.toString())
                        .replace("@PLAN@", plan)
                        .replace("@GOOD@", goodLayout.toString())
                        .replace("@WRONGHEX@", wrong == null ? good.hex() : wrong.hex())
                        .replace("@WRONG@", wrongLayout.toString()));
    }

    private Path layout(Image image) {
        final String name = image.archive().getFileName().toString();
        return dir.resolve("layout-" + name.substring(0, name.indexOf("-source")));
    }

    /** A program on the PATH ahead of the real ones, and a sleep that does not wait. */
    private void program(String name, String body) throws IOException {
        final Path bin = Files.createDirectories(dir.resolve("bin"));
        Files.writeString(bin.resolve(name), "#!/bin/sh\n" + body + "\n");
        bin.resolve(name).toFile().setExecutable(true);
        Files.writeString(bin.resolve("sleep"), "#!/bin/sh\n");
        bin.resolve("sleep").toFile().setExecutable(true);
    }

    private List<String> calls() throws IOException {
        final Path log = dir.resolve("calls");
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }

    private List<String> sources() throws IOException {
        final List<String> sources = new ArrayList<>();
        for (final String call : calls()) {
            // One per attempt: the copies follow the index.
            if (!call.startsWith("inspect --raw --no-creds")) {
                continue;
            }
            for (final String word : call.split(" ")) {
                if (word.startsWith("docker://")) {
                    sources.add(word.substring("docker://".length()));
                }
            }
        }
        return sources;
    }

    /** The archive's entries, each name with its content's digest. */
    private Map<String, String> entries(Path archive) throws IOException, InterruptedException {
        final Path into = Files.createTempDirectory(dir, "entries-");
        final Process tar =
                new ProcessBuilder("tar", "-xf", archive.toString(), "-C", into.toString())
                        .redirectErrorStream(true)
                        .start();
        tar.getInputStream().readAllBytes();
        assertThat(tar.waitFor()).isZero();
        final Map<String, String> entries = new java.util.TreeMap<>();
        try (var found = Files.walk(into)) {
            for (final Path file : found.filter(Files::isRegularFile).toList()) {
                entries.put(into.relativize(file).toString(), sha(file));
            }
        }
        return entries;
    }

    private static List<String> left(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return List.of();
        }
        try (var held = Files.list(directory)) {
            return held.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    private record Ran(String out, int exit) {}

    private Ran run(Map<String, String> env, String... args)
            throws IOException, InterruptedException {
        final List<String> command =
                new ArrayList<>(List.of("bash", SCRIPT.toAbsolutePath().toString()));
        command.addAll(List.of(args));
        final ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        final Path bin = dir.resolve("bin");
        if (!Files.exists(bin.resolve("skopeo"))) {
            // Never the real one, which would reach the network: a call is logged and refused.
            program("skopeo", "echo \"$*\" >> " + dir.resolve("calls") + "\nexit 1");
        }
        builder.environment()
                .put("PATH", (Files.isDirectory(bin) ? bin + ":" : "") + System.getenv("PATH"));
        // A real skopeo would reach the network; none is on the PATH unless a test names a
        // stand-in.
        builder.environment().put("PORELO_IMAGE_MIRROR", "");
        builder.environment().putAll(env);
        final Process bash = builder.start();
        final String out = new String(bash.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(bash.waitFor(120, TimeUnit.SECONDS)).isTrue();
        return new Ran(out, bash.exitValue());
    }

    private static boolean onPath(String program) {
        for (final String entry : System.getenv("PATH").split(":")) {
            if (Files.isExecutable(Path.of(entry, program))) {
                return true;
            }
        }
        return false;
    }

    private static String podman(Path where, String... args)
            throws IOException, InterruptedException {
        final List<String> command = new ArrayList<>(List.of("podman"));
        command.addAll(List.of(args));
        final Process process =
                new ProcessBuilder(command)
                        .directory(where.toFile())
                        .redirectErrorStream(true)
                        .start();
        final String out =
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(300, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(String.join(" ", command) + "\n" + out).isZero();
        return out;
    }

    private static void podmanQuietly(Path where, String... args) {
        try {
            final List<String> command = new ArrayList<>(List.of("podman"));
            command.addAll(List.of(args));
            final Process process =
                    new ProcessBuilder(command)
                            .directory(where.toFile())
                            .redirectErrorStream(true)
                            .start();
            process.getInputStream().readAllBytes();
            process.waitFor(120, TimeUnit.SECONDS);
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static String indexDigest(Path archive) throws IOException, InterruptedException {
        final Process tar =
                new ProcessBuilder("tar", "-xOf", archive.toString(), "index.json")
                        .redirectErrorStream(true)
                        .start();
        final String index =
                new String(tar.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(tar.waitFor()).isZero();
        final java.util.regex.Matcher found =
                java.util.regex.Pattern.compile("\"digest\":\"sha256:([0-9a-f]{64})\"")
                        .matcher(index);
        assertThat(found.find()).as(index).isTrue();
        return found.group(1);
    }

    private static String sha(Path file) throws IOException {
        return sha(Files.readAllBytes(file));
    }

    private static String sha(byte[] bytes) {
        try {
            return HexFormat.of()
                    .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
