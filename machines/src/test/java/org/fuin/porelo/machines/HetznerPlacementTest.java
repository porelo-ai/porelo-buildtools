package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Tests for {@link HetznerPlacement}, against an API that answers what the test tells it to. */
class HetznerPlacementTest {

    private static HetznerPlacement placementAt(StubApi stub) {
        return new HetznerPlacement(new Api("test-token", stub.base(), Waiting.SYSTEM));
    }

    @Tag("integration")
    @Test
    void picksALocationThatCanActuallyServeTheType() throws IOException {
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/server_types?name=cpx41&page=1&per_page=50",
                                "{\"server_types\":[{\"id\":9,\"locations\":[{\"name\":\"fsn1\",\"available\":false},{\"name\":\"ash\",\"available\":true},{\"name\":\"nbg1\",\"available\":true}]}],\"meta\":{\"pagination\":{\"next_page\":null}}}")
                        .answering(
                                "/locations?page=1&per_page=50",
                                """
                        {"locations":[{"name":"fsn1","network_zone":"eu-central"},{"name":"ash","network_zone":"us-east"},{"name":"nbg1","network_zone":"eu-central"}],"meta":{"pagination":{"next_page":null}}}""")) {
            // fsn1 offered zero server types on 2026-09-06 while nbg1 offered eighteen, and a
            // hard-coded location fails as "unsupported location for server type" - which reads
            // like a wrong type rather than a full datacentre. us-east has it and is not ours.
            assertThat(placementAt(stub).placements(List.of("cpx41")))
                    .containsExactly(new HetznerPlacement.Placement("cpx41", "nbg1"));
        }
    }

    @Tag("integration")
    @Test
    void keepsTheTypesThatAreOfferedInTheOrderTheyWereAskedFor() throws IOException {
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/locations?page=1&per_page=50",
                                """
                        {"locations":[{"name":"nbg1","network_zone":"eu-central"}],"meta":{"pagination":{"next_page":null}}}""")
                        .answering(
                                "/server_types?name=cx23&page=1&per_page=50",
                                "{\"server_types\":[{\"id\":23,\"locations\":[{\"name\":\"nbg1\",\"available\":false}]}],\"meta\":{\"pagination\":{\"next_page\":null}}}")
                        .answering(
                                "/server_types?name=cpx12&page=1&per_page=50",
                                "{\"server_types\":[{\"id\":12,\"locations\":[{\"name\":\"nbg1\",\"available\":false}]}],\"meta\":{\"pagination\":{\"next_page\":null}}}")
                        .answering(
                                "/server_types?name=cx33&page=1&per_page=50",
                                """
                    {"server_types":[{"id":33,"locations":[{"name":"nbg1","available":true}],"prices":[
                       {"location":"nbg1","price_hourly":{"gross":"0.01899000"}}]}],
                     "meta":{"pagination":{"next_page":null}}}""")) {
            // Only cx33 is offered here, so it is the only candidate - and a type nobody has is
            // dropped rather than ending the run.
            assertThat(placementAt(stub).placements(List.of("cx23", "cx33", "cpx12")))
                    .containsExactly(new HetznerPlacement.Placement("cx33", "nbg1"));
        }
    }

    @Test
    void saysWhatAnHourCostsToFourDecimals() {
        // The API answers with eight, which is noise; the reason for an ordered list is money, so
        // the number has to be readable in a log and checkable against a bill.
        assertThat(HetznerPlacement.trimmed("0.01899000")).isEqualTo("0.0190");
        assertThat(HetznerPlacement.trimmed("not a number")).isEqualTo("not a number");
    }

    @Tag("integration")
    @Test
    void saysWhereItLookedWhenNoLocationHasTheType() throws IOException {
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/server_types?name=cpx41&page=1&per_page=50",
                                "{\"server_types\":[{\"id\":9,\"locations\":[{\"name\":\"fsn1\",\"available\":false}]}],\"meta\":{\"pagination\":{\"next_page\":null}}}")
                        .answering(
                                "/locations?page=1&per_page=50",
                                """
                        {"locations":[{"name":"fsn1","network_zone":"eu-central"}],"meta":{"pagination":{"next_page":null}}}""")) {
            assertThatThrownBy(() -> placementAt(stub).placements(List.of("cpx41")))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("cpx41=not offered in fsn1");
        }
    }

    @Tag("integration")
    @Test
    void refusesAServerTypeThatDoesNotExist() throws IOException {
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/locations?page=1&per_page=50",
                                "{\"locations\":[],\"meta\":{\"pagination\":{\"next_page\":null}}}")
                        .answering(
                                "/server_types?name=nonsense&page=1&per_page=50",
                                "{\"server_types\":[],\"meta\":{\"pagination\":{\"next_page\":null}}}")) {
            assertThatThrownBy(() -> placementAt(stub).placements(List.of("nonsense")))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("no such type");
        }
    }
}
