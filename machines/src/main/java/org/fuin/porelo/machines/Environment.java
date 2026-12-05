package org.fuin.porelo.machines;

import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What the commands read from the process's environment: the API token, the private key, the pool,
 * and the run's identity.
 *
 * <p>Every method takes the environment as a parameter rather than reading it. A function that
 * reads ambient state cannot be tested for what it does when that state is absent.
 */
final class Environment {

    /** Named once so a partial rename cannot silently select a different credential. */
    static final String API_TOKEN = "PORELO_MACHINES_API";

    /** Where the private key is read from, as material rather than a path. */
    static final String SSH_KEY = "PORELO_MACHINES_SSH";

    /** Previous names remain readable until callers migrate. */
    static final String OLD_API_TOKEN = CentralSetup.OLD_API_TOKEN;

    /** Previous name for private key material. */
    static final String OLD_SSH_KEY = CentralSetup.OLD_SSH_KEY;

    /** Where the local pool's run key is read from, as material rather than a path. */
    static final String POOL_SSH = "PORELO_POOL_SSH";

    /** The pool file a job is told, set by the host's forge runner and unset on GitHub. */
    static final String POOL = "PORELO_MACHINES_POOL";

    private Environment() {
        throw new UnsupportedOperationException("Utility class");
    }

    static String apiToken(Map<String, String> env) {
        return token(environment(env, API_TOKEN, OLD_API_TOKEN));
    }

    static Credential credential(Map<String, String> env, @Nullable String key) {
        final String material = environment(env, SSH_KEY, OLD_SSH_KEY);
        if ((material == null || material.isBlank()) && key == null) {
            throw new IllegalArgumentException(
                    "No private key: set "
                            + SSH_KEY
                            + " or "
                            + OLD_SSH_KEY
                            + " in the environment, or pass --key <file>.");
        }
        return Credential.of(material, key == null ? null : java.nio.file.Path.of(key));
    }

    private static @Nullable String environment(
            Map<String, String> env, String current, String previous) {
        final String value = env.get(current);
        return value != null && !value.isBlank() ? value : env.get(previous);
    }

    static Credential poolCredential(@Nullable String fromEnvironment, @Nullable String key) {
        if ((fromEnvironment == null || fromEnvironment.isBlank()) && key == null) {
            throw new IllegalArgumentException(
                    "No private key for the pool: set "
                            + POOL_SSH
                            + " in the environment or pass --key <file>.");
        }
        return Credential.of(fromEnvironment, key == null ? null : java.nio.file.Path.of(key));
    }

    /**
     * Returns where the pool's locks are kept, which every run of this account must share.
     *
     * @param env The environment, for {@code XDG_STATE_HOME} and {@code HOME}.
     * @return The directory.
     */
    static java.nio.file.Path poolState(Map<String, String> env) {
        final String state = env.get("XDG_STATE_HOME");
        final java.nio.file.Path base =
                state != null && !state.isBlank()
                        ? java.nio.file.Path.of(state)
                        : java.nio.file.Path.of(env.getOrDefault("HOME", "."), ".local", "state");
        return base.resolve("porelo-machines").resolve("pool");
    }

    /**
     * Returns the API token, or refuses when there is none.
     *
     * <p>From the environment and never an argument: {@code /proc/<pid>/cmdline} is world readable,
     * and neither supported distribution mounts {@code /proc} with {@code hidepid}.
     *
     * <p><strong>Taken as a parameter rather than read here.</strong> A test that called the
     * version which read the environment itself passed on a developer's machine, where nothing sets
     * the token, and on CI - where the workflow does set it - authenticated against the real
     * project and swept the server the build was running on. A function that reads ambient state
     * cannot be tested for what it does when that state is absent.
     *
     * @param fromEnvironment What the environment holds, or {@code null}.
     * @return The token.
     */
    static String token(@Nullable String fromEnvironment) {
        if (fromEnvironment == null || fromEnvironment.isBlank()) {
            throw new IllegalStateException(
                    "No API token: set "
                            + API_TOKEN
                            + " or "
                            + OLD_API_TOKEN
                            + " in the environment.");
        }
        return fromEnvironment;
    }

    /**
     * Returns what identifies this run.
     *
     * <p>The workflow run in CI; a timestamp locally, which is enough to tell two developers apart
     * and does not pretend to be more. Both legs of a matrix share the run, so the leg is what
     * makes a server's label unique - and a sweep deletes by that label.
     *
     * <p><strong>The leg is carried whether or not there is a workflow run.</strong> It used to be
     * folded in only in CI, so a run started by hand produced {@code local-<millis>}: unique, which
     * is what the timestamp was written for, but saying nothing about whose it was. Several agents
     * share one cloud account, and a machine nobody can attribute is one nobody dares delete and
     * one anybody may delete by mistake. Uniqueness answers "is this the same run"; attribution
     * answers "is this yours", and only the second makes a shared account safe.
     *
     * @param run The workflow run, or {@code null} outside CI.
     * @param leg Which leg of the matrix, or {@code null}.
     * @return The run id.
     */
    static String runId(String run, String leg) {
        final String named = leg == null || leg.isBlank() ? "" : "-" + leg;
        if (run != null && !run.isBlank()) {
            return run + named;
        }
        return "local-" + System.currentTimeMillis() + named;
    }
}
