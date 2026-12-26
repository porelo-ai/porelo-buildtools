package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("integration")
class ArtifactoryTest {

    private static final String TOKEN = "test-token-not-a-secret";

    private HttpServer server;

    /** What each request asked: method, the raw path and query, and its Authorization header. */
    private final List<String> requests = new CopyOnWriteArrayList<>();

    /** Answers by "METHOD raw-path-and-query": status and body. */
    private final Map<String, Map.Entry<Integer, byte[]>> answers = new ConcurrentHashMap<>();

    private Artifactory artifactory;

    @BeforeEach
    void serve() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    final URI uri = exchange.getRequestURI();
                    final String key =
                            exchange.getRequestMethod()
                                    + " "
                                    + uri.getRawPath()
                                    + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
                    requests.add(
                            key + " " + exchange.getRequestHeaders().getFirst("Authorization"));
                    exchange.getRequestBody().readAllBytes();
                    final Map.Entry<Integer, byte[]> answer =
                            answers.getOrDefault(key, Map.entry(404, new byte[0]));
                    if (retryAfter != null) {
                        exchange.getResponseHeaders().add("Retry-After", retryAfter);
                    }
                    exchange.sendResponseHeaders(
                            answer.getKey(),
                            answer.getValue().length == 0 ? -1 : answer.getValue().length);
                    if (answer.getValue().length > 0) {
                        exchange.getResponseBody().write(answer.getValue());
                    }
                    exchange.close();
                });
        server.start();
        artifactory =
                Artifactory.overHttp(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort()), TOKEN);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    /** Sent as {@code Retry-After} with every answer when set. */
    private volatile String retryAfter;

    private void answer(String key, int status, String body) {
        answers.put(key, Map.entry(status, body.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void readsAListingAsArtifactoryWritesItWithTheTokenAsItsHeaderAlone() throws IOException {
        answer(
                "GET /artifactory/api/storage/porelo-dist-rpm/snapshots",
                200,
                """
                {"repo":"porelo-dist-rpm","path":"/snapshots","children":[
                  {"uri":"/repodata","folder":true},
                  {"uri":"/porelo-0.5.0~snapshot.289-1.x86_64.rpm","folder":false}]}
                """);

        assertThat(artifactory.children("porelo-dist-rpm", "snapshots"))
                .as("both entries, as folder and file")
                .contains(
                        List.of(
                                new Artifactory.Child("repodata", true),
                                new Artifactory.Child(
                                        "porelo-0.5.0~snapshot.289-1.x86_64.rpm", false)));
        assertThat(requests)
                .as("the token goes as a bearer header, never in the address")
                .containsExactly(
                        "GET /artifactory/api/storage/porelo-dist-rpm/snapshots Bearer " + TOKEN);
    }

    // Prevents a public index from being asked with a header no reader has a token for.
    @Test
    void readsAnIndexOfOneArchitectureWithoutATokenWhenGivenNone() throws IOException {
        answer(
                "GET /artifactory/porelo-dist-deb/dists/releases/main/binary-arm64/Packages",
                200,
                "Filename: x\n");
        final Artifactory open =
                Artifactory.overHttp(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "");

        assertThat(open.debianPackages("porelo-dist-deb", "releases", "arm64"))
                .contains("Filename: x\n");
        assertThat(open.debianPackages("porelo-dist-deb", "snapshots", "arm64")).isEmpty();
        assertThat(requests).hasSize(2).allSatisfy(asked -> assertThat(asked).endsWith(" null"));
    }

    // Prevents anything but a 404 from reading as "not published", an empty file above all.
    @Test
    void digestsWhatIsPublishedAndTakesA404AloneAsNothing() throws IOException {
        answer("GET /artifactory/porelo-dist-rpm/releases/a~1.rpm", 200, "abc");
        answer("GET /artifactory/porelo-dist-rpm/releases/empty.rpm", 200, "");
        answer("GET /artifactory/porelo-dist-rpm/releases/none.rpm", 204, "");
        answer("GET /artifactory/porelo-dist-rpm/releases/closed.rpm", 403, "no right");
        answer("GET /artifactory/porelo-dist-rpm/releases/down.rpm", 503, "overloaded");

        assertThat(artifactory.sha256("porelo-dist-rpm/releases/a~1.rpm"))
                .as("the SHA-256 of abc")
                .contains("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(artifactory.sha256("porelo-dist-rpm/releases/empty.rpm"))
                .as("an empty file is there, with the SHA-256 of nothing")
                .contains("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        assertThat(artifactory.sha256("porelo-dist-rpm/releases/gone.rpm")).as("a 404").isEmpty();
        assertThatThrownBy(() -> artifactory.sha256("porelo-dist-rpm/releases/none.rpm"))
                .as("an answer without a file")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("HTTP 204");
        assertThatThrownBy(() -> artifactory.sha256("porelo-dist-rpm/releases/closed.rpm"))
                .as("a refusal")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("HTTP 403: no right");
        assertThatThrownBy(() -> artifactory.sha256("porelo-dist-rpm/releases/down.rpm"))
                .as("a server error is asked again")
                .isInstanceOf(Artifactory.Unanswered.class)
                .hasMessageContaining("HTTP 503: overloaded");
    }

    // Prevents a body that stalls from hanging the job, and one cut short from reading as other
    // bytes than the file's.
    @Test
    void aFileNotReceivedWholeIsUnanswered() throws IOException {
        final CountDownLatch end = new CountDownLatch(1);
        server.createContext(
                "/artifactory/porelo-dist-rpm/stalls.rpm",
                exchange -> {
                    exchange.sendResponseHeaders(200, 10);
                    exchange.getResponseBody().write(new byte[5]);
                    exchange.getResponseBody().flush();
                    try {
                        end.await();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    exchange.close();
                });
        server.createContext(
                "/artifactory/porelo-dist-rpm/cut.rpm",
                exchange -> {
                    exchange.sendResponseHeaders(200, 10);
                    exchange.getResponseBody().write(new byte[5]);
                    exchange.getResponseBody().flush();
                    exchange.close();
                });
        final Artifactory impatient =
                new Artifactory.Http(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                        "",
                        Duration.ofSeconds(2));

        try {
            assertThatThrownBy(() -> artifactory.sha256("porelo-dist-rpm/cut.rpm"))
                    .as("half a file")
                    .isInstanceOf(Artifactory.Unanswered.class);
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                    Duration.ofSeconds(30),
                    () ->
                            assertThatThrownBy(() -> impatient.sha256("porelo-dist-rpm/stalls.rpm"))
                                    .as("a body that stalls after its headers")
                                    .isInstanceOf(Artifactory.Unanswered.class)
                                    .hasMessageContaining("not read whole within 2 s"));
        } finally {
            end.countDown();
        }
    }

    // Prevents the publishing token from travelling with a read everybody may make.
    @Test
    void leftSendsNoTokenThoughOneIsSet(@TempDir Path dir) throws Exception {
        final Path same = Files.writeString(dir.resolve("a.rpm"), "same");
        final Path missing = Files.writeString(dir.resolve("b.rpm"), "missing");
        final List<String> asked = new CopyOnWriteArrayList<>();
        final SSLContext trusted = loopbackCertificate(dir);
        final HttpsServer secure = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        secure.setHttpsConfigurator(new HttpsConfigurator(trusted));
        secure.createContext(
                "/",
                exchange -> {
                    final String path = exchange.getRequestURI().getRawPath();
                    asked.add(path + " " + exchange.getRequestHeaders().getFirst("Authorization"));
                    if (path.endsWith("/a.rpm")) {
                        exchange.sendResponseHeaders(200, 4);
                        exchange.getResponseBody().write("same".getBytes(StandardCharsets.UTF_8));
                    } else {
                        exchange.sendResponseHeaders(404, -1);
                    }
                    exchange.close();
                });
        secure.start();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final SSLContext before = SSLContext.getDefault();
        final int code;
        try {
            // The command takes an https address alone, and its client the default context.
            SSLContext.setDefault(trusted);
            code =
                    run(
                            new String[] {
                                "artifactory",
                                "left",
                                same.toString(),
                                "porelo-dist-rpm/releases/",
                                missing.toString(),
                                "porelo-dist-rpm/releases/"
                            },
                            Map.of(
                                    "JF_URL",
                                    "https://127.0.0.1:" + secure.getAddress().getPort(),
                                    "JF_ACCESS_TOKEN",
                                    TOKEN),
                            new PrintStream(out, true, StandardCharsets.UTF_8),
                            new PrintStream(err, true, StandardCharsets.UTF_8));
        } finally {
            SSLContext.setDefault(before);
            secure.stop(0);
        }

        assertThat(code).as(err.toString(StandardCharsets.UTF_8)).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8).lines())
                .as("the one file not published, alone on standard output")
                .containsExactly(missing.toString());
        assertThat(asked)
                .as("each file asked once, with no Authorization header")
                .containsExactly(
                        "/artifactory/porelo-dist-rpm/releases/a.rpm null",
                        "/artifactory/porelo-dist-rpm/releases/b.rpm null");
    }

    /** A context that serves, and trusts, a certificate made for this run's loopback address. */
    private static SSLContext loopbackCertificate(Path dir) throws Exception {
        final char[] password = "changeit".toCharArray();
        final Path store = dir.resolve("loopback.p12");
        Tools.run(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair",
                "-alias",
                "loopback",
                "-keyalg",
                "EC",
                "-dname",
                "CN=127.0.0.1",
                "-ext",
                "san=ip:127.0.0.1",
                "-storetype",
                "PKCS12",
                "-storepass",
                "changeit",
                "-keystore",
                store.toString());
        final KeyStore keys = KeyStore.getInstance(store.toFile(), password);
        final KeyManagerFactory own =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        own.init(keys, password);
        // A key entry is no trust anchor, so its certificate goes into a store of its own.
        final KeyStore anchors = KeyStore.getInstance("PKCS12");
        anchors.load(null, null);
        anchors.setCertificateEntry("loopback", keys.getCertificate("loopback"));
        final TrustManagerFactory trust =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(anchors);
        final SSLContext context = SSLContext.getInstance("TLS");
        context.init(own.getKeyManagers(), trust.getTrustManagers(), null);
        return context;
    }

    @Test
    void readsWhenAFileWasStoredAndAddressesItsTildeEncoded() throws IOException {
        answer(
                "GET /artifactory/api/storage/porelo-dist-rpm/snapshots/porelo-0.5.0~snapshot.1-1.x86_64.rpm",
                200,
                "{\"created\":\"2026-10-17T04:58:30.623Z\",\"size\":\"5\"}");

        assertThat(
                        artifactory.created(
                                "porelo-dist-rpm",
                                "snapshots/porelo-0.5.0~snapshot.1-1.x86_64.rpm"))
                .as("Artifactory's created")
                .isEqualTo(Instant.parse("2026-10-17T04:58:30.623Z"));
    }

    @Test
    void aDeleteRefusedOrOfNothingIsAFailureNeverAnAnswer() {
        answer("DELETE /artifactory/porelo-dist-deb/prune-probe/run-1.txt", 403, "");

        assertThatThrownBy(() -> artifactory.delete("porelo-dist-deb", "prune-probe/run-1.txt"))
                .as("403 is not deleted")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("HTTP 403")
                .hasMessageNotContaining(TOKEN);
        assertThatThrownBy(() -> artifactory.delete("porelo-dist-deb", "prune-probe/run-2.txt"))
                .as("404 deleted nothing either")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("HTTP 404");
    }

    @Test
    void aRefusalCarriesTheServicesWordsOnOneLineBoundedAndWithoutTheToken() {
        retryAfter = "30";
        answer(
                "DELETE /artifactory/porelo-dist-host/snapshots/0.5.1",
                403,
                "{\"errors\":[{\"message\":\"no delete\\nright for "
                        + TOKEN
                        + "\"}]}"
                        + "x".repeat(2000));
        answer("DELETE /artifactory/porelo-dist-host/snapshots/0.5.2", 503, "overloaded");

        assertThatThrownBy(() -> artifactory.delete("porelo-dist-host", "snapshots/0.5.1"))
                .as("the words, the retry hint, one bounded line, no token")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("HTTP 403")
                .hasMessageContaining("no delete")
                .hasMessageContaining("Retry-After: 30")
                .hasMessageNotContaining(TOKEN)
                .satisfies(
                        ex -> {
                            assertThat(ex.getMessage()).as("one line").doesNotContain("\n");
                            assertThat(ex.getMessage().length()).as("bounded").isLessThan(600);
                        });
        assertThatThrownBy(() -> artifactory.delete("porelo-dist-host", "snapshots/0.5.2"))
                .as("a server error stays unanswered and says its body")
                .isInstanceOf(Artifactory.Unanswered.class)
                .hasMessageContaining("HTTP 503")
                .hasMessageContaining("overloaded");
    }

    @Test
    void aFileWithNoPropertiesHasNoneButAMissingFileIsAFailure() throws IOException {
        answer(
                "GET /artifactory/api/storage/porelo-dist-deb/pool/a.deb",
                200,
                "{\"created\":\"2026-10-17T04:58:30Z\"}");

        assertThat(artifactory.properties("porelo-dist-deb", "pool/a.deb")).as("none").isEmpty();
        assertThatThrownBy(() -> artifactory.properties("porelo-dist-deb", "pool/gone.deb"))
                .as("a file that is not there has no channel to read")
                .isInstanceOf(IOException.class);
    }

    @Test
    void readsTheRpmPrimaryMetadataThroughItsIndex() throws IOException {
        answer(
                "GET /artifactory/porelo-dist-rpm/snapshots/repodata/repomd.xml",
                200,
                """
                <repomd><data type="other"><location href="repodata/o-other.xml.gz"/></data>
                <data type="primary">
                  <location href="repodata/p-primary.xml.gz"/>
                </data></repomd>
                """);
        final ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(packed)) {
            gzip.write("<location href=\"porelo-1.rpm\"/>".getBytes(StandardCharsets.UTF_8));
        }
        answers.put(
                "GET /artifactory/porelo-dist-rpm/snapshots/repodata/p-primary.xml.gz",
                Map.entry(200, packed.toByteArray()));

        assertThat(artifactory.rpmPrimary("porelo-dist-rpm", "snapshots"))
                .as("the primary metadata, unpacked")
                .contains("<location href=\"porelo-1.rpm\"/>");
    }

    @Test
    void theCommandRefusesToStartWithoutItsTokenOrWithTheWrongAddress() {
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final PrintStream errors = new PrintStream(err, true, StandardCharsets.UTF_8);
        final PrintStream out =
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        final String[] args = {"prune-snapshots", "--probe", "run-1"};

        assertThat(
                        Main.run(
                                args,
                                out,
                                errors,
                                (address, headers) -> java.util.Optional.empty(),
                                Map.of("JF_URL", "https://example.org"),
                                (tree, manifest, lockfile, work) -> lockfile))
                .as("no token")
                .isEqualTo(Stop.UNANSWERED);
        assertThat(
                        Main.run(
                                args,
                                out,
                                errors,
                                (address, headers) -> java.util.Optional.empty(),
                                Map.of(
                                        "JF_URL",
                                        "https://example.org/artifactory",
                                        "JF_ACCESS_TOKEN",
                                        TOKEN),
                                (tree, manifest, lockfile, work) -> lockfile))
                .as("the platform's address is wanted, not Artifactory's")
                .isEqualTo(Stop.UNANSWERED);
        assertThat(err.toString(StandardCharsets.UTF_8))
                .as("each says why, never the token")
                .contains("JF_ACCESS_TOKEN is not set")
                .contains("without /artifactory")
                .doesNotContain(TOKEN);
        assertThat(requests).as("nothing was asked of any server").isEmpty();
    }

    @Test
    void aListingOrPropertiesInAnotherShapeAreUnreadableNotEmpty() {
        answer("GET /artifactory/api/storage/porelo-dist-deb/pool/main/p", 200, "{}");
        answer(
                "GET /artifactory/api/storage/porelo-dist-deb/pool/a.deb?properties",
                200,
                "{\"uri\":\"x\"}");

        assertThatThrownBy(() -> artifactory.children("porelo-dist-deb", "pool/main/p"))
                .as("a listing without children is not an empty folder")
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> artifactory.properties("porelo-dist-deb", "pool/a.deb"))
                .as("an answer without properties is not a file without any")
                .isInstanceOf(IOException.class);
    }

    @Test
    void theCommandRefusesATokenItCouldOnlyLeakAPlainAddressAndAProbeOutsideItsFolder() {
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final PrintStream errors = new PrintStream(err, true, StandardCharsets.UTF_8);
        final PrintStream out =
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        final String local = "http://127.0.0.1:" + server.getAddress().getPort();

        assertThat(
                        run(
                                new String[] {"prune-snapshots", "--probe", "run-1"},
                                Map.of(
                                        "JF_URL",
                                        "https://example.org",
                                        "JF_ACCESS_TOKEN",
                                        TOKEN + "\r\n"),
                                out,
                                errors))
                .as("a token with a line break")
                .isEqualTo(Stop.UNANSWERED);
        assertThat(
                        run(
                                new String[] {"prune-snapshots", "--probe", "run-1"},
                                Map.of("JF_URL", local, "JF_ACCESS_TOKEN", TOKEN),
                                out,
                                errors))
                .as("a token over plain http")
                .isEqualTo(Stop.UNANSWERED);
        assertThat(
                        run(
                                new String[] {
                                    "prune-snapshots", "--probe", "../pool/main/p/porelo/x"
                                },
                                Map.of("JF_URL", "https://example.org", "JF_ACCESS_TOKEN", TOKEN),
                                out,
                                errors))
                .as("a probe name that leaves its folder")
                .isNotZero();
        assertThat(err.toString(StandardCharsets.UTF_8))
                .as("refused as an argument, before any address is tried")
                .contains("usage: prune-snapshots");
        assertThat(err.toString(StandardCharsets.UTF_8))
                .as("never the token")
                .doesNotContain(TOKEN);
        assertThat(requests).as("nothing was asked of any server").isEmpty();
    }

    private static int run(
            String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        return Main.run(
                args,
                out,
                err,
                (address, headers) -> java.util.Optional.empty(),
                env,
                (tree, manifest, lockfile, work) -> lockfile);
    }
}
