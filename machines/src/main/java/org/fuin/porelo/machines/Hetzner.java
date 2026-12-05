package org.fuin.porelo.machines;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Renting test machines, and making sure none is left behind.
 *
 * <p>A lease deletes its machine on close; the expiry sweep catches machines whose process could
 * not clean up. Every created machine carries a run label and an expiry so cleanup never needs to
 * infer ownership or active use from age.
 *
 * <p>This class only joins the parts: {@link HetznerServers} creates, lists and deletes servers,
 * {@link HetznerImages} handles snapshots, {@link HetznerPlacement} chooses where a server goes and
 * {@link HetznerSweeper} deletes by owner or by expiry.
 */
public final class Hetzner implements Machines {

    private final Api api;

    private final String runId;

    /** The clock a wait reads and the pause it takes. Moved at once by tests, never in use. */
    private final Waiting waiting;

    /** How long the job that rents may hold a server, which its expiry is made from. */
    private final Duration timeLimit;

    /** What a server's creation and the sweep's now are read from. Fixed by tests, never in use. */
    private final Clock clock;

    private final HetznerServers servers;

    private final HetznerImages images;

    private final HetznerPlacement placement;

    private final HetznerSweeper sweeper;

    private Hetzner(Api api, String runId, Waiting waiting, Duration timeLimit, Clock clock) {
        this.api = api;
        this.runId = runId;
        this.waiting = waiting;
        this.timeLimit = timeLimit;
        this.clock = clock;
        final HetznerActions actions = new HetznerActions(api, waiting);
        this.servers = new HetznerServers(api, actions, runId, timeLimit, clock);
        this.images = new HetznerImages(api, actions);
        this.placement = new HetznerPlacement(api);
        this.sweeper = new HetznerSweeper(servers, clock);
    }

    static Machines open(String token, String runId) {
        return new Hetzner(
                new Api(token),
                runId,
                Waiting.SYSTEM,
                Machines.DEFAULT_TIME_LIMIT,
                Clock.systemUTC());
    }

    /**
     * Returns the same connection for a job that may hold a server for another time.
     *
     * <p>The connection is shared, so closing either closes both.
     *
     * @param limit How long the job may hold a server: every server it creates expires that long
     *     after its creation, plus a margin.
     * @return The API, for that job.
     * @throws IllegalArgumentException If the limit is not positive.
     */
    @Override
    public Hetzner forJobsOf(Duration limit) {
        if (limit.isNegative() || limit.isZero()) {
            throw new IllegalArgumentException("a time limit must be positive, not " + limit);
        }
        return new Hetzner(api, runId, waiting, limit, clock);
    }

    /**
     * Returns the same connection reading the time from another clock, for a test.
     *
     * @param fixed The clock.
     * @return The API.
     */
    Hetzner at(Clock fixed) {
        return new Hetzner(api, runId, waiting, timeLimit, fixed);
    }

    /**
     * Points at another API root, for a test that stands one up.
     *
     * @param base The API root, without a trailing slash.
     * @param runId Identifies this run.
     * @return The API.
     */
    static Hetzner against(String base, String runId) {
        return against(base, runId, Waiting.SYSTEM);
    }

    /**
     * Points at another API root and waits as told, for a test of the waiting.
     *
     * @param base The API root, without a trailing slash.
     * @param runId Identifies this run.
     * @param waiting The clock a wait reads and the pause it takes.
     * @return The API.
     */
    static Hetzner against(String base, String runId, Waiting waiting) {
        return new Hetzner(
                new Api("test-token", base, waiting),
                runId,
                waiting,
                DEFAULT_TIME_LIMIT,
                Clock.systemUTC());
    }

    /**
     * Creates a server and hands back something that deletes it.
     *
     * <p>The delete is in the {@code close}, so a caller using try-with-resources cannot forget it
     * and cannot skip it by failing early. That is the whole reason this returns a resource rather
     * than a server.
     *
     * @param spec What to create.
     * @return The rented machine, which must be closed.
     * @throws IOException If it cannot be created.
     */
    @Override
    public Lease acquire(Spec spec) throws IOException {
        final Map<String, Object> snapshot = images.newestSnapshot(spec.os());
        return acquire(spec, Values.id(snapshot.get("id")), Values.text(snapshot, "description"));
    }

    /**
     * Returns what identifies this run.
     *
     * <p>Used in a server's name as well as its labels: a name built from a timestamp collides when
     * two runs start in the same second, which is exactly what two pushes landing together produce
     * - and the API refuses the second with "server name is already used", failing a leg for a
     * reason that has nothing to do with the change under test.
     *
     * @return The run id.
     */
    @Override
    public String runId() {
        return runId;
    }

    /**
     * Creates a machine from a stock image rather than from one of ours.
     *
     * <p>What the snapshot provisioner starts from: there is no snapshot yet when one is being
     * made.
     *
     * @param spec What to create.
     * @param image A stock image name, such as {@code ubuntu-26.04}.
     * @return The machine, which must be closed.
     * @throws IOException If it cannot be created.
     */
    @Override
    public Lease acquireFromStock(Spec spec, String image) throws IOException {
        return acquire(spec, image, image);
    }

    private Lease acquire(Spec spec, Object image, String describedAs) throws IOException {
        final List<String> types =
                spec.providerOverride().isEmpty()
                        ? CentralSetup.typesFor(spec.kind(), spec.accounts())
                        : spec.providerOverride();
        final List<HetznerPlacement.Placement> candidates = placement.placements(types);
        return servers.acquire(spec, image, describedAs, types, candidates);
    }

    /** {@inheritDoc} */
    @Override
    public void shutdown(long id) throws IOException {
        images.shutdown(id);
    }

    /** {@inheritDoc} */
    @Override
    public long snapshot(long id, String description, String os, String inputs) throws IOException {
        return images.snapshot(id, description, os, inputs);
    }

    /** {@inheritDoc} */
    @Override
    public void pruneSnapshots(String os, long taken) {
        images.pruneSnapshots(os, taken);
    }

    /** {@inheritDoc} */
    @Override
    public boolean snapshotCurrent(String os, String inputs) throws IOException {
        return images.snapshotCurrent(os, inputs);
    }

    /**
     * Returns every server this labelling knows about.
     *
     * @return What the project is holding.
     * @throws IOException If the API refuses.
     */
    public List<Server> servers() throws IOException {
        return servers.list();
    }

    /** {@inheritDoc} */
    @Override
    public int deleteRun(String run) throws IOException {
        return sweeper.deleteRun(run);
    }

    /** {@inheritDoc} */
    @Override
    public int sweep(boolean includingInUse, boolean dryRun) throws IOException {
        return sweeper.sweep(includingInUse, dryRun);
    }

    /** Closes the shared API connection. */
    @Override
    public void close() {
        api.close();
    }

    /**
     * A server the project is holding.
     *
     * @param id Its id.
     * @param name Its name.
     * @param run The run that created it, or an empty string.
     * @param created When it was created.
     * @param expires Its {@code porelo-expires} label as written, or an empty string.
     * @param address Its address.
     */
    public record Server(
            long id, String name, String run, Instant created, String expires, String address) {}
}
