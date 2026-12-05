package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Tests for {@link HetznerImages}, against an API that answers what the test tells it to. */
class HetznerImagesTest {

    private static final String PRUNE_LISTING =
            "/images?type=snapshot&label_selector=porelo=ci,os=ubuntu&page=1&per_page=50";

    private static HetznerImages imagesAt(StubApi stub) {
        final Api api = new Api("test-token", stub.base(), Waiting.SYSTEM);
        return new HetznerImages(api, new HetznerActions(api, Waiting.SYSTEM));
    }

    private static String image(long id, String os, String porelo, String status, String month) {
        return """
                {"id":%d,"description":"d%d","status":"%s","created":"2026-%s-01T00:00:00+00:00",
                "labels":{"os":"%s","porelo":"%s"}}"""
                .formatted(id, id, status, month, os, porelo);
    }

    private static String images(String... images) {
        return "{\"images\":["
                + String.join(",", images)
                + "],\"meta\":{\"pagination\":{\"next_page\":null}}}";
    }

    // Prevents each rebuild leaving a snapshot that costs storage and is never rented again.
    @Tag("integration")
    @Test
    void aRebuildKeepsTheNewSnapshotAndOneBeforeIt() throws IOException {
        try (StubApi stub =
                new StubApi()
                        .answering(
                                PRUNE_LISTING,
                                images(
                                        image(1, "ubuntu", "ci", "available", "01"),
                                        image(2, "ubuntu", "ci", "available", "02"),
                                        image(3, "ubuntu", "ci", "available", "03"),
                                        image(4, "ubuntu", "ci", "available", "04")))
                        .answering("/images/1", exchange -> new StubApi.Answer(204, ""))
                        .answering("/images/2", exchange -> new StubApi.Answer(204, ""))) {
            imagesAt(stub).pruneSnapshots("ubuntu", 4);
            assertThat(stub.asked())
                    .contains("DELETE /v1/images/1", "DELETE /v1/images/2")
                    .doesNotContain("DELETE /v1/images/3", "DELETE /v1/images/4");
        }
    }

    // Prevents a rebuild that came to nothing costing the snapshots that still work.
    @Test
    void aSnapshotThatIsNotAvailableDeletesNothing() throws IOException {
        for (final String listing :
                List.of(
                        images(
                                image(1, "ubuntu", "ci", "available", "01"),
                                image(2, "ubuntu", "ci", "available", "02"),
                                image(3, "ubuntu", "ci", "available", "03"),
                                image(4, "ubuntu", "ci", "creating", "04")),
                        images(
                                image(1, "ubuntu", "ci", "available", "01"),
                                image(2, "ubuntu", "ci", "available", "02"),
                                image(3, "ubuntu", "ci", "available", "03")))) {
            try (StubApi stub = new StubApi().answering(PRUNE_LISTING, listing)) {
                imagesAt(stub).pruneSnapshots("ubuntu", 4);
                assertThat(stub.asked()).noneMatch(call -> call.startsWith("DELETE"));
            }
        }
    }

    // Prevents a listing that answers too much taking what is not this system's CI snapshot.
    @Tag("integration")
    @Test
    void onlyThisSystemsCiSnapshotsAreDeletedWhateverTheListingSays() throws IOException {
        try (StubApi stub =
                new StubApi()
                        .answering(
                                PRUNE_LISTING,
                                images(
                                        image(1, "fedora", "ci", "available", "01"),
                                        image(2, "ubuntu", "other", "available", "02"),
                                        image(3, "ubuntu", "ci", "creating", "03"),
                                        image(4, "ubuntu", "ci", "available", "04"),
                                        image(5, "ubuntu", "ci", "available", "05"),
                                        image(6, "ubuntu", "ci", "available", "06")))
                        .answering("/images/4", exchange -> new StubApi.Answer(204, ""))) {
            imagesAt(stub).pruneSnapshots("ubuntu", 6);
            assertThat(stub.asked().stream().filter(call -> call.startsWith("DELETE")).toList())
                    .containsExactly("DELETE /v1/images/4");
        }
    }

    // Prevents a snapshot that could not be tidied away failing the rebuild that just succeeded.
    @Tag("integration")
    @Test
    void aRefusedDeleteOrListingIsSaidAndDoesNotFail() throws IOException {
        try (StubApi stub =
                new StubApi()
                        .answering(
                                PRUNE_LISTING,
                                images(
                                        image(1, "ubuntu", "ci", "available", "01"),
                                        image(2, "ubuntu", "ci", "available", "02"),
                                        image(3, "ubuntu", "ci", "available", "03"),
                                        image(4, "ubuntu", "ci", "available", "04")))
                        .answering(
                                "/images/1",
                                exchange ->
                                        new StubApi.Answer(
                                                423,
                                                "{\"error\":{\"code\":\"locked\",\"message\":\"in use\"}}"))
                        .answering("/images/2", exchange -> new StubApi.Answer(204, ""))) {
            imagesAt(stub).pruneSnapshots("ubuntu", 4);
            assertThat(stub.asked()).contains("DELETE /v1/images/1", "DELETE /v1/images/2");
        }
        try (StubApi stub = new StubApi()) {
            imagesAt(stub).pruneSnapshots("ubuntu", 4);
        }
    }

    @Tag("integration")
    @Test
    void picksTheNewestSnapshotThatIsActuallyAvailable() throws IOException {
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/images?type=snapshot&label_selector=porelo=ci,os=ubuntu&page=1&per_page=50",
                                """
                {"images":[
                  {"id":1,"description":"old","status":"available","created":"2026-01-01T00:00:00+00:00"},
                  {"id":2,"description":"newest but still building","status":"creating","created":"2026-09-01T00:00:00+00:00"},
                  {"id":3,"description":"newest available","status":"available","created":"2026-06-01T00:00:00+00:00"}],
                 "meta":{"pagination":{"next_page":null}}}""")) {
            final HetznerImages images = imagesAt(stub);
            assertThat(Values.text(images.newestSnapshot("ubuntu"), "description"))
                    .isEqualTo("newest available");
        }
    }

    @Tag("integration")
    @Test
    void saysWhichSnapshotsExistWhenTheOneAskedForDoesNot() throws IOException {
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/images?type=snapshot&label_selector=porelo=ci,os=debian&page=1&per_page=50",
                                "{\"images\":[],\"meta\":{\"pagination\":{\"next_page\":null}}}")
                        .answering(
                                "/images?type=snapshot&label_selector=porelo=ci&page=1&per_page=50",
                                """
                    {"images":[{"id":1,"labels":{"os":"ubuntu"}},{"id":2,"labels":{"os":"fedora"}}],
                     "meta":{"pagination":{"next_page":null}}}""")) {
            final HetznerImages images = imagesAt(stub);
            assertThatThrownBy(() -> images.newestSnapshot("debian"))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("No snapshot for 'debian'")
                    .hasMessageContaining("fedora")
                    .hasMessageContaining("ubuntu");
        }
    }
}
