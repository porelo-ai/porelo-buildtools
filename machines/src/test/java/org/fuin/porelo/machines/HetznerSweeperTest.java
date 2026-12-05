package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Tests for {@link HetznerSweeper}, against an API that answers what the test tells it to. */
class HetznerSweeperTest {

    private static final String NOW = "2999-01-01T00:00:00+00:00";

    private static final String LONG_AGO = "2000-01-01T00:00:00+00:00";

    /** The sweep's now, so an expiry a minute either side of it decides the same on every run. */
    private static final Clock SWEEP_TIME =
            Clock.fixed(Instant.parse("2026-10-18T04:13:00Z"), ZoneOffset.UTC);

    /** A minute before {@link #SWEEP_TIME}. */
    private static final String JUST_EXPIRED = "20261018T0412Z";

    /** A minute after {@link #SWEEP_TIME}. */
    private static final String STILL_IN_USE = "20261018T0414Z";

    private static HetznerSweeper sweeperAt(StubApi stub, Clock clock) {
        final Api api = new Api("test-token", stub.base(), Waiting.SYSTEM);
        final HetznerServers servers =
                new HetznerServers(
                        api,
                        new HetznerActions(api, Waiting.SYSTEM),
                        "run-1",
                        Machines.DEFAULT_TIME_LIMIT,
                        clock);
        return new HetznerSweeper(servers, clock);
    }

    @Tag("integration")
    @Test
    void deletesOnlyItsOwnRatherThanEverythingItFinds() throws IOException {
        final AtomicInteger deleted = new AtomicInteger();
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/servers?label_selector=porelo=ci&page=1&per_page=50",
                                """
                    {"servers":[
                      {"id":1,"name":"mine","labels":{"porelo":"ci","run":"run-1"},"created":"%s"},
                      {"id":2,"name":"another run's","labels":{"porelo":"ci","run":"run-2"},"created":"%s"}],
                     "meta":{"pagination":{"next_page":null}}}"""
                                        .formatted(NOW, NOW))
                        .answering(
                                "/servers/1",
                                exchange -> {
                                    deleted.incrementAndGet();
                                    return new StubApi.Answer(
                                            200, "{\"action\":{\"id\":5,\"status\":\"success\"}}");
                                })) {
            // Deleting by age instead would catch another run's server whenever that run is slower
            // than the window, and ssh dying part way through a build is undebuggable.
            assertThat(sweeperAt(stub, Clock.systemUTC()).deleteRun("run-1")).isEqualTo(1);
            assertThat(deleted.get()).isEqualTo(1);
            assertThat(stub.asked()).doesNotContain("DELETE /v1/servers/2");
        }
    }

    @Tag("integration")
    @Test
    void deletesTheRestOfARunsServersWhenOneCannotBeDeletedAndNamesIt() throws IOException {
        // A server left because another one refused bills until somebody notices.
        try (StubApi stub = twoServersTheFirstRefusing(NOW, "run-1")) {
            final HetznerSweeper sweeper = sweeperAt(stub, Clock.systemUTC());

            assertThatThrownBy(() -> sweeper.deleteRun("run-1"))
                    .as("the run's clean-up fails, naming the server it could not delete")
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("refused one");
            assertThat(stub.asked())
                    .as("the second server is deleted all the same")
                    .contains("DELETE /v1/servers/2");
        }
    }

    @Tag("integration")
    @Test
    void sweepsTheRestWhenOneServerCannotBeDeletedAndNamesIt() throws IOException {
        try (StubApi stub = twoServersTheFirstRefusing(LONG_AGO, "gone")) {
            final HetznerSweeper sweeper = sweeperAt(stub, Clock.systemUTC());

            assertThatThrownBy(() -> sweeper.sweep(false, false))
                    .as("the sweep fails, naming the server it could not delete")
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("refused one");
            assertThat(stub.asked())
                    .as("the second server is swept all the same")
                    .contains("DELETE /v1/servers/2");
        }
    }

    private static StubApi twoServersTheFirstRefusing(String created, String run)
            throws IOException {
        return new StubApi()
                .answering(
                        "/servers?label_selector=porelo=ci&page=1&per_page=50",
                        """
                    {"servers":[
                      {"id":1,"name":"refused one","labels":{"porelo":"ci","run":"%s"},"created":"%s"},
                      {"id":2,"name":"second one","labels":{"porelo":"ci","run":"%s"},"created":"%s"}],
                     "meta":{"pagination":{"next_page":null}}}"""
                                .formatted(run, created, run, created))
                .answering(
                        "/servers/1",
                        exchange ->
                                new StubApi.Answer(
                                        423,
                                        "{\"error\":{\"code\":\"locked\",\"message\":\"server is locked\"}}"))
                .answering("/servers/2", "{\"action\":{\"id\":5,\"status\":\"success\"}}");
    }

    @Tag("integration")
    @Test
    void sweepsWhatIsPastItsExpiryWhoeverLeftItAndSaysWhatItWouldDoFirst() throws IOException {
        // What a process killed between two statements leaves behind bills until it is swept.
        final AtomicInteger deleted = new AtomicInteger();
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/servers?label_selector=porelo=ci&page=1&per_page=50",
                                """
                    {"servers":[
                      {"id":1,"name":"left behind","labels":{"run":"gone","porelo-expires":"%s"},
                       "created":"%s"},
                      {"id":2,"name":"in use","labels":{"run":"live","porelo-expires":"%s"},
                       "created":"%s"}],
                     "meta":{"pagination":{"next_page":null}}}"""
                                        .formatted(JUST_EXPIRED, NOW, STILL_IN_USE, LONG_AGO))
                        .answering(
                                "/servers/1",
                                exchange -> {
                                    deleted.incrementAndGet();
                                    return new StubApi.Answer(
                                            200, "{\"action\":{\"id\":5,\"status\":\"success\"}}");
                                })) {
            final HetznerSweeper sweeper = sweeperAt(stub, SWEEP_TIME);
            assertThat(sweeper.sweep(false, true)).isEqualTo(1);
            assertThat(deleted.get()).as("a dry run must not delete").isZero();
            assertThat(sweeper.sweep(false, false)).isEqualTo(1);
            assertThat(deleted.get())
                    .as("the server a minute past its expiry is deleted")
                    .isEqualTo(1);
            assertThat(stub.asked())
                    .as("the server a minute within its time is not")
                    .doesNotContain("DELETE /v1/servers/2");
        }
    }

    @Tag("integration")
    @Test
    void sweepsAServerThatSaysNothingOfItsTimeHoweverYoung() throws IOException {
        // A porelo=ci server with no expiry was made by nothing that writes one: nobody can say
        // whose it is or how long it was meant for, so it bills until it is swept.
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/servers?label_selector=porelo=ci&page=1&per_page=50",
                                """
                    {"servers":[{"id":1,"name":"unattributed","labels":{"porelo":"ci"},"created":"%s"}],
                     "meta":{"pagination":{"next_page":null}}}"""
                                        .formatted(NOW))
                        .answering(
                                "/servers/1", "{\"action\":{\"id\":5,\"status\":\"success\"}}")) {
            assertThat(sweeperAt(stub, SWEEP_TIME).sweep(false, false)).isEqualTo(1);
            assertThat(stub.asked())
                    .as("a server created after the sweep's now but with no expiry is deleted")
                    .contains("DELETE /v1/servers/1");
        }
    }

    @Tag("integration")
    @Test
    void sweepsAServerWithinItsTimeOnlyWhenToldToIncludeThoseInUse() throws IOException {
        // Deleting a server in use ends somebody's run, so it takes a word of its own.
        try (StubApi stub = oneServerExpiring(STILL_IN_USE)) {
            final HetznerSweeper sweeper = sweeperAt(stub, SWEEP_TIME);
            assertThat(sweeper.sweep(false, false)).isZero();
            assertThat(stub.asked())
                    .as("without --including-in-use a server within its time is kept")
                    .doesNotContain("DELETE /v1/servers/1");

            assertThat(sweeper.sweep(true, false)).isEqualTo(1);
            assertThat(stub.asked()).as("with it, it is deleted").contains("DELETE /v1/servers/1");
        }
    }

    @Tag("integration")
    @Test
    void keepsAServerWhoseExpiryItCannotReadAndFailsNamingIt() throws IOException {
        // An expiry in a form this does not read was written by something newer or broken, not
        // left out; deleting the server may end a run in flight, and keeping it quietly bills.
        try (StubApi stub = oneServerExpiring("1760760780")) {
            final HetznerSweeper sweeper = sweeperAt(stub, SWEEP_TIME);
            assertThatThrownBy(() -> sweeper.sweep(false, false))
                    .as("the sweep fails, naming the server and what its label held")
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("expiring")
                    .hasMessageContaining("porelo-expires=1760760780");
            assertThat(stub.asked())
                    .as("the server is kept")
                    .doesNotContain("DELETE /v1/servers/1");
        }
    }

    private static StubApi oneServerExpiring(String expires) throws IOException {
        return new StubApi()
                .answering(
                        "/servers?label_selector=porelo=ci&page=1&per_page=50",
                        """
                    {"servers":[{"id":1,"name":"expiring","labels":{"porelo":"ci","run":"live",
                      "porelo-expires":"%s"},"created":"%s"}],
                     "meta":{"pagination":{"next_page":null}}}"""
                                .formatted(expires, LONG_AGO))
                .answering("/servers/1", "{\"action\":{\"id\":5,\"status\":\"success\"}}");
    }

    @Tag("integration")
    @Test
    void keepsAServerWithinItsTimeHoweverOldItIs() throws IOException {
        // A test that runs longer than an hour lost its machine to the hourly sweep while it was
        // still running; the time it was made for is what decides, not its age.
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/servers?label_selector=porelo=ci&page=1&per_page=50",
                                """
                    {"servers":[{"id":1,"name":"long test","labels":{"porelo":"ci","run":"live",
                      "porelo-expires":"29990101T0000Z"},"created":"%s"}],
                     "meta":{"pagination":{"next_page":null}}}"""
                                        .formatted(LONG_AGO))
                        .answering(
                                "/servers/1", "{\"action\":{\"id\":5,\"status\":\"success\"}}")) {
            sweeperAt(stub, Clock.systemUTC()).sweep(false, false);

            assertThat(stub.asked())
                    .as("a server older than an hour whose expiry lies ahead is kept")
                    .doesNotContain("DELETE /v1/servers/1");
        }
    }

    @Tag("integration")
    @Test
    void namesWhatItKeptSoZeroDeletionsIsNotTwoDifferentThings() throws IOException {
        // "0 to delete" covers a project holding three machines all in use and a project holding
        // none. The script this is being checked against says which, and so must this, or the two
        // cannot be compared on a real project at all.
        final java.io.ByteArrayOutputStream said = new java.io.ByteArrayOutputStream();
        final java.io.PrintStream was = System.out;
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/servers?label_selector=porelo=ci&page=1&per_page=50",
                                """
                    {"servers":[{"id":2,"name":"in use","labels":{"porelo-expires":"%s"},
                      "created":"%s"}],
                     "meta":{"pagination":{"next_page":null}}}"""
                                        .formatted(STILL_IN_USE, NOW))) {
            System.setOut(
                    new java.io.PrintStream(said, true, java.nio.charset.StandardCharsets.UTF_8));
            try {
                assertThat(sweeperAt(stub, SWEEP_TIME).sweep(false, true)).isZero();
            } finally {
                System.setOut(was);
            }
        }
        assertThat(said.toString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("keeping in use")
                .contains("nothing to sweep");
    }
}
