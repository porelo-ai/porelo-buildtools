package org.fuin.porelo.release;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The content of the third-party notices - sections of license texts - and how it is decoded and
 * rendered.
 */
final class NoticeText {

    /** A text larger than this is no license file, and is refused rather than read. */
    static final int MOST_BYTES = 1 << 20;

    /** The word as a whole name part: {@code LICENSE.txt}, {@code FastDoubleParser-LICENSE}. */
    static final Pattern NAME =
            Pattern.compile("(?i)(.*[-_.])?(licen[cs]es?|notices?|copying)([-_.].*)?");

    /** The line a section's heading stands between, and its reader looks for. */
    static final String RULE = "=".repeat(78);

    /** One license text and where it comes from. */
    record Text(String origin, String body) {}

    /** The texts of one component, or of the runtime, under a heading. */
    record Section(String heading, @Nullable String license, List<Text> texts) {}

    private NoticeText() {
        throw new UnsupportedOperationException("Utility class");
    }

    static String decode(byte[] bytes, String where) throws Stop {
        try {
            final String text =
                    UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes))
                            .toString()
                            .replace("\r\n", "\n");
            return text.endsWith("\n") ? text : text + "\n";
        } catch (CharacterCodingException ex) {
            throw Stop.refused(where + " is not UTF-8 text");
        }
    }

    static String render(List<Section> sections) {
        final StringBuilder text = new StringBuilder();
        text.append("THIRD-PARTY NOTICES\n\n")
                .append("This program compiles in the components below. Each section gives a\n")
                .append("component's license texts in full; a text that stood already is named.\n");
        final Map<String, String> seen = new HashMap<>();
        for (Section section : sections) {
            text.append('\n').append(RULE).append('\n').append(section.heading()).append('\n');
            if (section.license() != null) {
                text.append("License: ").append(section.license()).append('\n');
            }
            text.append(RULE).append('\n');
            for (Text one : section.texts()) {
                final String where = section.heading() + " " + one.origin();
                final String before = seen.putIfAbsent(one.body(), where);
                text.append("\n--- ").append(one.origin()).append(" ---\n");
                if (before == null) {
                    text.append(one.body());
                } else {
                    text.append("(same text as ").append(before).append(")\n");
                }
            }
        }
        return text.toString();
    }
}
