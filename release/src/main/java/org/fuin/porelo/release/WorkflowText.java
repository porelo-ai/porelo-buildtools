package org.fuin.porelo.release;

import java.util.stream.Stream;

/**
 * Reads a workflow's lines the way the rules need them: a line without its comment, its depth, and
 * a scalar without its quotes.
 */
final class WorkflowText {

    private WorkflowText() {}

    /**
     * Returns YAML without its comments: a line that starts with {@code #}, and a {@code #} after a
     * blank outside quotes to the end of its line. Each line stays where it was, so what follows is
     * still read as written.
     *
     * @param text The YAML.
     * @return The same lines, with every comment taken out.
     */
    static String uncommented(String text) {
        return String.join("\n", Stream.of(text.split("\n", -1)).map(WorkflowText::code).toList());
    }

    /**
     * Returns one line up to its comment.
     *
     * <p>A quoted scalar keeps a {@code #} inside it, and a {@code #} with no blank before it is
     * part of a value, as YAML reads both.
     *
     * @param line The line.
     * @return What precedes its comment, or the whole line.
     */
    static String code(String line) {
        char quote = 0;
        for (int at = 0; at < line.length(); at++) {
            final char c = line.charAt(at);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if ((c == '"' || c == '\'')
                    && (at == 0 || " \t[{,".indexOf(line.charAt(at - 1)) >= 0)) {
                // Only where a scalar starts: the apostrophe in a plain value is a letter, not a
                // quote.
                quote = c;
            } else if (c == '#' && (at == 0 || Character.isWhitespace(line.charAt(at - 1)))) {
                return line.substring(0, at);
            }
        }
        return line;
    }

    /**
     * Returns how deep a line stands.
     *
     * @param line The line.
     * @return The number of leading white-space characters.
     */
    static int indent(String line) {
        return line.length() - line.stripLeading().length();
    }

    /**
     * Returns a scalar without the single or double quotes around it.
     *
     * @param value The scalar.
     * @return The value inside one pair of matching quotes, or the value as it is.
     */
    static String unquoted(String value) {
        if (value.length() >= 2
                && (value.startsWith("'") && value.endsWith("'")
                        || value.startsWith("\"") && value.endsWith("\""))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }
}
