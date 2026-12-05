package org.fuin.porelo.release;

/**
 * One check of {@link CheckActions} that finds faults in a workflow or action file and counts them:
 * when every fault found is one rule's, that rule's {@link #summary} is what is printed after the
 * list.
 */
interface Rule {

    /**
     * Explains what to do when every fault found is this rule's.
     *
     * @param faults How many faults there are.
     * @return The explanation, or {@code null} when the rule has none of its own
     */
    default @org.jspecify.annotations.Nullable String summary(int faults) {
        return null;
    }
}
