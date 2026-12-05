package org.fuin.porelo.release;

import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** The commands that read or change a bill of materials, with the arguments each takes. */
final class BillCommands {

    private static final String NOTICES_USAGE =
            "third-party-notices CLASSPATH-FILE BILL JDK-HOME OUT [--own GROUP:ARTIFACT-REGEX]";

    private BillCommands() {
        throw new UnsupportedOperationException("Utility class");
    }

    // A usage error is exit 2, never 1: a caller must not read a mistyped workflow as "a person
    // must look".
    static int compareBills(List<String> args, Invocation call) {
        final PrintStream err = call.err();
        final List<String> positional = new ArrayList<>();
        final List<String> expectMoved = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            final String arg = args.get(i);
            if ("--expect-moved".equals(arg) && i + 1 < args.size()) {
                expectMoved.add(args.get(++i));
            } else if (arg.startsWith("--expect-moved=")) {
                expectMoved.add(arg.substring("--expect-moved=".length()));
            } else if (arg.startsWith("--")) {
                return compareUsage(err, "unknown or incomplete option '" + arg + "'");
            } else {
                positional.add(arg);
            }
        }
        if (positional.size() != 2) {
            return compareUsage(
                    err,
                    "expected a built bill and a published URL, got "
                            + positional.size()
                            + " arguments");
        }
        final URI address;
        try {
            address = URI.create(positional.get(1));
        } catch (IllegalArgumentException ex) {
            return compareUsage(err, "not a URL: " + positional.get(1));
        }
        return new CompareBills(call.out(), err, call.web())
                .compare(Path.of(positional.get(0)), address, expectMoved);
    }

    private static int compareUsage(PrintStream err, String problem) {
        err.println("compare-bills: " + problem);
        err.println(
                "usage: compare-bills <built.cdx.json> <published-url> [--expect-moved NAME]...");
        err.println("exit 0 publish, 1 a person must look, 2 the comparison could not be made");
        return CompareBills.UNANSWERED;
    }

    // With --pin, the artifact recorded is the one whose digest that pin's sha256 property holds.
    static int addFetchedCli(List<String> rest, Invocation call) {
        final PrintStream err = call.err();
        final Options options = Options.parse(rest, Set.of("--pin", "--pom"), Set.of());
        if (options == null
                || options.positional().size() != 3
                || (options.value("--pom") != null && options.value("--pin") == null)) {
            return Usage.print(
                    err,
                    "add-fetched-cli <package.cdx.json> <filtered agent.yaml> <component name>"
                            + " [--pin NAME [--pom FILE]] - --pom only reads the pin --pin names");
        }
        final List<String> positional = options.positional();
        final String pinName = options.value("--pin");
        final String sha256;
        try {
            sha256 = pinName == null ? null : Pin.of(Pom.read(options.pom()), pinName).heldDigest();
        } catch (Stop stop) {
            err.println("add-fetched-cli: " + stop.getMessage());
            return AddFetchedCli.FAILED;
        }
        return new AddFetchedCli(call.out(), err)
                .add(
                        Path.of(positional.get(0)),
                        Path.of(positional.get(1)),
                        positional.get(2),
                        sha256);
    }

    static int addComponent(List<String> rest, Invocation call) {
        final Options options =
                Options.parse(
                        rest,
                        Set.of("--name", "--version", "--url", "--sha256", "--license"),
                        Set.of());
        return options == null
                        || options.positional().size() != 1
                        || options.value("--name") == null
                        || options.value("--version") == null
                        || options.value("--url") == null
                        || options.value("--sha256") == null
                ? Usage.print(
                        call.err(),
                        "add-component <bill.cdx.json> --name N --version V --url U --sha256 D [--license L]")
                : new AddComponent(call.out(), call.err())
                        .add(
                                Path.of(options.positional().getFirst()),
                                options.value("--name"),
                                options.value("--version"),
                                options.value("--url"),
                                options.value("--sha256"),
                                options.value("--license"));
    }

    static int mergeTreeBill(List<String> rest, Invocation call) {
        return rest.size() != 2
                ? Usage.print(call.err(), "merge-tree-bill <package.cdx.json> <tree.cdx.json>")
                : new MergeTreeBill(call.out(), call.err())
                        .merge(Path.of(rest.get(0)), Path.of(rest.get(1)));
    }

    static int thirdPartyNotices(List<String> rest, Invocation call) {
        final Options options = Options.parse(rest, Set.of("--own"), Set.of());
        if (options == null || options.positional().size() != 4) {
            return Usage.print(call.err(), NOTICES_USAGE);
        }
        final String own = options.value("--own");
        final java.util.regex.Pattern pattern;
        try {
            pattern = java.util.regex.Pattern.compile(own == null ? "(?!)" : own);
        } catch (java.util.regex.PatternSyntaxException ex) {
            return Usage.print(call.err(), NOTICES_USAGE);
        }
        final List<Path> paths = options.positional().stream().map(Path::of).toList();
        return new ThirdPartyNotices(call.out(), call.err())
                .write(paths.get(0), paths.get(1), paths.get(2), paths.get(3), pattern);
    }
}
