package org.fuin.porelo.machines;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** The servers Hetzner holds for the project: creating, listing and deleting them. */
final class HetznerServers {

    /** Applied to everything created here, and how the sweep finds it again. */
    static final String LABEL_SELECTOR = "porelo=ci";

    /** Identifies the run that created a server, so a run can delete its own and only its own. */
    static final String RUN_LABEL = "run";

    /** When a server's time ends: before it, no sweep of everyone's servers deletes it. */
    static final String EXPIRES_LABEL = Machines.EXPIRES_LABEL;

    /**
     * How an expiry is written in its label.
     *
     * <p>A label value takes only letters, digits, {@code -}, {@code _} and {@code .}, so an ISO
     * instant with its {@code :} does not fit. This form rather than epoch seconds: a person
     * reading the console's labels sees when a server's time ends without converting, and minutes
     * are fine enough against {@link #EXPIRY_MARGIN}.
     */
    private static final DateTimeFormatter EXPIRY_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm'Z'").withZone(ZoneOffset.UTC);

    /**
     * Added to a job's time limit to make a server's expiry.
     *
     * <p>The limit a caller names is its step's, and the clean-up after it runs past that - the
     * snapshot job gives its 60-minute step 75 minutes. It also absorbs the minute the label drops
     * and a runner's clock that differs from the sweeping one.
     */
    static final Duration EXPIRY_MARGIN = Duration.ofMinutes(15);

    /**
     * How long to keep asking when the project is at its server limit, and how often.
     *
     * <p>Four repositories rent machines now and nothing coordinates them, so overlapping runs
     * collide. The API says {@code resource_limit_exceeded} and the run dies twenty minutes in,
     * having already built everything.
     */
    private static final Duration LIMIT_WAIT = Duration.ofSeconds(30);

    /**
     * How long to wait out a full project before giving up.
     *
     * <p>An hour, because acceptance legs run one after another: a run queued behind others waits
     * out their whole legs.
     */
    private static final Duration LIMIT_PATIENCE = Duration.ofMinutes(60);

    /** How many times to ask a full project: counted from the real wait, not a test's. */
    private static final int LIMIT_ATTEMPTS = (int) LIMIT_PATIENCE.dividedBy(LIMIT_WAIT);

    private final Api api;

    private final HetznerActions actions;

    private final String runId;

    /** How long the job that rents may hold a server, which its expiry is made from. */
    private final Duration timeLimit;

    /** What a server's creation is read from. Fixed by tests, never in use. */
    private final Clock clock;

    HetznerServers(Api api, HetznerActions actions, String runId, Duration timeLimit, Clock clock) {
        this.api = api;
        this.actions = actions;
        this.runId = runId;
        this.timeLimit = timeLimit;
        this.clock = clock;
    }

    /**
     * Creates a server on the first placement that takes the image, and hands back something that
     * deletes it.
     *
     * <p>The delete is in the {@code close}, so a caller using try-with-resources cannot forget it
     * and cannot skip it by failing early. That is the whole reason this returns a resource rather
     * than a server.
     *
     * @param spec What to create.
     * @param image What to create it from: an image id or a stock image name.
     * @param describedAs How the image is named in the log.
     * @param types The server types that were asked for, for the message when none can host it.
     * @param candidates Where it may be created, in order.
     * @return The rented machine, which must be closed.
     * @throws IOException If it cannot be created.
     */
    Lease acquire(
            Spec spec,
            Object image,
            String describedAs,
            List<String> types,
            List<HetznerPlacement.Placement> candidates)
            throws IOException {
        final long key = keyMatching(spec.credential());
        // One per machine, made before it exists: its public half is then known before the first
        // connection, which is what makes that connection proof of anything.
        final HostKeyPair hostKey = HostKeyPair.generate();

        Map<String, Object> created = null;
        HetznerPlacement.Placement placement = null;
        final List<String> refused = new ArrayList<>();
        for (final HetznerPlacement.Placement candidate : candidates) {
            System.out.println(
                    "creating "
                            + spec.name()
                            + ": "
                            + candidate.type()
                            + ", "
                            + describedAs
                            + ", "
                            + candidate.location());
            try {
                created = createWhenThereIsRoom(spec, image, candidate, key, hostKey);
                placement = candidate;
                break;
            } catch (Api.ApiException ex) {
                // A type this image cannot go on is the same answer as a type nobody has: move to
                // the next one named rather than ending the run. Measured against a snapshot taken
                // from a 160 GB machine - every cheaper type answered "image disk is bigger than
                // server type disk", which is a property of the pair and not of the project's
                // stock.
                if (!refusesTheType(ex)) {
                    throw ex;
                }
                System.out.println(
                        "  " + candidate.type() + " will not take this image: " + ex.getMessage());
                refused.add(candidate.type());
            }
        }
        if (created == null) {
            throw new IOException(
                    "none of "
                            + types
                            + " could host the '"
                            + spec.os()
                            + "' snapshot"
                            + (refused.isEmpty() ? "" : "; refused by " + refused)
                            + ". A snapshot can only be restored onto a disk at least as big as the one it"
                            + " was taken from, so cheaper types need a snapshot built on a smaller disk.");
        }
        final Map<String, Object> server = Values.object(created, "server");
        final long id = Values.id(server.get("id"));
        // The server bills from the moment the API answered. Until the Lease that deletes it
        // exists, a failure here is the only thing that knows its id, so it deletes it before
        // giving up.
        final String address;
        try {
            actions.await(Values.object(created, "action"));
            address = Values.text(Values.object(Values.object(server, "public_net"), "ipv4"), "ip");
            if (address.isBlank()) {
                throw new IOException(
                        "the API named no address for " + spec.name() + " (server " + id + ")");
            }
        } catch (IOException | RuntimeException ex) {
            System.err.println(
                    "deleting " + spec.name() + " (server " + id + "), which never became usable");
            try {
                delete(id);
            } catch (IOException | RuntimeException deleteFailed) {
                System.err.println(
                        "COULD NOT DELETE "
                                + spec.name()
                                + " (server "
                                + id
                                + "): "
                                + deleteFailed.getMessage()
                                + " - delete it by hand, it is billing");
                ex.addSuppressed(deleteFailed);
            }
            throw ex;
        }
        System.out.println("created  " + spec.name() + " at " + address);
        return new Lease(
                id,
                spec.name(),
                address,
                spec,
                HostKey.pinned(hostKey.publicLine()),
                () -> destroy(spec, id, address));
    }

    /**
     * Tells whether the API refused the type rather than the request.
     *
     * <p>Narrow on purpose: everything else - a bad token, a full project, an image that does not
     * exist - is a mistake that trying a different machine cannot fix, and quietly working through
     * a list of types would turn one clear error into several confusing ones.
     *
     * @param refusal What the API said.
     * @return Whether another type is worth trying.
     */
    private static boolean refusesTheType(Api.ApiException refusal) {
        return String.valueOf(refusal.getMessage()).contains("image disk is bigger than server");
    }

    /**
     * Destroys a rented server, or says loudly that it could not.
     *
     * @param spec What was asked for, which says whether to keep it.
     * @param id The server.
     * @param address Where it is, for a message somebody has to act on.
     * @throws IOException If it could not be deleted.
     */
    private void destroy(Spec spec, long id, String address) throws IOException {
        if (spec.keep()) {
            System.out.println(
                    "KEEPING "
                            + spec.name()
                            + " at "
                            + address
                            + " - it is costing money until it is swept or deleted by hand.");
            return;
        }
        System.out.println("deleting " + spec.name());
        try {
            delete(id);
            System.out.println("deleted  " + spec.name());
        } catch (IOException ex) {
            System.err.println("COULD NOT DELETE " + spec.name() + ": " + ex.getMessage());
            System.err.println("  delete it by hand, it is billing: " + address);
            throw ex;
        }
    }

    private Map<String, Object> createWhenThereIsRoom(
            Spec spec,
            Object image,
            HetznerPlacement.Placement placement,
            long key,
            HostKeyPair hostKey)
            throws IOException {
        final Map<String, Object> labels = new LinkedHashMap<>();
        labels.put("porelo", "ci");
        labels.put(RUN_LABEL, runId);
        final Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", spec.name());
        body.put("server_type", placement.type());
        body.put("image", image);
        body.put("location", placement.location());
        body.put("ssh_keys", List.of(key));
        body.put("labels", labels);
        // An IPv4 address only. The project holds 16 primary IPs, and a server made with an IPv6
        // address as well takes two of them, so eight servers filled it on 2026-10-18 while the
        // vCPUs stood at 20 of 32. Nothing here reads the IPv6 address; every ssh goes to the IPv4.
        final Map<String, Object> net = new LinkedHashMap<>();
        net.put("enable_ipv4", Boolean.TRUE);
        net.put("enable_ipv6", Boolean.FALSE);
        body.put("public_net", net);
        body.put("start_after_create", Boolean.TRUE);
        body.put("user_data", userData(hostKey));

        for (int attempt = 1; attempt <= LIMIT_ATTEMPTS; attempt++) {
            // Read at each request, so the time counts from creation and not from the wait's start.
            labels.put(EXPIRES_LABEL, expiry(clock.instant().plus(timeLimit).plus(EXPIRY_MARGIN)));
            try {
                return api.post("/servers", body);
            } catch (Api.ApiException ex) {
                // Only that one error is retried. Anything else - a bad image, a full datacentre, a
                // rejected token - is a mistake that waiting cannot fix, and burning an hour before
                // reporting it would be worse than failing now. The API names every quota of the
                // account with this code, the primary IPs as much as the vCPUs; its primary_ip_*
                // codes are about assigning an address, not about running out of them.
                if (!"resource_limit_exceeded".equals(ex.code())) {
                    throw ex;
                }
                if (attempt == LIMIT_ATTEMPTS) {
                    throw new IOException(
                            "the wait for a machine ended, no test ran: the project was still at its server limit after "
                                    + LIMIT_PATIENCE.toMinutes()
                                    + " minutes. Another "
                                    + "run is holding machines, or something leaked one: check with the "
                                    + "sweep.",
                            ex);
                }
                System.out.println(
                        "  at the project's server limit, waiting "
                                + LIMIT_WAIT.toSeconds()
                                + "s ("
                                + attempt
                                + "/"
                                + LIMIT_ATTEMPTS
                                + ")");
                actions.sleep(LIMIT_WAIT);
            }
        }
        throw new IOException("unreachable");
    }

    /**
     * Returns an instant as a label value.
     *
     * @param instant When a server's time ends.
     * @return It in {@link #EXPIRY_FORMAT}, the seconds dropped.
     */
    static String expiry(Instant instant) {
        return EXPIRY_FORMAT.format(instant.truncatedTo(ChronoUnit.MINUTES));
    }

    /**
     * Reads an expiry label.
     *
     * @param label What the label holds.
     * @return The instant, or {@code null} when it is not in {@link #EXPIRY_FORMAT}.
     */
    static @Nullable Instant expiryOf(String label) {
        try {
            return EXPIRY_FORMAT.parse(label, Instant::from);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    /**
     * Returns the cloud-config that gives a machine the host key made for it, and no other.
     *
     * <p>{@code ssh_deletekeys} removes the keys the image came with - a snapshot carries those of
     * the machine it was taken from - and {@code ssh_genkeytypes: []} has cloud-init make none of
     * its own, so the key here is the only one it leaves. Nothing else is configured: whatever the
     * image does at first boot stays as it was.
     *
     * @param hostKey The machine's key.
     * @return The {@code user_data}, which holds the private half and is never printed.
     */
    static String userData(HostKeyPair hostKey) {
        final StringBuilder config =
                new StringBuilder(
                        "#cloud-config\n"
                                + "ssh_deletekeys: true\n"
                                + "ssh_genkeytypes: []\n"
                                + "ssh_keys:\n"
                                + "  ed25519_private: |\n");
        hostKey.privateKey()
                .lines()
                .forEach(line -> config.append("    ").append(line).append('\n'));
        config.append("  ed25519_public: ").append(hostKey.publicLine()).append('\n');
        return config.toString();
    }

    /**
     * Returns the project's key that matches the private key in hand.
     *
     * <p>Matched by fingerprint rather than by name. Naming it means keeping two things in step -
     * the secret holding the private half and the key registered in the project - and when they
     * drift the server is created with a public key nobody holds, which shows up as a connection
     * refused twenty lines later. The fingerprint cannot drift.
     *
     * @param credential The private key that will be used to connect.
     * @return The id of the matching key in the project.
     * @throws IOException If none matches, listing what the project holds.
     */
    long keyMatching(Credential credential) throws IOException {
        final String wanted = Fingerprint.md5(credential);
        final List<Map<String, Object>> available = api.all("/ssh_keys", "ssh_keys");
        final List<String> held = new ArrayList<>();
        for (final Map<String, Object> key : available) {
            if (wanted.equals(Values.text(key, "fingerprint"))) {
                System.out.println(
                        "ssh key '"
                                + Values.text(key, "name")
                                + "' matches the private key in hand");
                return Values.id(key.get("id"));
            }
            held.add(Values.text(key, "name") + "=" + Values.text(key, "fingerprint"));
        }
        throw new IOException(
                "No key in the project matches the private key ("
                        + wanted
                        + ")."
                        + " In the project: "
                        + (held.isEmpty() ? "none" : held)
                        + ". Add its public half to the project.");
    }

    /**
     * Deletes one server.
     *
     * @param id Its id.
     * @throws IOException If the API refuses.
     */
    void delete(long id) throws IOException {
        actions.await(Values.object(api.delete("/servers/" + id), "action"));
    }

    /**
     * Returns every server this labelling knows about.
     *
     * @return What the project is holding.
     * @throws IOException If the API refuses.
     */
    List<Hetzner.Server> list() throws IOException {
        final List<Hetzner.Server> found = new ArrayList<>();
        for (final Map<String, Object> body :
                api.all("/servers?label_selector=" + LABEL_SELECTOR, "servers")) {
            final Map<String, String> labels = Values.labels(body);
            found.add(
                    new Hetzner.Server(
                            Values.id(body.get("id")),
                            Values.text(body, "name"),
                            labels.getOrDefault(RUN_LABEL, ""),
                            Values.created(body),
                            labels.getOrDefault(EXPIRES_LABEL, ""),
                            Values.text(
                                    Values.object(Values.object(body, "public_net"), "ipv4"),
                                    "ip")));
        }
        return found;
    }
}
