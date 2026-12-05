package org.fuin.porelo.release;

import java.util.List;

/** A rule that reads one {@code uses:} step. */
interface StepRule extends Rule {

    /**
     * Says what is wrong with one step, or nothing.
     *
     * @param lines The file's lines.
     * @param at The index of the step's {@code uses:} line.
     * @param step What that line names.
     * @return The fault without its file and line, or {@code null}
     */
    @org.jspecify.annotations.Nullable
    String check(List<String> lines, int at, UsesStep step);
}
