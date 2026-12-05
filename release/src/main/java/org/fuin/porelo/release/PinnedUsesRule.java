package org.fuin.porelo.release;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Refuses a workflow step fetched by a name its owner may repoint.
 *
 * <p><strong>Every step a workflow does not own runs beside the credentials the job holds.</strong>
 * A tag such as {@code @v7} is a promise to run whatever that name refers to when the job starts: a
 * new release, a retargeted tag, or whoever took the account over. A commit names one tree. So
 * every {@code uses:} names a commit, forty hexadecimal digits, and carries the version it stands
 * for as a comment - a pin nobody can read is a pin nobody updates. Only a step in the repository
 * itself ({@code ./...}) is exempt, because its history is the repository's own; a container image
 * is held to its digest.
 *
 * <p>GitHub's own actions are held to the same rule: the argument is the same, and the credentials
 * stand next to them all the same. {@code actions/setup-java} and {@code graalvm/setup-graalvm} are
 * refused even when pinned, because they fetch a JDK by its version name.
 */
final class PinnedUsesRule implements StepRule {

    /** A third-party step pinned to a commit. */
    private static final Pattern BY_COMMIT = Pattern.compile("^[\\w.-]+/[\\w./-]+@[0-9a-f]{40}$");

    /** A container image pinned to its digest. */
    private static final Pattern BY_DIGEST =
            Pattern.compile("^docker://[^@\\s]+@sha256:[0-9a-f]{64}$");

    /**
     * Actions that fetch a JDK by a version name, which a pin on the action itself does not pin:
     * pinned to a commit, {@code setup-graalvm} with {@code java-version: '25'} still fetched the
     * newest 25.x, unchecked. The JDK comes from {@code porelo-machines jdk --github}, which holds
     * its digest.
     */
    private static final Set<String> FETCHES_A_JDK =
            Set.of("graalvm/setup-graalvm", "actions/setup-java");

    /** The readable version beside a pin. */
    private static final Pattern VERSION = Pattern.compile("^\\s*#\\s*v?\\d+\\.\\d+\\.\\d+(\\s|$)");

    @Override
    public @org.jspecify.annotations.Nullable String check(
            List<String> lines, int at, UsesStep step) {
        return fault(step.reference(), step.rest());
    }

    /**
     * Says what is wrong with one step, or nothing.
     *
     * @param reference what {@code uses:} names
     * @param rest what follows it on the line
     * @return the fault, or {@code null}
     */
    private static @org.jspecify.annotations.Nullable String fault(String reference, String rest) {
        if (reference.startsWith("./")) {
            return null;
        }
        if (reference.startsWith("docker://")) {
            return BY_DIGEST.matcher(reference).matches()
                    ? null
                    : reference + " names an image by a tag; pin it to its sha256 digest";
        }
        final int at = reference.indexOf('@');
        if (at > 0 && FETCHES_A_JDK.contains(reference.substring(0, at))) {
            return reference.substring(0, at)
                    + " fetches a JDK by its version name, which no pin on the action"
                    + " holds; take the JDK from 'porelo-machines jdk --github'";
        }
        if (!BY_COMMIT.matcher(reference).matches()) {
            return reference + " names a tag or a branch, not a commit";
        }
        if (!VERSION.matcher(rest).find()) {
            return reference
                    + " carries no exact version beside it; add the release it stands for, '# v1.2.3' -"
                    + " '# v1' names a line of releases, not the one this commit is";
        }
        return null;
    }
}
