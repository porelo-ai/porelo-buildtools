package org.fuin.porelo.release;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Finds a workflow that builds a branch's commit twice: once for its push and once for its pull
 * request.
 *
 * <p>Two Builds of one commit hold a host's runner slots side by side, and a push's verdict is not
 * final after one of them. A push filtered to {@code main}, or to tags alone, builds no task
 * branch; a push without a branch filter, with a pattern, or with {@code branches-ignore} builds
 * every one of them.
 */
final class BuildsTwiceRule implements FileRule {

    @Override
    public boolean appliesTo(Path relative) {
        return relative.startsWith("workflows");
    }

    @Override
    public List<String> check(Path relative, List<String> lines) {
        final String twice = buildsTwice(String.join("\n", lines));
        return twice == null ? List.of() : List.of(relative + ": " + twice);
    }

    @Override
    public String summary(int faults) {
        return faults
                + " workflow(s) that build one commit twice. Build a task's branch by its pull"
                + " request alone and main by its push alone: under 'push', 'branches: [main]', with"
                + " 'tags:' where a release is built from one.";
    }

    /**
     * Finds a workflow that builds a branch's commit twice.
     *
     * @param text the workflow's YAML
     * @return the fault, or {@code null} when the workflow builds each commit once or cannot be
     *     read
     */
    private static @org.jspecify.annotations.Nullable String buildsTwice(String text) {
        final JsonNode data;
        try {
            data = WorkflowTree.read(text);
        } catch (IOException ex) {
            // Only the protected files (release.yml and the four prune workflows) are refused
            // when unreadable, by the rule that reads their jobs, naming why.
            return null;
        }
        if (data == null || !data.isObject()) {
            return null;
        }
        // YAML 1.1 reads a bare 'on' as true; the parser here keeps it as the key "on" or "true".
        final JsonNode on = data.has("on") ? data.get("on") : data.path("true");
        if (!triggers(on, "pull_request")) {
            return null;
        }
        if (!triggers(on, "push")) {
            return null;
        }
        final JsonNode push = on.path("push");
        if (push.isObject()) {
            // A push filtered by tags alone fires for no branch.
            if (!push.has("branches")
                    && !push.has("branches-ignore")
                    && (push.has("tags") || push.has("tags-ignore"))) {
                return null;
            }
            final JsonNode branches = push.path("branches");
            if (branches.isTextual() && branches.asText().equals("main")) {
                return null;
            }
            if (branches.isArray() && !branches.isEmpty()) {
                boolean mainOnly = true;
                for (final JsonNode branch : branches) {
                    mainOnly &= branch.isTextual() && branch.asText().equals("main");
                }
                if (mainOnly) {
                    return null;
                }
            }
        }
        return "builds a branch's commit on its 'push' and its 'pull_request' both";
    }

    /** Whether a workflow's {@code on} names an event, in any of its three forms. */
    private static boolean triggers(JsonNode on, String event) {
        if (on.isTextual()) {
            return on.asText().equals(event);
        }
        if (on.isArray()) {
            for (final JsonNode name : on) {
                if (name.isTextual() && name.asText().equals(event)) {
                    return true;
                }
            }
            return false;
        }
        return on.isObject() && on.has(event);
    }
}
