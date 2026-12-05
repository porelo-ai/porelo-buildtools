package org.fuin.porelo.release;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Finds what lets a fork's pull request run code with this repository's secrets.
 *
 * <p>{@code pull_request_target} runs on a fork's pull request with the secrets, and so does {@code
 * workflow_run} after it; either becomes the fork's code with the secrets once it checks that code
 * out, and the first needs no more than a step that builds. Both are refused here: the first
 * wherever it is a trigger, the second where it takes the pull request's commit, branch or
 * repository.
 */
final class ForkTriggerRule implements FileRule {

    /**
     * A trigger named as a key or in a list: not inside a quoted expression, where it is only
     * compared.
     */
    private static final Pattern TRIGGER_PULL_REQUEST_TARGET =
            Pattern.compile("(^|[\\s\\[,{])pull_request_target(\\s*:|\\s*[\\],}]|\\s*$)");

    /** The same for a run that follows another workflow's. */
    private static final Pattern TRIGGER_WORKFLOW_RUN =
            Pattern.compile("(^|[\\s\\[,{])workflow_run(\\s*:|\\s*[\\],}]|\\s*$)");

    /**
     * What a run after another takes from the pull request that raised it: its commit, branch or
     * repository.
     */
    private static final Pattern PULL_REQUESTS_CODE =
            Pattern.compile(
                    "github\\.event\\.workflow_run\\.(head_sha|head_branch|head_repository|pull_requests)");

    @Override
    public boolean appliesTo(Path relative) {
        return true;
    }

    @Override
    public List<String> check(Path relative, List<String> lines) {
        return forks(lines).stream().map(fork -> relative + ":" + fork).toList();
    }

    @Override
    public String summary(int faults) {
        return faults
                + " workflow(s) a fork's pull request can run with this repository's secrets."
                + " Run on 'pull_request', which a fork gets without them, and keep what needs a secret to a"
                + " workflow on this repository's own commits.";
    }

    /**
     * Finds what lets a fork's pull request run code with this repository's secrets.
     *
     * @param lines One workflow file.
     * @return Each fault as {@code "<line>: <what>"}, possibly none.
     */
    private static List<String> forks(List<String> lines) {
        final List<String> faults = new ArrayList<>();
        boolean afterAnother = false;
        for (int at = 0; at < lines.size(); at++) {
            final String code = WorkflowText.code(lines.get(at));
            if (TRIGGER_PULL_REQUEST_TARGET.matcher(code).find()) {
                faults.add(
                        (at + 1)
                                + ": 'pull_request_target' runs a fork's pull request with this repository's"
                                + " secrets");
            }
            afterAnother |= TRIGGER_WORKFLOW_RUN.matcher(code).find();
        }
        for (int at = 0; afterAnother && at < lines.size(); at++) {
            if (PULL_REQUESTS_CODE.matcher(WorkflowText.code(lines.get(at))).find()) {
                faults.add(
                        (at + 1)
                                + ": a 'workflow_run' that takes the triggering pull request's code runs a fork's"
                                + " code with this repository's secrets");
            }
        }
        return faults;
    }
}
