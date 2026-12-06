package org.fuin.porelo.release;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The commands that check a repository, with the arguments each takes. */
final class RepositoryChecks {

    private RepositoryChecks() {
        throw new UnsupportedOperationException("Utility class");
    }

    /** Checks one root. */
    @FunctionalInterface
    interface RootCheck {

        /**
         * Checks.
         *
         * @param call what the check talks to
         * @param root the root to check
         * @return the exit code
         */
        int check(Invocation call, Path root);
    }

    /**
     * A command whose one argument is the root to check, which may be left out.
     *
     * @param usage what is said when there are more arguments than that
     * @param fallback the root when none is given
     * @param refusesOption whether a single argument that is an option is no root either
     * @param check what checks a root
     * @return the command
     */
    static Command root(String usage, String fallback, boolean refusesOption, RootCheck check) {
        return (rest, call) -> {
            if (rest.size() > 1
                    || (refusesOption && rest.size() == 1 && rest.getFirst().startsWith("--"))) {
                return Usage.print(call.err(), usage);
            }
            return check.check(call, Path.of(rest.isEmpty() ? fallback : rest.getFirst()));
        };
    }

    static int checkShared(List<String> rest, Invocation call) {
        final Options options = Options.parse(rest, Set.of(), Set.of());
        if (options == null) {
            return Usage.print(call.err(), "check-shared [FILES|DIRECTORIES]");
        }
        return new CheckShared(call.out(), call.err())
                .check(
                        (options.positional().isEmpty()
                                        ? List.of("AGENTS.md")
                                        : options.positional())
                                .stream().map(Path::of).toList());
    }

    static int checkCommits(List<String> rest, Invocation call) {
        final PrintStream err = call.err();
        final Options options = Options.parse(rest, Set.of(), Set.of("--outside", "--event"));
        final boolean event = options != null && options.flag("--event");
        if (options == null
                || (event
                        ? !options.positional().isEmpty() || options.flag("--outside")
                        : options.positional().size() != 1)) {
            return Usage.print(err, "check-commits RANGE [--outside] | check-commits --event");
        }
        // git is read where the command runs: a repository's root.
        final CheckCommits check =
                new CheckCommits(call.out(), err, CheckCommits.Git.in(Path.of("."), Map.of()));
        if (!event) {
            return check.check(options.positional().getFirst(), options.flag("--outside"));
        }
        return check.checkEvent(call.env());
    }

    static int checkPushes(List<String> rest, Invocation call) {
        final PrintStream out = call.out();
        final PrintStream err = call.err();
        final Options options = Options.parse(rest, Set.of("--since"), Set.of());
        final String since = options == null ? null : options.value("--since");
        if (options == null
                || !options.positional().isEmpty()
                || since == null
                || !since.matches("[1-9][0-9]{0,3}")) {
            return Usage.print(err, "check-pushes --since HOURS");
        }
        // The pushes' commits are read where the command runs: a repository's root that holds them.
        final Path here = Path.of(".");
        return new CheckPushes(
                        out,
                        err,
                        call.web(),
                        call.env(),
                        java.time.Clock.systemUTC(),
                        range ->
                                new CheckCommits(out, err, CheckCommits.Git.in(here, Map.of()))
                                        .check(range, false))
                .check(java.time.Duration.ofHours(Integer.parseInt(since)));
    }

    static int checkReleases(List<String> rest, Invocation call) {
        final List<String> required = new java.util.ArrayList<>();
        String file = null;
        for (int at = 0; at < rest.size(); at++) {
            if ("--requires".equals(rest.get(at))
                    && at + 1 < rest.size()
                    && rest.get(at + 1).matches("[^:\\s]+:[^:\\s]+")) {
                required.add(rest.get(++at));
            } else if (file == null && !rest.get(at).startsWith("--")) {
                file = rest.get(at);
            } else {
                file = null;
                break;
            }
        }
        if (file == null) {
            return Usage.print(
                    call.err(), "check-releases EFFECTIVE-POM [--requires GROUP:ARTIFACT]...");
        }
        return new CheckReleases(call.out(), call.err()).check(Path.of(file), required);
    }

    static int checkDocSite(List<String> rest, Invocation call) {
        return rest.size() > 2
                ? Usage.print(
                        call.err(),
                        "check-doc-site [DOC DIRECTORY, default doc] [MKDOCS FILE, default"
                                + " mkdocs.yml]")
                : new CheckDocSite(call.out(), call.err())
                        .check(
                                Path.of(rest.isEmpty() ? "doc" : rest.getFirst()),
                                Path.of(rest.size() < 2 ? "mkdocs.yml" : rest.get(1)));
    }

    static int checkDeploy(List<String> rest, Invocation call) {
        return rest.size() != 1
                ? Usage.print(call.err(), "check-deploy DEPLOY-LOG")
                : new CheckDeploy(call.out(), call.err()).check(Path.of(rest.getFirst()));
    }

    static int checkLinkage(List<String> rest, PrintStream out, PrintStream err) {
        return checkLinkage(rest, out, err, CheckLinkage.ElfReader.READELF);
    }

    static int checkPackageVersion(
            List<String> rest,
            PrintStream out,
            PrintStream err,
            CheckPackageVersion.PackageMetadata metadata) {
        return rest.size() != 4
                ? Usage.print(err, "check-package-version NAME PROJECT-VERSION RUN DIRECTORY")
                : new CheckPackageVersion(out, err, metadata)
                        .check(rest.get(0), rest.get(1), rest.get(2), Path.of(rest.get(3)));
    }

    /** The command line of {@code check-package-notices}. */
    static final String NOTICES_CHECK_USAGE =
            "check-package-notices NAME DIRECTORY [--own GROUP:ARTIFACT-REGEX]"
                    + " [--require GROUP:ARTIFACT]...";

    static int checkPackageNotices(
            List<String> rest,
            PrintStream out,
            PrintStream err,
            CheckPackageNotices.PackageFiles files) {
        // One pass, so an option's value is always the word after it: --require is repeated, which
        // Options keeps one value of.
        final List<String> required = new java.util.ArrayList<>();
        final List<String> positional = new java.util.ArrayList<>();
        String own = null;
        for (int i = 0; i < rest.size(); i++) {
            final String arg = rest.get(i);
            final int equals = arg.indexOf('=');
            final String name = arg.startsWith("--") && equals > 0 ? arg.substring(0, equals) : arg;
            if (name.equals("--require") || name.equals("--own")) {
                final String value;
                if (equals > 0 && arg.startsWith("--")) {
                    value = arg.substring(equals + 1);
                } else if (i + 1 < rest.size() && !rest.get(i + 1).startsWith("--")) {
                    value = rest.get(++i);
                } else {
                    return Usage.print(err, NOTICES_CHECK_USAGE);
                }
                if (name.equals("--own")) {
                    own = value;
                } else {
                    required.add(value);
                }
            } else if (arg.startsWith("--")) {
                return Usage.print(err, NOTICES_CHECK_USAGE);
            } else {
                positional.add(arg);
            }
        }
        if (positional.size() != 2
                || !required.stream().allMatch(one -> one.matches("[^:\\s]+:[^:\\s]+"))) {
            return Usage.print(err, NOTICES_CHECK_USAGE);
        }
        final java.util.regex.Pattern pattern;
        try {
            pattern = own == null ? CheckPackageNotices.OWN : java.util.regex.Pattern.compile(own);
        } catch (java.util.regex.PatternSyntaxException ex) {
            return Usage.print(err, NOTICES_CHECK_USAGE);
        }
        return new CheckPackageNotices(out, err, files)
                .check(positional.get(0), Path.of(positional.get(1)), pattern, required);
    }

    /** Parses linkage arguments with an injectable ELF reader and the real CPU reader. */
    static int checkLinkage(
            List<String> rest, PrintStream out, PrintStream err, CheckLinkage.ElfReader reader) {
        return checkLinkage(rest, out, err, reader, CheckLinkage.CpuReader.IMAGE);
    }

    /** Parses linkage arguments before either reader can open a binary. */
    static int checkLinkage(
            List<String> rest,
            PrintStream out,
            PrintStream err,
            CheckLinkage.ElfReader reader,
            CheckLinkage.CpuReader cpuReader) {
        final java.util.Map<String, CheckLinkage.Declared> declared =
                new java.util.LinkedHashMap<>();
        final java.util.Map<String, String> ceilings = new java.util.LinkedHashMap<>();
        final List<Path> binaries = new java.util.ArrayList<>();
        boolean wrong = false;
        boolean declaredOnly = false;
        String march = null;
        for (int at = 0; at < rest.size() && !wrong; at++) {
            final String argument = rest.get(at);
            if ("--declared-only".equals(argument)) {
                declaredOnly = true;
            } else if ("--declare".equals(argument) && at + 1 < rest.size()) {
                final java.util.Map.Entry<String, CheckLinkage.Declared> one =
                        CheckLinkage.declared(rest.get(++at));
                wrong = one == null;
                if (one != null) {
                    declared.put(one.getKey(), one.getValue());
                }
            } else if ("--march".equals(argument) && at + 1 < rest.size()) {
                march = rest.get(++at);
            } else if ("--ceiling".equals(argument)
                    && at + 1 < rest.size()
                    && rest.get(at + 1).matches("[A-Z]+=[0-9]+(\\.[0-9]+)*")) {
                final String[] ceiling = rest.get(++at).split("=", 2);
                ceilings.put(ceiling[0], ceiling[1]);
            } else if (!argument.startsWith("--")) {
                binaries.add(Path.of(argument));
            } else {
                wrong = true;
            }
        }
        final boolean unknownMarch = march != null && !CheckLinkage.BASELINES.containsKey(march);
        if (wrong || unknownMarch || declared.isEmpty() || binaries.isEmpty()) {
            return Usage.print(
                    err,
                    "check-linkage [--declared-only] --declare LIBRARY=PREFIX:FLOOR..."
                            + " [--ceiling PREFIX=VERSION]... [--march x86-64] BINARY...");
        }
        return new CheckLinkage(out, err, reader, cpuReader)
                .check(binaries, declared, ceilings, declaredOnly, march);
    }
}
