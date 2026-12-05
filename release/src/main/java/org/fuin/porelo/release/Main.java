package org.fuin.porelo.release;

import java.io.PrintStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The command line an agent repository's build and update job call.
 *
 * <p>What differs between agents is read from the calling repository's {@code pom.xml}, found in
 * the working directory unless {@code --pom} names another. This only picks the command from {@link
 * Commands}; each command reads its own arguments.
 */
public final class Main {

    private Main() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Runs one command and exits with its code.
     *
     * @param args the command and its arguments
     */
    public static void main(String[] args) {
        System.exit(
                run(
                        args,
                        System.out,
                        System.err,
                        Web.overHttp(),
                        System.getenv(),
                        Relock.inPodman()));
    }

    static int run(
            String[] args,
            PrintStream out,
            PrintStream err,
            Web web,
            Map<String, String> env,
            Relock relock) {
        try {
            return dispatch(args, out, err, web, env, relock);
        } catch (RuntimeException ex) {
            // A fault here is never an answer: the JVM's own exit 1 would read as "stop" or "they
            // disagree".
            err.println("internal error - this is not an answer to the question asked:");
            ex.printStackTrace(err);
            return Stop.UNANSWERED;
        }
    }

    private static int dispatch(
            String[] args,
            PrintStream out,
            PrintStream err,
            Web web,
            Map<String, String> env,
            Relock relock) {
        final String command = args.length > 0 ? args[0] : "";
        final List<String> rest =
                args.length > 0 ? Arrays.asList(args).subList(1, args.length) : List.of();
        final Command known = Commands.named(command);
        return known == null
                ? unknown(command, err)
                : known.run(rest, new Invocation(out, err, web, env, relock));
    }

    private static int unknown(String command, PrintStream err) {
        if (command.isEmpty()) {
            err.println(
                    "usage: <command> [arguments] - one of " + String.join(", ", Commands.NAMES));
        } else {
            // Named, because a repository resolving a published snapshot can be handed a build
            // older than its caller.
            err.println(
                    "unknown command '"
                            + command
                            + "'. This build of the tooling knows "
                            + String.join(", ", Commands.NAMES)
                            + " - if you expected another, it is older than the caller.");
        }
        return 2;
    }
}
