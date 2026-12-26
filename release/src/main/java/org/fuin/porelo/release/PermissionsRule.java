package org.fuin.porelo.release;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Finds the permissions a workflow grants beyond what {@link #WRITES} allows.
 *
 * <p>Every workflow has {@code permissions:} at its top, read or nothing: without one its token
 * gets the repository's default, which may be write. A job may write only what the list names for
 * it, and {@code write-all} is refused everywhere. A file without {@code jobs:} is no workflow and
 * is not read.
 */
final class PermissionsRule implements FileRule {

    /**
     * The only jobs that may write, by workflow file and job id, and what each may write.
     * Everywhere else a workflow reads or holds nothing: a step it fetches runs beside its token,
     * and a token that can write lets that step push, delete or publish. A new entry is a change to
     * this list, with its reason.
     */
    static final Map<String, Set<String>> WRITES =
            Map.ofEntries(
                    // Deletes this repository's old runs; the shared copy, the same in every
                    // repository.
                    Map.entry("delete-runs.yml/delete", Set.of("actions")),
                    // Cancels the legs of a commit that failed its unit tests, so no machine is
                    // rented for nothing.
                    Map.entry("build.yml/build", Set.of("actions")),
                    // Moves a pin on a branch of its own and opens the pull request for it.
                    Map.entry("machines.yml/refresh", Set.of("contents", "pull-requests")),
                    Map.entry("update.yml/update", Set.of("contents", "pull-requests")),
                    // Moves the pinned packages' versions the same way.
                    Map.entry("update.yml/packages", Set.of("contents", "pull-requests")),
                    // Publishes the documentation site to GitHub Pages.
                    Map.entry("site.yml/publish", Set.of("pages", "id-token")),
                    // Creates porelo-host's release with the runner's gh; no checkout or fetched
                    // action runs in that job.
                    Map.entry("release.yml/publish", Set.of("contents")),
                    // Deletes all but the newest entry of each of the site's caches with the
                    // runner's gh; no checkout or fetched action runs in those jobs.
                    Map.entry("site.yml/prune", Set.of("actions")),
                    Map.entry("shared-rules.yml/prune", Set.of("actions")),
                    Map.entry("workflows.yml/prune", Set.of("actions")),
                    // Deletes all but the newest entry of each cache the Build restored or saved,
                    // the same way; no checkout or fetched action runs in that job.
                    Map.entry("build.yml/prune", Set.of("actions")),
                    // The Windows workflow's job attests that the Windows packages it built were
                    // built here, by this workflow.
                    Map.entry("windows.yml/windows", Set.of("id-token", "attestations")),
                    // Attests the Mac's disk image apart from the jobs that build it and run
                    // tests, so their steps never hold these rights.
                    Map.entry("build.yml/attest-macos", Set.of("id-token", "attestations")));

    /** The key every workflow's jobs stand under, once its comment is taken off. */
    private static final Pattern JOBS = Pattern.compile("^jobs:\\s*$");

    /** A permission and its value, one per line of a map. */
    private static final Pattern GRANT = Pattern.compile("^\\s+([\\w-]+):\\s*(\\S+)\\s*$");

    @Override
    public boolean appliesTo(Path relative) {
        return relative.startsWith("workflows");
    }

    @Override
    public List<String> check(Path relative, List<String> lines) {
        return permissions(relative.getFileName().toString(), lines).stream()
                .map(permission -> relative + ":" + permission)
                .toList();
    }

    @Override
    public String summary(int faults) {
        return faults
                + " permission(s) a workflow's token holds beyond what it needs. A workflow"
                + " reads or holds nothing at its top, and only the jobs check-actions' list names may write,"
                + " each only what the list names for it.";
    }

    /**
     * Finds the permissions a workflow grants beyond what {@link #WRITES} allows.
     *
     * @param file The workflow's file name.
     * @param lines Its lines.
     * @return Each fault as {@code "<line>: <what>"}, possibly none.
     */
    private static List<String> permissions(String file, List<String> lines) {
        final List<String> faults = new ArrayList<>();
        final List<String> code = lines.stream().map(WorkflowText::code).toList();
        final int jobs =
                IntStream.range(0, code.size())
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
                final int depth = WorkflowText.indent(line);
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
            final Set<String> allowed =
                    atTop ? Set.of() : WRITES.getOrDefault(file + "/" + job, Set.of());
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
                                                                            new TreeSet<>(allowed))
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
}
