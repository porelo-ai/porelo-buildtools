package org.fuin.porelo.release;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A workflow line that names what a step runs.
 *
 * @param reference What {@code uses:} names, without quotes.
 * @param rest What follows it on the line.
 */
record UsesStep(String reference, String rest) {

    /** {@code uses:} as a key, whether or not it opens a list item, and what follows it. */
    private static final Pattern USES = Pattern.compile("^\\s*(?:-\\s+)?uses:\\s*(\\S+)(.*)$");

    /**
     * Reads one line.
     *
     * @param line A line of a workflow or action file.
     * @return The step the line names, or {@code null} when it is no {@code uses:} line
     */
    static @org.jspecify.annotations.Nullable UsesStep of(String line) {
        final Matcher uses = USES.matcher(line);
        if (!uses.matches()) {
            return null;
        }
        return new UsesStep(WorkflowText.unquoted(uses.group(1)), uses.group(2));
    }
}
