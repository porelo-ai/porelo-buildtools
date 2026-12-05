package org.fuin.porelo.release;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/** The commands that read or move a pin, with the arguments each takes. */
final class PinCommands {

    private PinCommands() {
        throw new UnsupportedOperationException("Utility class");
    }

    static int upstreamVersion(List<String> rest, Invocation call) {
        final Options options =
                Options.parse(
                        rest,
                        Set.of("--channel", "--upstream", "--pom", "--pin", "--min-age"),
                        Set.of());
        return options == null || !options.positional().isEmpty()
                ? Usage.print(
                        call.err(),
                        "upstream-version [--pin NAME] [--channel C] [--upstream VERSION] [--min-age 3d]"
                                + " [--pom FILE]")
                : new UpstreamVersion(call.out(), call.err(), call.web(), call.env())
                        .answer(
                                options.pom(),
                                options.value("--channel"),
                                options.value("--upstream"),
                                options.value("--pin"),
                                options.value("--min-age"));
    }

    static int provenLegs(List<String> rest, Invocation call) {
        final Options options =
                Options.parse(
                        rest, Set.of("--repository", "--tree", "--jobs", "--max-age"), Set.of());
        return options == null
                        || !options.positional().isEmpty()
                        || options.value("--repository") == null
                        || options.value("--tree") == null
                        || options.value("--jobs") == null
                ? Usage.print(
                        call.err(),
                        "proven-legs --repository OWNER/NAME --tree HASH --jobs \"A,B;C\" [--max-age 24h]"
                                + " - a ',' joins jobs that must all be green, a ';' parts groups")
                : new ProvenLegs(
                                call.out(),
                                call.err(),
                                call.web(),
                                call.env(),
                                java.time.Clock.systemUTC())
                        .find(
                                options.value("--repository"),
                                options.value("--tree"),
                                java.util.Arrays.stream(options.value("--jobs").split(";"))
                                        .map(
                                                group ->
                                                        java.util.Arrays.stream(group.split(","))
                                                                .map(String::strip)
                                                                .filter(name -> !name.isEmpty())
                                                                .toList())
                                        .toList(),
                                java.util.Objects.requireNonNullElse(
                                        options.value("--max-age"), "24h"));
    }

    static int update(List<String> rest, Invocation call) {
        final Options options = Options.parse(rest, Set.of("--pom", "--pin"), Set.of("--dry-run"));
        final String pin = options == null ? null : options.value("--pin");
        final Update update =
                new Update(call.out(), call.err(), call.web(), call.relock(), call.env());
        return options == null || options.positional().size() != 1
                ? Usage.print(call.err(), "update <version> [--pin NAME] [--dry-run] [--pom FILE]")
                : pin == null
                        ? update.pin(
                                options.pom(),
                                options.positional().getFirst(),
                                options.flag("--dry-run"))
                        : update.pin(
                                options.pom(),
                                pin,
                                options.positional().getFirst(),
                                options.flag("--dry-run"));
    }

    static int checkPin(List<String> rest, Invocation call) {
        final Options options =
                Options.parse(rest, Set.of("--definition", "--pom", "--pin"), Set.of("--offline"));
        final String definition = options == null ? null : options.value("--definition");
        return options == null || !options.positional().isEmpty()
                ? Usage.print(
                        call.err(),
                        "check-pin [--definition FILE] [--offline] [--pom FILE] [--pin NAME]")
                : new CheckPin(
                                call.out(),
                                call.err(),
                                call.web().askedAgain(Thread::sleep, call.err()::println),
                                call.env())
                        .check(
                                options.pom(),
                                definition == null ? null : Path.of(definition),
                                options.flag("--offline"),
                                options.value("--pin"));
    }
}
