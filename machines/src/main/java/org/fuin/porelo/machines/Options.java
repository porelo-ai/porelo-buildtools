package org.fuin.porelo.machines;

import java.time.Duration;
import java.util.Map;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Walks a command's options, which start after the command's own name, and reads the {@code --for}
 * and {@code --channel} values that several commands take.
 *
 * <p>Each command keeps its own variables and its own {@code switch} over {@link #name()}; the
 * cursor makes the way an option's value is taken and refused one thing.
 */
final class Options {

    /**
     * The longest time limit {@code --for} takes, in minutes.
     *
     * <p>The longest a GitHub-hosted job may run. More can only be a slip of the keyboard, and it
     * would keep a forgotten server from the sweep for as long.
     */
    private static final int LONGEST_TIME_LIMIT = 360;

    private final String[] args;

    private int at;

    /**
     * Starts before the first option.
     *
     * @param args The command line, whose first word is the command.
     */
    Options(String[] args) {
        this.args = args;
    }

    /**
     * Moves to the next option.
     *
     * @return Whether there is one.
     */
    boolean next() {
        at++;
        return at < args.length;
    }

    /**
     * Returns the option the cursor is at.
     *
     * @return The word.
     */
    String name() {
        return args[at];
    }

    /**
     * Takes the option's value, which is the next word.
     *
     * <p>Refused rather than read as {@code null}: an option given last with nothing after it would
     * otherwise replace its default with nothing and fail somewhere that does not name it.
     *
     * @return The value.
     * @throws IllegalArgumentException If there is none.
     */
    String value() {
        if (at + 1 >= args.length) {
            throw new IllegalArgumentException("option " + args[at] + " needs a value");
        }
        return args[++at];
    }

    /**
     * Returns the word after the option without taking it.
     *
     * @return The word, or {@code null} when the option is the last.
     */
    @Nullable String peek() {
        return at + 1 < args.length ? args[at + 1] : null;
    }

    /**
     * Which channel a leg installs Porelo from: the one given, else a tag run's releases, else the
     * snapshots.
     *
     * @param given The {@code --channel} value, or {@code null}.
     * @param env The environment: {@code GITHUB_REF_TYPE}.
     * @param complain Where a refusal goes.
     * @return The channel, or {@code null} after a refusal.
     */
    static @Nullable String channel(
            @Nullable String given, Map<String, String> env, Consumer<String> complain) {
        if (given == null) {
            return "tag".equals(env.get("GITHUB_REF_TYPE"))
                    ? AgentLeg.RELEASES
                    : AgentLeg.SNAPSHOTS;
        }
        if (!AgentLeg.SNAPSHOTS.equals(given) && !AgentLeg.RELEASES.equals(given)) {
            complain.accept("--channel needs snapshots or releases, not " + given);
            return null;
        }
        return given;
    }

    /**
     * Reads how long a job may hold its machine.
     *
     * <p>Minutes, as a workflow's {@code timeout-minutes} beside it says them, so the two can be
     * read against each other on one screen.
     *
     * @param minutes What {@code --for} was given.
     * @param complain Where a refusal goes.
     * @return The limit, or {@code null} when it was refused.
     */
    static @Nullable Duration timeLimit(String minutes, Consumer<String> complain) {
        if (!minutes.matches("[1-9]\\d{0,2}") || Integer.parseInt(minutes) > LONGEST_TIME_LIMIT) {
            complain.accept(
                    "--for needs a number of minutes from 1 to "
                            + LONGEST_TIME_LIMIT
                            + ", not '"
                            + minutes
                            + "'");
            return null;
        }
        return Duration.ofMinutes(Integer.parseInt(minutes));
    }
}
