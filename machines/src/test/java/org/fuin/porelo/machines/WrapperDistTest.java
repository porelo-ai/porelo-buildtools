package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@code .github/actions/porelo-fetch/wrapper-dist.sh}: the wrapper's distribution is a
 * pinned file, placed where the wrapper looks.
 */
@Tag("documents")
@Tag("integration")
class WrapperDistTest {

    private static final Path SCRIPT =
            Path.of("../.github/actions/porelo-fetch/wrapper-dist.sh").toAbsolutePath();

    private static final Path MVNW = Path.of("../mvnw").toAbsolutePath();

    private static final String MIRROR = "https://mirror.example/files";

    private static final String MAVEN_URL =
            "https://wrapper.example/maven/apache-maven-9.9.9-bin.zip";

    @TempDir Path dir;

    /** The wrapper's folder, below the test's. */
    private String home = "m2";

    // Prevents a Build from failing on the wrapper's own fetch, which has no retry and no second
    // source: with the wrapper's host refused, the mirror's copy is placed and mvnw runs it.
    @Test
    void mvnwRunsTheMavenTheMirrorHeldWhenTheWrappersHostIsRefused() throws Exception {
        final byte[] archive = fakeMavenZip("apache-maven-9.9.9");
        final Path project = mavenProject(MAVEN_URL, sha256(archive));
        final Path served = Files.write(dir.resolve("served.zip"), archive);

        final Ran placed = run(project, curl("refuse", "serve " + served), "maven");
        final Ran version = run(project, curl("refuse", "serve " + served), "mvnw", "--version");

        assertThat(placed.exit()).as(placed.out()).isZero();
        assertThat(version.out())
                .as("mvnw ran the placed Maven")
                .isEqualTo("fake maven --version\n");
        assertThat(version.exit()).isZero();
        assertThat(Files.readAllLines(dir.resolve("calls")))
                .as("the wrapper's host, then the mirror, and no fetch by mvnw")
                .contains(MAVEN_URL)
                .contains(MIRROR + "/pinned/" + sha256(archive) + "/apache-maven-9.9.9-bin.zip");
        try (Stream<Path> placedDirs =
                Files.list(dir.resolve("m2/wrapper/dists/apache-maven-9.9.9"))) {
            assertThat(placedDirs.map(path -> path.getFileName().toString()).toList())
                    .as("the folder mvnw looks for, and nothing beside it")
                    .hasSize(1)
                    .allMatch(name -> name.matches("[0-9a-f]{1,8}"));
        }
    }

    // Prevents a Build from waiting on with nothing to take: both sources refused fails, names
    // both, and places nothing.
    @Test
    void itFailsNamingBothSourcesWhenBothAreRefused() throws Exception {
        final byte[] archive = fakeMavenZip("apache-maven-9.9.9");
        final Path project = mavenProject(MAVEN_URL, sha256(archive));

        final Ran ran = run(project, curl("refuse", "refuse"), "maven");

        assertThat(ran.exit()).as(ran.out()).isEqualTo(1);
        assertThat(ran.out())
                .contains(MAVEN_URL + " answered HTTP")
                .contains(MIRROR + "/pinned/" + sha256(archive) + "/apache-maven-9.9.9-bin.zip");
        assertNothingPlaced(dir.resolve("m2"));
    }

    // Prevents a folder's name from being run as a command when the script ends.
    @Test
    void aQuoteInTheFoldersNameIsNoCommand() throws Exception {
        final byte[] archive = fakeMavenZip("apache-maven-9.9.9");
        final Path project = mavenProject(MAVEN_URL, sha256(archive));
        home = "m'$(echo marker > ran)'2";

        final Ran ran = run(project, curl("refuse", "refuse"), "maven");

        assertThat(ran.exit()).as(ran.out()).isEqualTo(1);
        assertThat(project.resolve("ran")).as("what the name holds ran").doesNotExist();
        assertNothingPlaced(dir.resolve(home));
    }

    // Prevents a distribution that is not the pinned one from being placed.
    @Test
    void aWrongDigestPlacesNothing() throws Exception {
        final byte[] archive = fakeMavenZip("apache-maven-9.9.9");
        final Path project = mavenProject(MAVEN_URL, sha256(archive));
        final Path other =
                Files.write(dir.resolve("other.zip"), fakeMavenZip("apache-maven-9.9.9-other"));

        final Ran ran = run(project, curl("serve " + other, "serve " + other), "maven");

        assertThat(ran.exit()).as(ran.out()).isEqualTo(1);
        assertThat(ran.out()).contains("has the digest of something else");
        assertNothingPlaced(dir.resolve("m2"));
    }

    // Prevents a distribution placed by a Gradle address with properties escaping from landing
    // where Gradle does not look.
    @Test
    void anEscapedGradleAddressIsPlacedWhereGradleLooks() throws Exception {
        final String url = "https://wrapper.example/distributions/gradle-9.9.9-bin.zip";
        final byte[] archive = fakeZip(Map.of("gradle-9.9.9/bin/gradle", "echo gradle\n"));
        final Path project = dir.resolve("project");
        Files.createDirectories(project.resolve("gradle/wrapper"));
        Files.writeString(
                project.resolve("gradle/wrapper/gradle-wrapper.properties"),
                "distributionBase=GRADLE_USER_HOME\n"
                        + "distributionPath=wrapper/dists\n"
                        + "distributionUrl = "
                        + url.replace(":", "\\:")
                        + "\n"
                        + "  distributionSha256Sum\t= "
                        + sha256(archive)
                        + "\n"
                        + "zipStoreBase=GRADLE_USER_HOME\n"
                        + "zipStorePath=wrapper/dists\n");
        final Path served = Files.write(dir.resolve("served.zip"), archive);

        final Ran ran = run(project, curl("refuse", "serve " + served), "gradle");

        assertThat(ran.exit()).as(ran.out()).isZero();
        final Path place = dir.resolve("gradle/wrapper/dists/gradle-9.9.9-bin/" + gradleHash(url));
        assertThat(place.resolve("gradle-9.9.9/bin/gradle")).as("unpacked").isRegularFile();
        assertThat(place.resolve("gradle-9.9.9-bin.zip.ok")).as("marked complete").isRegularFile();
        assertThat(Files.readAllLines(dir.resolve("calls")).get(0))
                .as("asked for the address as the wrapper reads it")
                .isEqualTo(url);
        assertNothingBesides(place.getParent(), place);

        // A half place must not pass as the distribution, or the wrapper fetches on its own.
        Files.delete(place.resolve("gradle-9.9.9-bin.zip.ok"));
        final Ran half = run(project, curl("refuse", "serve " + served), "gradle");
        assertThat(half.exit()).as(half.out()).isEqualTo(1);
        assertThat(half.out()).contains("is there without gradle-9.9.9-bin.zip.ok");
    }

    // Prevents a hash that differs from the wrapper's own, which makes the wrapper fetch again.
    @Test
    void theHashesAreTheWrappersOwn() throws Exception {
        final Ran ran =
                bash(
                        ". "
                                + SCRIPT
                                + "; wrapper_hash_gradle https://services.gradle.org/distributions/gradle-9.8.1-bin.zip;"
                                + " wrapper_hash_maven https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.9.15/apache-maven-3.9.15-bin.zip;"
                                + " wrapper_hash_gradle x");

        assertThat(ran.out().lines())
                .as("pairs a Gradle and a Maven wrapper made themselves, and the base 36 of an MD5")
                .containsExactly("a2l6ltp3k1vth6lwipzm5p2jp", "9925cc1d", gradleHash("x"));
    }

    // Prevents a fetch for what is already there, which costs a Build the network it may lack.
    @Test
    void aDistributionAlreadyPlacedIsKeptAndNothingIsFetched() throws Exception {
        final byte[] archive = fakeMavenZip("apache-maven-9.9.9");
        final Path project = mavenProject(MAVEN_URL, sha256(archive));
        final Path served = Files.write(dir.resolve("served.zip"), archive);
        run(project, curl("serve " + served, "serve " + served), "maven");
        Files.delete(dir.resolve("calls"));

        final Ran again = run(project, curl("serve " + served, "serve " + served), "maven");

        assertThat(again.exit()).as(again.out()).isZero();
        assertThat(dir.resolve("calls")).as("curl was never called").doesNotExist();
    }

    // Prevents an archive from writing outside the folder it is unpacked into.
    @Test
    void anArchiveEntryLeavingTheFolderIsRefusedAndNothingIsPlaced() throws Exception {
        refuseEntry("../evil");
    }

    @Test
    void anArchiveEntryWithAnAbsoluteNameIsRefusedAndNothingIsPlaced() throws Exception {
        refuseEntry("/evil");
    }

    private void refuseEntry(String name) throws Exception {
        final byte[] archive =
                fakeZip(Map.of("apache-maven-9.9.9/bin/mvn", "#!/bin/sh\n", name, "planted\n"));
        final Path project = mavenProject(MAVEN_URL, sha256(archive));
        final Path served = Files.write(dir.resolve("served.zip"), archive);

        final Ran ran = run(project, curl("serve " + served, "serve " + served), "maven");

        assertThat(ran.exit()).as(ran.out()).isEqualTo(1);
        assertThat(ran.out()).contains("leaves the folder");
        assertThat(dir.resolve("m2/wrapper/dists/evil")).doesNotExist();
        assertThat(dir.resolve("m2/wrapper/dists/apache-maven-9.9.9/evil")).doesNotExist();
        assertNothingPlaced(dir.resolve("m2"));
    }

    // Prevents a tar.gz from being unpacked unchecked, and a good one from being refused.
    @Test
    void aTarGzDistributionIsPlacedAndOneLeavingTheFolderIsNot() throws Exception {
        final String url = "https://wrapper.example/maven/apache-maven-9.9.9-bin.tar.gz";
        final Path tree = Files.createDirectories(dir.resolve("tree/apache-maven-9.9.9/bin"));
        Files.writeString(tree.resolve("mvn"), "#!/bin/sh\necho fake maven\n");
        final Path good = dir.resolve("good.tar.gz");
        tar(good, "-C", dir.resolve("tree").toString(), "apache-maven-9.9.9");
        final Path bad = dir.resolve("bad.tar.gz");
        Files.writeString(dir.resolve("planted"), "planted\n");
        tar(bad, "--transform", "s|^|../|", "-C", dir.toString(), "planted");

        final Path project = mavenProject(url, sha256(Files.readAllBytes(good)));
        final Ran placed = run(project, curl("refuse", "serve " + good), "maven");
        final Path refusedProject = dir.resolve("refused");
        Files.createDirectories(refusedProject.resolve(".mvn/wrapper"));
        Files.writeString(
                refusedProject.resolve(".mvn/wrapper/maven-wrapper.properties"),
                "distributionUrl=https://wrapper.example/maven/apache-maven-8.8.8-bin.tar.gz\n"
                        + "distributionSha256Sum="
                        + sha256(Files.readAllBytes(bad))
                        + "\n");
        final Ran refused = run(refusedProject, curl("refuse", "serve " + bad), "maven");

        assertThat(placed.exit()).as(placed.out()).isZero();
        try (Stream<Path> found = Files.walk(dir.resolve("m2/wrapper/dists/apache-maven-9.9.9"))) {
            assertThat(found.filter(path -> path.endsWith("bin/mvn"))).hasSize(1);
        }
        assertThat(refused.exit()).as(refused.out()).isEqualTo(1);
        assertThat(refused.out()).contains("leaves the folder");
        assertThat(dir.resolve("m2/wrapper/dists/apache-maven-8.8.8/../planted"))
                .as("what the archive reached for")
                .doesNotExist();
        assertNothingBesides(dir.resolve("m2/wrapper/dists/apache-maven-8.8.8"));
    }

    // Prevents a pin that says less than it seems from being fetched: a missing, double or
    // malformed value fails naming the file and the key.
    @Test
    void aPinThatIsMissingDoubledOrMalformedFailsNamingFileAndKey() throws Exception {
        final String good = "a".repeat(64);
        final Map<String, String> cases = new LinkedHashMap<>();
        cases.put("distributionSha256Sum=" + good + "\n", "distributionUrl is missing");
        cases.put("distributionUrl=" + MAVEN_URL + "\n", "distributionSha256Sum is missing");
        cases.put(
                "distributionUrl="
                        + MAVEN_URL
                        + "\ndistributionUrl="
                        + MAVEN_URL
                        + "\n"
                        + "distributionSha256Sum="
                        + good
                        + "\n",
                "distributionUrl is given twice");
        cases.put(
                "distributionUrl=http://wrapper.example/maven/apache-maven-9.9.9-bin.zip\n"
                        + "distributionSha256Sum="
                        + good
                        + "\n",
                "distributionUrl is not an https address");
        cases.put(
                "distributionUrl=" + MAVEN_URL + "\ndistributionSha256Sum=" + "a".repeat(63) + "\n",
                "distributionSha256Sum is not 64 hex digits");
        cases.put(
                "distributionUrl=" + MAVEN_URL + "\ndistributionSha256Sum=" + "g".repeat(64) + "\n",
                "distributionSha256Sum is not 64 hex digits");
        int number = 0;
        for (final Map.Entry<String, String> entry : cases.entrySet()) {
            final Path project = dir.resolve("p" + number++);
            Files.createDirectories(project.resolve(".mvn/wrapper"));
            final Path properties = project.resolve(".mvn/wrapper/maven-wrapper.properties");
            Files.writeString(properties, entry.getKey());
            Files.deleteIfExists(dir.resolve("calls"));

            final Ran ran = run(project, curl("refuse", "refuse"), "maven");

            assertThat(ran.exit()).as(entry.getValue() + ": " + ran.out()).isEqualTo(1);
            assertThat(ran.out()).contains(properties + ": " + entry.getValue());
            assertThat(dir.resolve("calls")).as("nothing fetched").doesNotExist();
        }
    }

    private Path mavenProject(String url, String sha256) throws IOException {
        final Path project = Files.createDirectories(dir.resolve("project"));
        Files.createDirectories(project.resolve(".mvn/wrapper"));
        Files.writeString(
                project.resolve(".mvn/wrapper/maven-wrapper.properties"),
                "wrapperVersion=3.3.4\n"
                        + "distributionType=only-script\n"
                        + "distributionUrl="
                        + url
                        + "\n"
                        + "distributionSha256Sum="
                        + sha256
                        + "\n");
        Files.copy(
                MVNW, project.resolve("mvnw"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        project.resolve("mvnw").toFile().setExecutable(true);
        return project;
    }

    private static void assertNothingPlaced(Path home) throws IOException {
        if (!Files.exists(home)) {
            return;
        }
        try (Stream<Path> found = Files.walk(home)) {
            assertThat(found.filter(Files::isRegularFile).toList())
                    .as("no file, so no half of a distribution, left under " + home)
                    .isEmpty();
        }
    }

    private static void assertNothingBesides(Path parent) throws IOException {
        try (Stream<Path> left = Files.list(parent)) {
            assertThat(left.toList()).as("no place and no temporary folder in " + parent).isEmpty();
        }
    }

    private static void assertNothingBesides(Path parent, Path place) throws IOException {
        try (Stream<Path> left = Files.list(parent)) {
            assertThat(left.toList())
                    .as("only the place, no temporary folder")
                    .containsExactly(place);
        }
    }

    /**
     * A stand-in curl: it writes each address it is asked for to {@code calls}, and answers the
     * wrapper's host and the mirror as told, each {@code refuse} or {@code serve <file>}.
     */
    private String curl(String wrapperHost, String mirror) {
        return "for a; do last=$a; done\n"
                + "echo \"$last\" >> "
                + dir.resolve("calls")
                + "\nwhile [ $# -gt 0 ]; do [ \"$1\" = -o ] && out=$2; shift; done\n"
                + "case $last in "
                + MIRROR
                + "/*) "
                + answer(mirror)
                + " ;; *) "
                + answer(wrapperHost)
                + " ;; esac";
    }

    private static String answer(String how) {
        if (how.startsWith("serve ")) {
            return "cp " + how.substring("serve ".length()) + " \"$out\"; printf 200";
        }
        return "printf 000; exit 7";
    }

    /** What a run printed, standard error included, and how it ended. */
    private record Ran(String out, int exit) {}

    private Ran run(Path project, String curl, String what, String... args)
            throws IOException, InterruptedException {
        final Path bin = Files.createDirectories(dir.resolve("bin"));
        Files.writeString(bin.resolve("curl"), "#!/bin/sh\n" + curl + "\n");
        Files.writeString(bin.resolve("sleep"), "#!/bin/sh\nexit 0\n");
        bin.resolve("curl").toFile().setExecutable(true);
        bin.resolve("sleep").toFile().setExecutable(true);
        final List<String> command =
                switch (what) {
                    case "mvnw" -> List.of("./mvnw", args[0]);
                    default -> List.of("bash", SCRIPT.toString(), what, project.toString());
                };
        return start(new ProcessBuilder(command).directory(project.toFile()), bin);
    }

    private Ran bash(String script) throws IOException, InterruptedException {
        return start(new ProcessBuilder("bash", "-c", script).directory(dir.toFile()), dir);
    }

    private Ran start(ProcessBuilder builder, Path bin) throws IOException, InterruptedException {
        final Map<String, String> env = builder.redirectErrorStream(true).environment();
        env.keySet().removeIf(name -> name.startsWith("MVNW_") || name.startsWith("PORELO_"));
        env.remove("GITHUB_SERVER_URL");
        env.put("PATH", bin + ":" + env.get("PATH"));
        env.put("HOME", dir.resolve("home").toString());
        env.put("MAVEN_USER_HOME", dir.resolve(home).toString());
        env.put("GRADLE_USER_HOME", dir.resolve("gradle").toString());
        env.put("PORELO_PINNED_MIRROR", MIRROR);
        env.put("JAVA_HOME", System.getProperty("java.home"));
        final Process process = builder.start();
        final String out =
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Ran(out, process.waitFor());
    }

    private static void tar(Path archive, String... options)
            throws IOException, InterruptedException {
        final List<String> command =
                new java.util.ArrayList<>(List.of("tar", "czf", archive.toString()));
        command.addAll(List.of(options));
        final Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        final String said =
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(said).isZero();
    }

    private static String sha256(byte[] bytes) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /** What Gradle names its folder: the base 36 of the address's MD5. */
    private static String gradleHash(String url) throws NoSuchAlgorithmException {
        return new BigInteger(
                        1,
                        MessageDigest.getInstance("MD5")
                                .digest(url.getBytes(StandardCharsets.UTF_8)))
                .toString(36);
    }

    private static byte[] fakeMavenZip(String top) throws IOException {
        return fakeZip(Map.of(top + "/bin/mvn", "#!/bin/sh\necho fake maven \"$@\"\n"));
    }

    /**
     * A zip with the files given, each marked as a Unix file mode 0755 so that unzip makes it
     * runnable.
     */
    private static byte[] fakeZip(Map<String, String> files) throws IOException {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (final Map.Entry<String, String> file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        final byte[] zip = bytes.toByteArray();
        final ByteBuffer buffer = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        // The central directory's entries: made by Unix, with the mode in the upper half of the
        // attributes.
        for (int at = 0; at + 46 < zip.length; at++) {
            if (buffer.getInt(at) == 0x02014b50) {
                buffer.putShort(at + 4, (short) 0x031E);
                buffer.putInt(at + 38, 0100755 << 16);
            }
        }
        return zip;
    }
}
