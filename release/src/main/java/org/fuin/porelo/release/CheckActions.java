package org.fuin.porelo.release;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Checks the workflows and actions under a directory: runs the file rules, the step rules and the
 * Dependabot check, lists every fault with its file, and, when one rule found all of them, picks
 * that rule's summary.
 */
final class CheckActions {

    /** The rules that read a file as a whole, in the order their faults are listed. */
    private final List<FileRule> fileRules =
            List.of(
                    new ForkTriggerRule(),
                    new PermissionsRule(),
                    new FetchedByWritingJobsRule(),
                    new BuildsTwiceRule());

    /** The rules that read each {@code uses:} step, in the order their faults are listed. */
    private final List<StepRule> stepRules =
            List.of(new PinnedUsesRule(), new CheckoutCredentialsRule());

    private final DependabotCheck dependabot = new DependabotCheck();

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
     * @return 0 when no rule finds a fault, {@link Stop#REFUSED} for any fault, {@link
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
        final Map<Rule, Integer> found = new HashMap<>();
        int steps = 0;
        try (Stream<Path> files = Files.walk(directory)) {
            for (final Path file : files.filter(CheckActions::isYaml).sorted().toList()) {
                final Path relative = directory.relativize(file);
                final List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (final FileRule rule : fileRules) {
                    if (rule.appliesTo(relative)) {
                        final List<String> own = rule.check(relative, lines);
                        faults.addAll(own);
                        found.merge(rule, own.size(), Integer::sum);
                    }
                }
                for (int at = 0; at < lines.size(); at++) {
                    final UsesStep step = UsesStep.of(lines.get(at));
                    if (step == null) {
                        continue;
                    }
                    steps++;
                    for (final StepRule rule : stepRules) {
                        final String fault = rule.check(lines, at, step);
                        if (fault != null) {
                            faults.add(relative + ":" + (at + 1) + ": " + fault);
                            found.merge(rule, 1, Integer::sum);
                        }
                    }
                }
            }
            faults.addAll(dependabot.check(directory));
        } catch (IOException ex) {
            err.println("could not read the workflows under " + directory + ": " + ex.getMessage());
            return Stop.UNANSWERED;
        }
        if (!faults.isEmpty()) {
            faults.forEach(err::println);
            // A fault belongs to one rule, so at most one rule can have found them all.
            for (final Map.Entry<Rule, Integer> entry : found.entrySet()) {
                if (entry.getValue() == faults.size()) {
                    final String summary = entry.getKey().summary(faults.size());
                    if (summary != null) {
                        err.println(summary);
                        return Stop.REFUSED;
                    }
                }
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

    private static boolean isYaml(Path file) {
        final String name = file.getFileName().toString();
        return Files.isRegularFile(file) && (name.endsWith(".yml") || name.endsWith(".yaml"));
    }
}
