package org.fuin.porelo.release;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLParser;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A workflow tree, its source lines, and the places where it uses YAML indirection.
 *
 * @param data The parsed mapping.
 * @param lines The source line of each token, by its path.
 * @param indirections Each alias and merge key, in file order.
 */
record WorkflowTree(
        JsonNode data, Map<JsonPointer, Integer> lines, List<Indirection> indirections) {

    /**
     * A YAML alias or merge key.
     *
     * @param path Where the token stands.
     * @param line Its source line.
     * @param alias {@code true} for an alias, {@code false} for a merge key.
     * @param word How a message names it: {@code alias ('*name')} or {@code merge key}.
     */
    record Indirection(JsonPointer path, int line, boolean alias, String word) {}

    /** Duplicate keys must not hide code from the protected jobs' structural check. */
    private static final ObjectMapper YAML =
            new ObjectMapper(
                    new YAMLFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION));

    /**
     * Reads a YAML text into a tree, refusing duplicate keys.
     *
     * @param text The YAML.
     * @return Its tree
     * @throws IOException If the text cannot be parsed.
     */
    static JsonNode read(String text) throws IOException {
        return YAML.readTree(text);
    }

    /** Falls back to the job's token location when a child token has no source location. */
    String where(JsonPointer path, JsonPointer job) {
        final int at = lines.getOrDefault(path, -1);
        return line(at > 0 ? at : lines.getOrDefault(job, -1));
    }

    /** Names missing source locations explicitly instead of inventing a line number. */
    static String line(int number) {
        return number > 0 ? Integer.toString(number) : "line unknown";
    }

    /**
     * Reads one mapping, retaining locations and noting every alias and merge key.
     *
     * @param text The workflow's YAML.
     * @return Its tree, token locations, and alias and merge-key positions.
     * @throws IOException If parsing fails.
     */
    static WorkflowTree parse(String text) throws IOException {
        final JsonNode data;
        try (var parser = YAML.createParser(text)) {
            data = YAML.readTree(parser);
            if (parser.nextToken() != null) {
                throw new JsonParseException(parser, "expected exactly one YAML document");
            }
            if (data == null || !data.isObject()) {
                throw new JsonParseException(parser, "expected a YAML mapping");
            }
        }
        final Map<JsonPointer, Integer> lines = new HashMap<>();
        final List<Indirection> indirections = new ArrayList<>();
        try (var parser = (YAMLParser) YAML.createParser(text)) {
            JsonToken token;
            while ((token = parser.nextToken()) != null) {
                if (token.isStructEnd()) {
                    continue;
                }
                final JsonPointer path = parser.getParsingContext().pathAsPointer();
                lines.putIfAbsent(path, parser.currentTokenLocation().getLineNr());
                final boolean alias = parser.isCurrentAlias();
                final boolean merge =
                        token == JsonToken.FIELD_NAME && "<<".equals(parser.currentName());
                if (!alias && !merge) {
                    continue;
                }
                indirections.add(
                        new Indirection(
                                path,
                                parser.currentTokenLocation().getLineNr(),
                                alias,
                                alias ? "alias ('*" + parser.getText() + "')" : "merge key"));
            }
        }
        return new WorkflowTree(data, lines, indirections);
    }
}
