package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What {@code pinned-mirror} does for an image: asks a loopback listener that behaves like a
 * registry, runs a stand-in {@code porelo-image.sh} that drops an OCI archive built here, and
 * pushes. No network outside this machine is reached.
 */
@Tag("integration")
class RegistryMirrorTest {

    private static final String TOKEN = "test-token-not-a-secret";

    private static final String API = "/artifactory/api/docker/porelo-images/v2/";

    private static final String NAME = "docker.io/library/ubuntu";

    private static final String OCI_MANIFEST = "application/vnd.oci.image.manifest.v1+json";

    private static final String OCI_INDEX = "application/vnd.oci.image.index.v1+json";

    private static final String LAYER = "application/vnd.oci.image.layer.v1.tar+gzip";

    private static final Pattern OBJECT =
            Pattern.compile(API + "(.+)/(manifests|blobs)/(sha256:[0-9a-f]{64})");

    private static final Pattern UPLOAD = Pattern.compile(API + "(.+)/blobs/uploads/([a-z0-9.]*)");

    @TempDir Path dir;

    private HttpServer registry;

    private HttpServer elsewhere;

    /** Each request the registry saw: method, path and query. */
    private final List<String> log = new CopyOnWriteArrayList<>();

    private final List<String> authorizations = new CopyOnWriteArrayList<>();

    private final List<String> elsewhereSaw = new CopyOnWriteArrayList<>();

    private final Map<String, String> manifests = new ConcurrentHashMap<>();

    private final Map<String, byte[]> blobs = new ConcurrentHashMap<>();

    /** The Location a started upload answers, or null for a relative one. */
    private volatile String location;

    /** Whether a manifest's HEAD answers 200 without a Docker-Content-Digest header. */
    private volatile boolean withoutDigestHeader;

    /** A status the registry answers to this method, with a body that names the token. */
    private volatile String failMethod = "";

    private volatile int failStatus;

    /** How many requests of {@link #failMethod} fail before it answers as usual; -1 for all. */
    private volatile int failTimes = -1;

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();

    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    private final PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);

    private final PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);

    @BeforeEach
    void serve() throws IOException {
        registry = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        registry.createContext("/", this::answer);
        registry.start();
        elsewhere = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        elsewhere.createContext(
                "/",
                exchange -> {
                    elsewhereSaw.add(
                            exchange.getRequestMethod()
                                    + " "
                                    + exchange.getRequestURI()
                                    + " auth="
                                    + exchange.getRequestHeaders().getFirst("Authorization"));
                    exchange.sendResponseHeaders(201, -1);
                    exchange.close();
                });
        elsewhere.start();
    }

    @AfterEach
    void stop() {
        registry.stop(0);
        elsewhere.stop(0);
    }

    // What the last PATCH of an upload brought, until its PUT names the digest.
    private byte @Nullable [] patched;

    private void answer(HttpExchange exchange) throws IOException {
        final String method = exchange.getRequestMethod();
        final String path = exchange.getRequestURI().getRawPath();
        final String query = exchange.getRequestURI().getRawQuery();
        authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
        final byte[] body = exchange.getRequestBody().readAllBytes();
        log.add(method + " " + path + (query == null ? "" : "?" + query));
        if (method.equals(failMethod) && failTimes != 0) {
            if (failTimes > 0) {
                failTimes--;
            }
            final byte[] words =
                    ("{\"errors\":[{\"code\":\"DENIED\",\"message\":\"policy says no, token "
                                    + TOKEN
                                    + " is not allowed\"}]}")
                            .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(failStatus, words.length);
            exchange.getResponseBody().write(words);
            exchange.close();
            return;
        }
        final Matcher object = OBJECT.matcher(path);
        final Matcher upload = UPLOAD.matcher(path);
        // As Artifactory answers the start of an upload that accepts manifests alone.
        final String accept = exchange.getRequestHeaders().getFirst("Accept");
        if (upload.matches() && accept != null && !accept.contains("*/*")) {
            final byte[] words =
                    "{\"errors\":[{\"status\":406,\"message\":\"Not Acceptable\"}]}"
                            .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(406, words.length);
            exchange.getResponseBody().write(words);
            exchange.close();
            return;
        }
        if (object.matches()) {
            final String digest = object.group(3);
            final boolean manifest = object.group(2).equals("manifests");
            if (method.equals("PUT") && manifest) {
                manifests.put(digest, exchange.getRequestHeaders().getFirst("Content-Type"));
                exchange.getResponseHeaders().add("Docker-Content-Digest", digest);
                exchange.sendResponseHeaders(201, -1);
            } else if (manifest ? manifests.containsKey(digest) : blobs.containsKey(digest)) {
                if (!(manifest && withoutDigestHeader)) {
                    exchange.getResponseHeaders().add("Docker-Content-Digest", digest);
                }
                exchange.sendResponseHeaders(200, -1);
            } else {
                exchange.sendResponseHeaders(404, -1);
            }
        } else if (upload.matches() && method.equals("POST")) {
            exchange.getResponseHeaders()
                    .add(
                            "Location",
                            location != null
                                    ? location
                                    // As Artifactory names it: without the repository's key.
                                    : "/v2/" + upload.group(1) + "/blobs/uploads/u1.patch");
            exchange.sendResponseHeaders(202, -1);
        } else if (upload.matches() && method.equals("PATCH")) {
            patched = body;
            exchange.getResponseHeaders()
                    .add("Location", "/v2/" + upload.group(1) + "/blobs/uploads/u1.patch");
            exchange.sendResponseHeaders(202, -1);
        } else if (upload.matches() && method.equals("PUT")) {
            final String digest = query == null ? "" : query.replaceFirst(".*digest=", "");
            final byte[] sent = patched;
            patched = null;
            final String length = exchange.getRequestHeaders().getFirst("Content-Length");
            if (sent == null || !"0".equals(length) || !("sha256:" + sha(sent)).equals(digest)) {
                exchange.sendResponseHeaders(400, -1);
            } else {
                blobs.put(digest, sent);
                exchange.getResponseHeaders().add("Docker-Content-Digest", digest);
                exchange.sendResponseHeaders(201, -1);
            }
        } else {
            exchange.sendResponseHeaders(404, -1);
        }
        exchange.close();
    }

    // The archive's pieces, by what each is.
    private record Entry(String name, byte[] data, char type, boolean pax) {

        static Entry file(String name, byte[] data) {
            return new Entry(name, data, '0', false);
        }
    }

    /** An image layout in memory: its files and the digest of the manifest it lists. */
    private static final class Layout {

        final Map<String, byte[]> files = new LinkedHashMap<>();

        final List<Entry> extra = new ArrayList<>();

        String top;

        String blob(String content) {
            return blob(content.getBytes(StandardCharsets.UTF_8));
        }

        String blob(byte[] content) {
            final String hex = sha(content);
            files.put("blobs/sha256/" + hex, content);
            return hex;
        }

        String json(String text) {
            return blob(text);
        }

        String descriptor(String type, String hex) {
            return "{\"mediaType\":\""
                    + type
                    + "\",\"digest\":\"sha256:"
                    + hex
                    + "\",\"size\":"
                    + files.get("blobs/sha256/" + hex).length
                    + "}";
        }

        /** A one-platform image manifest over a config and a layer, returning its hex. */
        String image(String config, String layer, String layerType) {
            final String configHex = blob(config);
            final String layerHex = blob(layer);
            return json(
                    "{\"schemaVersion\":2,\"mediaType\":\""
                            + OCI_MANIFEST
                            + "\",\"config\":"
                            + descriptor("application/vnd.oci.image.config.v1+json", configHex)
                            + ",\"layers\":["
                            + descriptor(layerType, layerHex)
                            + "]}");
        }

        String index(String... children) {
            final List<String> listed = new ArrayList<>();
            for (final String child : children) {
                listed.add(descriptor(OCI_MANIFEST, child));
            }
            return json(
                    "{\"schemaVersion\":2,\"mediaType\":\""
                            + OCI_INDEX
                            + "\",\"manifests\":["
                            + String.join(",", listed)
                            + "]}");
        }

        /** The archive's bytes, with the layout's own files first. */
        byte[] tar(boolean paxForIndex) {
            final List<Entry> entries = new ArrayList<>();
            entries.add(
                    Entry.file(
                            "oci-layout",
                            "{\"imageLayoutVersion\":\"1.0.0\"}".getBytes(StandardCharsets.UTF_8)));
            final Matcher own =
                    Pattern.compile("\"mediaType\":\"([^\"]+)\"")
                            .matcher(
                                    new String(
                                            files.get("blobs/sha256/" + top),
                                            StandardCharsets.UTF_8));
            final String type = own.find() ? own.group(1) : OCI_MANIFEST;
            final byte[] index =
                    ("{\"schemaVersion\":2,\"manifests\":[" + descriptor(type, top) + "]}")
                            .getBytes(StandardCharsets.UTF_8);
            entries.add(
                    paxForIndex
                            ? new Entry("index.json", index, '0', true)
                            : Entry.file("index.json", index));
            files.forEach((name, data) -> entries.add(Entry.file(name, data)));
            entries.addAll(extra);
            return Tars.of(entries);
        }
    }

    /** A minimal tar writer: USTAR headers and the pax records of a long name. */
    private static final class Tars {

        static byte[] of(List<Entry> entries) {
            final ByteArrayOutputStream tar = new ByteArrayOutputStream();
            for (final Entry entry : entries) {
                if (entry.pax()) {
                    final String record = " path=" + entry.name() + "\n";
                    final int digits = String.valueOf(record.length()).length();
                    int length = record.length() + digits;
                    if (String.valueOf(length).length() != digits) {
                        length++;
                    }
                    final byte[] data = (length + record).getBytes(StandardCharsets.UTF_8);
                    block(tar, "PaxHeader", data, 'x');
                    block(tar, "short", entry.data(), entry.type());
                } else {
                    block(tar, entry.name(), entry.data(), entry.type());
                }
            }
            tar.writeBytes(new byte[1024]);
            return tar.toByteArray();
        }

        private static void block(ByteArrayOutputStream tar, String name, byte[] data, char type) {
            final byte[] header = new byte[512];
            put(header, 0, name);
            put(header, 100, "0000644");
            put(header, 108, "0000000");
            put(header, 116, "0000000");
            put(header, 124, String.format("%011o", data.length));
            put(header, 136, "00000000000");
            java.util.Arrays.fill(header, 148, 156, (byte) ' ');
            header[156] = (byte) type;
            put(header, 257, "ustar");
            put(header, 263, "00");
            long sum = 0;
            for (final byte b : header) {
                sum += b & 0xff;
            }
            put(header, 148, String.format("%06o", sum));
            header[155] = ' ';
            tar.writeBytes(header);
            tar.writeBytes(data);
            tar.writeBytes(new byte[(512 - data.length % 512) % 512]);
        }

        private static void put(byte[] header, int at, String text) {
            final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            System.arraycopy(bytes, 0, header, at, bytes.length);
        }
    }

    private static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Path marker() {
        return dir.resolve("marker.txt");
    }

    /**
     * A stand-in for the image script: notes how it was called, then drops the prepared archive.
     */
    private Path script(String body) throws IOException {
        final Path script = dir.resolve("porelo-image.sh");
        Files.writeString(script, body);
        return script;
    }

    private Path script() throws IOException {
        return script(
                """
                [ "$1" = fetch ] || exit 64
                {
                  printf 'args=%s\\n' "$#"
                  printf 'mirror=[%s]\\n' "${PORELO_IMAGE_MIRROR-unset}"
                  printf 'token=[%s]\\n' "${JF_ACCESS_TOKEN-unset}"
                  status=0
                  read -r -t 2 _ || status=$?
                  printf 'stdin=%s\\n' "$status"
                } > "$MARKER"
                mkdir -p "$3"
                cp "$FIXTURE" "$3/${2##*@sha256:}.tar"
                """);
    }

    private int copy(Path script, byte[] archive, String hex) throws IOException {
        return copyOf(script, archive, "docker.io/library/ubuntu:24.04@sha256:" + hex);
    }

    private int copyOf(Path script, byte[] archive, String reference) throws IOException {
        final Path fixture = dir.resolve("fixture.tar");
        Files.write(fixture, archive);
        final Map<String, String> env = new HashMap<>();
        env.put("PATH", System.getenv("PATH"));
        env.put("MARKER", marker().toString());
        env.put("FIXTURE", fixture.toString());
        env.put("JF_ACCESS_TOKEN", TOKEN);
        env.put("PORELO_IMAGE_MIRROR", "https://must-not-be-used.invalid/porelo-images");
        final URI base = URI.create("http://127.0.0.1:" + registry.getAddress().getPort());
        final Path scratch = Files.createDirectories(dir.resolve("scratch"));
        return new RegistryMirror(
                        base,
                        TOKEN,
                        script,
                        env,
                        scratch,
                        new ArtifactoryCommand(
                                Artifactory.overHttp(base, TOKEN), out, err, time -> {}),
                        out,
                        err)
                .copy(new Downloads.Image("the test image", reference));
    }

    private String errors() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    private Layout single() {
        final Layout layout = new Layout();
        layout.top = layout.image("{\"os\":\"linux\"}", "layer one", LAYER);
        return layout;
    }

    private static String manifestPath(String hex) {
        return API + NAME + "/manifests/sha256:" + hex;
    }

    // Prevents an image the mirror holds from being fetched and pushed again on every run.
    @Test
    void anImageAlreadyThereFetchesNothing() throws Exception {
        final Layout layout = single();
        manifests.put("sha256:" + layout.top, OCI_MANIFEST);

        final int code = copy(script(), layout.tar(false), layout.top);

        assertThat(code).as(errors()).isZero();
        assertThat(log)
                .as("one question, no upload")
                .containsExactly("HEAD " + manifestPath(layout.top));
        assertThat(marker()).as("the script was not run").doesNotExist();
    }

    // Prevents a registry from holding an index whose manifests or blobs are missing: the parts go
    // first, the index last, each with its own type.
    @Test
    void aWholeIndexOfTwoPlatformsIsPushedBlobsFirstAndTheIndexLast() throws Exception {
        final Layout layout = new Layout();
        final String amd64 = layout.image("{\"architecture\":\"amd64\"}", "layer amd64", LAYER);
        final String arm64 = layout.image("{\"architecture\":\"arm64\"}", "layer arm64", LAYER);
        layout.top = layout.index(amd64, arm64);

        final int code = copy(script(), layout.tar(true), layout.top);

        assertThat(code).as(errors()).isZero();
        assertThat(blobs).as("two configs and two layers").hasSize(4);
        assertThat(manifests)
                .as("the manifests with their own types")
                .containsEntry("sha256:" + amd64, OCI_MANIFEST)
                .containsEntry("sha256:" + arm64, OCI_MANIFEST)
                .containsEntry("sha256:" + layout.top, OCI_INDEX);
        final List<String> puts = log.stream().filter(line -> line.startsWith("PUT ")).toList();
        assertThat(puts).as("four blobs, two children and the index").hasSize(7);
        assertThat(puts.subList(0, 4))
                .as("blobs first")
                .allMatch(put -> put.contains("/blobs/uploads/"));
        assertThat(puts.subList(4, 7))
                .containsExactly(
                        "PUT " + manifestPath(amd64),
                        "PUT " + manifestPath(arm64),
                        "PUT " + manifestPath(layout.top));
        assertThat(authorizations)
                .as("every call carried the token")
                .allMatch(("Bearer " + TOKEN)::equals);
    }

    // Prevents the token from reaching the script, which talks to the outside, and the mirror from
    // being the copy's own source.
    @Test
    void theScriptGetsNoTokenAnEmptyMirrorAndNoInput() throws Exception {
        final Layout layout = single();

        final int code = copy(script(), layout.tar(false), layout.top);

        assertThat(code).as(errors()).isZero();
        assertThat(Files.readAllLines(marker()))
                .as("what the script saw")
                .containsExactly("args=3", "mirror=[]", "token=[unset]", "stdin=1");
    }

    // Prevents bytes under a digest they do not have from being stored in the registry.
    @Test
    void aBlobWhoseBytesDoNotMatchItsNameUploadsNothing() throws Exception {
        final Layout layout = single();
        final String wrongName = sha("something else".getBytes(StandardCharsets.UTF_8));
        layout.files.put("blobs/sha256/" + wrongName, "not that".getBytes(StandardCharsets.UTF_8));

        final int code = copy(script(), layout.tar(false), layout.top);

        assertThat(code).isEqualTo(Stop.REFUSED);
        assertThat(errors())
                .contains("blob blobs/sha256/" + wrongName + " holds the bytes of sha256:");
        assertThat(log)
                .as("only the first question")
                .containsExactly("HEAD " + manifestPath(layout.top));
        assertThat(blobs).isEmpty();
    }

    // Prevents the token from being handed to a host that the registry's answer names.
    @Test
    void aLocationOnAnotherHostNeverSeesTheToken() throws Exception {
        final Layout layout = single();
        location =
                "http://localhost:" + elsewhere.getAddress().getPort() + "/v2/x/blobs/uploads/u1";

        final int code = copy(script(), layout.tar(false), layout.top);

        assertThat(code).isEqualTo(Stop.REFUSED);
        assertThat(elsewhereSaw).as("nothing reached the other host").isEmpty();
        assertThat(errors()).contains("Location on another host").doesNotContain(TOKEN);
    }

    // Prevents a refusal from being swallowed, or from carrying the secret into a log.
    @ParameterizedTest
    @ValueSource(ints = {401, 403})
    void aRefusalIsSaidWithTheServicesWordsAndWithoutTheToken(int status) throws Exception {
        final Layout layout = single();
        failMethod = "POST";
        failStatus = status;

        final int code = copy(script(), layout.tar(false), layout.top);

        assertThat(code).isEqualTo(Stop.REFUSED);
        assertThat(errors())
                .contains("HTTP " + status)
                .contains("policy says no, token *** is not allowed")
                .doesNotContain(TOKEN);
    }

    // Prevents a registry that fails for a moment from losing the image for the whole run.
    @Test
    void aServerErrorIsAskedAgainAndAGivenUpOneIsUnanswered() throws Exception {
        final Layout layout = single();
        failMethod = "POST";
        failStatus = 503;
        failTimes = 1;

        assertThat(copy(script(), layout.tar(false), layout.top)).as(errors()).isZero();
        assertThat(log.stream().filter(line -> line.startsWith("POST ")).count())
                .as("the upload was asked for twice, a blob each time")
                .isGreaterThan(2);

        log.clear();
        manifests.clear();
        blobs.clear();
        failTimes = -1;

        assertThat(copy(script(), layout.tar(false), layout.top)).isEqualTo(Stop.UNANSWERED);
        assertThat(errors()).contains("HTTP 503").contains("given up after");
    }

    // Prevents a file that leaves the layout, or a link, from being read as part of an image.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "../evil",
                "blobs/sha256/../../evil",
                "/etc/evil",
                "etc/evil",
                "blobs/sha256/not-a-digest"
            })
    void aNameThatIsNoPartOfTheLayoutIsRefused(String name) throws Exception {
        final Layout layout = single();
        layout.extra.add(Entry.file(name, "x".getBytes(StandardCharsets.UTF_8)));

        final int code = copy(script(), layout.tar(false), layout.top);

        assertThat(code).as(errors()).isEqualTo(Stop.REFUSED);
        assertThat(log)
                .as("nothing was pushed")
                .containsExactly("HEAD " + manifestPath(layout.top));
    }

    @Test
    void aLinkInTheArchiveIsRefused() throws Exception {
        final Layout layout = single();
        layout.extra.add(new Entry("blobs/sha256/" + "b".repeat(64), new byte[0], '2', false));

        final int code = copy(script(), layout.tar(false), layout.top);

        assertThat(code).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("not a regular file");
        assertThat(log).containsExactly("HEAD " + manifestPath(layout.top));
    }

    // Prevents a layer that may not be redistributed from being copied into the mirror.
    @Test
    void aForeignLayerIsRefusedByName() throws Exception {
        final Layout layout = new Layout();
        layout.top =
                layout.image(
                        "{}", "layer", "application/vnd.docker.image.rootfs.foreign.diff.tar.gzip");

        final int code = copy(script(), layout.tar(false), layout.top);

        assertThat(code).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("foreign");
        assertThat(blobs).isEmpty();
    }

    // Prevents a manifest of a kind the mirror cannot serve from being stored as if it were one.
    @Test
    void anUnknownManifestTypeIsRefused() throws Exception {
        final Layout layout = new Layout();
        layout.top =
                layout.json(
                        "{\"schemaVersion\":1,\"mediaType\":\"application/vnd.docker.distribution.manifest.v1+json\"}");

        final int code = copy(script(), layout.tar(false), layout.top);

        assertThat(code).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("manifest.v1+json").contains("not copied");
    }

    // Prevents a missing tool from being taken for an image that is simply not there.
    @Test
    void aMissingScriptOrAFailingOneIsUnanswered() throws Exception {
        final Layout layout = single();

        assertThat(copy(dir.resolve("nothing.sh"), layout.tar(false), layout.top))
                .isEqualTo(Stop.UNANSWERED);
        assertThat(errors()).contains("nothing.sh is not there");

        assertThat(
                        copy(
                                script("echo 'skopeo is not installed' >&2\nexit 1\n"),
                                layout.tar(false),
                                layout.top))
                .isEqualTo(Stop.UNANSWERED);
        assertThat(errors()).contains("ended with 1").contains("skopeo is not installed");
    }

    /** Prevents an interrupted fetch from leaving children writing into a removed folder. */
    @Test
    void aFetchThatIsInterruptedLeavesNoProcessOfTheScriptBehind() throws Exception {
        final Layout layout = single();
        final Path pid = dir.resolve("child.pid");
        final Path shellPid = dir.resolve("shell.pid");
        final List<ProcessHandle> processes = new ArrayList<>();
        final Path script =
                script(
                        """
                        pid="${BASH_SOURCE[0]%/*}/child.pid"
                        echo $$ > "${BASH_SOURCE[0]%/*}/shell.pid"
                        setsid sleep 300 &
                        echo $! > "$pid.part"
                        mv "$pid.part" "$pid"
                        sleep 300
                        """);
        final java.util.concurrent.atomic.AtomicInteger code =
                new java.util.concurrent.atomic.AtomicInteger(-1);
        final Thread runner =
                new Thread(
                        () -> {
                            try {
                                code.set(copy(script, layout.tar(false), layout.top));
                            } catch (IOException ex) {
                                throw new java.io.UncheckedIOException(ex);
                            }
                        });
        runner.start();
        final long until = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        try {
            final ProcessHandle shell = startedChild(shellPid);
            processes.add(shell);
            final ProcessHandle child = startedChild(pid);
            processes.add(child);
            final long ready = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            final List<ProcessHandle> sleeps = new ArrayList<>();
            while (sleeps.size() < 2 && System.nanoTime() < ready) {
                sleeps.clear();
                for (final ProcessHandle descendant : shell.descendants().toList()) {
                    processes.add(descendant);
                    if (commandName(descendant.pid()).equals("sleep")) {
                        sleeps.add(descendant);
                    }
                }
                if (sleeps.size() < 2) {
                    Thread.sleep(50);
                }
            }
            processes.addAll(shell.descendants().toList());
            assertThat(sleeps)
                    .as("the shell has both its detached and foreground sleep")
                    .hasSize(2);
            assertThat(gone(child.pid()))
                    .as("the script's child is still running before interruption")
                    .isFalse();
            runner.interrupt();
            awaitRunner(runner, until);

            assertThat(code.get())
                    .as("the interrupted fetch could not answer")
                    .isEqualTo(Stop.UNANSWERED);
            for (final ProcessHandle process : processes) {
                awaitGone(process.pid());
            }
        } finally {
            runner.interrupt();
            try {
                while (runner.isAlive() && System.nanoTime() < until) {
                    runner.join(50);
                }
            } finally {
                for (final Path published : List.of(shellPid, pid)) {
                    if (Files.exists(published)) {
                        ProcessHandle.of(Long.parseLong(Files.readString(published).strip()))
                                .ifPresent(processes::add);
                    }
                }
                destroyProcesses(processes);
            }
        }
    }

    /** Prevents the termination check from accepting a child that still runs. */
    @Test
    void aRunningChildFailsTheBoundedGoneCheck() throws Exception {
        final Process child = new ProcessBuilder("sleep", "300").start();
        try {
            assertThat(gone(child.pid())).as("a live sleep is not gone").isFalse();
            final long start = System.nanoTime();
            assertThatThrownBy(() -> awaitGone(child.pid()))
                    .as("waiting for a running child must fail")
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("the child of the script no longer runs");
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .as("the five-second wait fails within its bound plus scheduling slack")
                    .isLessThan(Duration.ofSeconds(10));
            assertThat(child.isAlive()).as("the check did not end the child").isTrue();
        } finally {
            destroyProcesses(List.of(child.toHandle()));
            child.waitFor();
        }
    }

    /** Prevents stop from returning while a live detached descendant can still write. */
    @Test
    void stopKillsAndWaitsForARunningChild() throws Exception {
        final Path pid = dir.resolve("running.pid");
        final Path script =
                script(
                        """
                        pid="${BASH_SOURCE[0]%/*}/running.pid"
                        setsid sleep 300 &
                        echo $! > "$pid.part"
                        mv "$pid.part" "$pid"
                        exec sleep 300
                        """);
        final Process parent = new ProcessBuilder("bash", script.toString()).start();
        final List<ProcessHandle> processes = new ArrayList<>();
        processes.add(parent.toHandle());
        try {
            final ProcessHandle child = startedChild(pid);
            processes.add(child);
            assertThat(parent.descendants().map(ProcessHandle::pid).toList())
                    .as("stop will find the running child")
                    .contains(child.pid());
            assertThat(RegistryMirror.ended(child))
                    .as("stop must not count a running child as ended")
                    .isFalse();
            assertThat(gone(child.pid())).as("the child runs before stop").isFalse();

            final var stop = RegistryMirror.class.getDeclaredMethod("stop", Process.class);
            stop.setAccessible(true);
            stop.invoke(null, parent);

            assertThat(gone(child.pid())).as("stop waited until the child no longer runs").isTrue();
            assertThat(parent.isAlive()).as("stop ended the parent too").isFalse();
        } finally {
            destroyProcesses(processes);
            parent.waitFor();
        }
    }

    /** Prevents parentheses in a live command name from being mistaken for zombie state. */
    @Test
    void aCommandNameContainingZombieStateStillRuns() throws Exception {
        final Path sleep = dir.resolve("sleep) Z (");
        final Process probe = new ProcessBuilder("sleep", "300").start();
        try {
            Files.copy(Path.of("/proc", Long.toString(probe.pid()), "exe"), sleep);
        } finally {
            destroyProcesses(List.of(probe.toHandle()));
            probe.waitFor();
        }
        assertThat(sleep.toFile().setExecutable(true))
                .as("the copied sleep binary is executable")
                .isTrue();
        final Process child = new ProcessBuilder(sleep.toString(), "300").start();
        try {
            assertThat(commandName(child.pid()))
                    .as("the live fixture's command name contains a false zombie field")
                    .isEqualTo("sleep) Z (");
            assertThat(gone(child.pid())).as("the command is running, not a zombie").isFalse();
            assertThat(RegistryMirror.ended(child.toHandle()))
                    .as("stop reads the state after the last closing parenthesis")
                    .isFalse();
        } finally {
            destroyProcesses(List.of(child.toHandle()));
            child.waitFor();
        }
    }

    /** Prevents each dead descendant from consuming the full stop timeout. */
    @Test
    void stopDoesNotWaitOutAZombieChild() throws Exception {
        final Path pid = dir.resolve("zombie.pid");
        final Path script =
                script(
                        """
                        pid="${BASH_SOURCE[0]%/*}/zombie.pid"
                        setsid sleep 300 &
                        echo $! > "$pid.part"
                        mv "$pid.part" "$pid"
                        exec sleep 300
                        """);
        final Process parent = new ProcessBuilder("bash", script.toString()).start();
        try {
            final ProcessHandle child = startedChild(pid);
            try {
                final long ready = System.nanoTime() + Duration.ofSeconds(20).toNanos();
                while (!commandName(parent.pid()).equals("sleep") && System.nanoTime() < ready) {
                    Thread.sleep(50);
                }
                assertThat(commandName(parent.pid()))
                        .as("the parent is sleep, which does not reap children")
                        .isEqualTo("sleep");
                assertThat(parent.descendants().map(ProcessHandle::pid).toList())
                        .as("stop will find the child under its parent")
                        .contains(child.pid());
                assertThat(gone(child.pid()))
                        .as("a running child is not counted as gone")
                        .isFalse();
                assertThat(child.destroyForcibly())
                        .as("the child was sent a forced termination")
                        .isTrue();
                final long zombie = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                while (!state(child.pid()).startsWith("Z ") && System.nanoTime() < zombie) {
                    Thread.sleep(50);
                }
                assertThat(state(child.pid()))
                        .as("the child is a zombie before stop begins")
                        .startsWith("Z ");

                final var stop = RegistryMirror.class.getDeclaredMethod("stop", Process.class);
                stop.setAccessible(true);
                final long start = System.nanoTime();
                stop.invoke(null, parent);
                final Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

                assertThat(elapsed)
                        .as("stop does not wait for a dead child to be reaped")
                        .isLessThan(Duration.ofSeconds(5));
                assertThat(gone(child.pid())).as("the child can no longer run").isTrue();
                assertThat(parent.isAlive()).as("stop ended the parent too").isFalse();
            } finally {
                destroyProcesses(List.of(child));
            }
        } finally {
            destroyProcesses(List.of(parent.toHandle()));
            parent.waitFor();
        }
    }

    /** Reads the kernel command name even when an executable is a multi-call binary. */
    private static String commandName(long pid) throws IOException {
        try {
            return Files.readString(Path.of("/proc", Long.toString(pid), "comm")).strip();
        } catch (NoSuchFileException ex) {
            return "";
        }
    }

    /** Cleans up captured processes and their descendants without assertions. */
    private static void destroyProcesses(List<ProcessHandle> processes) throws IOException {
        final List<ProcessHandle> all = new ArrayList<>(processes);
        for (final ProcessHandle process : processes) {
            all.addAll(process.descendants().toList());
        }
        all.forEach(ProcessHandle::destroyForcibly);
        // Bounded, so a cleanup never hangs a run; a process still standing then is the test's
        // failure to show.
        final long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        boolean interrupted = false;
        try {
            for (final ProcessHandle process : all) {
                while (!gone(process.pid()) && System.nanoTime() < until) {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException ex) {
                        interrupted = true;
                    }
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Reads the complete pid after the script has published it. */
    private static ProcessHandle startedChild(Path pid) throws IOException, InterruptedException {
        final long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while ((!Files.exists(pid) || Files.readString(pid).isBlank())
                && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        assertThat(pid).as("the script started its child").exists();
        return ProcessHandle.of(Long.parseLong(Files.readString(pid).strip())).orElseThrow();
    }

    /** Bounds a thread wait and reports where the thread is stuck if it does not finish. */
    private static void awaitRunner(Thread runner, long until) throws InterruptedException {
        while (runner.isAlive() && System.nanoTime() < until) {
            runner.join(50);
        }
        assertThat(runner.isAlive())
                .as(
                        "the fetch thread ended; its remaining stack is %s",
                        Arrays.toString(runner.getStackTrace()))
                .isFalse();
    }

    /** Waits for termination without depending on the host's orphan reaper. */
    private static void awaitGone(long pid) throws IOException, InterruptedException {
        final long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!gone(pid) && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        assertThat(gone(pid)).as("the child of the script no longer runs").isTrue();
    }

    /** Counts a missing process or a zombie as dead, but never a running child. */
    private static boolean gone(long pid) throws IOException {
        if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
            return true;
        }
        final String state = state(pid);
        return state.isEmpty() || state.startsWith("Z ");
    }

    /** Reads the state after the last parenthesis because the command name may contain one. */
    private static String state(long pid) throws IOException {
        try {
            final String stat =
                    Files.readString(
                            Path.of("/proc", Long.toString(pid), "stat"),
                            StandardCharsets.ISO_8859_1);
            return stat.substring(stat.lastIndexOf(')') + 1).stripLeading();
        } catch (NoSuchFileException ex) {
            return "";
        }
    }

    // Prevents a reference without a registry host, or with a tag no registry takes, from being
    // fetched and reported as an outage: it is the pin that is wrong.
    @Test
    void aReferenceWithoutARegistryHostOrWithABadTagIsRefusedBeforeAnythingRuns() throws Exception {
        final Layout layout = single();
        final String hex = layout.top;

        assertThat(copyOf(script(), layout.tar(false), "library/ubuntu:24.04@sha256:" + hex))
                .isEqualTo(Stop.REFUSED);
        assertThat(copyOf(script(), layout.tar(false), NAME + ":.bad@sha256:" + hex))
                .isEqualTo(Stop.REFUSED);

        assertThat(log).as("the registry was never asked").isEmpty();
        assertThat(marker()).as("the script was never run").doesNotExist();
    }

    // Prevents a 200 without the digest header, which a proxy or an error page can send, from
    // passing as the image being there.
    @Test
    void aManifestAnswerWithoutADigestHeaderIsNotTakenAsPresent() throws Exception {
        final Layout layout = single();
        manifests.put("sha256:" + layout.top, OCI_MANIFEST);
        withoutDigestHeader = true;

        final int code = copy(script(), layout.tar(false), layout.top);

        assertThat(code).as(errors()).isZero();
        assertThat(marker()).as("the image was fetched again").exists();
    }

    // Prevents a Location with a fragment from swallowing the digest query, which would leave the
    // upload without its digest.
    @Test
    void aLocationWithAFragmentStillCarriesTheDigest() throws Exception {
        final Layout layout = single();
        location = API + NAME + "/blobs/uploads/u1#part";

        final int code = copy(script(), layout.tar(false), layout.top);

        assertThat(code).as(errors()).isZero();
        assertThat(blobs).as("both blobs arrived under their digests").hasSize(2);
    }

    // Prevents the token or a blob from going to an address of the platform that is not the
    // mirror's
    // own repository.
    @Test
    void aLocationOutsideTheRepositoryNeverSeesTheToken() throws Exception {
        for (final String path :
                List.of(
                        "/v2/other/blobs/uploads/u1",
                        "/artifactory/api/docker/other/v2/" + NAME + "/blobs/uploads/u1",
                        API + NAME + "/blobs/uploads/../../../../../x",
                        "/artifactory/other/u1")) {
            log.clear();
            location = path;

            final int code = copy(script(), single().tar(false), single().top);

            assertThat(code).as(path).isEqualTo(Stop.REFUSED);
            assertThat(log)
                    .as(path)
                    .noneMatch(call -> call.startsWith("PATCH ") || call.startsWith("PUT "));
        }
    }
}
