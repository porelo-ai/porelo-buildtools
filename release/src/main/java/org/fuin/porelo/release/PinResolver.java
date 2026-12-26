package org.fuin.porelo.release;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.fuin.porelo.json.Json;
import org.fuin.porelo.json.JsonException;
import org.fuin.porelo.release.Pin.Artifact;
import org.fuin.porelo.release.Pin.PinDigest;
import org.jspecify.annotations.Nullable;

/**
 * Reads what upstream publishes for a pin's release: the digest and download address of a build, by
 * the kind its {@link PinDigest} names, and the digest of an image built for the version.
 *
 * <p><strong>Apart from {@link Pin}</strong>, which only says what the pom holds: how each upstream
 * publishes a release changes for reasons of its own.
 */
public final class PinResolver {

    private final Web web;

    private final Map<String, String> env;

    /**
     * Reads through one web client with one environment.
     *
     * @param web where to read
     * @param env the environment, for a token
     */
    public PinResolver(Web web, Map<String, String> env) {
        this.web = web;
        this.env = env;
    }

    /**
     * Reads the build of a release.
     *
     * @param digests where the pin's digest is read
     * @param version the release
     * @return the build, or empty for a pin without a digest
     * @throws Stop refused when there is no such release or build, unanswered when it cannot be
     *     read
     */
    public Optional<Artifact> artifact(PinDigest digests, String version) throws Stop {
        return switch (digests) {
            case PinDigest.None none -> Optional.empty();
            case PinDigest.Sums sums -> sums(sums.template(), sums.asset(), version);
            case PinDigest.Sha256File file -> sha256File(file.template(), version);
            case PinDigest.GithubAsset asset ->
                    githubAsset(asset.template(), asset.name(), version);
            case PinDigest.Manifest manifest ->
                    manifest(manifest.template(), manifest.platform(), version);
        };
    }

    /**
     * Reads the digest of the image built for a version.
     *
     * @param pin the pin whose image is read
     * @param version the version
     * @return the digest, or empty for a pin without an image
     * @throws Stop refused when the tag does not exist, unanswered when it cannot be read
     */
    public Optional<String> imageDigest(Pin pin, String version) throws Stop {
        final @Nullable String image = pin.image();
        if (image == null) {
            return Optional.empty();
        }
        final URI address = URI.create(image.replace("{version}", version));
        final Object digest =
                field(json(fetch(web, address, Map.of(), version), address), "digest");
        if (!(digest instanceof String found) || !Digests.IMAGE.matcher(found).matches()) {
            throw Stop.refused(
                    address + " gives '" + digest + "' as the image's digest, which is not one");
        }
        return Optional.of(found);
    }

    private Optional<Artifact> sums(String template, String asset, String version) throws Stop {
        final URI address = URI.create(template.replace("{version}", version));
        return Optional.of(
                new Artifact(
                        Digests.fromSums(
                                fetch(web, address, Map.of(), version),
                                asset.replace("{version}", version),
                                version),
                        null));
    }

    private Optional<Artifact> manifest(String template, String platform, String version)
            throws Stop {
        final URI address = URI.create(template.replace("{version}", version));
        return Optional.of(
                new Artifact(
                        Digests.fromManifest(
                                fetch(web, address, Map.of(), version), platform, version),
                        null));
    }

    private Optional<Artifact> sha256File(String template, String version) throws Stop {
        final URI address = URI.create(template.replace("{version}", version));
        final String[] words = fetch(web, address, Map.of(), version).strip().split("\\s+");
        if (!Digests.SHA256.matcher(words[0]).matches()) {
            throw Stop.refused(
                    address + " holds '" + words[0] + "', which is not a SHA-256 digest");
        }
        return Optional.of(new Artifact(words[0], null));
    }

    private Optional<Artifact> githubAsset(String template, Pattern name, String version)
            throws Stop {
        final URI address = URI.create(template.replace("{version}", version));
        final Object assets =
                field(
                        json(
                                fetch(web, address, Release.githubHeaders(address, env), version),
                                address),
                        "assets");
        final List<Map<?, ?>> matching = new ArrayList<>();
        if (assets instanceof List<?> all) {
            for (final Object each : all) {
                if (each instanceof Map<?, ?> asset
                        && asset.get("name") instanceof String file
                        && name.matcher(file).matches()) {
                    matching.add(asset);
                }
            }
        }
        if (matching.size() != 1) {
            throw Stop.refused(
                    version
                            + " has "
                            + matching.size()
                            + " assets matching '"
                            + name
                            + "' - exactly one is pinned, refusing to guess");
        }
        final Map<?, ?> asset = matching.getFirst();
        final Object digest = asset.get("digest");
        final Object url = asset.get("browser_download_url");
        if (!(digest instanceof String text)
                || !text.startsWith("sha256:")
                || !Digests.SHA256.matcher(text.substring("sha256:".length())).matches()) {
            throw Stop.refused(
                    asset.get("name") + " in " + version + " carries no SHA-256 digest: " + digest);
        }
        if (!(url instanceof String download) || !download.startsWith("https://")) {
            throw Stop.refused(
                    asset.get("name") + " in " + version + " has no https download address");
        }
        return Optional.of(new Artifact(text.substring("sha256:".length()), download));
    }

    // A 404 is an answer - there is no such release - and every other failure is not.
    private static String fetch(Web web, URI address, Map<String, String> headers, String version)
            throws Stop {
        final Optional<byte[]> body;
        try {
            body = web.read(address, headers);
        } catch (IOException ex) {
            throw Stop.unanswered(
                    java.util.Objects.requireNonNullElse(ex.getMessage(), ex.toString()), ex);
        }
        if (body.isEmpty()) {
            throw Stop.refused("there is no release " + version + " - " + address + " answers 404");
        }
        return new String(body.get(), StandardCharsets.UTF_8);
    }

    private static @Nullable Object json(String body, URI address) throws Stop {
        try {
            return Json.parse(body);
        } catch (JsonException ex) {
            throw Stop.unanswered(address + " did not answer with JSON: " + ex.getMessage(), ex);
        }
    }

    private static @Nullable Object field(@Nullable Object parsed, String key) {
        return parsed instanceof Map<?, ?> map ? map.get(key) : null;
    }
}
