package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What {@code pinned-mirror} copies from a repository's {@code downloads.yml}: files into a local
 * listener that stands in for Artifactory, images through a fake image mirror.
 */
class DownloadsMirrorTest {

    private static final String BASE = "https://example.invalid/";

    @TempDir Path dir;

    private HttpServer server;

    /** What the stand-in holds: path under /artifactory to body. */
    private final Map<String, byte[]> held = new ConcurrentHashMap<>();

    private final FakeWeb web = new FakeWeb();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private final List<String> images = new ArrayList<>();

    @BeforeEach
    void serve() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/artifactory/",
                exchange -> {
                    final String path =
                            exchange.getRequestURI()
                                    .getRawPath()
                                    .substring("/artifactory/".length());
                    final byte[] body = exchange.getRequestBody().readAllBytes();
                    if (exchange.getRequestMethod().equals("PUT")) {
                        final String sent =
                                exchange.getRequestHeaders().getFirst("X-Checksum-Sha256");
                        if (!sha256(body).equals(sent)) {
                            exchange.sendResponseHeaders(400, -1);
                        } else {
                            held.put(path, body);
                            exchange.sendResponseHeaders(201, -1);
                        }
                    } else {
                        final String folder = path.substring("api/storage/".length()) + "/";
                        final List<String> names =
                                held.keySet().stream()
                                        .filter(
                                                key ->
                                                        key.startsWith(folder)
                                                                && key.indexOf('/', folder.length())
                                                                        < 0)
                                        .map(key -> key.substring(folder.length()))
                                        .toList();
                        if (names.isEmpty()) {
                            exchange.sendResponseHeaders(404, -1);
                        } else {
                            final byte[] json =
                                    ("{\"children\":["
                                                    + String.join(
                                                            ",",
                                                            names.stream()
                                                                    .map(
                                                                            n ->
                                                                                    "{\"uri\":\"/"
                                                                                            + n
                                                                                            + "\",\"folder\":false}")
                                                                    .toList())
                                                    + "]}")
                                            .getBytes(StandardCharsets.UTF_8);
                            exchange.sendResponseHeaders(200, json.length);
                            exchange.getResponseBody().write(json);
                        }
                    }
                    exchange.close();
                });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String sha256(String text) {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    private int run() throws Stop {
        final PrintStream errors = new PrintStream(err, true, StandardCharsets.UTF_8);
        final PrintStream out =
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        final Artifactory artifactory =
                Artifactory.overHttp(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "token");
        return Downloads.copy(
                PinnedMirror.collect(dir),
                PinnedMirror.of(artifactory, web, out, errors, time -> {}),
                image -> {
                    images.add(image.reference());
                    return 0;
                });
    }

    private void write(String name, String text) throws IOException {
        final Path file = dir.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private String errors() {
        return err.toString(StandardCharsets.UTF_8);
    }

    // Prevents a pin that a downloads.yml names from never reaching the mirror: a file by key, a
    // wrapper's properties, a definition's artifacts, and an image, all copied.
    @Test
    void copiesAFileAnImageAndADefinitionsArtifactsByTheirDigests() throws Stop, IOException {
        final String image = "ubuntu:26.04@sha256:" + "c".repeat(64);
        write(
                "tools.yml",
                "tool:\n  url: "
                        + BASE
                        + "tool-1.tgz\n  sha256: "
                        + sha256("tool")
                        + "\nbase: "
                        + image
                        + "\n");
        write(
                "agent/pom.xml",
                AgentRepository.pom(
                        "porelo-agent-x",
                        "1.0.0-SNAPSHOT",
                        "1.0.0",
                        Map.of("porelo.release.definition", "src/main/resources/agent/x.yaml")));
        write(
                "agent/target/classes/agent/x.yaml",
                "install:\n  version: 1.0.0\n  artifacts:\n    - url: "
                        + BASE
                        + "cli-1.0.0\n      sha256: "
                        + sha256("cli")
                        + "\n");
        write(
                "downloads.yml",
                """
                hosts:
                  - host: example.invalid
                    kind: file
                    mechanism: pinned_fetch
                    pins:
                      - {file: tools.yml, key: tool}
                      - {definition: agent}
                  - host: registry.example.invalid
                    kind: image
                    mechanism: porelo-image
                    pins:
                      - {file: tools.yml, key: base}
                """);
        web.serve(BASE + "tool-1.tgz", "tool").serve(BASE + "cli-1.0.0", "cli");

        final int code = run();

        assertThat(code).as(errors()).isZero();
        assertThat(held)
                .containsOnlyKeys(
                        "porelo-files/pinned/" + sha256("tool") + "/tool-1.tgz",
                        "porelo-files/pinned/" + sha256("cli") + "/cli-1.0.0");
        assertThat(images).containsExactly(image);
    }

    // Prevents a file whose address serves other bytes from reaching the mirror.
    @Test
    void refusesAWrongDigestAndCopiesNothingOfIt() throws Stop, IOException {
        write(
                "downloads.yml",
                "hosts:\n  - host: example.invalid\n    kind: file\n    mechanism: pinned_fetch\n    pins:\n"
                        + "      - {url: '"
                        + BASE
                        + "tool-1.tgz', sha256: '"
                        + sha256("tool")
                        + "'}\n");
        web.serve(BASE + "tool-1.tgz", "planted");

        assertThat(run()).isEqualTo(Stop.REFUSED);
        assertThat(held).isEmpty();
        assertThat(errors()).contains("not the pinned " + sha256("tool"));
    }

    // Prevents a pin whose key vanished from being skipped: the command stops and says which.
    @Test
    void refusesAPinWhoseFileNoLongerHoldsTheKey() throws IOException {
        write("tools.yml", "other: 1\n");
        write(
                "downloads.yml",
                "hosts:\n  - host: example.invalid\n    kind: file\n    mechanism: pinned_fetch\n    pins:\n"
                        + "      - {file: tools.yml, key: tool}\n");

        org.assertj.core.api.Assertions.assertThatThrownBy(this::run)
                .isInstanceOfSatisfying(
                        Stop.class, stop -> assertThat(stop.code()).isEqualTo(Stop.REFUSED))
                .hasMessageContaining("tools.yml no longer holds the key tool");
    }

    // Prevents a second run from copying again what the mirror holds.
    @Test
    void leavesWhatTheMirrorHoldsAlone() throws Stop, IOException {
        write(
                "downloads.yml",
                "hosts:\n  - host: example.invalid\n    kind: file\n    mechanism: pinned_fetch\n    pins:\n"
                        + "      - {url: '"
                        + BASE
                        + "tool-1.tgz', sha256: '"
                        + sha256("tool")
                        + "'}\n");
        web.serve(BASE + "tool-1.tgz", "tool");
        assertThat(run()).isZero();
        web.asked.clear();

        assertThat(run()).isZero();
        assertThat(web.asked).as("nothing fetched again").isEmpty();
    }

    // Prevents an image from being skipped quietly while the script that copies it is not wired:
    // the command cannot answer.
    @Test
    void cannotAnswerForAnImageWhileTheImageScriptIsNotWired() throws Stop, IOException {
        write(
                "downloads.yml",
                "hosts:\n  - host: registry.example.invalid\n    kind: image\n    mechanism: porelo-image\n"
                        + "    pins:\n      - {file: Containerfile}\n");
        write("Containerfile", "FROM ubuntu:26.04@sha256:" + "c".repeat(64) + "\n");
        final PrintStream errors = new PrintStream(err, true, StandardCharsets.UTF_8);

        final int code =
                Downloads.copy(
                        PinnedMirror.collect(dir),
                        PinnedMirror.of(
                                Artifactory.overHttp(URI.create("http://127.0.0.1:1"), "token"),
                                web,
                                errors,
                                errors,
                                time -> {}),
                        Downloads.notWired(errors));

        assertThat(code).isEqualTo(Stop.UNANSWERED);
        assertThat(errors()).contains("the image script is not wired in yet");
    }
}
