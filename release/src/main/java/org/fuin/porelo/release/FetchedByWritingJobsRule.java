package org.fuin.porelo.release;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Refuses job and step keys outside the known runner commands beside a writing token: a job that
 * may write holds only commands the runner itself provides, and no fetched code.
 */
final class FetchedByWritingJobsRule implements FileRule {

    /** A name a program reads changes what runs, and no list of such names is complete. */
    private static final Map<String, Set<String>> NO_FETCHED_CODE =
            Map.of(
                    "release.yml/publish",
                    Set.of("GH_TOKEN", "TAG", "VERSION", "ARTIFACT"),
                    "site.yml/prune",
                    Set.of("GH_TOKEN", "KEEP"),
                    "shared-rules.yml/prune",
                    Set.of("GH_TOKEN", "KEEP"),
                    "workflows.yml/prune",
                    Set.of("GH_TOKEN", "KEEP"),
                    "build.yml/prune",
                    Set.of("GH_TOKEN", "KEEP"));

    /** Runner features grow and defaults replace shells, so only known job keys pass. */
    private static final Set<String> RUNNER_JOB_KEYS =
            Set.of(
                    "name",
                    "runs-on",
                    "timeout-minutes",
                    "needs",
                    "if",
                    "permissions",
                    "env",
                    "concurrency",
                    "outputs",
                    "continue-on-error",
                    "steps");

    /** Shell templates can run other programs, so only known command-step keys pass. */
    private static final Set<String> RUNNER_STEP_KEYS =
            Set.of(
                    "name",
                    "id",
                    "if",
                    "run",
                    "env",
                    "working-directory",
                    "timeout-minutes",
                    "continue-on-error");

    @Override
    public boolean appliesTo(Path relative) {
        return relative.startsWith("workflows");
    }

    @Override
    public List<String> check(Path relative, List<String> lines) throws IOException {
        return fetchedByWritingJobs(relative.getFileName().toString(), lines).stream()
                .map(fetched -> relative + ":" + fetched)
                .toList();
    }

    @Override
    public String summary(int faults) {
        return faults
                + " fault(s) in jobs with a writing token; keep these jobs to known runner commands.";
    }

    /**
     * Refuses job and step keys outside the known runner commands beside a writing token.
     *
     * @param file The workflow's file name.
     * @param lines Its lines.
     * @return Each fault with its line or {@code line unknown}, possibly none.
     * @throws IOException If the YAML parser cannot read the input.
     */
    private static List<String> fetchedByWritingJobs(String file, List<String> lines)
            throws IOException {
        final List<String> jobs =
                NO_FETCHED_CODE.keySet().stream()
                        .filter(job -> job.startsWith(file + "/"))
                        .map(job -> job.substring(file.length() + 1))
                        .toList();
        if (jobs.isEmpty()) {
            return List.of();
        }
        final List<String> faults = new ArrayList<>();
        try {
            final WorkflowTree workflow = WorkflowTree.parse(String.join("\n", lines));
            faults.addAll(indirections(workflow, jobs));
            for (final var entry : workflow.data().path("jobs").properties()) {
                final String job = entry.getKey();
                final Set<String> allowedEnv = NO_FETCHED_CODE.get(file + "/" + job);
                if (allowedEnv == null) {
                    continue;
                }
                final JsonPointer path = JsonPointer.compile("/jobs").appendProperty(job);
                final JsonNode definition = entry.getValue();
                final String reason =
                        ": job '" + job + "' writes and so may hold only runner commands";
                if (workflow.data().has("defaults")) {
                    faults.add(
                            workflow.where(JsonPointer.compile("/defaults"), path)
                                    + reason
                                    + "; 'defaults' is not one");
                }
                if (workflow.data().has("env")) {
                    faults.add(
                            workflow.where(JsonPointer.compile("/env"), path)
                                    + ": job '"
                                    + job
                                    + "' writes and so may inherit no workflow env");
                }
                faults.addAll(environment(workflow, definition, path, job, allowedEnv));
                faults.addAll(expressions(workflow, definition, path, job, job, false));
                for (final var property : definition.properties()) {
                    final String key = property.getKey();
                    if (!RUNNER_JOB_KEYS.contains(key)) {
                        faults.add(
                                workflow.where(path.appendProperty(key), path)
                                        + reason
                                        + "; '"
                                        + key
                                        + "' is not one");
                    }
                }
                final JsonNode steps = definition.path("steps");
                final JsonPointer stepsPath = path.appendProperty("steps");
                boolean mappings = steps.isArray();
                if (steps.isArray()) {
                    for (int at = 0; at < steps.size(); at++) {
                        final JsonNode step = steps.path(at);
                        mappings &= step.isObject();
                        if (!step.isObject()) {
                            continue;
                        }
                        final String where =
                                workflow.where(stepsPath.appendIndex(at), path) + reason;
                        faults.addAll(runnerKeys(step, where));
                        faults.addAll(
                                environment(
                                        workflow,
                                        step,
                                        stepsPath.appendIndex(at),
                                        job,
                                        allowedEnv));
                    }
                }
                if (!mappings) {
                    faults.add(
                            workflow.where(stepsPath, path)
                                    + ": job '"
                                    + job
                                    + "' writes and so its steps must be a sequence of mappings");
                }
            }
        } catch (JsonProcessingException ex) {
            faults.add(
                    WorkflowTree.line(ex.getLocation() == null ? -1 : ex.getLocation().getLineNr())
                            + ": invalid YAML: "
                            + ex.getOriginalMessage());
        }
        return faults;
    }

    /** Allows only the environment names explicitly assigned to this protected job. */
    private static List<String> environment(
            WorkflowTree workflow,
            JsonNode scope,
            JsonPointer scopePath,
            String job,
            Set<String> allowed) {
        if (!scope.has("env")) {
            return List.of();
        }
        final JsonNode env = scope.path("env");
        final JsonPointer path = scopePath.appendProperty("env");
        final JsonPointer jobPath = JsonPointer.compile("/jobs").appendProperty(job);
        if (!env.isObject()) {
            return List.of(
                    workflow.where(path, jobPath)
                            + ": job '"
                            + job
                            + "' writes and so its env must be a mapping");
        }
        final List<String> found = new ArrayList<>();
        for (final var entry : env.properties()) {
            final String name = entry.getKey();
            if (!allowed.contains(name)) {
                found.add(
                        workflow.where(path.appendProperty(name), jobPath)
                                + ": job '"
                                + job
                                + "' writes and so may set only "
                                + String.join(", ", new TreeSet<>(allowed))
                                + " in env, not '"
                                + name
                                + "'");
            }
        }
        return found;
    }

    /** Keeps expression data out of command settings while allowing env and if values. */
    private static List<String> expressions(
            WorkflowTree workflow,
            JsonNode node,
            JsonPointer path,
            String job,
            String key,
            boolean allowValue) {
        final List<String> found = new ArrayList<>();
        if (node.isObject()) {
            for (final var entry : node.properties()) {
                final String name = entry.getKey();
                final JsonPointer child = path.appendProperty(name);
                if (name.contains("${{")) {
                    found.add(expression(workflow, child, job, name));
                }
                found.addAll(
                        expressions(
                                workflow,
                                entry.getValue(),
                                child,
                                job,
                                name,
                                allowValue || name.equals("env") || name.equals("if")));
            }
        } else if (node.isArray()) {
            for (int at = 0; at < node.size(); at++) {
                found.addAll(
                        expressions(
                                workflow,
                                node.path(at),
                                path.appendIndex(at),
                                job,
                                key,
                                allowValue));
            }
        } else if (!allowValue && node.isTextual() && node.asText().contains("${{")) {
            found.add(expression(workflow, path, job, key));
        }
        return found;
    }

    /** Names the expression's owning key and source location. */
    private static String expression(
            WorkflowTree workflow, JsonPointer path, String job, String key) {
        return workflow.where(path, JsonPointer.compile("/jobs").appendProperty(job))
                + ": job '"
                + job
                + "' writes and so may take no expression in '"
                + key
                + "'; pass it through env";
    }

    /** Refuses aliases and merge keys in the protected jobs, which hide code from this check. */
    private static List<String> indirections(WorkflowTree workflow, List<String> jobs) {
        final List<String> found = new ArrayList<>();
        for (final WorkflowTree.Indirection use : workflow.indirections()) {
            for (final String job : jobs) {
                final JsonPointer jobPath = JsonPointer.compile("/jobs").appendProperty(job);
                if (use.path().equals(jobPath)
                        || use.path().toString().startsWith(jobPath + "/")
                        || (use.alias() && use.path().equals(JsonPointer.compile("/jobs")))) {
                    found.add(
                            WorkflowTree.line(use.line())
                                    + ": job '"
                                    + job
                                    + "' writes and so may use no YAML "
                                    + use.word());
                }
            }
        }
        return found;
    }

    /** Requires a command string and refuses every step key outside the execution allowlist. */
    private static List<String> runnerKeys(JsonNode step, String where) {
        final List<String> faults = new ArrayList<>();
        for (final var property : step.properties()) {
            final String key = property.getKey();
            if (!RUNNER_STEP_KEYS.contains(key)) {
                faults.add(where + "; '" + key + "' is not one");
            }
        }
        if (!step.path("run").isTextual()) {
            faults.add(where + "; step 'run' must be a string");
        }
        return faults;
    }
}
