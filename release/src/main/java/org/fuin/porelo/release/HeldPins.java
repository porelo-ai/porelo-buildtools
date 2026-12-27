package org.fuin.porelo.release;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

/**
 * The pinned files a repository's text holds: an https address beside the SHA-256 digest of what it
 * serves, in one of the four forms {@code doc/downloads-yml.md} names. An address put together from
 * variables is none.
 */
final class HeldPins {

    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    /** A whole address: nothing a shell, a pom or a template still fills in. */
    private static final Pattern ADDRESS = Pattern.compile("https://[^\\s$`{}'\"<>]+");

    private static final Pattern LINE =
            Pattern.compile("\\s*(" + ADDRESS.pattern() + ")\\s+(" + DIGEST.pattern() + ")\\s*");

    private static final Pattern CONSTANT =
            Pattern.compile(
                    "\\s*(?:(?:export|readonly|local)\\s+)?([A-Za-z_][A-Za-z0-9_]*)="
                            + "(['\"]?)([^\\s'\"]*)\\2\\s*(?:#.*)?");

    private static final Pattern DIGEST_NAME = Pattern.compile("(.+)_(?:sha256|SHA256)");

    private static final int MERGES = 5;

    private static final Set<String> TEST_DATA = Set.of("test", "tests", "testdata", "fixtures");

    private static final Set<String> DOCUMENTS = Set.of("doc", "docs");

    private HeldPins() {}

    /**
     * One pin.
     *
     * @param line the line its digest stands on, from 1
     * @param url the address
     * @param sha256 the digest
     */
    record Held(int line, String url, String sha256) {}

    private record Constant(int line, String name, String value) {}

    /**
     * Whether a file is searched: all but documents, changelogs and tests' data.
     *
     * @param relative the path in the repository, written with {@code /}
     * @return whether a pin in it counts
     */
    static boolean searched(String relative) {
        final String[] parts = relative.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (TEST_DATA.contains(parts[i])
                    || DOCUMENTS.contains(parts[i])
                    || parts[i].equals("changelog")) {
                return false;
            }
        }
        final String name = parts[parts.length - 1].toLowerCase(Locale.ROOT);
        return !name.endsWith(".md") && !name.endsWith(".adoc") && !name.startsWith("changelog");
    }

    /**
     * The pins in a file.
     *
     * @param relative its path, whose name says which forms it can hold
     * @param text its text
     * @return the pins, in the order of the forms and then of their lines
     * @throws Stop refused when a YAML or properties file that holds an address and a digest cannot
     *     be parsed
     */
    static List<Held> in(String relative, String text) throws Stop {
        final List<Held> found = new ArrayList<>();
        final List<String> lines = text.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            final Matcher line = LINE.matcher(lines.get(i));
            if (line.matches()) {
                found.add(new Held(i + 1, line.group(1), line.group(2)));
            }
        }
        if (relative.endsWith(".sh") || relative.endsWith(".conf")) {
            script(lines, found);
        } else if (!text.contains("https") || !DIGEST.matcher(text).find()) {
            // Nothing to pair, so whether it can be parsed is not this check's business.
            return found;
        } else if (relative.endsWith(".yml") || relative.endsWith(".yaml")) {
            yaml(relative, text, found);
        } else if (relative.endsWith(".properties")) {
            properties(relative, text, lines, found);
        }
        return found;
    }

    private static void yaml(String relative, String text, List<Held> found) throws Stop {
        final LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(Integer.MAX_VALUE);
        final Set<Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        try {
            for (final Node document :
                    new Yaml(new SafeConstructor(options)).composeAll(new StringReader(text))) {
                walk(document, seen, found);
            }
        } catch (YAMLException ex) {
            throw Stop.refused(
                    relative + " holds an address and a digest and is no YAML: " + ex.getMessage(),
                    ex);
        }
    }

    private static void walk(Node node, Set<Node> seen, List<Held> found) {
        // An alias leads to the very node its anchor names, which may hold it.
        if (!seen.add(node)) {
            return;
        }
        if (node instanceof SequenceNode sequence) {
            sequence.getValue().forEach(value -> walk(value, seen, found));
        } else if (node instanceof MappingNode mapping) {
            mapping.getValue().forEach(entry -> walk(entry.getValueNode(), seen, found));
            final ScalarNode url = value(mapping, "url", 0);
            final ScalarNode sha256 = value(mapping, "sha256", 0);
            if (url != null && sha256 != null && pin(url.getValue(), sha256.getValue())) {
                found.add(
                        new Held(
                                sha256.getStartMark().getLine() + 1,
                                url.getValue(),
                                sha256.getValue()));
            }
        }
    }

    /** A key's text in a mapping, its own before one a merge ({@code <<}) brings. */
    private static @Nullable ScalarNode value(MappingNode mapping, String name, int depth) {
        final List<MappingNode> merged = new ArrayList<>();
        for (final NodeTuple entry : mapping.getValue()) {
            if (!(entry.getKeyNode() instanceof ScalarNode key)) {
                continue;
            }
            if (key.getValue().equals(name) && entry.getValueNode() instanceof ScalarNode value) {
                return value;
            }
            if (key.getValue().equals("<<")) {
                if (entry.getValueNode() instanceof MappingNode one) {
                    merged.add(one);
                } else if (entry.getValueNode() instanceof SequenceNode several) {
                    several.getValue().stream()
                            .filter(MappingNode.class::isInstance)
                            .map(MappingNode.class::cast)
                            .forEach(merged::add);
                }
            }
        }
        // A merge may name a mapping that holds it; no real file nests them this deep.
        if (depth < MERGES) {
            for (final MappingNode one : merged) {
                final ScalarNode value = value(one, name, depth + 1);
                if (value != null) {
                    return value;
                }
            }
        }
        return null;
    }

    private static void properties(
            String relative, String text, List<String> lines, List<Held> found) throws Stop {
        final Properties properties = new Properties();
        try {
            properties.load(new StringReader(text));
        } catch (IOException | IllegalArgumentException ex) {
            throw Stop.refused("cannot read " + relative + ": " + ex.getMessage(), ex);
        }
        for (final String name : properties.stringPropertyNames().stream().sorted().toList()) {
            if (!name.endsWith("Sha256Sum")) {
                continue;
            }
            final String stem = name.substring(0, name.length() - "Sha256Sum".length());
            final String sha256 = properties.getProperty(name).strip();
            final String url = properties.getProperty(stem + "Url", "").strip();
            if (pin(url, sha256)) {
                int line = 1;
                while (line < lines.size() && !lines.get(line - 1).contains(sha256)) {
                    line++;
                }
                found.add(new Held(line, url, sha256));
            }
        }
    }

    private static void script(List<String> lines, List<Held> found) {
        final List<Constant> constants = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            for (final String command : lines.get(i).split(";")) {
                final Matcher constant = CONSTANT.matcher(command);
                if (constant.matches()) {
                    constants.add(new Constant(i + 1, constant.group(1), constant.group(3)));
                }
            }
        }
        for (final Constant digest : constants) {
            final Matcher name = DIGEST_NAME.matcher(digest.name());
            if (!name.matches() || !DIGEST.matcher(digest.value()).matches()) {
                continue;
            }
            final Constant address = nearest(constants, name.group(1), digest.line());
            if (address != null) {
                found.add(new Held(digest.line(), address.value(), digest.value()));
            }
        }
    }

    // One name may be set once per architecture, each beside its own digest.
    private static @Nullable Constant nearest(List<Constant> constants, String stem, int line) {
        Constant nearest = null;
        for (final Constant constant : constants) {
            if (Set.of(stem, stem + "_url", stem + "_URL").contains(constant.name())
                    && ADDRESS.matcher(constant.value()).matches()
                    && (nearest == null
                            || Math.abs(constant.line() - line)
                                    < Math.abs(nearest.line() - line))) {
                nearest = constant;
            }
        }
        return nearest;
    }

    private static boolean pin(String url, String sha256) {
        return ADDRESS.matcher(url).matches() && DIGEST.matcher(sha256).matches();
    }
}
