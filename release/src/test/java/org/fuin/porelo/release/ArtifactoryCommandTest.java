package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code artifactory} command over an Artifactory held in memory; what {@link
 * Artifactory#overHttp} sends for it, {@link ArtifactoryUploadTest} proves.
 */
class ArtifactoryCommandTest {

    private static final String TOKEN = "test-token-not-a-secret";

    @TempDir Path dir;

    private final FakeArtifactory artifactory = new FakeArtifactory();

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private Instant clock = Instant.parse("2026-11-08T12:00:00Z");

    private final List<Duration> waited = new ArrayList<>();

    /** Records each upload and call, fails as told in turn, and answers {@link #body}. */
    private static final class FakeArtifactory implements Artifactory {

        final List<String> asked = new ArrayList<>();

        final List<byte[]> sent = new ArrayList<>();

        final Deque<IOException> failures = new ArrayDeque<>();

        String body = "";

        final Map<String, String> indexes = new java.util.HashMap<>();

        /** What is published, by target. */
        final Map<String, String> published = new java.util.HashMap<>();

        /** The target that stays unanswered, or empty for none. */
        String down = "";

        private void fail() throws IOException {
            final IOException failure = failures.poll();
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public void upload(String target, Path file, String properties) throws IOException {
            asked.add("upload " + target + " " + file.getFileName() + " [" + properties + "]");
            sent.add(Files.readAllBytes(file));
            fail();
        }

        @Override
        public byte[] call(String method, String path) throws IOException {
            asked.add("call " + method + " " + path);
            fail();
            return body.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public Optional<List<Child>> children(String repository, String folder) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Instant created(String repository, String path) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<String, List<String>> properties(String repository, String path) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void put(String repository, String path, byte[] body) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void delete(String repository, String path) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<String> debianPackages(
                String repository, String distribution, String architecture) throws IOException {
            asked.add("index " + repository + " " + distribution + " " + architecture);
            fail();
            return Optional.ofNullable(indexes.get(architecture));
        }

        @Override
        public Optional<String> sha256(String target) throws IOException {
            asked.add("sha256 " + target);
            fail();
            if (target.equals(down)) {
                throw unanswered("503");
            }
            return Optional.ofNullable(published.get(target)).map(FakeArtifactory::digest);
        }

        private static String digest(String text) {
            try {
                return java.util.HexFormat.of()
                        .formatHex(
                                java.security.MessageDigest.getInstance("SHA-256")
                                        .digest(text.getBytes(StandardCharsets.UTF_8)));
            } catch (java.security.NoSuchAlgorithmException ex) {
                throw new IllegalStateException(ex);
            }
        }

        @Override
        public Optional<String> rpmPrimary(String repository, String folder) {
            throw new UnsupportedOperationException();
        }
    }

    private static Artifactory.Unanswered unanswered(String status) {
        return new Artifactory.Unanswered("PUT x: HTTP " + status);
    }

    @Test
    void putsAFileUnderItsOwnNameWithItsProperties() throws Exception {
        final Path file = Files.writeString(dir.resolve("porelo-mcp_0.1.0_amd64.deb"), "a package");

        final int code =
                run(
                        "put",
                        file.toString(),
                        "porelo-dist-deb/pool/main/p/porelo-mcp/",
                        "deb.distribution=snapshots;deb.component=main;deb.architecture=amd64");

        assertThat(code).as(said()).isZero();
        assertThat(artifactory.asked)
                .as("one upload to the file's own name, with the properties")
                .containsExactly(
                        "upload porelo-dist-deb/pool/main/p/porelo-mcp/porelo-mcp_0.1.0_amd64.deb"
                                + " porelo-mcp_0.1.0_amd64.deb"
                                + " [deb.distribution=snapshots;deb.component=main;deb.architecture=amd64]");
        assertThat(stdout())
                .as("what was put")
                .contains(
                        "  put   porelo-dist-deb/pool/main/p/porelo-mcp/porelo-mcp_0.1.0_amd64.deb");
    }

    @Test
    void putsAFileUnderTheNameGiven() throws Exception {
        final Path file = Files.writeString(dir.resolve("setup.sh"), "#!/bin/sh\n");

        assertThat(run("put", file.toString(), "porelo-dist-deb/setup/porelo-setup-latest.sh"))
                .as(said())
                .isZero();
        assertThat(artifactory.asked)
                .as("the target as it was named, no properties")
                .containsExactly("upload porelo-dist-deb/setup/porelo-setup-latest.sh setup.sh []");
    }

    @Test
    void asksAgainWhatWasUnansweredByThePinnedRule() throws Exception {
        final Path file = Files.writeString(dir.resolve("a.rpm"), "rpm");
        artifactory.failures.add(unanswered("503"));
        artifactory.failures.add(unanswered("502"));

        assertThat(run("put", file.toString(), "porelo-dist-rpm/snapshots/")).as(said()).isZero();

        assertThat(artifactory.asked).as("two unanswered, then stored").hasSize(3);
        assertThat(artifactory.sent)
                .as("the whole file each time")
                .allSatisfy(sent -> assertThat(sent).isEqualTo(Files.readAllBytes(file)));
        assertThat(waited)
                .as("the rule's first pauses")
                .containsExactly(Duration.ofSeconds(15), Duration.ofSeconds(30));
        assertThat(stderr())
                .as("each attempt said")
                .contains("HTTP 503 on attempt 1 of 8; trying again in 15 s");
    }

    @Test
    void asksTheRestInterfaceAgainWhenUnanswered() throws Exception {
        artifactory.failures.add(unanswered("502"));
        artifactory.body = "{}";

        assertThat(run("api", "GET", "/api/repositories")).as(said()).isZero();
        assertThat(artifactory.asked).as("asked again").hasSize(2);
        assertThat(waited).containsExactly(Duration.ofSeconds(15));
    }

    @Test
    void refusesAFileChangedWhileItWasSent() throws Exception {
        final Path file = Files.writeString(dir.resolve("a.rpm"), "a longer package");
        artifactory.failures.add(new IOException("PUT x: " + file + " changed while it was sent"));

        assertThat(run("put", file.toString(), "porelo-dist-rpm/snapshots/"))
                .as(said())
                .isEqualTo(Stop.REFUSED);
        assertThat(artifactory.asked).as("not asked again with other bytes").hasSize(1);
        assertThat(stderr()).contains("changed while it was sent");
    }

    @Test
    void refusesAFileWhoseNameNoTargetHolds() throws Exception {
        final Path file = Files.writeString(dir.resolve("a;deb.distribution=x.rpm"), "rpm");

        assertThat(run("put", file.toString(), "porelo-dist-rpm/snapshots/"))
                .isEqualTo(Stop.REFUSED);
        assertThat(artifactory.asked).as("nothing asked").isEmpty();
        assertThat(stderr()).contains("is no target");
    }

    @Test
    void takesAnInterruptionAsUnansweredNotRefused() {
        artifactory.failures.add(unanswered("503"));
        final int code =
                new ArtifactoryCommand(
                                artifactory,
                                new PrintStream(out, true, StandardCharsets.UTF_8),
                                new PrintStream(err, true, StandardCharsets.UTF_8),
                                time -> {
                                    throw new InterruptedException("stopped");
                                })
                        .run(List.of("ping"));
        final boolean interrupted = Thread.interrupted();

        assertThat(code).as(said()).isEqualTo(Stop.UNANSWERED);
        assertThat(interrupted).as("the interruption kept").isTrue();
    }

    @Test
    void asksAgainOnlyWhatMayBeAnsweredNextTime() {
        assertThat(Web.mayAnswerNextTime(new java.net.ConnectException()))
                .as("no connection")
                .isTrue();
        assertThat(Web.mayAnswerNextTime(new java.net.http.HttpTimeoutException("timed out")))
                .as("a timeout")
                .isTrue();
        assertThat(
                        Web.mayAnswerNextTime(
                                new javax.net.ssl.SSLHandshakeException(
                                        "PKIX",
                                        new java.security.cert.CertificateException("untrusted"))))
                .as("a refused certificate")
                .isFalse();
        assertThat(
                        Web.mayAnswerNextTime(
                                new IOException(
                                        "wrapped", new java.nio.file.NoSuchFileException("a.rpm"))))
                .as("a file gone, wrapped as the client does")
                .isFalse();
        assertThat(
                        Web.mayAnswerNextTime(
                                new IOException(
                                        "wrapped",
                                        new java.io.UncheckedIOException(new IOException("EIO")))))
                .as("a file that could not be read")
                .isFalse();
    }

    @Test
    void givesUpAtTheDeadline() throws Exception {
        final Path file = Files.writeString(dir.resolve("a.rpm"), "rpm");
        for (int i = 0; i < 20; i++) {
            artifactory.failures.add(unanswered("504"));
        }

        assertThat(run("put", file.toString(), "porelo-dist-rpm/snapshots/"))
                .as(said())
                .isEqualTo(Stop.UNANSWERED);
        assertThat(artifactory.asked).as("eight attempts at most").hasSize(8);
        assertThat(stderr())
                .as("why it stopped")
                .contains("given up after 8 of at most 8 attempts");
    }

    @Test
    void failsAtOnceOnWhatAskingAgainWillNotMend() throws Exception {
        final Path file = Files.writeString(dir.resolve("a.rpm"), "rpm");
        artifactory.failures.add(new IOException("PUT x: HTTP 403"));

        assertThat(run("put", file.toString(), "porelo-dist-rpm/snapshots/"))
                .as(said())
                .isEqualTo(Stop.REFUSED);
        assertThat(artifactory.asked).as("asked once").hasSize(1);
        assertThat(waited).as("no pause").isEmpty();
        assertThat(stderr()).as("the answer named").contains("HTTP 403");
    }

    @Test
    void refusesAMissingFileOrALinkBeforeAskingAnything() throws Exception {
        final Path target = Files.writeString(dir.resolve("real.rpm"), "rpm");
        final Path link = Files.createSymbolicLink(dir.resolve("link.rpm"), target);

        assertThat(run("put", dir.resolve("none.rpm").toString(), "porelo-dist-rpm/snapshots/"))
                .isEqualTo(Stop.REFUSED);
        assertThat(run("put", link.toString(), "porelo-dist-rpm/snapshots/"))
                .isEqualTo(Stop.REFUSED);
        assertThat(artifactory.asked).as("nothing asked").isEmpty();
        assertThat(stderr()).as("the file named").contains("no file '" + dir.resolve("none.rpm"));
    }

    @Test
    void printsWhatTheRestInterfaceAnswers() {
        artifactory.body = "{\"packageType\":\"rpm\"}";

        assertThat(run("api", "GET", "/api/repositories/porelo-dist-rpm")).as(said()).isZero();
        assertThat(stdout()).as("the answer, as it came").isEqualTo(artifactory.body);
        assertThat(artifactory.asked).containsExactly("call GET /api/repositories/porelo-dist-rpm");
    }

    @Test
    void takesA404OfTheRestInterfaceAsRefused() {
        artifactory.failures.add(new IOException("DELETE x: HTTP 404"));

        assertThat(run("api", "DELETE", "/porelo-dist-test/smoke.txt")).isEqualTo(Stop.REFUSED);
        assertThat(stderr()).as("the answer named").contains("HTTP 404");
    }

    @Test
    void pingsAndWantsOk() {
        artifactory.body = "OK\n";
        assertThat(run("ping")).as(said()).isZero();

        artifactory.body = "Unauthorized";
        assertThat(run("ping")).as("an answer that is not OK").isEqualTo(Stop.REFUSED);
        assertThat(artifactory.asked)
                .as("both asked the ping")
                .containsOnly("call GET /api/system/ping")
                .hasSize(2);
    }

    @Test
    void takesOnlyTheThreeCallsInTheirForm() {
        for (final List<String> wrong :
                List.of(
                        List.<String>of(),
                        List.of("get"),
                        List.of("put", "a.rpm"),
                        List.of("put", "a.rpm", "/porelo-dist-rpm/x"),
                        List.of("put", "a.rpm", "porelo-dist-rpm"),
                        List.of("put", "a.rpm", "porelo-dist-rpm/../other/x"),
                        List.of("put", "a.rpm", "porelo-dist-rpm//x"),
                        List.of("put", "a.rpm", "porelo-dist-rpm/x", "novalue"),
                        List.of("put", "a.rpm", "porelo-dist-rpm/x", "a=b?c"),
                        List.of("put", "a.rpm", "porelo-dist-rpm/x", "k=a|b"),
                        List.of("put", "a.rpm", "porelo-dist-rpm/x", "k=a b"),
                        List.of("put", "a.rpm", "porelo-dist-rpm/x;deb.distribution=snapshots"),
                        List.of("put", "a.rpm", "porelo-dist-rpm/a b"),
                        List.of("put", "a.rpm", "porelo-dist-rpm/%2e%2e/x"),
                        List.of("put", "a.rpm", "porelo-dist-rpm/./x"),
                        List.of("api", "GET", "/../access/api/v1/tokens"),
                        List.of("api", "GET", "/api/%2e%2e/x"),
                        List.of("api", "GET", "/api/%2E./x"),
                        List.of("api", "GET", "/api/a%2fb"),
                        List.of("api", "GET", "/api/./x"),
                        List.of("api", "GET", "/x//y"),
                        List.of("api", "GET", "/api/{x}"),
                        List.of("api", "GET", "/api/%ZZ"),
                        List.of("api", "GET", "/api/x#y"),
                        List.of("api", "HEAD", "/x"),
                        List.of("api", "GET", "x"),
                        List.of("api", "GET", "//elsewhere.example/x"),
                        List.of("ping", "again"))) {
            assertThat(ArtifactoryCommand.fits(wrong)).as(wrong.toString()).isFalse();
        }
        assertThat(
                        ArtifactoryCommand.fits(
                                List.of("api", "PUT", "/api/storage/a/b?properties=smoke=1")))
                .as("a query in a call")
                .isTrue();
        assertThat(
                        ArtifactoryCommand.fits(
                                List.of(
                                        "put",
                                        "a.deb",
                                        "porelo-dist-deb/pool/p/porelo_0.5.0~snapshot.3+b1_amd64.deb")))
                .as("a Debian package's name")
                .isTrue();
        assertThat(ArtifactoryCommand.fits(List.of("api", "GET", "/api/search/aql%20x/")))
                .as("an escape that is no dot or slash")
                .isTrue();
    }

    @Test
    void refusesWithoutTheSettingsAndNeverSaysTheToken() {
        final Web unused =
                (address, headers) -> {
                    throw new AssertionError("artifactory reads nothing over Web");
                };
        final ByteArrayOutputStream said = new ByteArrayOutputStream();
        final PrintStream stream = new PrintStream(said, true, StandardCharsets.UTF_8);

        final int noUrl =
                Main.run(
                        new String[] {"artifactory", "ping"},
                        stream,
                        stream,
                        unused,
                        Map.of("JF_ACCESS_TOKEN", TOKEN),
                        (tree, manifest, lockfile, work) -> lockfile);
        final int plain =
                Main.run(
                        new String[] {"artifactory", "ping"},
                        stream,
                        stream,
                        unused,
                        Map.of("JF_URL", "http://example.invalid", "JF_ACCESS_TOKEN", TOKEN),
                        (tree, manifest, lockfile, work) -> lockfile);
        final int noToken =
                Main.run(
                        new String[] {"artifactory", "ping"},
                        stream,
                        stream,
                        unused,
                        Map.of("JF_URL", "https://example.invalid"),
                        (tree, manifest, lockfile, work) -> lockfile);
        final int usage =
                Main.run(
                        new String[] {"artifactory", "put"},
                        stream,
                        stream,
                        unused,
                        Map.of("JF_URL", "https://example.invalid", "JF_ACCESS_TOKEN", TOKEN),
                        (tree, manifest, lockfile, work) -> lockfile);

        assertThat(List.of(noUrl, plain, noToken))
                .as(said.toString(StandardCharsets.UTF_8))
                .containsOnly(Stop.UNANSWERED);
        assertThat(usage).as("a call out of its form").isEqualTo(2);
        assertThat(said.toString(StandardCharsets.UTF_8))
                .as("what was said")
                .contains("JF_URL must be the platform's https address")
                .contains("JF_ACCESS_TOKEN is not set")
                .contains("usage: artifactory put")
                .doesNotContain(TOKEN);
    }

    // Prevents an address with no host name, with a space, a query or a password from reaching a
    // request, where it would crash the run or send the token to a wrong place.
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "https://foo_bar.jfrog.io",
                "https://bad host",
                "https://fuinorg.jfrog.io?a=1",
                "https://user:pw@fuinorg.jfrog.io",
                "https://fuinorg.jfrog.io#x"
            })
    void anAddressOfNoPlainHostIsRefusedWithoutCrashing(String url) {
        final ByteArrayOutputStream said = new ByteArrayOutputStream();
        final PrintStream stream = new PrintStream(said, true, StandardCharsets.UTF_8);

        final var client =
                ArtifactoryRegistryCommands.artifactoryOf(
                        "artifactory", Map.of("JF_URL", url, "JF_ACCESS_TOKEN", TOKEN), stream);

        assertThat(client).as("no client for " + url).isNull();
        assertThat(said.toString(StandardCharsets.UTF_8))
                .contains("JF_URL must be the platform's https address")
                .doesNotContain(TOKEN)
                .doesNotContain("pw@");
    }

    /** A real package, as dpkg-deb builds it. */
    private Path deb(String name, String version, String architecture) throws Exception {
        final Path tree = Files.createDirectories(dir.resolve("tree-" + name + architecture));
        final Path control = Files.createDirectories(tree.resolve("DEBIAN")).resolve("control");
        Files.writeString(
                control,
                "Package: %s\nVersion: %s\nArchitecture: %s\nMaintainer: x\nDescription: x\n"
                        .formatted(name, version, architecture));
        final Path deb = dir.resolve(name + "_" + version + "_" + architecture + ".deb");
        Tools.run("dpkg-deb", "--root-owner-group", "-b", tree.toString(), deb.toString());
        return deb;
    }

    private static String listing(String... files) {
        final StringBuilder index = new StringBuilder();
        for (final String file : files) {
            index.append("Package: x\nFilename: pool/main/p/").append(file).append("\n\n");
        }
        return index.toString();
    }

    // Prevents a release from replacing a package people have installed already.
    @Test
    void refusesEachPackageTheIndexOfItsArchitectureLists() throws Exception {
        final String amd64 = deb("porelo-x", "1.0.0", "amd64").toString();
        final String arm64 = deb("porelo-x", "1.0.0", "arm64").toString();
        final String all = deb("porelo-y", "1.0.0", "all").toString();
        artifactory.indexes.put("amd64", listing("porelo-x/porelo-x_0.9.0_amd64.deb"));
        artifactory.indexes.put("arm64", listing("porelo-x/porelo-x_0.9.0_arm64.deb"));

        assertThat(run("unreleased", amd64, arm64, all)).as(said()).isZero();

        artifactory.indexes.put(
                "amd64",
                listing("porelo-x/porelo-x_1.0.0_amd64.deb", "porelo-y/porelo-y_1.0.0_all.deb"));
        artifactory.indexes.put("arm64", listing("porelo-x/porelo-x_1.0.0_arm64.deb"));

        assertThat(run("unreleased", amd64, arm64, all)).as(said()).isEqualTo(Stop.REFUSED);
        assertThat(stderr())
                .contains("porelo-x_1.0.0_amd64.deb is released already")
                .contains("porelo-x_1.0.0_arm64.deb is released already")
                .contains("porelo-y_1.0.0_all.deb is released already");
        assertThat(run("unreleased", arm64)).as("arm64 alone").isEqualTo(Stop.REFUSED);
    }

    // Prevents one architecture's index from going unread because two packages bear one file name.
    @Test
    void asksEachArchitectureForPackagesOfOneFileName() throws Exception {
        final Path amd64 = Files.createDirectory(dir.resolve("a")).resolve("porelo-x.deb");
        final Path arm64 = Files.createDirectory(dir.resolve("b")).resolve("porelo-x.deb");
        Files.move(deb("porelo-x", "1.0.0", "amd64"), amd64);
        Files.move(deb("porelo-x", "1.0.0", "arm64"), arm64);
        artifactory.indexes.put("amd64", listing("porelo-y/porelo-y.deb"));
        artifactory.indexes.put("arm64", listing("porelo-x/porelo-x.deb"));

        assertThat(run("unreleased", arm64.toString(), amd64.toString()))
                .as(said())
                .isEqualTo(Stop.REFUSED);
        assertThat(stderr()).contains("porelo-x.deb is released already for arm64");
    }

    // Prevents a release step from needing, or sending, the token to read what everybody may.
    @Test
    void asksWithoutATokenInTheEnvironment() throws Exception {
        final String none = Files.writeString(dir.resolve("a.deb"), "no package").toString();
        final PrintStream stream = new PrintStream(out, true, StandardCharsets.UTF_8);

        final int code =
                Main.run(
                        new String[] {"artifactory", "unreleased", none},
                        stream,
                        stream,
                        (address, headers) -> {
                            throw new AssertionError("artifactory reads nothing over Web");
                        },
                        Map.of("JF_URL", "https://example.invalid"),
                        (tree, manifest, lockfile, work) -> lockfile);

        assertThat(code).as(stdout()).isEqualTo(Stop.REFUSED);
        assertThat(stdout()).contains("dpkg-deb").doesNotContain("JF_ACCESS_TOKEN");
    }

    // Prevents the first arm64 release from being refused, and a lost index from reading as empty.
    @Test
    void onlyArm64sIndexMayBeMissing() throws Exception {
        final String amd64 = deb("porelo-x", "1.0.0", "amd64").toString();
        final String arm64 = deb("porelo-x", "1.0.0", "arm64").toString();
        artifactory.indexes.put("amd64", listing("porelo-x/porelo-x_0.9.0_amd64.deb"));

        assertThat(run("unreleased", amd64, arm64)).as(said()).isZero();

        artifactory.indexes.put("amd64", "");
        assertThat(run("unreleased", amd64)).as("an empty index").isEqualTo(Stop.UNANSWERED);
        assertThat(stderr()).contains("index of amd64 is empty");

        assertThat(run("unreleased", arm64)).as("for arm64 too").isEqualTo(Stop.UNANSWERED);

        artifactory.indexes.remove("amd64");
        assertThat(run("unreleased", amd64)).as("no index").isEqualTo(Stop.UNANSWERED);
        assertThat(stderr()).contains("index of amd64 is missing");
    }

    @Test
    void anIndexThatStaysUnreadIsNoAnswer() throws Exception {
        final String arm64 = deb("porelo-x", "1.0.0", "arm64").toString();
        for (int i = 0; i < 1000; i++) {
            artifactory.failures.add(unanswered("500"));
        }

        assertThat(run("unreleased", arm64)).as(said()).isEqualTo(Stop.UNANSWERED);
        assertThat(waited).as("asked again until the attempts ended").isNotEmpty();

        artifactory.failures.clear();
        artifactory.failures.add(new IOException("GET x: HTTP 403"));
        artifactory.asked.clear();
        assertThat(run("unreleased", arm64)).as("refused").isEqualTo(Stop.UNANSWERED);
        assertThat(stderr()).contains("index of amd64 stays unread").contains("HTTP 403");
    }

    @Test
    void refusesWhatIsNoPackageOrForAnotherArchitectureBeforeAnyCall() throws Exception {
        final String riscv = deb("porelo-x", "1.0.0", "riscv64").toString();
        final String none = Files.writeString(dir.resolve("a.deb"), "no package").toString();

        assertThat(run("unreleased", riscv)).as(said()).isEqualTo(Stop.REFUSED);
        assertThat(stderr()).contains("is for 'riscv64'");
        assertThat(run("unreleased", none)).as(said()).isEqualTo(Stop.REFUSED);
        assertThat(artifactory.asked).isEmpty();
        assertThat(ArtifactoryCommand.fits(List.of("unreleased"))).as("no file").isFalse();
    }

    private static final String DEBS = "porelo-dist-deb/pool/main/p/porelo-x/";

    private static final String RPMS = "porelo-dist-rpm/releases/";

    /** The files of a release in the order they are uploaded, each with its published place. */
    private static final List<Map.Entry<String, String>> RELEASE =
            List.of(
                    Map.entry("amd64/porelo-x_1.0.0_amd64.deb", DEBS + "porelo-x_1.0.0_amd64.deb"),
                    Map.entry("arm64/porelo-x_1.0.0_arm64.deb", DEBS + "porelo-x_1.0.0_arm64.deb"),
                    Map.entry(
                            "amd64/porelo-x-1.0.0-1.x86_64.rpm",
                            RPMS + "porelo-x-1.0.0-1.x86_64.rpm"),
                    Map.entry(
                            "arm64/porelo-x-1.0.0-1.aarch64.rpm",
                            RPMS + "porelo-x-1.0.0-1.aarch64.rpm"));

    /** Builds the release's files and answers the call that names each with its folder. */
    private String[] leftOfTheRelease() throws IOException {
        final List<String> args = new ArrayList<>(List.of("left"));
        for (final Map.Entry<String, String> each : RELEASE) {
            final Path file = dir.resolve(each.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, bytesOf(each));
            args.add(file.toString());
            args.add(each.getValue().substring(0, each.getValue().lastIndexOf('/') + 1));
        }
        return args.toArray(String[]::new);
    }

    private static String bytesOf(Map.Entry<String, String> file) {
        return "bytes of " + file.getKey();
    }

    private void publish(List<Map.Entry<String, String>> files) {
        files.forEach(each -> artifactory.published.put(each.getValue(), bytesOf(each)));
    }

    // Prevents a release from staying published for one architecture alone.
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1, 2, 3})
    void leavesExactlyTheFilesNotPublishedYetInTheirOrder(int published) throws Exception {
        final String[] call = leftOfTheRelease();
        publish(RELEASE.subList(0, published));

        assertThat(run(call)).as(said()).isZero();
        assertThat(stdout().lines())
                .as("what is left after %d of 4 uploads, as it was given", published)
                .containsExactlyElementsOf(
                        RELEASE.subList(published, RELEASE.size()).stream()
                                .map(each -> dir.resolve(each.getKey()).toString())
                                .toList());
    }

    // Prevents a package people have installed from being replaced by another build's.
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 3})
    void refusesAReleaseWithAFilePublishedWithOtherBytes(int which) throws Exception {
        final String[] call = leftOfTheRelease();
        final String target = RELEASE.get(which).getValue();
        artifactory.published.put(target, "bytes of another build");

        assertThat(run(call)).as(said()).isEqualTo(Stop.REFUSED);
        assertThat(stdout()).as("no list a caller could upload from").isEmpty();
        assertThat(stderr())
                .as("the file and the way out are named")
                .contains(target + " is published already with other bytes")
                .contains("Re-run failed jobs")
                .contains("Re-run all jobs");
    }

    // Prevents a finished release from passing as one that has something to upload.
    @Test
    void refusesAReleaseWhoseFilesAreAllPublished() throws Exception {
        final String[] call = leftOfTheRelease();
        publish(RELEASE);

        assertThat(run(call)).as(said()).isEqualTo(Stop.REFUSED);
        assertThat(stdout()).as("nothing is left").isEmpty();
        assertThat(stderr())
                .as("why it stopped")
                .contains("every file of this release is published already");
    }

    // Prevents an empty published file from being replaced as if it were missing.
    @Test
    void refusesAnEmptyPublishedFile() throws Exception {
        final Path file = Files.writeString(dir.resolve("a.rpm"), "a package");
        final Path next = Files.writeString(dir.resolve("b.rpm"), "not published");
        artifactory.published.put(RPMS + "a.rpm", "");

        assertThat(run("left", file.toString(), RPMS, next.toString(), RPMS))
                .as(said())
                .isEqualTo(Stop.REFUSED);
        assertThat(stdout()).as("no list").isEmpty();
        assertThat(stderr()).as("the file named").contains(RPMS + "a.rpm is published already");
    }

    // Prevents an outage from reading as "not published", which would replace a published file.
    @Test
    void aFileThatStaysUnansweredIsNeverLeft() throws Exception {
        final String[] call = leftOfTheRelease();
        artifactory.down = RELEASE.getLast().getValue();

        assertThat(run(call)).as(said()).isEqualTo(Stop.UNANSWERED);
        assertThat(waited).as("asked again until the attempts ended").hasSize(7);
        assertThat(stdout()).as("no list, though three are not published").isEmpty();
        assertThat(stderr())
                .as("the file and the service's answer")
                .contains(artifactory.down + " is published stays unknown")
                .contains("HTTP 503");
    }

    // Prevents a refused read from reading as "not published", or as an answer about the release.
    @Test
    void aRefusedReadIsNoAnswer() throws Exception {
        final String[] call = leftOfTheRelease();
        artifactory.failures.add(new IOException("GET x: HTTP 403"));

        assertThat(run(call)).as(said()).isEqualTo(Stop.UNANSWERED);
        assertThat(waited).as("asking again does not mend it").isEmpty();
        assertThat(stdout()).as("no list").isEmpty();
        assertThat(stderr()).as("the service's answer").contains("HTTP 403");
    }

    // Prevents a release from being finished without a file that was never built, or elsewhere.
    @Test
    void refusesAMissingFileAndABadTargetBeforeAskingAnything() throws Exception {
        final String good = Files.writeString(dir.resolve("a.rpm"), "rpm").toString();
        final String none = dir.resolve("none.rpm").toString();

        assertThat(run("left", good, RPMS, none, RPMS)).as(said()).isEqualTo(Stop.REFUSED);
        assertThat(stderr()).as("the file named").contains("no file '" + none);
        for (final String bad :
                List.of("porelo-dist-rpm", "porelo-dist-rpm/", "/x/y", "porelo-dist-rpm/../x/")) {
            assertThat(run("left", good, RPMS, good, bad)).as(bad).isEqualTo(Stop.REFUSED);
            assertThat(stderr()).as("the target named").contains("'" + bad + "' is no target");
        }
        assertThat(artifactory.asked).as("nothing asked").isEmpty();
        assertThat(stdout()).as("no list").isEmpty();
    }

    // Prevents one package from replacing another's published bytes, and one nobody can install.
    @Test
    void refusesATargetNamedTwiceAndAnEmptyFileBeforeAskingAnything() throws Exception {
        final String amd64 =
                Files.writeString(Files.createDirectory(dir.resolve("amd64")).resolve("a.rpm"), "x")
                        .toString();
        final String arm64 =
                Files.writeString(Files.createDirectory(dir.resolve("arm64")).resolve("a.rpm"), "y")
                        .toString();
        final String empty = Files.createFile(dir.resolve("empty.rpm")).toString();

        assertThat(run("left", amd64, RPMS, arm64, RPMS)).as(said()).isEqualTo(Stop.REFUSED);
        assertThat(stderr()).as("the target named").contains("a.rpm is named twice");
        assertThat(run("left", amd64, RPMS, empty, RPMS)).as(said()).isEqualTo(Stop.REFUSED);
        assertThat(stderr()).as("the file named").contains("empty.rpm' is empty");
        assertThat(artifactory.asked).as("nothing asked").isEmpty();
        assertThat(stdout()).as("no list").isEmpty();
    }

    // Prevents a release from ending as whole when the list was cut short by a full disk.
    @Test
    void aListThatCannotBeWrittenIsNoSuccess() throws Exception {
        final String file = Files.writeString(dir.resolve("a.rpm"), "rpm").toString();
        final PrintStream full =
                new PrintStream(
                        new java.io.OutputStream() {
                            @Override
                            public void write(int b) throws IOException {
                                throw new IOException("No space left on device");
                            }
                        },
                        true,
                        StandardCharsets.UTF_8);

        assertThat(runInto(full, "left", file, RPMS)).as(said()).isEqualTo(Stop.REFUSED);
        assertThat(stderr()).contains("was not written whole");
    }

    // Prevents a file from being checked against the next file's name when a target is forgotten.
    @Test
    void takesFilesOnlyInPairsWithTheirTargets() {
        for (final String[] wrong :
                List.of(
                        new String[] {"artifactory", "left"},
                        new String[] {"artifactory", "left", "a.rpm"},
                        new String[] {"artifactory", "left", "a.rpm", RPMS, "b.rpm"})) {
            final ByteArrayOutputStream said = new ByteArrayOutputStream();
            final PrintStream stream = new PrintStream(said, true, StandardCharsets.UTF_8);
            final int code =
                    Main.run(
                            wrong,
                            stream,
                            stream,
                            (address, headers) -> {
                                throw new AssertionError("artifactory reads nothing over Web");
                            },
                            Map.of("JF_URL", "https://example.invalid"),
                            (tree, manifest, lockfile, work) -> lockfile);

            assertThat(code).as(String.join(" ", wrong)).isEqualTo(2);
            assertThat(said.toString(StandardCharsets.UTF_8))
                    .as("refused for its form: " + String.join(" ", wrong))
                    .startsWith("usage: ");
        }
    }

    private int run(String... args) {
        return runInto(new PrintStream(out, true, StandardCharsets.UTF_8), args);
    }

    private int runInto(PrintStream into, String... args) {
        final ArtifactoryCommand.Pause pause =
                new ArtifactoryCommand.Pause() {
                    @Override
                    public void of(Duration time) {
                        waited.add(time);
                        clock = clock.plus(time);
                    }

                    @Override
                    public Instant now() {
                        return clock;
                    }
                };
        return new ArtifactoryCommand(
                        artifactory,
                        into,
                        new PrintStream(err, true, StandardCharsets.UTF_8),
                        pause)
                .run(List.of(args));
    }

    private String stdout() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private String said() {
        return stdout() + stderr();
    }
}
