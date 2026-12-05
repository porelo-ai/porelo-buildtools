package org.fuin.porelo.release;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.json.Json;
import org.fuin.porelo.json.JsonException;
import org.jspecify.annotations.Nullable;

/** Reads the licenses a CycloneDX bill names for each component, for the third-party notices. */
final class NoticeBill {

    /**
     * What a bill says of one component.
     *
     * @param licenses the SPDX ids, or names where the bill has no id
     * @param exceptions the SPDX ids named after {@code WITH}
     * @param unread what the bill names of a license that tells none, such as a URL alone
     * @param sha256 the jar's SHA-256 in lower-case hex, or {@code null} when the bill carries none
     */
    record Component(
            List<String> licenses,
            List<String> exceptions,
            List<String> unread,
            @Nullable String sha256) {

        /**
         * A component named by license ids alone.
         *
         * @param licenses the SPDX ids
         * @param sha256 the jar's SHA-256, or {@code null}
         */
        Component(List<String> licenses, @Nullable String sha256) {
            this(licenses, List.of(), List.of(), sha256);
        }
    }

    private NoticeBill() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Reads the licenses a CycloneDX bill names for each component.
     *
     * @param bill the bill, in JSON
     * @return the components, by {@code groupId:artifactId:version}, with {@code :classifier} where
     *     the component's purl names one
     * @throws Stop when the bill cannot be read, or names one component twice, differently
     */
    static Map<String, Component> licenses(Path bill) throws Stop {
        final Object parsed;
        try {
            parsed = Json.parse(Files.readString(bill, UTF_8));
        } catch (IOException | JsonException ex) {
            throw Stop.unanswered("could not read the bill " + bill + ": " + ex.getMessage());
        }
        if (!(parsed instanceof Map<?, ?> document)
                || !"CycloneDX".equals(document.get("bomFormat"))) {
            throw Stop.unanswered(bill + " is no CycloneDX bill in JSON");
        }
        final Map<String, Component> licenses = new HashMap<>();
        components(document.get("components"), licenses);
        return licenses;
    }

    private static void components(@Nullable Object list, Map<String, Component> licenses)
            throws Stop {
        if (!(list instanceof List<?> components)) {
            return;
        }
        for (Object one : components) {
            if (one instanceof Map<?, ?> component
                    && component.get("group") instanceof String group
                    && component.get("name") instanceof String name
                    && component.get("version") instanceof String version) {
                final String classifier = classifier(component.get("purl"));
                final String key =
                        group
                                + ":"
                                + name
                                + ":"
                                + version
                                + (classifier == null ? "" : ":" + classifier);
                final Component read =
                        component(component.get("licenses"), sha256(component.get("hashes")));
                final Component before = licenses.putIfAbsent(key, read);
                if (before != null && !before.equals(read)) {
                    throw Stop.refused(
                            "the bill names "
                                    + key
                                    + " twice, with other licenses or another hash");
                }
            }
            if (one instanceof Map<?, ?> component) {
                components(component.get("components"), licenses);
            }
        }
    }

    private static @Nullable String classifier(@Nullable Object purl) {
        if (purl instanceof String text && text.indexOf('?') >= 0) {
            for (String qualifier : text.substring(text.indexOf('?') + 1).split("[&#]")) {
                if (qualifier.startsWith("classifier=")) {
                    return qualifier.substring("classifier=".length());
                }
            }
        }
        return null;
    }

    private static @Nullable String sha256(@Nullable Object list) {
        if (list instanceof List<?> hashes) {
            for (Object one : hashes) {
                if (one instanceof Map<?, ?> hash
                        && "SHA-256".equals(hash.get("alg"))
                        && hash.get("content") instanceof String content) {
                    return content.toLowerCase(java.util.Locale.ROOT);
                }
            }
        }
        return null;
    }

    /** The name Bouncy Castle's POMs give their licence, read as MIT only with its own URL. */
    private static final String BOUNCY_CASTLE_NAME = "Bouncy Castle Licence";

    /** Bouncy Castle's own licence page, the URL its POMs give beside that name. */
    private static final String BOUNCY_CASTLE_URL = "https://www.bouncycastle.org/licence.html";

    private static Component component(@Nullable Object list, @Nullable String sha256) {
        final List<String> licenses = new ArrayList<>();
        final List<String> exceptions = new ArrayList<>();
        final List<String> unread = new ArrayList<>();
        if (list instanceof List<?> entries) {
            for (Object entry : entries) {
                if (!(entry instanceof Map<?, ?> choice)) {
                    unread.add(String.valueOf(entry));
                } else if (choice.get("expression") instanceof String expression) {
                    expression(expression, licenses, exceptions, unread);
                } else if (choice.get("license") instanceof Map<?, ?> license
                        && license.get("id") instanceof String id) {
                    licenses.add(id);
                } else if (choice.get("license") instanceof Map<?, ?> license
                        && license.get("name") instanceof String name) {
                    // Bouncy Castle's POMs name their licence with no SPDX id; it is the MIT
                    // license
                    // with its own copyright line, told apart by its exact name and its own URL.
                    licenses.add(
                            BOUNCY_CASTLE_NAME.equals(name)
                                            && BOUNCY_CASTLE_URL.equals(license.get("url"))
                                    ? "MIT"
                                    : name);
                } else {
                    unread.add(String.valueOf(choice));
                }
            }
        }
        return new Component(
                List.copyOf(licenses), List.copyOf(exceptions), List.copyOf(unread), sha256);
    }

    private static void expression(
            String expression,
            List<String> licenses,
            List<String> exceptions,
            List<String> unread) {
        boolean exception = false;
        for (String word : expression.trim().split("[\\s()]+")) {
            if (word.isEmpty() || word.equalsIgnoreCase("AND") || word.equalsIgnoreCase("OR")) {
                continue;
            }
            if (word.equalsIgnoreCase("WITH")) {
                if (exception || licenses.isEmpty()) {
                    unread.add(expression);
                }
                exception = true;
            } else if (exception) {
                exceptions.add(word);
                exception = false;
            } else {
                licenses.add(word);
            }
        }
        if (exception) {
            unread.add(expression);
        }
    }
}
