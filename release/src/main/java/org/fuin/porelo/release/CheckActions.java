package org.fuin.porelo.release;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLParser;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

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
 * stand next to them all the same.
 *
 * <p>Every {@code actions/checkout} step sets {@code persist-credentials: false}: otherwise the
 * job's token stays in the checkout's {@code .git/config}, where every later step can read it. No
 * step is excepted.
 */
final class CheckActions {

    /** {@code uses:} as a key, whether or not it opens a list item, and what follows it. */
    private static final Pattern USES = Pattern.compile("^\\s*(?:-\\s+)?uses:\\s*(\\S+)(.*)$");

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
    private static final java.util.Set<String> FETCHES_A_JDK =
            java.util.Set.of("graalvm/setup-graalvm", "actions/setup-java");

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

    /**
     * The only jobs that may write, by workflow file and job id, and what each may write.
     * Everywhere else a workflow reads or holds nothing: a step it fetches runs beside its token,
     * and a token that can write lets that step push, delete or publish. A new entry is a change to
     * this list, with its reason.
     */
    static final java.util.Map<String, java.util.Set<String>> WRITES =
            java.util.Map.ofEntries(
                    // Deletes this repository's old runs; the shared copy, the same in every
                    // repository.
                    java.util.Map.entry("delete-runs.yml/delete", java.util.Set.of("actions")),
                    // Cancels the legs of a commit that failed its unit tests, so no machine is
                    // rented for nothing.
                    java.util.Map.entry("build.yml/build", java.util.Set.of("actions")),
                    // Moves a pin on a branch of its own and opens the pull request for it.
                    java.util.Map.entry(
                            "machines.yml/refresh", java.util.Set.of("contents", "pull-requests")),
                    java.util.Map.entry(
                            "update.yml/update", java.util.Set.of("contents", "pull-requests")),
                    // Publishes the documentation site to GitHub Pages.
                    java.util.Map.entry("site.yml/publish", java.util.Set.of("pages", "id-token")),
                    // Creates porelo-host's release with the runner's gh; no checkout or fetched
                    // action runs in that job.
                    java.util.Map.entry("release.yml/publish", java.util.Set.of("contents")),
                    // Deletes all but the newest entry of each of the site's caches with the
                    // runner's
                    // gh; no checkout or fetched action runs in those jobs.
                    java.util.Map.entry("site.yml/prune", java.util.Set.of("actions")),
                    java.util.Map.entry("shared-rules.yml/prune", java.util.Set.of("actions")),
                    java.util.Map.entry("workflows.yml/prune", java.util.Set.of("actions")),
                    // Deletes all but the newest entry of each cache the Build restored or saved,
                    // the same way; no checkout or fetched action runs in that job.
                    java.util.Map.entry("build.yml/prune", java.util.Set.of("actions")),
                    // The Build's Windows job attests that the interface's ZIP was built here, by
                    // this workflow.
                    java.util.Map.entry(
                            "build.yml/windows", java.util.Set.of("id-token", "attestations")),
                    // The Windows workflow's job attests that the Windows packages it built were
                    // built here, by this workflow.
                    java.util.Map.entry(
                            "windows.yml/windows", java.util.Set.of("id-token", "attestations")));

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

    /** Duplicate keys must not hide code from the protected jobs' structural check. */
    private static final ObjectMapper YAML =
            new ObjectMapper(
                    new YAMLFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION));

    /** The key every workflow's jobs stand under, once its comment is taken off. */
    private static final Pattern JOBS = Pattern.compile("^jobs:\\s*$");

    /** A permission and its value, one per line of a map. */
    private static final Pattern GRANT = Pattern.compile("^\\s+([\\w-]+):\\s*(\\S+)\\s*$");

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

    /** The readable version beside a pin. */
    private static final Pattern VERSION = Pattern.compile("^\\s*#\\s*v?\\d+\\.\\d+\\.\\d+(\\s|$)");

    private final PrintStream out;

    private final PrintStream err;

    /**
     * Constructor.
     *
     * @param out where the result goes
     * @param err where a refusal goes
     */
    CheckActions(PrintStream out, PrintStream err) {
        this.out = out;
        this.err = err;
    }

    /**
     * Checks every workflow and action under a directory.
     *
     * @param directory usually the repository's {@code .github}
     * @return 0 when every step is pinned, {@link Stop#REFUSED} when one is not, {@link
     *     Stop#UNANSWERED} when the files cannot be read
     */
    int check(Path directory) {
        if (!Files.isDirectory(directory)) {
            err.println(
                    "there is no "
                            + directory
                            + " to check - run this from the repository's root, or name"
                            + " the directory");
            return Stop.UNANSWERED;
        }
        final List<String> faults = new ArrayList<>();
        int steps = 0;
        int forkFaults = 0;
        int permissionFaults = 0;
        int checkoutFaults = 0;
        int writingJobFaults = 0;
        int doubleBuildFaults = 0;
        try (Stream<Path> files = Files.walk(directory)) {
            for (final Path file : files.filter(CheckActions::isYaml).sorted().toList()) {
                final List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (final String fork : forks(lines)) {
                    faults.add(directory.relativize(file) + ":" + fork);
                    forkFaults++;
                }
                if (directory.relativize(file).startsWith("workflows")) {
                    for (final String permission :
                            permissions(file.getFileName().toString(), lines)) {
                        faults.add(directory.relativize(file) + ":" + permission);
                        permissionFaults++;
                    }
                    for (final String fetched :
                            fetchedByWritingJobs(file.getFileName().toString(), lines)) {
                        faults.add(directory.relativize(file) + ":" + fetched);
                        writingJobFaults++;
                    }
                    final String twice = buildsTwice(String.join("\n", lines));
                    if (twice != null) {
                        faults.add(directory.relativize(file) + ": " + twice);
                        doubleBuildFaults++;
                    }
                }
                for (int at = 0; at < lines.size(); at++) {
                    final Matcher uses = USES.matcher(lines.get(at));
                    if (!uses.matches()) {
                        continue;
                    }
                    steps++;
                    final String reference = unquoted(uses.group(1));
                    final String fault = fault(reference, uses.group(2));
                    if (fault != null) {
                        faults.add(directory.relativize(file) + ":" + (at + 1) + ": " + fault);
                    }
                    final String credentials =
                            reference.startsWith(CHECKOUT + "@") ? credentials(lines, at) : null;
                    if (credentials != null) {
                        faults.add(
                                directory.relativize(file) + ":" + (at + 1) + ": " + credentials);
                        checkoutFaults++;
                    }
                }
            }
            faults.addAll(dependabot(directory));
        } catch (IOException ex) {
            err.println("could not read the workflows under " + directory + ": " + ex.getMessage());
            return Stop.UNANSWERED;
        }
        if (!faults.isEmpty()) {
            faults.forEach(err::println);
            if (writingJobFaults == faults.size()) {
                err.println(
                        faults.size()
                                + " fault(s) in jobs with a writing token; keep these jobs to known runner commands.");
                return Stop.REFUSED;
            }
            if (doubleBuildFaults == faults.size()) {
                err.println(
                        faults.size()
                                + " workflow(s) that build one commit twice. Build a task's branch by its pull"
                                + " request alone and main by its push alone: under 'push', 'branches: [main]', with"
                                + " 'tags:' where a release is built from one.");
                return Stop.REFUSED;
            }
            if (forkFaults == faults.size()) {
                err.println(
                        faults.size()
                                + " workflow(s) a fork's pull request can run with this repository's secrets."
                                + " Run on 'pull_request', which a fork gets without them, and keep what needs a secret to a"
                                + " workflow on this repository's own commits.");
                return Stop.REFUSED;
            }
            if (checkoutFaults == faults.size()) {
                err.println(
                        faults.size()
                                + " checkout(s) that leave the job's token in .git/config for every later"
                                + " step. Give each actions/checkout step 'persist-credentials: false' under its 'with:';"
                                + " a step that must push with git is named in the channel, never excepted here.");
                return Stop.REFUSED;
            }
            if (permissionFaults == faults.size()) {
                err.println(
                        faults.size()
                                + " permission(s) a workflow's token holds beyond what it needs. A workflow"
                                + " reads or holds nothing at its top, and only the jobs check-actions' list names may write,"
                                + " each only what the list names for it.");
                return Stop.REFUSED;
            }
            err.println(
                    faults.size()
                            + " fault(s) in what the build runs or in what moves it. Pin each step to"
                            + " the commit its version stands for, with the version beside it:");
            err.println("    uses: owner/action@<40-digit commit> # v1.2.3");
            err.println(
                    "The commit is the one the release tag points at: gh api"
                            + " repos/<owner>/<action>/commits/v1.2.3 --jq .sha. Dependabot keeps the pins current.");
            return Stop.REFUSED;
        }
        out.println(
                "OK    "
                        + steps
                        + " step(s) under "
                        + directory
                        + ", each pinned to a commit or its own");
        return 0;
    }

    /**
     * Finds a workflow that builds a branch's commit twice: once for its push and once for its pull
     * request.
     *
     * <p>Two Builds of one commit hold a host's runner slots side by side, and a push's verdict is
     * not final after one of them. A push filtered to {@code main}, or to tags alone, builds no
     * task branch; a push without a branch filter, with a pattern, or with {@code branches-ignore}
     * builds every one of them.
     *
     * @param text the workflow's YAML
     * @return the fault, or {@code null} when the workflow builds each commit once or cannot be
     *     read
     */
    static @org.jspecify.annotations.Nullable String buildsTwice(String text) {
        final JsonNode data;
        try {
            data = YAML.readTree(text);
        } catch (IOException ex) {
            // An unreadable workflow is refused by the check that reads its jobs, naming why.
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

    /**
     * Finds what lets a fork's pull request run code with this repository's secrets.
     *
     * <p>{@code pull_request_target} runs on a fork's pull request with the secrets, and so does
     * {@code workflow_run} after it; either becomes the fork's code with the secrets once it checks
     * that code out, and the first needs no more than a step that builds. Both are refused here:
     * the first wherever it is a trigger, the second where it takes the pull request's commit,
     * branch or repository.
     *
     * @param lines One workflow file.
     * @return Each fault as {@code "<line>: <what>"}, possibly none.
     */
    static List<String> forks(List<String> lines) {
        final List<String> faults = new ArrayList<>();
        boolean afterAnother = false;
        for (int at = 0; at < lines.size(); at++) {
            final String code = code(lines.get(at));
            if (TRIGGER_PULL_REQUEST_TARGET.matcher(code).find()) {
                faults.add(
                        (at + 1)
                                + ": 'pull_request_target' runs a fork's pull request with this repository's"
                                + " secrets");
            }
            afterAnother |= TRIGGER_WORKFLOW_RUN.matcher(code).find();
        }
        for (int at = 0; afterAnother && at < lines.size(); at++) {
            if (PULL_REQUESTS_CODE.matcher(code(lines.get(at))).find()) {
                faults.add(
                        (at + 1)
                                + ": a 'workflow_run' that takes the triggering pull request's code runs a fork's"
                                + " code with this repository's secrets");
            }
        }
        return faults;
    }

    /**
     * Finds the permissions a workflow grants beyond what {@link #WRITES} allows.
     *
     * <p>Every workflow has {@code permissions:} at its top, read or nothing: without one its token
     * gets the repository's default, which may be write. A job may write only what the list names
     * for it, and {@code write-all} is refused everywhere. A file without {@code jobs:} is no
     * workflow and is not read.
     *
     * @param file The workflow's file name.
     * @param lines Its lines.
     * @return Each fault as {@code "<line>: <what>"}, possibly none.
     */
    static List<String> permissions(String file, List<String> lines) {
        final List<String> faults = new ArrayList<>();
        final List<String> code = lines.stream().map(CheckActions::code).toList();
        final int jobs =
                java.util.stream.IntStream.range(0, code.size())
                        .filter(at -> JOBS.matcher(code.get(at)).matches())
                        .findFirst()
                        .orElse(-1);
        if (jobs < 0) {
            return faults;
        }
        boolean top = false;
        String job = null;
        // Read from the file, not assumed: a job is as deep as the first key under 'jobs:', and
        // its own keys as deep as its first.
        int jobIndent = -1;
        int keyIndent = -1;
        for (int at = 0; at < code.size(); at++) {
            final String line = code.get(at);
            if (at > jobs && !line.isBlank()) {
                final int depth = indent(line);
                if (depth == 0) {
                    job = null;
                } else if (jobIndent < 0 || depth == jobIndent) {
                    jobIndent = depth;
                    job = line.strip().replaceFirst(":.*$", "");
                    keyIndent = -1;
                    continue;
                } else if (job != null && keyIndent < 0 && depth > jobIndent) {
                    keyIndent = depth;
                }
            }
            final Matcher key = Pattern.compile("^( *)permissions:\\s*(.*?)\\s*$").matcher(line);
            if (!key.matches()) {
                continue;
            }
            final boolean atTop = key.group(1).isEmpty();
            if (!atTop && (job == null || key.group(1).length() != keyIndent)) {
                continue;
            }
            top |= atTop;
            final String where = atTop ? "at its top" : "in job '" + job + "'";
            final java.util.Set<String> allowed =
                    atTop
                            ? java.util.Set.of()
                            : WRITES.getOrDefault(file + "/" + job, java.util.Set.of());
            final String inline = key.group(2);
            if (!inline.isEmpty()) {
                if (inline.equals("write-all")) {
                    faults.add(
                            (at + 1)
                                    + ": 'write-all' "
                                    + where
                                    + " lets every step write everything; name each"
                                    + " permission");
                } else if (!inline.equals("read-all") && !inline.equals("{}")) {
                    faults.add(
                            (at + 1)
                                    + ": 'permissions: "
                                    + inline
                                    + "' "
                                    + where
                                    + " is not read-all, {} or a"
                                    + " map");
                }
                continue;
            }
            for (int next = at + 1; next < code.size(); next++) {
                final Matcher grant = GRANT.matcher(code.get(next));
                if (code.get(next).isBlank()) {
                    continue;
                }
                if (!grant.matches()
                        || code.get(next).indexOf(grant.group(1)) <= key.group(1).length()) {
                    break;
                }
                if (grant.group(2).equals("write") && !allowed.contains(grant.group(1))) {
                    faults.add(
                            (next + 1)
                                    + ": '"
                                    + grant.group(1)
                                    + ": write' "
                                    + where
                                    + "; "
                                    + (atTop
                                            ? "the top reads or holds nothing, and a job that writes says so in its own block"
                                            : "the check's list allows "
                                                    + (allowed.isEmpty()
                                                            ? "no write there"
                                                            : "only "
                                                                    + String.join(
                                                                            ", ",
                                                                            new java.util.TreeSet<>(
                                                                                    allowed))
                                                                    + " there")));
                }
            }
        }
        if (!top) {
            faults.add(
                    0,
                    (jobs + 1)
                            + ": no 'permissions:' at its top, so its token gets the repository's default,"
                            + " which may be write; add 'permissions:' with 'contents: read', or '{}'");
        }
        return faults;
    }

    /**
     * Refuses job and step keys outside the known runner commands beside a writing token.
     *
     * @param file The workflow's file name.
     * @param lines Its lines.
     * @return Each fault with its line or {@code line unknown}, possibly none.
     * @throws IOException If the YAML parser cannot read the input.
     */
    static List<String> fetchedByWritingJobs(String file, List<String> lines) throws IOException {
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
            final Workflow workflow = workflow(String.join("\n", lines), jobs);
            faults.addAll(workflow.faults());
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
                faults.addAll(workflow.environment(definition, path, job, allowedEnv));
                faults.addAll(workflow.expressions(definition, path, job, job, false));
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
                                workflow.environment(
                                        step, stepsPath.appendIndex(at), job, allowedEnv));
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
                    line(ex.getLocation() == null ? -1 : ex.getLocation().getLineNr())
                            + ": invalid YAML: "
                            + ex.getOriginalMessage());
        }
        return faults;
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

    /** A workflow tree, its source lines, and faults for protected jobs' YAML indirection. */
    private record Workflow(JsonNode data, Map<JsonPointer, Integer> lines, List<String> faults) {
        /** Falls back to the job's token location when a child token has no source location. */
        String where(JsonPointer path, JsonPointer job) {
            final int at = lines.getOrDefault(path, -1);
            return line(at > 0 ? at : lines.getOrDefault(job, -1));
        }

        /** Allows only the environment names explicitly assigned to this protected job. */
        List<String> environment(
                JsonNode scope, JsonPointer scopePath, String job, Set<String> allowed) {
            if (!scope.has("env")) {
                return List.of();
            }
            final JsonNode env = scope.path("env");
            final JsonPointer path = scopePath.appendProperty("env");
            final JsonPointer jobPath = JsonPointer.compile("/jobs").appendProperty(job);
            if (!env.isObject()) {
                return List.of(
                        where(path, jobPath)
                                + ": job '"
                                + job
                                + "' writes and so its env must be a mapping");
            }
            final List<String> found = new ArrayList<>();
            for (final var entry : env.properties()) {
                final String name = entry.getKey();
                if (!allowed.contains(name)) {
                    found.add(
                            where(path.appendProperty(name), jobPath)
                                    + ": job '"
                                    + job
                                    + "' writes and so may set only "
                                    + String.join(", ", new java.util.TreeSet<>(allowed))
                                    + " in env, not '"
                                    + name
                                    + "'");
                }
            }
            return found;
        }

        /** Keeps expression data out of command settings while allowing env and if values. */
        List<String> expressions(
                JsonNode node, JsonPointer path, String job, String key, boolean allowValue) {
            final List<String> found = new ArrayList<>();
            if (node.isObject()) {
                for (final var entry : node.properties()) {
                    final String name = entry.getKey();
                    final JsonPointer child = path.appendProperty(name);
                    if (name.contains("${{")) {
                        found.add(expression(child, job, name));
                    }
                    found.addAll(
                            expressions(
                                    entry.getValue(),
                                    child,
                                    job,
                                    name,
                                    allowValue || name.equals("env") || name.equals("if")));
                }
            } else if (node.isArray()) {
                for (int at = 0; at < node.size(); at++) {
                    found.addAll(
                            expressions(node.path(at), path.appendIndex(at), job, key, allowValue));
                }
            } else if (!allowValue && node.isTextual() && node.asText().contains("${{")) {
                found.add(expression(path, job, key));
            }
            return found;
        }

        /** Names the expression's owning key and source location. */
        private String expression(JsonPointer path, String job, String key) {
            return where(path, JsonPointer.compile("/jobs").appendProperty(job))
                    + ": job '"
                    + job
                    + "' writes and so may take no expression in '"
                    + key
                    + "'; pass it through env";
        }
    }

    /** Names missing source locations explicitly instead of inventing a line number. */
    private static String line(int number) {
        return number > 0 ? Integer.toString(number) : "line unknown";
    }

    /**
     * Reads one mapping, retaining locations and refusing indirection in protected job paths.
     *
     * @param text The workflow's YAML.
     * @param jobs The job ids that may run no fetched code.
     * @return Its tree, token locations, and alias or merge-key faults.
     * @throws IOException If parsing fails.
     */
    private static Workflow workflow(String text, List<String> jobs) throws IOException {
        final JsonNode data;
        try (var parser = YAML.createParser(text)) {
            data = YAML.readTree(parser);
            if (parser.nextToken() != null) {
                throw new JsonParseException(parser, "expected exactly one YAML document");
            }
            if (data == null || !data.isObject()) {
                throw new JsonParseException(parser, "expected a YAML mapping");
            }
        }
        final Map<JsonPointer, Integer> lines = new HashMap<>();
        final List<String> faults = new ArrayList<>();
        try (var parser = (YAMLParser) YAML.createParser(text)) {
            JsonToken token;
            while ((token = parser.nextToken()) != null) {
                if (token.isStructEnd()) {
                    continue;
                }
                final JsonPointer path = parser.getParsingContext().pathAsPointer();
                lines.putIfAbsent(path, parser.currentTokenLocation().getLineNr());
                final boolean alias = parser.isCurrentAlias();
                final boolean merge =
                        token == JsonToken.FIELD_NAME && "<<".equals(parser.currentName());
                if (!alias && !merge) {
                    continue;
                }
                for (final String job : jobs) {
                    final JsonPointer jobPath = JsonPointer.compile("/jobs").appendProperty(job);
                    if (path.equals(jobPath)
                            || path.toString().startsWith(jobPath + "/")
                            || (alias && path.equals(JsonPointer.compile("/jobs")))) {
                        faults.add(
                                line(parser.currentTokenLocation().getLineNr())
                                        + ": job '"
                                        + job
                                        + "' writes and so may use no YAML "
                                        + (alias
                                                ? "alias ('*" + parser.getText() + "')"
                                                : "merge key"));
                    }
                }
            }
        }
        return new Workflow(data, lines, faults);
    }

    /**
     * Says what is missing from what keeps the pins current: a pin nobody moves rots.
     *
     * @param directory The repository's {@code .github}.
     * @return The faults, possibly none.
     * @throws IOException If the configuration cannot be read.
     */
    static List<String> dependabot(Path directory) throws IOException {
        final Path config =
                Files.isRegularFile(directory.resolve("dependabot.yml"))
                        ? directory.resolve("dependabot.yml")
                        : directory.resolve("dependabot.yaml");
        if (!Files.isRegularFile(config)) {
            return List.of(
                    "dependabot.yml: missing, so nothing moves the pins; add one for the github-actions ecosystem");
        }
        // Read as Dependabot reads it: a comment that names what is missing is not what is missing.
        final String text = uncommented(Files.readString(config, StandardCharsets.UTF_8));
        final List<String> faults = new ArrayList<>();
        if (!text.contains("github-actions")) {
            faults.add(
                    "dependabot.yml: no github-actions ecosystem, so nothing moves the workflows' pins");
        }
        final boolean localActions;
        try (Stream<Path> entries =
                Files.isDirectory(directory.resolve("actions"))
                        ? Files.list(directory.resolve("actions"))
                        : Stream.empty()) {
            localActions = entries.anyMatch(Files::isDirectory);
        }
        if (localActions && !text.contains("/.github/actions/*")) {
            faults.add(
                    "dependabot.yml: does not watch /.github/actions/*, so the local actions' pins never move");
        }
        // Both asked of each github-actions entry itself: a grouped docker or maven entry beside it
        // says nothing about how the actions move.
        for (final String entry : entries(text)) {
            if (!java.util.regex.Pattern.compile("package-ecosystem:\\s*[\"']?github-actions")
                    .matcher(entry)
                    .find()) {
                continue;
            }
            // A release younger than three days is not taken, as with every other pin.
            final java.util.regex.Matcher cooldown =
                    java.util.regex.Pattern.compile("default-days:\\s*(\\d+)").matcher(entry);
            if (!cooldown.find() || Integer.parseInt(cooldown.group(1)) < 3) {
                faults.add(
                        "dependabot.yml: the github-actions entry has no 'cooldown: default-days: 3' or more,"
                                + " so a release is taken the day it appears");
            }
            // One pull request per update is one CI run per update.
            if (!java.util.regex.Pattern.compile("(?m)^\\s*groups:").matcher(entry).find()) {
                faults.add(
                        "dependabot.yml: the github-actions entry has no 'groups:', so every moved action is a"
                                + " pull request and a CI run of its own");
            }
        }
        // The Maven a build downloads is checked against its digest like everything else it runs.
        final Path wrapper =
                directory.toAbsolutePath().getParent() == null
                        ? null
                        : directory
                                .toAbsolutePath()
                                .getParent()
                                .resolve(".mvn/wrapper/maven-wrapper.properties");
        if (wrapper != null
                && Files.isRegularFile(wrapper)
                && !Files.readString(wrapper, StandardCharsets.UTF_8)
                        .contains("distributionSha256Sum=")) {
            faults.add(
                    ".mvn/wrapper/maven-wrapper.properties: no distributionSha256Sum, so the Maven mvnw downloads"
                            + " is not checked against its digest");
        }
        // The Gradle a Gradle repository downloads, held as Maven's is: a version of its own, and
        // its digest.
        final Path gradle =
                directory.toAbsolutePath().getParent() == null
                        ? null
                        : directory
                                .toAbsolutePath()
                                .getParent()
                                .resolve("gradle/wrapper/gradle-wrapper.properties");
        if (gradle != null && Files.isRegularFile(gradle)) {
            final String properties = Files.readString(gradle, StandardCharsets.UTF_8);
            if (!properties.contains("distributionSha256Sum=")) {
                faults.add(
                        "gradle/wrapper/gradle-wrapper.properties: no distributionSha256Sum, so the Gradle gradlew"
                                + " downloads is not checked against its digest");
            }
            if (!java.util.regex.Pattern.compile(
                            "(?m)^distributionUrl=.*/gradle-\\d+(\\.\\d+)+-(bin|all)\\.zip\\s*$")
                    .matcher(properties)
                    .find()) {
                faults.add(
                        "gradle/wrapper/gradle-wrapper.properties: its distributionUrl names no version, so what it"
                                + " downloads can change under the same name");
            }
        }
        return faults;
    }

    /**
     * Returns YAML without its comments: a line that starts with {@code #}, and a {@code #} after a
     * blank outside quotes to the end of its line. Each line stays where it was, so what follows is
     * still read as written.
     *
     * @param text The YAML.
     * @return The same lines, with every comment taken out.
     */
    static String uncommented(String text) {
        return String.join("\n", Stream.of(text.split("\n", -1)).map(CheckActions::code).toList());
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
    private static String code(String line) {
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
     * Splits a Dependabot configuration into its update entries, each from its {@code -
     * package-ecosystem:} line to the next.
     *
     * @param text The configuration.
     * @return The entries' text, in order.
     */
    static List<String> entries(String text) {
        final List<String> entries = new ArrayList<>();
        final java.util.regex.Matcher start =
                java.util.regex.Pattern.compile("(?m)^\\s*-\\s*package-ecosystem:").matcher(text);
        int from = -1;
        while (start.find()) {
            if (from >= 0) {
                entries.add(text.substring(from, start.start()));
            }
            from = start.start();
        }
        if (from >= 0) {
            entries.add(text.substring(from));
        }
        return entries;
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
    static @org.jspecify.annotations.Nullable String credentials(List<String> lines, int uses) {
        int item = uses;
        while (item > 0 && !code(lines.get(item)).stripLeading().startsWith("- ")) {
            item--;
        }
        final int dash = indent(lines.get(item));
        String name = null;
        boolean inWith = false;
        int withIndent = -1;
        for (int at = item; at < lines.size(); at++) {
            final String line = code(lines.get(at));
            if (line.isBlank()) {
                continue;
            }
            final String key =
                    at == item ? line.stripLeading().substring(2).stripLeading() : line.strip();
            final int keyIndent = at == item ? line.indexOf(key) : indent(line);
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
                name = unquoted(key.substring("name:".length()).strip());
            }
        }
        return (name == null ? "step at line " + (item + 1) : "step '" + name + "'")
                + " checks out without 'persist-credentials: false', so the job's token stays in .git/config for"
                + " every later step";
    }

    private static int indent(String line) {
        return line.length() - line.stripLeading().length();
    }

    /**
     * Says what is wrong with one step, or nothing.
     *
     * @param reference what {@code uses:} names
     * @param rest what follows it on the line
     * @return the fault, or {@code null}
     */
    static @org.jspecify.annotations.Nullable String fault(String reference, String rest) {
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

    private static String unquoted(String value) {
        if (value.length() >= 2
                && (value.startsWith("'") && value.endsWith("'")
                        || value.startsWith("\"") && value.endsWith("\""))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static boolean isYaml(Path file) {
        final String name = file.getFileName().toString();
        return Files.isRegularFile(file) && (name.endsWith(".yml") || name.endsWith(".yaml"));
    }
}
