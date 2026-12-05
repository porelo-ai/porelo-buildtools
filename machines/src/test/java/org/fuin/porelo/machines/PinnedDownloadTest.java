package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link PinnedDownload}: what a download asks again for and what it does not, its
 * limits, and where the job's token goes and where it never does.
 */
class PinnedDownloadTest {

    @Tag("integration")
    @Test
    void takesA5xxAsUnavailableAlsoBehindARedirect() throws IOException {
        final HttpServer server = server();
        server.createContext(
                "/redirect",
                exchange -> {
                    exchange.getResponseHeaders().add("Location", "/gateway");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.createContext("/gateway", exchange -> answer(exchange, 504));
        server.start();
        try {
            assertThatThrownBy(() -> fetch(server, "/redirect", new ByteArrayOutputStream()))
                    .isInstanceOf(PinnedDownload.Unavailable.class)
                    .hasMessageContaining("HTTP 504");
        } finally {
            server.stop(0);
        }
    }

    @Tag("integration")
    @Test
    void takesA404AsRefused() throws IOException {
        final HttpServer server = server();
        server.createContext("/gone", exchange -> answer(exchange, 404));
        server.start();
        try {
            assertThatThrownBy(() -> fetch(server, "/gone", new ByteArrayOutputStream()))
                    .isInstanceOf(IOException.class)
                    .isNotInstanceOf(PinnedDownload.Unavailable.class)
                    .hasMessageContaining("HTTP 404");
        } finally {
            server.stop(0);
        }
    }

    @Tag("integration")
    @Test
    void takesAnAnswerBeyondThe5xxAsRefused() throws IOException {
        final HttpServer server = server();
        server.createContext("/odd", exchange -> answer(exchange, 600));
        server.start();
        try {
            assertThatThrownBy(() -> fetch(server, "/odd", new ByteArrayOutputStream()))
                    .isInstanceOf(IOException.class)
                    .isNotInstanceOf(PinnedDownload.Unavailable.class)
                    .hasMessageContaining("HTTP 600");
        } finally {
            server.stop(0);
        }
    }

    @Tag("integration")
    @Test
    void takesARefusedConnectionAsUnavailable() throws IOException {
        final int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }

        assertThatThrownBy(
                        () ->
                                PinnedDownload.fetch(
                                        HttpClient.newHttpClient(),
                                        URI.create("http://127.0.0.1:" + port + "/"),
                                        new ByteArrayOutputStream()))
                .isInstanceOf(PinnedDownload.Unavailable.class);
    }

    private static final PinnedDownload.Limits SHORT =
            new PinnedDownload.Limits(Duration.ofSeconds(20), 1024, Duration.ofSeconds(1));

    // Prevents a host that accepts and never answers, or stops in the middle, from holding an
    // attempt until the job's timeout.
    @Tag("integration")
    @Test
    void endsATransferThatStalls() throws IOException {
        final HttpServer server = server();
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/never", exchange -> await(done));
        server.createContext(
                "/half",
                exchange -> {
                    exchange.sendResponseHeaders(200, 100_000);
                    exchange.getResponseBody().write(new byte[4096]);
                    exchange.getResponseBody().flush();
                    await(done);
                });
        server.start();
        try {
            for (final String path : List.of("/never", "/half")) {
                final long start = System.nanoTime();
                assertThatThrownBy(() -> limited(server, path, SHORT))
                        .as(path)
                        .isInstanceOf(PinnedDownload.Unavailable.class);
                assertThat(Duration.ofNanos(System.nanoTime() - start))
                        .as(path)
                        .isLessThan(Duration.ofSeconds(10));
            }
        } finally {
            done.countDown();
            server.stop(0);
        }
    }

    // Prevents a host that trickles just fast enough from holding an attempt past its end.
    @Tag("integration")
    @Test
    void endsATransferThatTakesLongerThanAnAttempt() throws IOException {
        final HttpServer server = server();
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        server.createContext(
                "/trickle",
                exchange -> {
                    exchange.sendResponseHeaders(200, 0);
                    try {
                        while (!done.await(20, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                            exchange.getResponseBody().write(new byte[1024]);
                            exchange.getResponseBody().flush();
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                });
        server.start();
        try {
            assertThatThrownBy(
                            () ->
                                    limited(
                                            server,
                                            "/trickle",
                                            new PinnedDownload.Limits(
                                                    Duration.ofSeconds(3),
                                                    1024,
                                                    Duration.ofSeconds(1))))
                    .isInstanceOf(PinnedDownload.Unavailable.class)
                    .hasMessageContaining("took longer than 3 s");
        } finally {
            done.countDown();
            server.stop(0);
        }
    }

    private static void limited(HttpServer server, String path, PinnedDownload.Limits limits)
            throws IOException {
        PinnedDownload.fetch(
                PinnedDownload.client(),
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path),
                null,
                new ByteArrayOutputStream(),
                limits);
    }

    private static void await(java.util.concurrent.CountDownLatch done) {
        try {
            done.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Tag("integration")
    @Test
    void takesABodyThatBreaksOffAsUnavailable() throws IOException {
        final HttpServer server = server();
        server.createContext(
                "/short",
                exchange -> {
                    exchange.sendResponseHeaders(200, 1000);
                    exchange.getResponseBody().write(new byte[10]);
                    exchange.getResponseBody().flush();
                    exchange.close();
                });
        server.start();
        try {
            assertThatThrownBy(() -> fetch(server, "/short", new ByteArrayOutputStream()))
                    .isInstanceOf(PinnedDownload.Unavailable.class);
        } finally {
            server.stop(0);
        }
    }

    @Tag("integration")
    @Test
    void takesAWriteThatFailsAsNothingToTryAgain() throws IOException {
        final HttpServer server = server();
        server.createContext(
                "/whole",
                exchange -> {
                    exchange.sendResponseHeaders(200, 10);
                    exchange.getResponseBody().write(new byte[10]);
                    exchange.close();
                });
        server.start();
        try {
            assertThatThrownBy(
                            () ->
                                    fetch(
                                            server,
                                            "/whole",
                                            new OutputStream() {
                                                @Override
                                                public void write(int value) throws IOException {
                                                    throw new IOException("disk full");
                                                }
                                            }))
                    .isInstanceOf(IOException.class)
                    .isNotInstanceOf(PinnedDownload.Unavailable.class)
                    .hasMessageContaining("disk full");
        } finally {
            server.stop(0);
        }
    }

    @Tag("integration")
    @Test
    void writesWhatTheServerAnswers() throws IOException {
        final HttpServer server = server();
        server.createContext(
                "/whole",
                exchange -> {
                    exchange.sendResponseHeaders(200, 3);
                    exchange.getResponseBody().write(new byte[] {1, 2, 3});
                    exchange.close();
                });
        server.start();
        try {
            final ByteArrayOutputStream into = new ByteArrayOutputStream();
            fetch(server, "/whole", into);
            assertThat(into.toByteArray()).containsExactly(1, 2, 3);
        } finally {
            server.stop(0);
        }
    }

    @Tag("integration")
    @Test
    void sendsTheTokenToItsOriginAndNeverAlongARedirect() throws IOException {
        final HttpServer github = server();
        final HttpServer elsewhere = server();
        final List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        github.createContext(
                "/asked",
                exchange -> {
                    seen.add("asked " + authorization(exchange));
                    redirect(exchange, "/again");
                });
        github.createContext(
                "/again",
                exchange -> {
                    seen.add("again " + authorization(exchange));
                    redirect(exchange, origin(elsewhere) + "/signed");
                });
        elsewhere.createContext(
                "/signed",
                exchange -> {
                    seen.add("signed " + authorization(exchange));
                    final byte[] body = "archive".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        github.start();
        elsewhere.start();
        try {
            final ByteArrayOutputStream into = new ByteArrayOutputStream();
            PinnedDownload.fetch(
                    noRedirects(),
                    URI.create(origin(github) + "/asked"),
                    new PinnedDownload.Credential(URI.create(origin(github)), TOKEN),
                    into);

            assertThat(into.toString(StandardCharsets.UTF_8))
                    .as("the archive")
                    .isEqualTo("archive");
            assertThat(seen)
                    .as(
                            "the token with the address asked for; not along a redirect, not even back to its own origin")
                    .containsExactly("asked Bearer " + TOKEN, "again none", "signed none");
        } finally {
            github.stop(0);
            elsewhere.stop(0);
        }
    }

    @Tag("integration")
    @Test
    void sendsTheTokenNowhereButItsOrigin() throws IOException {
        final HttpServer github = server();
        final HttpServer elsewhere = server();
        final List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        elsewhere.createContext(
                "/archive",
                exchange -> {
                    seen.add(authorization(exchange));
                    answer(exchange, 200);
                });
        elsewhere.start();
        try {
            PinnedDownload.fetch(
                    noRedirects(),
                    URI.create(origin(elsewhere) + "/archive"),
                    new PinnedDownload.Credential(URI.create(origin(github)), TOKEN),
                    new ByteArrayOutputStream());

            assertThat(seen).as("another port is another origin").containsExactly("none");
        } finally {
            elsewhere.stop(0);
        }
    }

    @Tag("integration")
    @Test
    void takesA401OrA403AsRefusedNotUnavailable() throws IOException {
        for (final int status : new int[] {401, 403}) {
            final HttpServer server = server();
            server.createContext("/refused", exchange -> answer(exchange, status));
            server.start();
            try {
                assertThatThrownBy(
                                () ->
                                        PinnedDownload.fetch(
                                                noRedirects(),
                                                URI.create(origin(server) + "/refused"),
                                                new PinnedDownload.Credential(
                                                        URI.create(origin(server)), TOKEN),
                                                new ByteArrayOutputStream()))
                        .as("HTTP " + status + " is not asked again")
                        .isInstanceOf(IOException.class)
                        .isNotInstanceOf(PinnedDownload.Unavailable.class)
                        .hasMessageContaining("HTTP " + status)
                        .hasMessageNotContaining(TOKEN);
            } finally {
                server.stop(0);
            }
        }
    }

    @Tag("integration")
    @Test
    void followsNoEndlessRedirects() throws IOException {
        final HttpServer server = server();
        server.createContext("/loop", exchange -> redirect(exchange, "/loop"));
        server.start();
        try {
            assertThatThrownBy(
                            () ->
                                    PinnedDownload.fetch(
                                            noRedirects(),
                                            URI.create(origin(server) + "/loop"),
                                            null,
                                            new ByteArrayOutputStream()))
                    .hasMessageContaining("redirected more than 10 times");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void takesTheJobsTokenOnlyOnGithubAndOnlyOfATokensForm() {
        final Map<String, String> github =
                Map.of(
                        "GITHUB_SERVER_URL",
                        "https://github.com",
                        PinnedDownload.TOKEN_VARIABLE,
                        TOKEN);

        assertThat(PinnedDownload.githubToken(github))
                .as("on github.com")
                .isEqualTo(new PinnedDownload.Credential(URI.create("https://github.com"), TOKEN));
        assertThat(
                        PinnedDownload.githubToken(
                                Map.of(
                                        "GITHUB_SERVER_URL",
                                        "http://127.0.0.1:3000",
                                        PinnedDownload.TOKEN_VARIABLE,
                                        TOKEN)))
                .as("a host's forge: its token is not GitHub's")
                .isNull();
        assertThat(PinnedDownload.githubToken(Map.of(PinnedDownload.TOKEN_VARIABLE, TOKEN)))
                .as("no server named")
                .isNull();
        assertThat(
                        PinnedDownload.githubToken(
                                Map.of(
                                        "GITHUB_SERVER_URL",
                                        "https://github.com/",
                                        PinnedDownload.TOKEN_VARIABLE,
                                        TOKEN)))
                .as("exactly https://github.com")
                .isNull();
        assertThat(
                        PinnedDownload.githubToken(
                                Map.of(
                                        "GITHUB_SERVER_URL",
                                        "https://github.com",
                                        PinnedDownload.TOKEN_VARIABLE,
                                        "abc\r\nX-Injected: 1")))
                .as("not of a token's form")
                .isNull();
        assertThat(PinnedDownload.githubToken(Map.of("GITHUB_SERVER_URL", "https://github.com")))
                .as("no token given")
                .isNull();
        assertThat(String.valueOf(PinnedDownload.githubToken(github)))
                .as("never told")
                .doesNotContain(TOKEN);
    }

    @Test
    void sendsTheTokenToGithubComAloneByItsWholeOrigin() {
        assertThat(
                        new PinnedDownload.Credential(URI.create("https://github.com"), TOKEN)
                                .isFor(
                                        URI.create(
                                                "https://github.com/graalvm/releases/download/x.tar.gz")))
                .as("github.com's release download")
                .isTrue();
        assertThat(
                        new PinnedDownload.Credential(URI.create("https://github.com"), TOKEN)
                                .isFor(URI.create("https://github.com.evil.example/x.tar.gz")))
                .as("a host that only begins like it")
                .isFalse();
        assertThat(
                        new PinnedDownload.Credential(URI.create("https://github.com"), TOKEN)
                                .isFor(URI.create("http://github.com/x.tar.gz")))
                .as("not over http")
                .isFalse();
        assertThat(
                        new PinnedDownload.Credential(URI.create("https://github.com"), TOKEN)
                                .isFor(URI.create("https://api.github.com/x")))
                .as("not another host of GitHub's")
                .isFalse();
    }

    @Tag("integration")
    @Test
    void namesWhereARedirectLedByItsHostAloneNeverItsSignature() throws IOException {
        final HttpServer github = server();
        final HttpServer signed = server();
        github.createContext(
                "/asked",
                exchange -> redirect(exchange, origin(signed) + "/object?X-Amz-Signature=s3cret"));
        signed.createContext("/object", exchange -> answer(exchange, 504));
        github.start();
        signed.start();
        try {
            assertThatThrownBy(
                            () ->
                                    PinnedDownload.fetch(
                                            noRedirects(),
                                            URI.create(origin(github) + "/asked"),
                                            null,
                                            new ByteArrayOutputStream()))
                    .isInstanceOf(PinnedDownload.Unavailable.class)
                    .hasMessageContaining(
                            origin(github) + "/asked (redirected to " + origin(signed) + ")")
                    .hasMessageNotContaining("s3cret");
        } finally {
            github.stop(0);
            signed.stop(0);
        }
    }

    @Tag("integration")
    @Test
    void followsTenRedirectsAndNoMore() throws IOException {
        final HttpServer server = server();
        server.createContext(
                "/r",
                exchange -> {
                    final int left = Integer.parseInt(exchange.getRequestURI().getQuery());
                    if (left == 0) {
                        answer(exchange, 200);
                    } else {
                        redirect(exchange, "/r?" + (left - 1));
                    }
                });
        server.start();
        try {
            PinnedDownload.fetch(
                    noRedirects(),
                    URI.create(origin(server) + "/r?10"),
                    null,
                    new ByteArrayOutputStream());
            assertThatThrownBy(
                            () ->
                                    PinnedDownload.fetch(
                                            noRedirects(),
                                            URI.create(origin(server) + "/r?11"),
                                            null,
                                            new ByteArrayOutputStream()))
                    .hasMessageContaining("redirected more than 10 times");
        } finally {
            server.stop(0);
        }
    }

    @Tag("integration")
    @Test
    void followsARedirectOnlyToAnAddressOverHttpsOnceOnHttps() throws IOException {
        final URI https = URI.create("https://github.com/x");

        assertThat(PinnedDownload.redirected(https, "HTTPS://objects.example/y", "x"))
                .as("a scheme in capitals is the same")
                .hasHost("objects.example");
        assertThat(PinnedDownload.redirected(https, "/y", "x"))
                .as("relative")
                .hasToString("https://github.com/y");
        assertThatThrownBy(() -> PinnedDownload.redirected(https, "http://objects.example/y", "x"))
                .as("from https to http")
                .hasMessageContaining("not https");
        assertThatThrownBy(() -> PinnedDownload.redirected(https, "ftp://objects.example/y", "x"))
                .hasMessageContaining("not https");
        assertThatThrownBy(() -> PinnedDownload.redirected(https, "https://a b/ y", "x"))
                .as("no address")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("redirected to an address that is none");
        assertThatThrownBy(() -> PinnedDownload.redirected(https, "https:///path", "x"))
                .as("no host")
                .isInstanceOf(IOException.class);
    }

    @Test
    void theDownloadsClientFollowsNoRedirectItself() {
        assertThat(PinnedDownload.client().followRedirects())
                .as("a client that follows would take the token along a same-origin redirect")
                .isEqualTo(HttpClient.Redirect.NEVER);
    }

    @Test
    void takesNoTokenOfAnotherFormHoweverLong() {
        for (final String wrong :
                List.of(
                        "ghs_" + "A".repeat(30) + "\"",
                        "ghs_" + "A".repeat(30) + "\nurl = https://evil.example",
                        "ghs_" + "A".repeat(30) + " x",
                        "A".repeat(256))) {
            assertThat(
                            PinnedDownload.githubToken(
                                    Map.of(
                                            "GITHUB_SERVER_URL",
                                            "https://github.com",
                                            PinnedDownload.TOKEN_VARIABLE,
                                            wrong)))
                    .as(wrong)
                    .isNull();
        }
    }

    private static final String TOKEN = "ghs_" + "A".repeat(36);

    private static HttpClient noRedirects() {
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    }

    private static String origin(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static String authorization(com.sun.net.httpserver.HttpExchange exchange) {
        final String value = exchange.getRequestHeaders().getFirst("Authorization");
        return value == null ? "none" : value;
    }

    private static void redirect(com.sun.net.httpserver.HttpExchange exchange, String to)
            throws IOException {
        exchange.getResponseHeaders().add("Location", to);
        exchange.sendResponseHeaders(302, -1);
        exchange.close();
    }

    private static HttpServer server() throws IOException {
        return HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    private static void answer(com.sun.net.httpserver.HttpExchange exchange, int status)
            throws IOException {
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    private static void fetch(HttpServer server, String path, OutputStream into)
            throws IOException {
        PinnedDownload.fetch(
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build(),
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path),
                into);
    }

    // Prevents a host that sends one burst a minute from holding an attempt for its whole length.
    @Test
    void endsATransferOfSparseBursts() throws Exception {
        final java.util.concurrent.CountDownLatch closed =
                new java.util.concurrent.CountDownLatch(1);
        final java.io.InputStream body =
                new java.io.InputStream() {
                    @Override
                    public int read() {
                        return -1;
                    }

                    @Override
                    public void close() {
                        closed.countDown();
                    }
                };
        try (StallWatch watch =
                new StallWatch(
                        body,
                        new PinnedDownload.Limits(
                                java.time.Duration.ofSeconds(30),
                                1024,
                                java.time.Duration.ofSeconds(2)),
                        System.nanoTime())) {
            for (int i = 0; i < 6 && closed.getCount() > 0; i++) {
                watch.read(150);
                closed.await(1, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertThat(watch.ended())
                    .as("150 bytes once a second are no 1024 a second")
                    .contains("stalled");
        }
    }
}
