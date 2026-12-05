package org.fuin.porelo.machines;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Deletes servers the project is holding: a run's own, and those whose time has ended. */
final class HetznerSweeper {

    private final HetznerServers servers;

    /** What the sweep's now is read from. Fixed by tests, never in use. */
    private final Clock clock;

    HetznerSweeper(HetznerServers servers, Clock clock) {
        this.servers = servers;
        this.clock = clock;
    }

    /**
     * Deletes what one named run created, and only that.
     *
     * <p>Whatever their expiry: they are still within their time when the run clears up, and that
     * clean-up is what they exist for. Deleting by age instead would catch another run's server
     * whenever that run is slower than the window, and the symptom - ssh dying part way through a
     * build - is close to undebuggable.
     *
     * <p><strong>Named rather than implied, because a run id is not always reproducible.</strong>
     * In CI it comes from {@code GITHUB_RUN_ID} and the leg, so every step of one leg derives the
     * same one and {@code deleteMine} is enough. Locally it is a timestamp, and a second process
     * cannot derive what a first one used - so a lease writes its id down and a sweep is told it.
     * Without this, that line in the file would be something nothing could read.
     *
     * @param run The id to match, as {@code lease --write} recorded it.
     * @return How many were deleted.
     * @throws IOException If the provider refuses.
     */
    int deleteRun(String run) throws IOException {
        int deleted = 0;
        final List<IOException> refused = new ArrayList<>();
        for (final Hetzner.Server server : servers.list()) {
            if (server.run().equals(run)) {
                System.out.println("deleting " + server.name());
                deleted += deleted(server, refused);
            }
        }
        failIfRefused(refused);
        return deleted;
    }

    /**
     * Deletes one server, keeping a refusal for later rather than leaving the rest behind.
     *
     * @return 1 when it was deleted, 0 when it was refused.
     */
    private int deleted(Hetzner.Server server, List<IOException> refused) {
        try {
            servers.delete(server.id());
            return 1;
        } catch (IOException ex) {
            refused.add(
                    new IOException(
                            "could not delete "
                                    + server.name()
                                    + " ("
                                    + server.id()
                                    + "): "
                                    + ex.getMessage(),
                            ex));
            return 0;
        }
    }

    private static void failIfRefused(List<IOException> refused) throws IOException {
        if (refused.isEmpty()) {
            return;
        }
        final IOException failure =
                new IOException(
                        refused.size()
                                + " server(s) left, still billing: "
                                + String.join(
                                        "; ",
                                        refused.stream().map(IOException::getMessage).toList()));
        refused.forEach(failure::addSuppressed);
        throw failure;
    }

    /**
     * Deletes the servers whose time has ended, whoever created them.
     *
     * <p>This is the net under everything else: a process killed between two statements cannot
     * clean up after itself, and what it leaves behind bills until somebody notices. A server goes
     * once its {@code porelo-expires} has passed, or when it has none - nobody can say whose it is
     * or how long it was meant for. Its age does not come into it: a test that runs longer than an
     * hour keeps its machine as long as the time it was made for.
     *
     * <p>A label that cannot be read keeps its server and fails the sweep, naming it: that is not a
     * server without an expiry but one written by something this does not understand, and deleting
     * it may end a run in flight.
     *
     * @param includingInUse Whether to delete the servers still within their time as well.
     * @param dryRun Whether to only say what would go.
     * @return How many were deleted, or would have been.
     * @throws IOException If the API refuses, or an expiry cannot be read.
     */
    int sweep(boolean includingInUse, boolean dryRun) throws IOException {
        final Instant now = clock.instant();
        int swept = 0;
        final List<IOException> refused = new ArrayList<>();
        for (final Hetzner.Server server : servers.list()) {
            final Instant expires =
                    server.expires().isEmpty() ? null : HetznerServers.expiryOf(server.expires());
            if (!server.expires().isEmpty() && expires == null) {
                System.out.println("keeping " + server.name() + ", expiry not readable");
                refused.add(
                        new IOException(
                                "could not read the expiry of "
                                        + server.name()
                                        + " ("
                                        + server.id()
                                        + "): "
                                        + HetznerServers.EXPIRES_LABEL
                                        + "="
                                        + server.expires()));
                continue;
            }
            if (expires != null && expires.isAfter(now) && !includingInUse) {
                // Said out loud, because "0 to delete" otherwise covers two different worlds: a
                // project holding three machines that are all in use, and a project holding none.
                // Only one of those means the sweep is looking at what it thinks it is.
                System.out.println(
                        "keeping "
                                + server.name()
                                + ", created "
                                + server.created()
                                + ", expires "
                                + expires);
                continue;
            }
            System.out.println(
                    (dryRun ? "WOULD DELETE " : "deleting ")
                            + server.name()
                            + ", created "
                            + server.created()
                            + (expires == null
                                    ? ", no expiry"
                                    : (expires.isAfter(now) ? ", in use until " : ", expired ")
                                            + expires)
                            + " (run "
                            + server.run()
                            + ")");
            swept += dryRun ? 1 : deleted(server, refused);
        }
        if (swept == 0 && refused.isEmpty()) {
            System.out.println("nothing to sweep");
        }
        failIfRefused(refused);
        return swept;
    }
}
