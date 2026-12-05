package org.fuin.porelo.release;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Every {@code actions/checkout} step sets {@code persist-credentials: false}: otherwise the job's
 * token stays in the checkout's {@code .git/config}, where every later step can read it. No step is
 * excepted.
 */
final class CheckoutCredentialsRule implements StepRule {

    /**
     * The step that checks the repository out, and leaves the job's token in {@code .git/config} by
     * default.
     */
    private static final String CHECKOUT = "actions/checkout";

    /**
     * The one value of {@code persist-credentials} that keeps the token out of the checkout, quoted
     * or not.
     */
    private static final Pattern NO_CREDENTIALS =
            Pattern.compile("^\\s*persist-credentials:\\s*(false|'false'|\"false\")\\s*$");

    @Override
    public @org.jspecify.annotations.Nullable String check(
            List<String> lines, int at, UsesStep step) {
        return step.reference().startsWith(CHECKOUT + "@") ? credentials(lines, at) : null;
    }

    @Override
    public String summary(int faults) {
        return faults
                + " checkout(s) that leave the job's token in .git/config for every later"
                + " step. Give each actions/checkout step 'persist-credentials: false' under its 'with:';"
                + " a step that must push with git is named in the channel, never excepted here.";
    }

    /**
     * Says whether a checkout step keeps the job's token out of its checkout.
     *
     * <p>The step is the list item {@code uses:} belongs to: from its {@code -} to the next line
     * indented no deeper than that. Only its own {@code with:} counts.
     *
     * @param lines the workflow's lines
     * @param uses the index of the step's {@code uses:} line
     * @return the fault, or {@code null} when the step sets {@code persist-credentials: false}
     */
    private static @org.jspecify.annotations.Nullable String credentials(
            List<String> lines, int uses) {
        int item = uses;
        while (item > 0 && !WorkflowText.code(lines.get(item)).stripLeading().startsWith("- ")) {
            item--;
        }
        final int dash = WorkflowText.indent(lines.get(item));
        String name = null;
        boolean inWith = false;
        int withIndent = -1;
        for (int at = item; at < lines.size(); at++) {
            final String line = WorkflowText.code(lines.get(at));
            if (line.isBlank()) {
                continue;
            }
            final String key =
                    at == item ? line.stripLeading().substring(2).stripLeading() : line.strip();
            final int keyIndent = at == item ? line.indexOf(key) : WorkflowText.indent(line);
            if (at > item && keyIndent <= dash) {
                break;
            }
            if (inWith && keyIndent > withIndent) {
                if (NO_CREDENTIALS.matcher(key).matches()) {
                    return null;
                }
                continue;
            }
            inWith = key.equals("with:");
            withIndent = keyIndent;
            if (key.startsWith("name:")) {
                name = WorkflowText.unquoted(key.substring("name:".length()).strip());
            }
        }
        return (name == null ? "step at line " + (item + 1) : "step '" + name + "'")
                + " checks out without 'persist-credentials: false', so the job's token stays in .git/config for"
                + " every later step";
    }
}
