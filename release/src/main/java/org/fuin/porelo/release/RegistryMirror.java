package org.fuin.porelo.release;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Copies a pinned image into the organization's Artifactory repository {@code porelo-images} by the
 * Docker registry API, as {@code porelo-images/<registry>/<path>@sha256:<digest>}.
 *
 * <p>An image already there by its digest is left alone and nothing is fetched. Any other is
 * fetched by {@code porelo-image.sh fetch} as an OCI archive, which is read strictly ({@link
 * OciArchive}) and checked blob by blob before the first byte is sent; then the blobs go up, the
 * child manifests after them and the index last, so the registry never holds a manifest whose parts
 * are missing.
 *
 * <p>The token goes as a header to the platform's host alone: a redirect is never followed and an
 * upload address on another host is refused. What did not answer, or answered a 5xx, is asked again
 * by the pauses {@link ArtifactoryCommand#retried} keeps; a refusal is said with the service's own
 * words, bounded, and never with the token.
 */
final class RegistryMirror implements Downloads.ImageMirror {

    /** The Artifactory repository the images are kept in. */
    static final String REPOSITORY = "porelo-images";

    /** The image script's place under a repository's root. */
    static final Path SCRIPT = Path.of(".github", "actions", "porelo-fetch", "porelo-image.sh");

    private static final String TOKEN_VARIABLE = "JF_ACCESS_TOKEN";

    private static final int SAID = 400;

    private static final Duration FETCH_LIMIT = Duration.ofMinutes(35);

    private static final String MANIFEST_TYPES =
            "application/vnd.oci.image.index.v1+json, application/vnd.oci.image.manifest.v1+json,"
                    + " application/vnd.docker.distribution.manifest.list.v2+json,"
                    + " application/vnd.docker.distribution.manifest.v2+json";

    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:[._-]+[a-z0-9]+)*");

    private static final Pattern TAG = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");

    /** One upload's name: no slash, and no dots alone. */
    private static final Pattern UPLOAD = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]*");

    private static final Pattern REGISTRY = Pattern.compile("[a-z0-9]+(?:[.-][a-z0-9]+)*");

    /** What the registry answered, its body bounded. */
    private record Reply(int status, HttpHeaders headers, String words, URI address) {}

    private final URI base;

    private final String token;

    private final Path script;

    private final Map<String, String> env;

    private final @Nullable Path scratch;

    private final ArtifactoryCommand retries;

    private final PrintStream out;

    private final PrintStream err;

    private final HttpClient client =
            HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(60))
                    .build();

    /**
     * The mirror.
     *
     * @param base the platform's address, without a path; the only host the token goes to
     * @param token the access token
     * @param script {@code porelo-image.sh} of the repository whose pins are copied
     * @param env the environment the script gets, the token taken out of it
     * @param scratch where an image is unpacked, or {@code null} for the system's temporary folder
     * @param retries how a call is asked again
     * @param out where what was done goes
     * @param err where what failed goes
     */
    RegistryMirror(
            URI base,
            String token,
            Path script,
            Map<String, String> env,
            @Nullable Path scratch,
            ArtifactoryCommand retries,
            PrintStream out,
            PrintStream err) {
        this.base = base;
        this.token = token;
        this.script = script;
        this.env = env;
        this.scratch = scratch;
        this.retries = retries;
        this.out = out;
        this.err = err;
    }

    @Override
    public int copy(Downloads.Image image) {
        final Matcher parts =
                Pattern.compile("([^/@]+)/([^@]+)@sha256:([0-9a-f]{64})")
                        .matcher(image.reference());
        if (!parts.matches()) {
            err.println("::error::" + image.what() + ": " + image.reference() + " is no image");
            return Stop.REFUSED;
        }
        final String registry = parts.group(1);
        final String path = parts.group(2).replaceFirst("(?<=[^/]):[^/:]+$", "");
        final String hex = parts.group(3);
        final String tag = parts.group(2).substring(path.length());
        // A registry host has a dot, or the first word is a repository of Docker Hub, which the
        // image script refuses and the mirror has no path for; a tag is at most 128 of these.
        if (!REGISTRY.matcher(registry).matches()
                || !registry.contains(".")
                || !(tag.isEmpty() || TAG.matcher(tag.substring(1)).matches())
                || !Pattern.compile(NAME + "(?:/" + NAME + ")*").matcher(path).matches()) {
            err.println(
                    "::error::"
                            + image.what()
                            + ": "
                            + registry
                            + "/"
                            + path
                            + " has no repository name here");
            return Stop.REFUSED;
        }
        final String name = registry + "/" + path;
        final String shown = name + "@sha256:" + hex;
        Path work = null;
        try {
            if (there(name, "manifests/sha256:" + hex, "sha256:" + hex)) {
                out.println("  there " + shown);
                return 0;
            }
            work =
                    scratch == null
                            ? Files.createTempDirectory("porelo-image-")
                            : Files.createTempDirectory(scratch, "porelo-image-");
            final Path fetched = Files.createDirectory(work.resolve("fetched"));
            final Path blobs = Files.createDirectory(work.resolve("blobs"));
            fetch(image.reference(), fetched, work.resolve("fetch.log"));
            final OciArchive.Plan plan =
                    OciArchive.read(fetched.resolve(hex + ".tar"), blobs).plan(hex);
            for (final OciArchive.Blob blob : plan.blobs()) {
                blob(name, blob);
            }
            for (final OciArchive.Manifest manifest : plan.manifests()) {
                manifest(name, manifest);
            }
            out.println(
                    "  put   "
                            + shown
                            + " ("
                            + plan.blobs().size()
                            + " blobs, "
                            + plan.manifests().size()
                            + " manifests)");
            return 0;
        } catch (Stop stop) {
            err.println("::error::" + image.what() + ": " + clean(stop.getMessage()));
            return stop.code();
        } catch (Artifactory.Unanswered ex) {
            err.println("::error::" + image.what() + ": " + clean(ex.getMessage()));
            return Stop.UNANSWERED;
        } catch (IOException ex) {
            err.println("::error::" + image.what() + ": " + clean(Web.reason(ex)));
            return Thread.currentThread().isInterrupted() ? Stop.UNANSWERED : Stop.REFUSED;
        } finally {
            if (work != null) {
                remove(work);
            }
        }
    }

    private void fetch(String reference, Path directory, Path log) throws Stop {
        if (!Files.isRegularFile(script)) {
            throw Stop.unanswered(script + " is not there, so " + reference + " cannot be fetched");
        }
        final ProcessBuilder builder =
                new ProcessBuilder(
                        "bash", script.toString(), "fetch", reference, directory.toString());
        builder.environment().clear();
        builder.environment().putAll(env);
        builder.environment().remove(TOKEN_VARIABLE);
        // Empty, never unset: an unset variable would let the copy come from the mirror it fills.
        builder.environment().put("PORELO_IMAGE_MIRROR", "");
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        final Process process;
        try {
            process = builder.start();
            process.getOutputStream().close();
        } catch (IOException ex) {
            throw Stop.unanswered("cannot run bash for " + script + ": " + Web.reason(ex), ex);
        }
        try {
            if (!process.waitFor(FETCH_LIMIT.toSeconds(), TimeUnit.SECONDS)) {
                stop(process);
                throw Stop.unanswered(
                        script + " fetch of " + reference + " took longer than " + FETCH_LIMIT);
            }
        } catch (InterruptedException ex) {
            stop(process);
            Thread.currentThread().interrupt();
            throw Stop.unanswered("interrupted while " + script + " fetched " + reference, ex);
        }
        if (process.exitValue() != 0) {
            throw Stop.unanswered(
                    script
                            + " fetch of "
                            + reference
                            + " ended with "
                            + process.exitValue()
                            + ": "
                            + tail(log));
        }
    }

    /**
     * Kills the script and everything it started, and waits until they no longer run. The script
     * runs its tools in groups of their own, so ending {@code bash} alone leaves them writing into
     * the folder that is removed next; the list is taken first because a killed parent hands its
     * children to init.
     */
    private static void stop(Process process) {
        final List<ProcessHandle> children = process.descendants().toList();
        process.destroyForcibly();
        children.forEach(ProcessHandle::destroyForcibly);
        boolean interrupted = false;
        try {
            for (final ProcessHandle child : children) {
                final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!ended(child) && System.nanoTime() < until) {
                    try {
                        TimeUnit.MILLISECONDS.sleep(50);
                    } catch (InterruptedException ex) {
                        interrupted = true;
                    }
                }
            }
            while (true) {
                try {
                    process.waitFor(10, TimeUnit.SECONDS);
                    break;
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** A zombie has stopped writing even when its new parent has not reaped it yet. */
    static boolean ended(ProcessHandle process) {
        if (!process.isAlive()) {
            return true;
        }
        if (!Files.isDirectory(Path.of("/proc"))) {
            return false;
        }
        try {
            final String stat =
                    Files.readString(
                            Path.of("/proc", Long.toString(process.pid()), "stat"),
                            StandardCharsets.ISO_8859_1);
            final int nameEnd = stat.lastIndexOf(')');
            return nameEnd >= 0 && stat.substring(nameEnd + 1).stripLeading().startsWith("Z ");
        } catch (NoSuchFileException ex) {
            return true;
        } catch (IOException ex) {
            // Without a readable state, keep waiting for the process handle to report its exit.
            return false;
        }
    }

    private static String tail(Path log) {
        try {
            final byte[] bytes = Files.readAllBytes(log);
            final int from = Math.max(0, bytes.length - SAID * 4);
            return new String(bytes, from, bytes.length - from, StandardCharsets.UTF_8).strip();
        } catch (IOException ex) {
            return "(its output could not be read)";
        }
    }

    private boolean there(String name, String what, String digest) throws IOException {
        return retries.retried("HEAD " + name + "/" + what, () -> thereOnce(name, what, digest));
    }

    private boolean thereOnce(String name, String what, String digest) throws IOException {
        final Reply reply = send("HEAD", address(name, what), null, null);
        if (reply.status() == 404) {
            return false;
        }
        if (reply.status() / 100 != 2) {
            throw refusal("HEAD", reply);
        }
        final boolean manifest = what.startsWith("manifests/");
        final String answered =
                reply.headers().firstValue("Docker-Content-Digest").orElse(manifest ? "" : digest);
        if (manifest && answered.isEmpty()) {
            // A proxy or an error page can answer 200 for anything; only the digest proves it.
            return false;
        }
        if (manifest && !answered.equals(digest)) {
            throw new IOException(
                    "HEAD "
                            + reply.address()
                            + " answered the digest "
                            + clean(answered)
                            + ", not the asked "
                            + digest);
        }
        return true;
    }

    private void blob(String name, OciArchive.Blob blob) throws IOException {
        final String digest = "sha256:" + blob.hex();
        retries.retried(
                "upload " + name + "@" + digest,
                () -> {
                    if (thereOnce(name, "blobs/" + digest, digest)) {
                        return Boolean.FALSE;
                    }
                    final Reply started = send("POST", address(name, "blobs/uploads/"), null, null);
                    if (started.status() / 100 != 2) {
                        throw refusal("POST", started);
                    }
                    // The bytes first, then the digest alone, as every registry client uploads.
                    final Reply sent =
                            send(
                                    "PATCH",
                                    located("POST", started, name),
                                    HttpRequest.BodyPublishers.ofFile(blob.file()),
                                    "application/octet-stream");
                    if (sent.status() / 100 != 2) {
                        throw refusal("PATCH", sent);
                    }
                    final URI location = located("PATCH", sent, name);
                    final String query = location.getRawQuery();
                    final URI target =
                            URI.create(location + (query == null ? "?" : "&") + "digest=" + digest);
                    final Reply done = send("PUT", target, null, null);
                    if (done.status() / 100 != 2) {
                        throw refusal("PUT", done);
                    }
                    return Boolean.TRUE;
                });
    }

    private void manifest(String name, OciArchive.Manifest manifest) throws IOException {
        final String digest = "sha256:" + manifest.hex();
        retries.retried(
                "PUT " + name + "/manifests/" + digest,
                () -> {
                    final Reply done =
                            send(
                                    "PUT",
                                    address(name, "manifests/" + digest),
                                    HttpRequest.BodyPublishers.ofFile(manifest.file()),
                                    manifest.mediaType());
                    if (done.status() / 100 != 2) {
                        throw refusal("PUT", done);
                    }
                    final String answered =
                            done.headers().firstValue("Docker-Content-Digest").orElse(digest);
                    if (!answered.equals(digest)) {
                        throw new IOException(
                                "PUT "
                                        + done.address()
                                        + " stored the digest "
                                        + clean(answered)
                                        + ", not "
                                        + digest);
                    }
                    return Boolean.TRUE;
                });
    }

    /**
     * The upload address the registry named, below this image's uploads in the mirror's repository.
     * Artifactory leaves the repository out of it, as a proxy before it would put it back, so it is
     * put back here; any other address gets neither the token nor a byte.
     */
    private URI located(String method, Reply reply, String name) throws IOException {
        final String said = method + " " + reply.address();
        final String header = reply.headers().firstValue("Location").orElse("");
        if (header.isBlank()) {
            throw new IOException(said + " named no Location to upload to");
        }
        final URI location;
        try {
            // A fragment would swallow the digest query appended after it.
            location = reply.address().resolve(header.replaceFirst("#.*$", ""));
        } catch (IllegalArgumentException ex) {
            throw new IOException(said + " named a Location that is no address", ex);
        }
        if (!sameOrigin(location)) {
            throw new IOException(
                    said
                            + " named a Location on another host, "
                            + clean(String.valueOf(location.getHost()))
                            + ", which the token is never sent to");
        }
        final String path = String.valueOf(location.getRawPath());
        final String uploads = name + "/blobs/uploads/";
        final String own = address(name, "blobs/uploads/").getRawPath();
        final String upload =
                path.startsWith("/v2/" + uploads)
                        ? path.substring(("/v2/" + uploads).length())
                        : path.startsWith(own) ? path.substring(own.length()) : "";
        if (!UPLOAD.matcher(upload).matches()) {
            throw new IOException(
                    said
                            + " named a Location outside the repository, "
                            + clean(path)
                            + ", which the token is never sent to");
        }
        final String query = location.getRawQuery();
        return URI.create(
                address(name, "blobs/uploads/" + upload) + (query == null ? "" : "?" + query));
    }

    private boolean sameOrigin(URI other) {
        return base.getScheme().equalsIgnoreCase(String.valueOf(other.getScheme()))
                && base.getHost().equalsIgnoreCase(String.valueOf(other.getHost()))
                && port(base) == port(other)
                && other.getRawUserInfo() == null;
    }

    private static int port(URI address) {
        if (address.getPort() >= 0) {
            return address.getPort();
        }
        return "https".equalsIgnoreCase(address.getScheme()) ? 443 : 80;
    }

    private URI address(String name, String what) {
        final String root = base.toString().replaceAll("/+$", "");
        // The repository's own API path: the platform's bare /v2/ names a token service that
        // answers 404.
        return URI.create(
                root + "/artifactory/api/docker/" + REPOSITORY + "/v2/" + name + "/" + what);
    }

    private Reply send(
            String method,
            URI address,
            HttpRequest.@Nullable BodyPublisher body,
            @Nullable String type)
            throws IOException {
        final HttpRequest.Builder request =
                HttpRequest.newBuilder(address)
                        .timeout(Duration.ofMinutes(10))
                        .header("Authorization", "Bearer " + token)
                        .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : body);
        if (type != null) {
            request.header("Content-Type", type);
        } else if (address.getRawPath().contains("/manifests/sha256:")) {
            // For a manifest alone: the start of an upload answers none of these types, and
            // Artifactory refuses it with 406.
            request.header("Accept", MANIFEST_TYPES);
        }
        final HttpResponse<InputStream> response;
        try {
            response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted: " + method + " " + address, ex);
        } catch (IOException ex) {
            final String why = method + " " + address + ": " + clean(Web.reason(ex));
            throw Web.mayAnswerNextTime(ex)
                    ? new Artifactory.Unanswered(why, ex)
                    : new IOException(why, ex);
        }
        final String words;
        try (InputStream in = response.body()) {
            words = new String(in.readNBytes(SAID), StandardCharsets.UTF_8);
        }
        if (response.statusCode() / 100 == 5) {
            throw new Artifactory.Unanswered(
                    method + " " + address + ": HTTP " + response.statusCode() + said(words));
        }
        return new Reply(response.statusCode(), response.headers(), words, address);
    }

    private IOException refusal(String method, Reply reply) {
        final String location =
                reply.status() / 100 == 3 ? " (a redirect, which is not followed)" : "";
        return new IOException(
                method
                        + " "
                        + reply.address()
                        + ": HTTP "
                        + reply.status()
                        + location
                        + said(reply.words()));
    }

    private String said(String words) {
        final String clean = clean(words).replaceAll("\\s+", " ").strip();
        return clean.isEmpty() ? "" : ": " + clean;
    }

    /** A text with the token and anything a log line must not carry taken out. */
    private String clean(@Nullable String text) {
        final String plain = String.valueOf(text).replace(token, "***");
        return plain.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "?");
    }

    private void remove(Path folder) {
        try {
            Files.walkFileTree(
                    folder,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                                throws IOException {
                            Files.deleteIfExists(file);
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(
                                Path directory, @Nullable IOException failure) throws IOException {
                            Files.deleteIfExists(directory);
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException ex) {
            err.println("::warning::" + folder + " is left behind: " + clean(Web.reason(ex)));
        }
    }

    /**
     * The image script of a repository.
     *
     * @param root the repository
     * @return its {@code porelo-image.sh}
     */
    static Path script(Path root) {
        return root.resolve(SCRIPT);
    }
}
