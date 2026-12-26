package org.fuin.porelo.release;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.fuin.porelo.pinned.PinnedRetry;

/** Where the commands read what a vendor or a repository has published. */
@FunctionalInterface
public interface Web {

    /**
     * Reads what is published at an address.
     *
     * @param address what to read
     * @param headers request headers, for example an authorization
     * @return its bytes, or empty when the address answers 404
     * @throws IOException when it could not be read, which is never the same as "not there"
     */
    Optional<byte[]> read(URI address, Map<String, String> headers) throws IOException;

    /**
     * Reads with no extra headers.
     *
     * @param address what to read
     * @return its bytes, or empty when the address answers 404
     * @throws IOException when it could not be read
     */
    default Optional<byte[]> read(URI address) throws IOException {
        return read(address, Map.of());
    }

    /**
     * Reads text with no extra headers.
     *
     * @param address what to read
     * @return its content as UTF-8, or empty when the address answers 404
     * @throws IOException when it could not be read
     */
    default Optional<String> text(URI address) throws IOException {
        return read(address).map(body -> new String(body, StandardCharsets.UTF_8));
    }

    /**
     * Reads into a file, which may be larger than memory holds. The readers over HTTP stream it;
     * this one, for a web held in memory, does not.
     *
     * @param address what to read
     * @param file where its bytes go; what is there is replaced
     * @return the SHA-256 of the bytes read, in lower-case hex, or empty when the address answers
     *     404
     * @throws IOException when it could not be read or written
     */
    default Optional<String> file(URI address, Path file) throws IOException {
        final Optional<byte[]> body = read(address);
        if (body.isEmpty()) {
            return Optional.empty();
        }
        try (FileBody written = new FileBody(file)) {
            written.accept(body);
            return Optional.of(written.digest());
        }
    }

    /**
     * Says why something failed: its message, or its kind when it has none.
     *
     * @param failure what was thrown
     * @return never null, so a caller neither prints "null" nor takes it for no failure
     */
    static String reason(Throwable failure) {
        return reasonOf(failure);
    }

    /**
     * Whether a request that failed before an answer may be answered next time: no connection, a
     * timeout, a connection broken off. Not a refused certificate, nor a local file that could not
     * be read, which asking again does not mend.
     *
     * @param failure what the client threw
     * @return whether to ask again
     */
    static boolean mayAnswerNextTime(java.io.IOException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.security.cert.CertificateException
                    || cause instanceof java.security.cert.CertPathValidatorException
                    || cause instanceof javax.net.ssl.SSLPeerUnverifiedException
                    || cause instanceof java.nio.file.FileSystemException
                    || cause instanceof java.io.FileNotFoundException
                    || cause instanceof java.io.UncheckedIOException) {
                return false;
            }
        }
        return true;
    }

    private static String reasonOf(Throwable failure) {
        final String message = failure.getMessage();
        return message == null ? failure.getClass().getSimpleName() : message;
    }

    /** How a wait between attempts is spent, and the clock the deadline is kept by. */
    interface Pause {

        /**
         * Waits.
         *
         * @param time how long
         * @throws InterruptedException if interrupted
         */
        void of(Duration time) throws InterruptedException;

        /**
         * The time now, on a clock that only counts up.
         *
         * @return a point on it; only the time between two counts
         */
        default Instant now() {
            return Instant.EPOCH.plusNanos(System.nanoTime());
        }
    }

    /**
     * Reads over HTTP, once.
     *
     * <p>Redirects are followed: Artifactory serves a small bill directly and offloads a large one
     * with a 302, so a reader that stops there gets an empty body for the packages with the most to
     * say.
     *
     * @return a reader that treats 404 as "not there", no answer and a 5xx as {@link Unanswered},
     *     and every other failure as unreadable
     */
    static Web overHttp() {
        // Measured on JDK 25: a redirect to another host drops Authorization, so a credential stays
        // where it was sent.
        return overHttp(
                HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .connectTimeout(Duration.ofSeconds(60))
                        .build());
    }

    /**
     * Reads over HTTP with the given client, once.
     *
     * @param client the client
     * @return the reader
     */
    static Web overHttp(HttpClient client) {
        return new Web() {
            @Override
            public Optional<byte[]> read(URI address, Map<String, String> headers)
                    throws IOException {
                return once(client, address, headers);
            }

            @Override
            public Optional<String> file(URI address, Path file) throws IOException {
                return onceInto(client, address, file);
            }
        };
    }

    /**
     * This reader, with what did not answer or answered a 5xx read again by the pinned rule's
     * pauses and deadline. Only for a command whose job allows the 15 minutes: each address read
     * may take them.
     *
     * @param pause how a wait is spent
     * @param say where an attempt that failed is told
     * @return the reader
     */
    default Web askedAgain(Pause pause, Consumer<String> say) {
        final Web once = this;
        return new Web() {
            @Override
            public Optional<byte[]> read(URI address, Map<String, String> headers)
                    throws IOException {
                return again(address, () -> once.read(address, headers), pause, say);
            }

            @Override
            public Optional<String> file(URI address, Path file) throws IOException {
                return again(address, () -> once.file(address, file), pause, say);
            }
        };
    }

    /** One attempt at an address. */
    @FunctionalInterface
    interface Attempt<T> {

        /**
         * Asks once.
         *
         * @return what it answered, or empty for a 404
         * @throws IOException when it could not be read
         */
        Optional<T> make() throws IOException;
    }

    private static <T> Optional<T> again(
            URI address, Attempt<T> once, Pause pause, Consumer<String> say) throws IOException {
        final Instant start = pause.now();
        for (int attempt = 1; ; attempt++) {
            try {
                return once.make();
            } catch (Unanswered ex) {
                final Duration elapsed = Duration.between(start, pause.now());
                final Optional<Duration> next = PinnedRetry.pauseAfter(attempt, elapsed);
                if (next.isEmpty()) {
                    throw new IOException(
                            ex.getMessage()
                                    + "; given up after "
                                    + attempt
                                    + " of at most "
                                    + PinnedRetry.attempts()
                                    + " attempts in "
                                    + Math.max(0, elapsed.toSeconds())
                                    + " s",
                            ex);
                }
                say.accept(
                        "::warning::"
                                + ex.getMessage()
                                + " on attempt "
                                + attempt
                                + " of "
                                + PinnedRetry.attempts()
                                + "; trying again in "
                                + next.get().toSeconds()
                                + " s");
                try {
                    pause.of(next.get());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted while reading " + address, interrupted);
                }
            }
        }
    }

    /** No answer, or a 5xx: worth reading again. */
    final class Unanswered extends IOException {

        @java.io.Serial private static final long serialVersionUID = 1L;

        Unanswered(String message, @org.jspecify.annotations.Nullable Throwable cause) {
            super(message, cause);
        }
    }

    private static Optional<byte[]> once(
            HttpClient client, URI address, Map<String, String> headers) throws IOException {
        final HttpRequest.Builder request =
                HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(60)).GET();
        headers.forEach(request::header);
        final HttpResponse<byte[]> response;
        try {
            response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while reading " + address, ex);
        } catch (IOException ex) {
            throw failed(address, ex);
        }
        return answered(address, response);
    }

    /** Streams an answer into a file, its digest taken as it passes. */
    private static Optional<String> onceInto(HttpClient client, URI address, Path file)
            throws IOException {
        final HttpRequest request =
                HttpRequest.newBuilder(address).timeout(PinnedRetry.STALL).GET().build();
        try (FileBody written = new FileBody(file)) {
            // Sent asynchronously, since a request's own timeout ends with the answer's headers and
            // a body that stalls would hang the job.
            final CompletableFuture<HttpResponse<String>> sending =
                    client.sendAsync(
                            request,
                            info ->
                                    info.statusCode() == 200
                                            ? HttpResponse.BodySubscribers.mapping(
                                                    HttpResponse.BodySubscribers
                                                            .ofByteArrayConsumer(written::accept),
                                                    read -> "")
                                            : HttpResponse.BodySubscribers.replacing(""));
            final HttpResponse<String> response;
            try {
                response = sending.get(PinnedRetry.ATTEMPT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                sending.cancel(true);
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while reading " + address, ex);
            } catch (TimeoutException ex) {
                sending.cancel(true);
                throw new Unanswered(
                        address
                                + ": not read whole within "
                                + PinnedRetry.ATTEMPT.toSeconds()
                                + " s",
                        ex);
            } catch (ExecutionException ex) {
                throw failed(
                        address,
                        ex.getCause() instanceof IOException cause
                                ? cause
                                : new IOException(ex.getCause()));
            }
            return answered(address, response).isEmpty()
                    ? Optional.empty()
                    : Optional.of(written.digest());
        }
    }

    /** A file as it is written, and the digest of what went into it. */
    final class FileBody implements AutoCloseable {

        private final Path file;

        private final OutputStream out;

        private final MessageDigest digest;

        private @org.jspecify.annotations.Nullable IOException failure;

        FileBody(Path file) throws IOException {
            this.file = file;
            this.out = Files.newOutputStream(file);
            try {
                this.digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException ex) {
                throw new IllegalStateException("every Java has SHA-256", ex);
            }
        }

        /**
         * Takes the next part; a failure is kept for {@link #digest}, since a client has no use for
         * it.
         */
        synchronized void accept(Optional<byte[]> part) {
            if (part.isEmpty() || failure != null) {
                return;
            }
            try {
                out.write(part.get());
                digest.update(part.get());
            } catch (IOException ex) {
                failure = ex;
            }
        }

        /** The digest of all that was written, once it is all there. */
        synchronized String digest() throws IOException {
            if (failure != null) {
                throw new IOException("cannot write " + file + ": " + reason(failure), failure);
            }
            return HexFormat.of().formatHex(digest.digest());
        }

        @Override
        public synchronized void close() throws IOException {
            out.close();
        }
    }

    private static IOException failed(URI address, IOException ex) {
        // The JDK names no address in a timeout, an unreachable network or a TLS failure, and
        // with no network at all its ConnectException has no message: name both, as an HTTP
        // status below is named.
        final String why = address + ": " + reason(ex);
        return mayAnswerNextTime(ex) ? new Unanswered(why, ex) : new IOException(why, ex);
    }

    private static <T> Optional<T> answered(URI address, HttpResponse<T> response)
            throws IOException {
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        if (response.statusCode() / 100 == 5) {
            throw new Unanswered(address + ": HTTP " + response.statusCode(), null);
        }
        if (response.statusCode() != 200) {
            throw new IOException(address + ": HTTP " + response.statusCode());
        }
        return Optional.of(response.body());
    }
}
