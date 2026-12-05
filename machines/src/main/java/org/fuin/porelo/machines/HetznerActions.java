package org.fuin.porelo.machines;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/** Waits for the actions the provider's API starts, and pauses as {@link Waiting} says. */
final class HetznerActions {

    /** How long a create or delete may take before something is wrong with it. */
    private static final Duration ACTION_PATIENCE = Duration.ofMinutes(5);

    private final Api api;

    /** The clock a wait reads and the pause it takes. Moved at once by tests, never in use. */
    private final Waiting waiting;

    HetznerActions(Api api, Waiting waiting) {
        this.api = api;
        this.waiting = waiting;
    }

    /**
     * Waits for an action to finish, because "created" is not "ready".
     *
     * @param action The action the API returned.
     * @throws IOException If it failed, or took longer than anything reasonable.
     */
    void await(Map<String, Object> action) throws IOException {
        if (action.isEmpty()) {
            return;
        }
        final long id = Values.id(action.get("id"));
        final Instant deadline = waiting.now().plus(ACTION_PATIENCE);
        String status = Values.text(action, "status");
        while ("running".equals(status)) {
            if (waiting.now().isAfter(deadline)) {
                throw new IOException(
                        "action "
                                + id
                                + " was still running after "
                                + ACTION_PATIENCE.toMinutes()
                                + " minutes");
            }
            sleep(Duration.ofSeconds(2));
            status = Values.text(Values.object(api.get("/actions/" + id), "action"), "status");
        }
        if (!"success".equals(status)) {
            throw new IOException("action " + id + " ended as '" + status + "'");
        }
    }

    /** Pauses as the run's {@link Waiting} says, failing if the thread is interrupted. */
    void sleep(Duration duration) throws IOException {
        try {
            waiting.sleep(duration);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting", ex);
        }
    }
}
