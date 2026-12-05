package org.fuin.porelo.machines;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.fuin.porelo.pinned.PinnedRetry;
import org.jspecify.annotations.Nullable;

/**
 * The client a pinned archive is downloaded with: HTTPS only, with limits on an attempt's time and
 * on a stalled transfer, and the job's token for github.com alone.
 *
 * <p>Redirects are followed here, not by the client, so the token never goes along to the signed
 * address a release download is sent on to, and never anywhere on a host's forge, whose token it
 * would be. A 5xx or a connection that failed or broke off is {@link Unavailable}, which asking
 * again may help; a 4xx, a 401 or 403 included, and a failed write are plain {@link IOException}s,
 * which asking again will not. Which attempts are repeated, and what the bytes are checked against,
 * {@link PinnedJdk} decides.
 */
final class PinnedDownload {

    /** The size of the buffer a body is read through. */
    private static final int BUFFER = 64 * 1024;

    private PinnedDownload() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * How long one attempt may take, and when its transfer counts as stalled.
     *
     * @param attempt how long the attempt may take at most
     * @param bytes the bytes a second below which the transfer is too slow
     * @param stall how long it may stay too slow, the wait for an answer included
     */
    record Limits(Duration attempt, int bytes, Duration stall) {

        /** The rule's. */
        static final Limits RULE =
                new Limits(PinnedRetry.ATTEMPT, PinnedRetry.STALL_BYTES, PinnedRetry.STALL);
    }

    /** The one origin the job's token is sent to. */
    static final URI GITHUB = URI.create("https://github.com");

    /** Where the token is named, set by the action only on github.com. */
    static final String TOKEN_VARIABLE = "PORELO_PINNED_GITHUB_TOKEN";

    /** How many redirects a download follows. */
    private static final int REDIRECTS = 10;

    /**
     * A token and the one origin it is sent to.
     *
     * @param origin scheme, host and port the token goes to, and nothing else
     * @param token the token, never told
     */
    record Credential(URI origin, String token) {

        @Override
        public String toString() {
            return "Credential[origin=" + origin + ", token=<hidden>]";
        }

        boolean isFor(URI address) {
            return origin.getScheme().equals(address.getScheme())
                    && origin.getHost().equalsIgnoreCase(String.valueOf(address.getHost()))
                    && port(origin) == port(address);
        }

        private static int port(URI address) {
            if (address.getPort() >= 0) {
                return address.getPort();
            }
            return "https".equals(address.getScheme()) ? 443 : 80;
        }
    }

    /**
     * The job's token for github.com, when the job runs on github.com and was given one.
     *
     * @param env the job's environment
     * @return the credential, or {@code null} on a host's forge, without a token, or with one not
     *     of a token's form
     */
    static @Nullable Credential githubToken(Map<String, String> env) {
        final String token = env.get(TOKEN_VARIABLE);
        if (!GITHUB.toString().equals(env.get("GITHUB_SERVER_URL"))
                || token == null
                || !token.matches("[A-Za-z0-9_]{20,255}")) {
            return null;
        }
        return new Credential(GITHUB, token);
    }

    /** Where an archive is fetched from. */
    interface Download {

        /**
         * Writes what an address serves into a stream.
         *
         * @param address where the archive is
         * @param into where its bytes go
         * @throws Unavailable if the server could not answer, and asking again may help
         * @throws IOException if it cannot be fetched completely, and asking again will not help
         */
        void to(URI address, OutputStream into) throws IOException;
    }

    /** A download that may answer next time: a 5xx, or a connection that failed or broke off. */
    static final class Unavailable extends IOException {

        private static final long serialVersionUID = 1L;

        Unavailable(String message) {
            super(message);
        }

        Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Fetches over HTTPS, following the redirect GitHub answers a release download with.
     *
     * @param credential the token for its one origin, or {@code null}
     * @return the download
     */
    static Download overHttps(@Nullable Credential credential) {
        final HttpClient http = client();
        return (address, into) -> {
            if (!"https".equals(address.getScheme())) {
                throw new IOException(
                        "refusing to fetch a JDK over " + address.getScheme() + ": " + address);
            }
            fetch(http, address, credential, into);
        };
    }

    /**
     * The client a download goes through: it follows no redirect itself, so {@link #fetch} decides
     * where the token goes.
     *
     * @return the client
     */
    static HttpClient client() {
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(30))
                .build();
    }

    /**
     * Where a redirect leads, refused when it is no address, not http(s), or leaves https.
     *
     * @param at the address that answered the redirect
     * @param location its {@code Location}
     * @param name how the download is named in a failure
     * @return the next address
     * @throws IOException when it is refused
     */
    static URI redirected(URI at, String location, String name) throws IOException {
        final URI next;
        try {
            next = at.resolve(location.strip());
        } catch (IllegalArgumentException ex) {
            throw new IOException(name + " redirected to an address that is none", ex);
        }
        if (next.getHost() == null
                || !("https".equalsIgnoreCase(next.getScheme())
                        || "http".equalsIgnoreCase(next.getScheme()))
                || ("https".equalsIgnoreCase(at.getScheme())
                        && !"https".equalsIgnoreCase(next.getScheme()))) {
            throw new IOException(name + " redirected to " + next.getScheme() + ", not https");
        }
        return next;
    }

    /**
     * Fetches an address once and tells what asking again may help with from what it will not.
     *
     * @param http the client
     * @param address where the archive is
     * @param into where its bytes go
     * @throws Unavailable if the server answered a 5xx, or the connection failed or broke off
     * @throws IOException if the server answered anything else but 200, or writing failed
     */
    static void fetch(HttpClient http, URI address, OutputStream into) throws IOException {
        fetch(http, address, null, into);
    }

    /**
     * Fetches an address once, following its redirects, with a token for its one origin.
     *
     * @param http the client, which follows no redirect itself
     * @param address where the archive is
     * @param credential the token and the one origin it goes to, or {@code null}
     * @param into where its bytes go
     * @throws Unavailable if the server answered a 5xx, or the connection failed or broke off
     * @throws IOException if the server answered anything else but 200, or writing failed
     */
    static void fetch(
            HttpClient http, URI address, @Nullable Credential credential, OutputStream into)
            throws IOException {
        fetch(http, address, credential, into, Limits.RULE);
    }

    /**
     * As {@link #fetch(HttpClient, URI, Credential, OutputStream)}, with limits of its own.
     *
     * @param http the client, which follows no redirect itself
     * @param address where the archive is
     * @param credential the token and the one origin it goes to, or {@code null}
     * @param into where its bytes go
     * @param limits when the attempt ends
     * @throws Unavailable if the server answered a 5xx, the connection failed or broke off, or a
     *     limit passed
     * @throws IOException if the server answered anything else but 200, or writing failed
     */
    static void fetch(
            HttpClient http,
            URI address,
            @Nullable Credential credential,
            OutputStream into,
            Limits limits)
            throws IOException {
        final long started = System.nanoTime();
        URI at = address;
        String name = address.toString();
        for (int hop = 0; ; hop++) {
            // The token goes with the address asked for, and never along a redirect, wherever it
            // leads.
            final HttpResponse<InputStream> response =
                    send(http, at, hop == 0 ? credential : null, name, limits, started);
            final int status = response.statusCode();
            final Optional<String> location = response.headers().firstValue("Location");
            if (isRedirect(status) && location.isPresent()) {
                response.body().close();
                if (hop >= REDIRECTS) {
                    throw new IOException(
                            address + " redirected more than " + REDIRECTS + " times");
                }
                final URI next = redirected(at, location.get(), name);
                at = next;
                // Where a release download is sent on carries its signature in the query: named by
                // its host alone.
                name =
                        address
                                + " (redirected to "
                                + next.getScheme()
                                + "://"
                                + next.getRawAuthority()
                                + ")";
                continue;
            }
            answered(name, response, into, limits, started);
            return;
        }
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static HttpResponse<InputStream> send(
            HttpClient http,
            URI address,
            @Nullable Credential credential,
            String name,
            Limits limits,
            long started)
            throws IOException {
        final Duration left = limits.attempt().minus(Duration.ofNanos(System.nanoTime() - started));
        if (!left.isPositive()) {
            throw new Unavailable(
                    name + " took longer than " + limits.attempt().toSeconds() + " s");
        }
        final HttpRequest.Builder request;
        try {
            // Until the answer's headers; the body is timed by its reading.
            request =
                    HttpRequest.newBuilder(address)
                            .timeout(left.compareTo(limits.stall()) < 0 ? left : limits.stall())
                            .GET();
        } catch (IllegalArgumentException ex) {
            throw new IOException(name + " is no address to fetch", ex);
        }
        if (credential != null && credential.isFor(address)) {
            request.header("Authorization", "Bearer " + credential.token());
        }
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while fetching " + name, ex);
        } catch (IOException ex) {
            throw new Unavailable(
                    name + " could not be reached: " + ex.getClass().getSimpleName(), ex);
        }
    }

    private static void answered(
            String address,
            HttpResponse<InputStream> response,
            OutputStream into,
            Limits limits,
            long started)
            throws IOException {
        try (InputStream body = response.body()) {
            final int status = response.statusCode();
            if (status >= 500 && status < 600) {
                throw new Unavailable(address + " answered HTTP " + status);
            }
            if (status != 200) {
                throw new IOException(address + " answered HTTP " + status);
            }
            copy(address, body, into, limits, started);
        }
    }

    // Not transferTo: a body that breaks off is worth another attempt, a disk that is full is not.
    private static void copy(
            String address, InputStream body, OutputStream into, Limits limits, long started)
            throws IOException {
        final byte[] buffer = new byte[BUFFER];
        try (StallWatch watch = new StallWatch(body, limits, started)) {
            while (true) {
                final int read;
                try {
                    read = body.read(buffer);
                } catch (IOException ex) {
                    final String ended = watch.ended();
                    throw new Unavailable(
                            address
                                    + (ended == null
                                            ? " broke off: " + ex.getClass().getSimpleName()
                                            : " " + ended),
                            ex);
                }
                final String ended = watch.ended();
                if (ended != null) {
                    throw new Unavailable(address + " " + ended);
                }
                if (read < 0) {
                    return;
                }
                watch.read(read);
                into.write(buffer, 0, read);
            }
        }
    }
}
