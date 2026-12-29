package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.fuin.porelo.json.Json;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Tests for {@link Hetzner}, against an API that answers what the test tells it to. */
class HetznerTest {

    /** The sweep's now, so an expiry a minute either side of it decides the same on every run. */
    private static final Clock SWEEP_TIME =
            Clock.fixed(Instant.parse("2026-10-18T04:13:00Z"), ZoneOffset.UTC);

    @org.junit.jupiter.api.Nested
    @Tag("integration")
    class Acquisition {

        private static StubApi lookups() throws IOException {
            return new StubApi()
                    .answering(
                            "/images?type=snapshot&label_selector=porelo=ci,os=ubuntu&page=1&per_page=50",
                            """
                        {"images":[{"id":11,"description":"ubuntu","status":"available",
                          "created":"2026-09-01T00:00:00+00:00"}],
                         "meta":{"pagination":{"next_page":null}}}""")
                    .answering(
                            "/server_types?name=cpx41&page=1&per_page=50",
                            "{\"server_types\":[{\"id\":9,\"locations\":[{\"name\":\"nbg1\",\"available\":true}]}],\"meta\":{\"pagination\":{\"next_page\":null}}}")
                    .answering(
                            "/locations?page=1&per_page=50",
                            """
                        {"locations":[{"name":"nbg1","network_zone":"eu-central"}],"meta":{"pagination":{"next_page":null}}}""");
        }

        /**
         * The type these stubs answer for.
         *
         * <p>Named here rather than taken from the build kind's defaults: a test that follows the
         * default breaks when the default moves for a reason that has nothing to do with it, which
         * is what happened when the images gained a 320 GB floor.
         */
        private static final String TYPE = "cpx41";

        private static Spec spec(Credential credential) {
            return new Spec(
                    "porelo-ci-test",
                    "ubuntu",
                    Kind.AMD64_BUILD,
                    "build",
                    credential,
                    false,
                    1,
                    List.of(TYPE));
        }

        @Test
        void waitsOutAFullProjectRatherThanFailingTheRun() throws IOException {
            final Credential credential = Keys.generated();
            final AtomicInteger attempts = new AtomicInteger();
            try (StubApi stub =
                    lookups()
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    keys(Fingerprint.md5(credential)))
                            .answering(
                                    "/servers",
                                    exchange -> {
                                        if (attempts.incrementAndGet() < 3) {
                                            // Four repositories rent machines and nothing
                                            // coordinates
                                            // them, so overlapping runs collide. Failing here kills
                                            // a
                                            // run twenty minutes in, after it has already built
                                            // everything.
                                            return new StubApi.Answer(
                                                    403,
                                                    "{\"error\":{\"code\":"
                                                            + "\"resource_limit_exceeded\",\"message\":\"full\"}}");
                                        }
                                        return new StubApi.Answer(201, created());
                                    })
                            .answering(
                                    "/servers/77",
                                    exchange ->
                                            new StubApi.Answer(
                                                    200,
                                                    "{\"action\":{\"id\":5,\"status\":\"success\"}}"))) {
                final Hetzner hetzner = Hetzner.against(stub.base(), "run-1", new MovingClock());
                try (Lease rental = hetzner.acquire(spec(credential))) {
                    assertThat(rental.address()).isEqualTo("1.2.3.4");
                }
                assertThat(attempts.get()).isEqualTo(3);
            }
        }

        // Prevents a sweep from deleting a machine in use because the wait for it was counted.
        @Test
        void aServersTimeStartsAfterTheWaitForIt() throws IOException {
            final Credential credential = Keys.generated();
            final MovingClock clock = new MovingClock();
            final java.time.Clock moving =
                    new java.time.Clock() {
                        @Override
                        public java.time.ZoneId getZone() {
                            return java.time.ZoneOffset.UTC;
                        }

                        @Override
                        public java.time.Clock withZone(java.time.ZoneId zone) {
                            return this;
                        }

                        @Override
                        public java.time.Instant instant() {
                            return clock.now();
                        }
                    };
            final AtomicInteger attempts = new AtomicInteger();
            final AtomicReference<String> sent = new AtomicReference<>();
            try (StubApi stub =
                    lookups()
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    keys(Fingerprint.md5(credential)))
                            .answering(
                                    "/servers",
                                    exchange -> {
                                        try {
                                            sent.set(
                                                    new String(
                                                            exchange.getRequestBody()
                                                                    .readAllBytes(),
                                                            StandardCharsets.UTF_8));
                                        } catch (IOException ex) {
                                            throw new java.io.UncheckedIOException(ex);
                                        }
                                        return attempts.incrementAndGet() <= 100
                                                ? new StubApi.Answer(
                                                        403,
                                                        "{\"error\":{\"code\":"
                                                                + "\"resource_limit_exceeded\",\"message\":\"full\"}}")
                                                : new StubApi.Answer(201, created());
                                    })
                            .answering(
                                    "/servers/77",
                                    exchange ->
                                            new StubApi.Answer(
                                                    200,
                                                    "{\"action\":{\"id\":5,\"status\":\"success\"}}"))) {
                Hetzner.against(stub.base(), "run-1", clock)
                        .at(moving)
                        .acquire(spec(credential))
                        .close();
            }
            assertThat(
                            Values.object(Values.object(Json.parse(sent.get())), "labels")
                                    .get("porelo-expires"))
                    .as("50 minutes of waiting, then the job's 60 and the margin of 15")
                    .isEqualTo("20261112T0205Z");
        }

        @Test
        void createsTheServerWithAnIpv4AddressAndNoIpv6One() throws IOException {
            // The project may hold 16 primary IPs, and a server made with both kinds takes two: 8
            // servers filled it on
            // 2026-10-18 while the vCPUs stood at 20 of 32. Nothing reads the IPv6 address.
            final Credential credential = Keys.generated();
            final AtomicReference<String> sent = new AtomicReference<>();
            try (StubApi stub =
                    lookups()
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    keys(Fingerprint.md5(credential)))
                            .answering(
                                    "/servers",
                                    exchange -> {
                                        try {
                                            sent.set(
                                                    new String(
                                                            exchange.getRequestBody()
                                                                    .readAllBytes(),
                                                            StandardCharsets.UTF_8));
                                        } catch (IOException ex) {
                                            throw new java.io.UncheckedIOException(ex);
                                        }
                                        return new StubApi.Answer(201, created());
                                    })
                            .answering(
                                    "/servers/77",
                                    exchange ->
                                            new StubApi.Answer(
                                                    200,
                                                    "{\"action\":{\"id\":5,\"status\":\"success\"}}"))) {
                try (Lease rental =
                        Hetzner.against(stub.base(), "run-1", new MovingClock())
                                .acquire(spec(credential))) {
                    assertThat(rental.address()).isEqualTo("1.2.3.4");
                }
            }
            assertThat(Values.object(Values.object(Json.parse(sent.get())), "public_net"))
                    .as("the server create's public network, in %s", sent.get())
                    .isEqualTo(Map.of("enable_ipv4", Boolean.TRUE, "enable_ipv6", Boolean.FALSE));
        }

        @Test
        void labelsTheServerWithTheEndOfTheTimeItsJobMayHoldIt() throws IOException {
            // Without it the sweep of everyone's servers cannot tell one in use from one forgotten,
            // and either takes a long test's machine or leaves a leaked one billing.
            final Clock created =
                    Clock.fixed(Instant.parse("2026-10-18T04:13:27Z"), ZoneOffset.UTC);
            assertThat(labelsSent(hetzner -> hetzner.at(created)))
                    .as("by default an hour's job plus the margin, the seconds dropped")
                    .isEqualTo(
                            Map.of(
                                    "porelo",
                                    "ci",
                                    "run",
                                    "run-1",
                                    "porelo-expires",
                                    "20261018T0528Z"));
            assertThat(labelsSent(hetzner -> hetzner.at(created).forJobsOf(Duration.ofMinutes(90))))
                    .as("a job of 90 minutes, plus the margin")
                    .isEqualTo(
                            Map.of(
                                    "porelo",
                                    "ci",
                                    "run",
                                    "run-1",
                                    "porelo-expires",
                                    "20261018T0558Z"));
        }

        private static Map<String, Object> labelsSent(
                java.util.function.UnaryOperator<Hetzner> configured) throws IOException {
            final Credential credential = Keys.generated();
            final AtomicReference<String> sent = new AtomicReference<>();
            try (StubApi stub =
                    lookups()
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    keys(Fingerprint.md5(credential)))
                            .answering(
                                    "/servers",
                                    exchange -> {
                                        try {
                                            sent.set(
                                                    new String(
                                                            exchange.getRequestBody()
                                                                    .readAllBytes(),
                                                            StandardCharsets.UTF_8));
                                        } catch (IOException ex) {
                                            throw new java.io.UncheckedIOException(ex);
                                        }
                                        return new StubApi.Answer(201, created());
                                    })
                            .answering(
                                    "/servers/77",
                                    exchange ->
                                            new StubApi.Answer(
                                                    200,
                                                    "{\"action\":{\"id\":5,\"status\":\"success\"}}"))) {
                try (Lease rental =
                        configured
                                .apply(Hetzner.against(stub.base(), "run-1", new MovingClock()))
                                .acquire(spec(credential))) {
                    assertThat(rental.address()).isEqualTo("1.2.3.4");
                }
            }
            return Values.object(Values.object(Json.parse(sent.get())), "labels");
        }

        @Test
        void createsTheServerWithAHostKeyMadeForItAndPinsThatKey() throws IOException {
            // Without it a connection accepts whatever answers at the address, and somebody on the
            // path
            // to the provider can take what a leg sends and answer it as passed.
            final Credential credential = Keys.generated();
            final AtomicReference<String> sent = new AtomicReference<>();
            final HostKey pinned;
            try (StubApi stub =
                    lookups()
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    keys(Fingerprint.md5(credential)))
                            .answering(
                                    "/servers",
                                    exchange -> {
                                        try {
                                            sent.set(
                                                    new String(
                                                            exchange.getRequestBody()
                                                                    .readAllBytes(),
                                                            StandardCharsets.UTF_8));
                                        } catch (IOException ex) {
                                            throw new java.io.UncheckedIOException(ex);
                                        }
                                        return new StubApi.Answer(201, created());
                                    })
                            .answering(
                                    "/servers/77",
                                    exchange ->
                                            new StubApi.Answer(
                                                    200,
                                                    "{\"action\":{\"id\":5,\"status\":\"success\"}}"))) {
                try (Lease rental =
                        Hetzner.against(stub.base(), "run-1", new MovingClock())
                                .acquire(spec(credential))) {
                    pinned = rental.hostKey();
                }
            }
            final String userData = Values.text(Values.object(Json.parse(sent.get())), "user_data");
            final String block =
                    userData.lines()
                            .filter(line -> line.startsWith("    "))
                            .map(String::strip)
                            .collect(java.util.stream.Collectors.joining("\n", "", "\n"));
            assertThat(pinned)
                    .as("the lease pins the key whose private half the server was created with")
                    .isEqualTo(HostKey.pinned(HostKeyPairTest.publicLineOf(block)));
        }

        @Test
        void givesUpOnAFullProjectOnlyAfterAnHour() throws IOException {
            final Credential credential = Keys.generated();
            final MovingClock clock = new MovingClock();
            final AtomicInteger attempts = new AtomicInteger();
            try (StubApi stub =
                    lookups()
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    keys(Fingerprint.md5(credential)))
                            .answering(
                                    "/servers",
                                    exchange -> {
                                        attempts.incrementAndGet();
                                        return new StubApi.Answer(
                                                403,
                                                "{\"error\":{\"code\":"
                                                        + "\"resource_limit_exceeded\",\"message\":\"full\"}}");
                                    })) {
                assertThatThrownBy(
                                () ->
                                        Hetzner.against(stub.base(), "run-1", clock)
                                                .acquire(spec(credential)))
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("after 60 minutes")
                        .hasMessageContaining("the wait for a machine ended, no test ran");
                assertThat(clock.sleeps)
                        .as("30 seconds between attempts, none after the last")
                        .hasSize(119)
                        .containsOnly(Duration.ofSeconds(30));
                // Acceptance legs run one after another, so a run queued behind others waits out
                // their
                // whole legs: every 30 seconds for an hour.
                assertThat(attempts.get()).isEqualTo(120);
            }
        }

        @Test
        void movesToTheNextTypeWhenOneWillNotTakeTheImage() throws IOException {
            final Credential credential = Keys.generated();
            final AtomicInteger creates = new AtomicInteger();
            try (StubApi stub =
                    new StubApi()
                            .answering(
                                    "/images?type=snapshot&label_selector=porelo=ci,os=ubuntu&page=1&per_page=50",
                                    """
                        {"images":[{"id":11,"description":"ubuntu","status":"available",
                          "created":"2026-09-01T00:00:00+00:00"}],
                         "meta":{"pagination":{"next_page":null}}}""")
                            .answering(
                                    "/server_types?name=cx23&page=1&per_page=50",
                                    "{\"server_types\":[{\"id\":23,\"locations\":[{\"name\":\"nbg1\",\"available\":true}]}],\"meta\":{\"pagination\":{\"next_page\":null}}}")
                            .answering(
                                    "/server_types?name=cpx42&page=1&per_page=50",
                                    "{\"server_types\":[{\"id\":42,\"locations\":[{\"name\":\"nbg1\",\"available\":true}]}],\"meta\":{\"pagination\":{\"next_page\":null}}}")
                            .answering(
                                    "/locations?page=1&per_page=50",
                                    """
                        {"locations":[{"name":"nbg1","network_zone":"eu-central"}],"meta":{"pagination":{"next_page":null}}}""")
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    """
                        {"ssh_keys":[{"id":2,"name":"ours","fingerprint":"%s"}],
                         "meta":{"pagination":{"next_page":null}}}"""
                                            .formatted(Fingerprint.md5(credential)))
                            .answering(
                                    "/servers",
                                    exchange -> {
                                        if (creates.incrementAndGet() == 1) {
                                            // A snapshot can only be restored onto a disk at least
                                            // as
                                            // big as the one it was taken from. Measured against
                                            // the
                                            // real API, which answers 422.
                                            return new StubApi.Answer(
                                                    422,
                                                    "{\"error\":{\"code\":\"invalid_input\","
                                                            + "\"message\":\"image disk is bigger than server type disk\"}}");
                                        }
                                        return new StubApi.Answer(
                                                201,
                                                """
                            {"server":{"id":77,"name":"p",
                               "public_net":{"ipv4":{"ip":"1.2.3.4"}}},
                             "action":{"id":5,"status":"success"}}""");
                                    })
                            .answering(
                                    "/servers/77",
                                    exchange ->
                                            new StubApi.Answer(
                                                    200,
                                                    "{\"action\":{\"id\":6,\"status\":\"success\"}}"))) {
                final Hetzner hetzner = Hetzner.against(stub.base(), "run-1", new MovingClock());
                try (Lease lease =
                        hetzner.acquire(
                                new Spec(
                                        "p",
                                        "ubuntu",
                                        Kind.AMD64_BUILD,
                                        "build",
                                        credential,
                                        false,
                                        1,
                                        List.of("cx23", "cpx42")))) {
                    assertThat(lease.address()).isEqualTo("1.2.3.4");
                }
                assertThat(creates.get()).as("did not try the second type").isEqualTo(2);
            }
        }

        @Test
        void saysWhyNoTypeCouldHostTheImage() throws IOException {
            final Credential credential = Keys.generated();
            try (StubApi stub =
                    new StubApi()
                            .answering(
                                    "/images?type=snapshot&label_selector=porelo=ci,os=ubuntu&page=1&per_page=50",
                                    """
                        {"images":[{"id":11,"description":"ubuntu","status":"available",
                          "created":"2026-09-01T00:00:00+00:00"}],
                         "meta":{"pagination":{"next_page":null}}}""")
                            .answering(
                                    "/server_types?name=cx23&page=1&per_page=50",
                                    "{\"server_types\":[{\"id\":23,\"locations\":[{\"name\":\"nbg1\",\"available\":true}]}],\"meta\":{\"pagination\":{\"next_page\":null}}}")
                            .answering(
                                    "/locations?page=1&per_page=50",
                                    """
                        {"locations":[{"name":"nbg1","network_zone":"eu-central"}],"meta":{"pagination":{"next_page":null}}}""")
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    """
                        {"ssh_keys":[{"id":2,"name":"ours","fingerprint":"%s"}],
                         "meta":{"pagination":{"next_page":null}}}"""
                                            .formatted(Fingerprint.md5(credential)))
                            .answering(
                                    "/servers",
                                    exchange ->
                                            new StubApi.Answer(
                                                    422,
                                                    "{\"error\":{\"code\":\"invalid_input\",\"message\":"
                                                            + "\"image disk is bigger than server type disk\"}}"))) {
                assertThatThrownBy(
                                () ->
                                        Hetzner.against(stub.base(), "run-1", new MovingClock())
                                                .acquire(
                                                        new Spec(
                                                                "p",
                                                                "ubuntu",
                                                                Kind.AMD64_BUILD,
                                                                "build",
                                                                credential,
                                                                false,
                                                                1,
                                                                List.of("cx23"))))
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("could host")
                        .hasMessageContaining("smaller disk");
            }
        }

        @Test
        void givesUpOnAnythingWaitingCannotFix() throws IOException {
            final Credential credential = Keys.generated();
            final AtomicInteger attempts = new AtomicInteger();
            try (StubApi stub =
                    lookups()
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    keys(Fingerprint.md5(credential)))
                            .answering(
                                    "/servers",
                                    exchange -> {
                                        attempts.incrementAndGet();
                                        return new StubApi.Answer(
                                                400,
                                                "{\"error\":{\"code\":\"invalid_input\","
                                                        + "\"message\":\"image is not available\"}}");
                                    })) {
                // Burning an hour before reporting a bad image would be worse than failing now.
                assertThatThrownBy(
                                () ->
                                        Hetzner.against(stub.base(), "run-1", new MovingClock())
                                                .acquire(spec(credential)))
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("image is not available");
                assertThat(attempts.get())
                        .as("retried something that waiting cannot fix")
                        .isEqualTo(1);
            }
        }

        @Test
        void deletesTheServerEvenWhenTheWorkFailed() throws IOException {
            final Credential credential = Keys.generated();
            final AtomicInteger deleted = new AtomicInteger();
            try (StubApi stub =
                    lookups()
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    keys(Fingerprint.md5(credential)))
                            .answering("/servers", exchange -> new StubApi.Answer(201, created()))
                            .answering(
                                    "/servers/77",
                                    exchange -> {
                                        deleted.incrementAndGet();
                                        return new StubApi.Answer(
                                                200,
                                                "{\"action\":{\"id\":5,\"status\":\"success\"}}");
                                    })) {
                final Hetzner hetzner = Hetzner.against(stub.base(), "run-1", new MovingClock());
                assertThatThrownBy(
                                () -> {
                                    try (Lease rental = hetzner.acquire(spec(credential))) {
                                        throw new IllegalStateException(
                                                "the work failed on line three");
                                    }
                                })
                        .isInstanceOf(IllegalStateException.class);
                // The expensive mistake is a server that outlives a script which failed early.
                assertThat(deleted.get()).isEqualTo(1);
            }
        }

        @Test
        void keepsTheServerWhenAskedAndSaysItIsCostingMoney() throws IOException {
            final Credential credential = Keys.generated();
            final AtomicInteger deleted = new AtomicInteger();
            try (StubApi stub =
                    lookups()
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    keys(Fingerprint.md5(credential)))
                            .answering("/servers", exchange -> new StubApi.Answer(201, created()))
                            .answering(
                                    "/servers/77",
                                    exchange -> {
                                        deleted.incrementAndGet();
                                        return new StubApi.Answer(
                                                200,
                                                "{\"action\":{\"id\":5,\"status\":\"success\"}}");
                                    })) {
                final Hetzner hetzner = Hetzner.against(stub.base(), "run-1", new MovingClock());
                try (Lease rental = hetzner.acquire(spec(credential).kept())) {
                    assertThat(rental.address()).isEqualTo("1.2.3.4");
                }
                assertThat(deleted.get()).isZero();
            }
        }

        @Test
        void waitsForTheCreateToFinishBecauseCreatedIsNotReady() throws IOException {
            final Credential credential = Keys.generated();
            final AtomicInteger polls = new AtomicInteger();
            try (StubApi stub =
                    lookups()
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    keys(Fingerprint.md5(credential)))
                            .answering(
                                    "/servers",
                                    exchange -> new StubApi.Answer(201, created("running")))
                            .answering(
                                    "/actions/5",
                                    exchange ->
                                            new StubApi.Answer(
                                                    200,
                                                    "{\"action\":{\"id\":5,\"status\":\""
                                                            + (polls.incrementAndGet() < 2
                                                                    ? "running"
                                                                    : "success")
                                                            + "\"}}"))
                            .answering(
                                    "/servers/77",
                                    exchange ->
                                            new StubApi.Answer(
                                                    200,
                                                    "{\"action\":{\"id\":6,\"status\":\"success\"}}"))) {
                try (Lease rental =
                        Hetzner.against(stub.base(), "run-1", new MovingClock())
                                .acquire(spec(credential))) {
                    assertThat(rental.address()).isEqualTo("1.2.3.4");
                }
                assertThat(polls.get()).isGreaterThanOrEqualTo(2);
            }
        }

        @Test
        void failsWhenTheCreateActionItselfFails() throws IOException {
            final Credential credential = Keys.generated();
            try (StubApi stub =
                    lookups()
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    keys(Fingerprint.md5(credential)))
                            .answering(
                                    "/servers",
                                    exchange -> new StubApi.Answer(201, created("error")))
                            .answering(
                                    "/servers/77",
                                    exchange ->
                                            new StubApi.Answer(
                                                    200,
                                                    "{\"action\":{\"id\":6,\"status\":\"success\"}}"))) {
                assertThatThrownBy(
                                () ->
                                        Hetzner.against(stub.base(), "run-1", new MovingClock())
                                                .acquire(spec(credential)))
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("ended as 'error'");
                // The server exists and bills from the moment the API answered, whether or not it
                // ever
                // came up.
                assertThat(stub.asked()).contains("DELETE /v1/servers/77");
            }
        }

        @Test
        void deletesAServerItCouldNotReadAndKeepsWhyTheDeleteFailedToo() throws IOException {
            final Credential credential = Keys.generated();
            try (StubApi stub =
                    lookups()
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    keys(Fingerprint.md5(credential)))
                            .answering(
                                    "/servers",
                                    exchange ->
                                            new StubApi.Answer(
                                                    201,
                                                    """
                        {"server":{"id":77,"name":"porelo-ci-test","public_net":{}},
                         "action":{"id":5,"status":"success"}}"""))
                            .answering(
                                    "/servers/77",
                                    exchange ->
                                            new StubApi.Answer(
                                                    500,
                                                    "{\"error\":{\"code\":\"server_error\",\"message\":\"try again\"}}"))) {
                assertThatThrownBy(
                                () ->
                                        Hetzner.against(stub.base(), "run-1", new MovingClock())
                                                .acquire(spec(credential)))
                        .satisfies(
                                thrown ->
                                        assertThat(thrown.getSuppressed())
                                                .as("why the delete failed")
                                                .anySatisfy(
                                                        delete ->
                                                                assertThat(delete)
                                                                        .hasMessageContaining(
                                                                                "try again")));
                assertThat(stub.asked()).contains("DELETE /v1/servers/77");
            }
        }

        private static String keys(String fingerprint) {
            return """
            {"ssh_keys":[{"id":2,"name":"ours","fingerprint":"%s"}],
             "meta":{"pagination":{"next_page":null}}}"""
                    .formatted(fingerprint);
        }

        private static String created() {
            return created("success");
        }

        private static String created(String status) {
            return """
            {"server":{"id":77,"name":"porelo-ci-test",
               "public_net":{"ipv4":{"ip":"1.2.3.4"}}},
             "action":{"id":5,"status":"%s"}}"""
                    .formatted(status);
        }
    }

    @org.junit.jupiter.api.Nested
    class CommandLine {
        private static final Consumer<String> QUIET = message -> {};

        @Test
        void keepsAServerWithinItsTimeWhenAskedToActuallyDelete() throws IOException {
            // '--now' means "delete rather than say", not "delete everything". Ignoring the expiry
            // here
            // would take out the servers of every run in flight.
            try (StubApi stub = twoServers("live")) {
                assertThat(
                                Main.run(
                                        new String[] {"sweep", "--now"},
                                        QUIET,
                                        () -> Hetzner.against(stub.base(), "run-1").at(SWEEP_TIME)))
                        .isZero();
                assertThat(stub.asked()).contains("DELETE /v1/servers/1");
                assertThat(stub.asked()).doesNotContain("DELETE /v1/servers/2");
            }
        }

        @Test
        void deletesServersInUseOnlyWhenToldTo() throws IOException {
            try (StubApi stub = twoServers("live")) {
                assertThat(
                                Main.run(
                                        new String[] {"sweep", "--including-in-use", "--now"},
                                        QUIET,
                                        () -> Hetzner.against(stub.base(), "run-1").at(SWEEP_TIME)))
                        .isZero();
                assertThat(stub.asked())
                        .as("--including-in-use deletes the server within its time too")
                        .contains("DELETE /v1/servers/1", "DELETE /v1/servers/2");
            }
        }

        @Test
        void deletesTheRunsOwnServersWithinTheirTime() throws IOException {
            // A job clearing up after itself does so while its servers are still within their time;
            // keeping them until they expire would bill for the margin on every run.
            try (StubApi stub = twoServers("run-1")) {
                assertThat(
                                Main.run(
                                        new String[] {"sweep", "--mine"},
                                        QUIET,
                                        () -> Hetzner.against(stub.base(), "run-1").at(SWEEP_TIME)))
                        .isZero();
                assertThat(stub.asked())
                        .as("--mine deletes the run's server whose expiry lies ahead")
                        .contains("DELETE /v1/servers/2");
            }
        }

        @Test
        void deletesNothingUnlessToldTo() throws IOException {
            // Dry by default, and a non-zero exit so a scheduled run that found something it was
            // not
            // allowed to remove is visible rather than quietly green.
            try (StubApi stub = twoServers("live")) {
                assertThat(
                                Main.run(
                                        new String[] {"sweep"},
                                        QUIET,
                                        () -> Hetzner.against(stub.base(), "run-1").at(SWEEP_TIME)))
                        .isEqualTo(1);
                assertThat(stub.asked())
                        .doesNotContain("DELETE /v1/servers/1", "DELETE /v1/servers/2");
            }
        }

        /**
         * One server a minute past its expiry and one a minute within its time at {@link
         * #SWEEP_TIME}, both ninety minutes old.
         *
         * @param run The run the one within its time belongs to.
         * @return The stub.
         * @throws IOException If it cannot be started.
         */
        private static StubApi twoServers(String run) throws IOException {
            final String old = "2026-10-18T02:43:00+00:00";
            return new StubApi()
                    .answering(
                            "/servers?label_selector=porelo=ci&page=1&per_page=50",
                            """
                    {"servers":[
                      {"id":1,"name":"forgotten","labels":{"run":"gone",
                        "porelo-expires":"20261018T0412Z"},"created":"%s"},
                      {"id":2,"name":"in use","labels":{"run":"%s",
                        "porelo-expires":"20261018T0414Z"},"created":"%s"}],
                     "meta":{"pagination":{"next_page":null}}}"""
                                    .formatted(old, run, old))
                    .answering(
                            "/servers/1",
                            exchange ->
                                    new StubApi.Answer(
                                            200, "{\"action\":{\"id\":5,\"status\":\"success\"}}"))
                    .answering(
                            "/servers/2",
                            exchange ->
                                    new StubApi.Answer(
                                            200, "{\"action\":{\"id\":6,\"status\":\"success\"}}"));
        }
    }

    @org.junit.jupiter.api.Nested
    class CurrentSnapshots {
        @Test
        void willNotBuildAnImageOnAMachineTooSmallToBuildOn() {
            // cpx12 has one core and 2 GB and is often the only small type on offer, so the
            // availability fallback picked it - for a job that compiles six native images, one of
            // which
            // peaked at 2.32 GB resident.
            assertThat(CentralSetup.BUILD_TYPES).doesNotContain("cpx12");
            assertThat(CentralSetup.BUILD_TYPES).isNotEmpty();
        }

        @Test
        void takesTheNewestSnapshotAsCurrentOnlyWhenItWasMadeFromTheSameInputs()
                throws IOException {
            final String listing =
                    "/images?type=snapshot&label_selector=porelo=ci,os=ubuntu&page=1&per_page=50";
            try (StubApi stub =
                    new StubApi()
                            .answering(
                                    listing,
                                    "{\"images\":[{\"id\":3,\"status\":\"available\",\"created\":\"2026-10-17T00:00:00+00:00\","
                                            + "\"labels\":{\"porelo\":\"ci\",\"os\":\"ubuntu\",\"inputs\":\"0123456789abcdef\"}}],"
                                            + "\"meta\":{\"pagination\":{\"next_page\":null}}}")) {
                final Hetzner hetzner = Hetzner.against(stub.base(), "run-1");
                assertThat(SnapshotRecipe.current(hetzner, "ubuntu", "0123456789abcdef"))
                        .as("the same inputs")
                        .isTrue();
                assertThat(SnapshotRecipe.current(hetzner, "ubuntu", "fedcba9876543210"))
                        .as("other inputs")
                        .isFalse();
            }
        }

        @Test
        void takesASnapshotWithoutInputsOrNoneAtAllAsNotCurrent() throws IOException {
            final String listing =
                    "/images?type=snapshot&label_selector=porelo=ci,os=ubuntu&page=1&per_page=50";
            try (StubApi stub =
                    new StubApi()
                            .answering(
                                    listing,
                                    "{\"images\":[{\"id\":3,\"status\":\"available\",\"created\":\"2026-10-17T00:00:00+00:00\","
                                            + "\"labels\":{\"porelo\":\"ci\",\"os\":\"ubuntu\"}}],"
                                            + "\"meta\":{\"pagination\":{\"next_page\":null}}}")
                            .answering(
                                    "/images?type=snapshot&label_selector=porelo=ci,os=fedora&page=1&per_page=50",
                                    "{\"images\":[],\"meta\":{\"pagination\":{\"next_page\":null}}}")
                            .answering(
                                    "/images?type=snapshot&label_selector=porelo=ci&page=1&per_page=50",
                                    "{\"images\":[],\"meta\":{\"pagination\":{\"next_page\":null}}}")) {
                final Hetzner hetzner = Hetzner.against(stub.base(), "run-1");
                assertThat(SnapshotRecipe.current(hetzner, "ubuntu", "0123456789abcdef"))
                        .as("an image from before")
                        .isFalse();
                assertThat(SnapshotRecipe.current(hetzner, "fedora", "0123456789abcdef"))
                        .as("no image")
                        .isFalse();
            }
        }
    }

    @Test
    void oldCommandLineTypesStillReachAcquisitionWithTheirOverrides() {
        // Existing workflows must keep the capacity they explicitly chose.
        for (final String command : List.of("snapshot", "acceptance", "lease")) {
            final RecordingMachines source = new RecordingMachines();
            final List<String> args =
                    new java.util.ArrayList<>(
                            List.of(command, "--os", "ubuntu", "--type", "ccx33"));
            if (command.equals("acceptance")) {
                args.addAll(List.of("--package", "porelo-agent", "--cucumber", "."));
            }
            assertThatThrownBy(
                            () ->
                                    Main.run(
                                            args.toArray(String[]::new),
                                            message -> {},
                                            Map.of(Environment.OLD_SSH_KEY, "test key"),
                                            () -> source))
                    .as("%s retains --type and the previous key variable", command)
                    .hasMessage("acquisition recorded");
            final Spec request = source.requested.getFirst();
            assertThat(request.kind())
                    .as("%s routes its previous request by kind", command)
                    .isEqualTo(command.equals("snapshot") ? Kind.AMD64_SNAPSHOT : Kind.AMD64_BUILD);
            assertThat(request.providerOverride())
                    .as("%s preserves its explicit type", command)
                    .containsExactly("ccx33");
        }
    }

    @Test
    void aTypeListIsReadInOrderAndAKeptRequestStillTriesIt() {
        // A misread or dropped type list rents other machines than the job named.
        assertThat(Spec.order(" ccx33, cpx42 ,"))
                .as("each named type, stripped, in the order given")
                .containsExactly("ccx33", "cpx42");
        assertThat(Spec.order(" "))
                .as("a blank list asks for the build kind's types")
                .isEqualTo(CentralSetup.DEFAULT_TYPES);
        final Spec named =
                new Spec(
                        "named",
                        "ubuntu",
                        Kind.AMD64_BUILD,
                        "root",
                        Keys.generated(),
                        false,
                        1,
                        List.of("ccx33", "cpx42"));
        assertThat(named.kept().providerOverride())
                .as("keeping the machine keeps the types it tries")
                .containsExactly("ccx33", "cpx42");
        assertThat(named.forAccounts(4).providerOverride())
                .as("more accounts keep the types it tries")
                .containsExactly("ccx33", "cpx42");
    }

    @Tag("integration")
    @Test
    void kindsAndAccountCountsSelectAdequateProviderCapacity() throws IOException {
        // Small snapshot disks must not grow and several accounts must not share a tiny server.
        final List<List<String>> orders =
                List.of(
                        List.of("cpx12"),
                        List.of("cpx42", "cx43", "cpx32", "cx33"),
                        List.of("cpx42", "cx43", "cpx32", "cx33"),
                        List.of("cx23", "cpx22", "cx33"));
        final List<Kind> kinds =
                List.of(Kind.AMD64, Kind.AMD64, Kind.AMD64_BUILD, Kind.AMD64_SNAPSHOT);
        final List<Integer> accounts = List.of(1, 4, 1, 1);
        for (int at = 0; at < kinds.size(); at++) {
            final Kind kind = kinds.get(at);
            final int count = accounts.get(at);
            final List<String> types = orders.get(at);
            final Credential key = Keys.generated();
            final AtomicReference<String> created = new AtomicReference<>();
            try (StubApi stub =
                    new StubApi()
                            .answering(
                                    "/locations?page=1&per_page=50",
                                    """
                            {"locations":[{"name":"nbg1","network_zone":"eu-central"}],"meta":{"pagination":{"next_page":null}}}
                            """)
                            .answering(
                                    "/ssh_keys?page=1&per_page=50",
                                    Acquisition.keys(Fingerprint.md5(key)))
                            .answering(
                                    "/servers",
                                    exchange -> {
                                        try {
                                            created.set(
                                                    new String(
                                                            exchange.getRequestBody()
                                                                    .readAllBytes(),
                                                            StandardCharsets.UTF_8));
                                        } catch (IOException ex) {
                                            throw new java.io.UncheckedIOException(ex);
                                        }
                                        return new StubApi.Answer(201, Acquisition.created());
                                    })
                            .answering(
                                    "/servers/77",
                                    "{\"action\":{\"id\":5,\"status\":\"success\"}}")) {
                for (final String type : types) {
                    stub.answering(
                            "/server_types?name=" + type + "&page=1&per_page=50",
                            """
                            {"server_types":[{"locations":[{"name":"nbg1","available":true}]}],"meta":{"pagination":{"next_page":null}}}
                            """);
                }
                try (Machines source = Hetzner.against(stub.base(), "sizing");
                        Lease lease =
                                source.acquireFromStock(
                                        Spec.of("capacity", "ubuntu", kind, "root", key)
                                                .forAccounts(count),
                                        "ubuntu-26.04")) {
                    assertThat(Values.object(Json.parse(created.get())).get("server_type"))
                            .as("%s for %s accounts rents its preferred capacity", kind, count)
                            .isEqualTo(types.getFirst());
                    assertThat(
                                    stub.asked().stream()
                                            .filter(request -> request.contains("/server_types")))
                            .as("the full ordered fallback set is queried")
                            .containsExactlyElementsOf(
                                    types.stream()
                                            .map(
                                                    type ->
                                                            "GET /v1/server_types?name="
                                                                    + type
                                                                    + "&page=1&per_page=50")
                                            .toList());
                }
            }
        }
    }
}
