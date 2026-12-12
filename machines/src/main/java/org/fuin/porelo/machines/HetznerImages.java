package org.fuin.porelo.machines;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** The snapshots Hetzner holds for the project: finding, taking and pruning them. */
final class HetznerImages {

    /**
     * How long the provider may take to make a snapshot's image: it has taken seconds and it has
     * taken past the five minutes a create or delete gets, then finished. The snapshot step's 70
     * minutes hold about 5 before the proof build, its 40, the shutdown's 5, these 15 and the
     * pruning, so this error comes before the step's own timeout.
     */
    static final Duration IMAGE_PATIENCE = Duration.ofMinutes(15);

    private final Api api;

    private final HetznerActions actions;

    HetznerImages(Api api, HetznerActions actions) {
        this.api = api;
        this.actions = actions;
    }

    /**
     * Returns the most recent snapshot for one operating system.
     *
     * <p>By label rather than by id, so a workflow does not carry a number that goes stale the next
     * time a snapshot is rebuilt. Newest wins, because rebuilding is how an image is updated.
     *
     * @param os The {@code os} label a snapshot was built with, such as {@code fedora}.
     * @return The snapshot.
     * @throws IOException If there is none, saying which were built.
     */
    Map<String, Object> newestSnapshot(String os) throws IOException {
        final List<Map<String, Object>> available = new ArrayList<>();
        for (final Map<String, Object> image :
                api.all(
                        "/images?type=snapshot&label_selector="
                                + HetznerServers.LABEL_SELECTOR
                                + ",os="
                                + os,
                        "images")) {
            if ("available".equals(Values.text(image, "status"))) {
                available.add(image);
            }
        }
        if (available.isEmpty()) {
            final TreeSet<String> built = new TreeSet<>();
            for (final Map<String, Object> image :
                    api.all(
                            "/images?type=snapshot&label_selector=" + HetznerServers.LABEL_SELECTOR,
                            "images")) {
                built.add(Values.labels(image).getOrDefault("os", "?"));
            }
            throw new IOException(
                    "No snapshot for '"
                            + os
                            + "'. Built: "
                            + (built.isEmpty() ? "none" : built)
                            + ". Build one with the snapshot provisioner before running a leg.");
        }
        return available.stream().max(Comparator.comparing(Values::created)).orElseThrow();
    }

    /**
     * Stops a server, so an image of it is not a picture of a half-written disk.
     *
     * @param id The server.
     * @throws IOException If the API refuses.
     */
    void shutdown(long id) throws IOException {
        actions.await(
                Values.object(
                        api.post("/servers/" + id + "/actions/shutdown", Map.of()), "action"));
    }

    /**
     * Takes a snapshot of a stopped server.
     *
     * @param id The server.
     * @param description What to call it.
     * @param os The {@code os} label, which is how a leg finds it again.
     * @param inputs The {@code inputs} label: what the image is made from, so a push that changes
     *     none of it builds no new one.
     * @return The new image's id.
     * @throws IOException If the API refuses.
     */
    long snapshot(long id, String description, String os, String inputs) throws IOException {
        final Map<String, Object> answer =
                api.post(
                        "/servers/" + id + "/actions/create_image",
                        Map.of(
                                "description",
                                description,
                                "type",
                                "snapshot",
                                "labels",
                                Map.of("porelo", "ci", "os", os, "inputs", inputs)));
        actions.await(Values.object(answer, "action"), IMAGE_PATIENCE);
        return Values.id(Values.object(answer, "image").get("id"));
    }

    /**
     * Removes the snapshots a new one replaces, keeping the new one and the one before it.
     *
     * <p>A failure is said, not thrown: the snapshot just taken is what matters.
     *
     * @param os The {@code os} label the snapshots were built with.
     * @param taken The snapshot just taken.
     */
    void pruneSnapshots(String os, long taken) {
        try {
            final List<Map<String, Object>> ours = new ArrayList<>();
            for (final Map<String, Object> image :
                    api.all(
                            "/images?type=snapshot&label_selector="
                                    + HetznerServers.LABEL_SELECTOR
                                    + ",os="
                                    + os,
                            "images")) {
                final Map<String, String> labels = Values.labels(image);
                // Whatever the listing says: a selector is the API's word, and this deletes.
                if ("ci".equals(labels.get("porelo"))
                        && os.equals(labels.get("os"))
                        && "available".equals(Values.text(image, "status"))) {
                    ours.add(image);
                }
            }
            ours.sort(Comparator.comparing(Values::created).reversed());
            final List<Map<String, Object>> others = new ArrayList<>(ours);
            if (!others.removeIf(image -> Values.id(image.get("id")) == taken)) {
                System.out.println("snapshot " + taken + " is not available, so none is deleted");
                return;
            }
            System.out.println("kept     snapshot " + taken);
            for (int at = 0; at < others.size(); at++) {
                final Map<String, Object> image = others.get(at);
                if (at == 0) {
                    System.out.println("kept     snapshot " + Values.id(image.get("id")));
                } else {
                    deleteSnapshot(os, image);
                }
            }
        } catch (IOException ex) {
            System.out.println("the old snapshots stay: " + ex.getMessage());
        }
    }

    private void deleteSnapshot(String os, Map<String, Object> image) {
        final long id = Values.id(image.get("id"));
        final String named =
                id
                        + " ("
                        + os
                        + ", "
                        + Values.created(image)
                        + ", "
                        + Values.text(image, "description")
                        + ")";
        try {
            api.delete("/images/" + id);
            System.out.println("deleted  snapshot " + named);
        } catch (IOException ex) {
            System.out.println("not deleted: snapshot " + named + ": " + ex.getMessage());
        }
    }

    /**
     * Checks whether the newest snapshot for one operating system was built from these inputs.
     *
     * @param os The {@code os} label a snapshot was built with.
     * @param inputs The digest of the build inputs.
     * @return Whether the newest snapshot carries those inputs; false when there is none.
     * @throws IOException If the API refuses.
     */
    boolean snapshotCurrent(String os, String inputs) throws IOException {
        final Map<String, Object> newest;
        try {
            newest = newestSnapshot(os);
        } catch (IOException ex) {
            if (ex.getMessage() != null && ex.getMessage().startsWith("No snapshot for")) {
                return false;
            }
            throw ex;
        }
        return inputs.equals(Values.labels(newest).get("inputs"));
    }
}
