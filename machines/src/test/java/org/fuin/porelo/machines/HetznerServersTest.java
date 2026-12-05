package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Tests for {@link HetznerServers}, against an API that answers what the test tells it to. */
class HetznerServersTest {

    private static final String NOW = "2999-01-01T00:00:00+00:00";

    private static HetznerServers serversAt(StubApi stub) {
        final Api api = new Api("test-token", stub.base(), Waiting.SYSTEM);
        return new HetznerServers(
                api,
                new HetznerActions(api, Waiting.SYSTEM),
                "run-1",
                Machines.DEFAULT_TIME_LIMIT,
                Clock.systemUTC());
    }

    @Tag("integration")
    @Test
    void matchesTheProjectsKeyByFingerprintRatherThanByName() throws IOException {
        final Credential credential = Keys.generated();
        final String fingerprint = Fingerprint.md5(credential);
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/ssh_keys?page=1&per_page=50",
                                """
                {"ssh_keys":[
                  {"id":1,"name":"somebody else's","fingerprint":"00:11:22"},
                  {"id":2,"name":"ours","fingerprint":"%s"}],
                 "meta":{"pagination":{"next_page":null}}}"""
                                        .formatted(fingerprint))) {
            // Naming it means keeping the secret and the registered key in step; when they drift
            // the server is created with a public key nobody holds, and that shows up as a
            // connection refused twenty lines later.
            assertThat(serversAt(stub).keyMatching(credential)).isEqualTo(2L);
        }
    }

    @Tag("integration")
    @Test
    void saysWhatTheProjectHoldsWhenNoKeyMatches() throws IOException {
        final Credential credential = Keys.generated();
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/ssh_keys?page=1&per_page=50",
                                """
                {"ssh_keys":[{"id":1,"name":"somebody else's","fingerprint":"00:11:22"}],
                 "meta":{"pagination":{"next_page":null}}}""")) {
            assertThatThrownBy(() -> serversAt(stub).keyMatching(credential))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("somebody else's=00:11:22");
        }
    }

    @Tag("integration")
    @Test
    void findsServersOnEveryPage() throws IOException {
        try (StubApi stub =
                new StubApi()
                        .answering(
                                "/servers?label_selector=porelo=ci&page=1&per_page=50",
                                """
                    {"servers":[{"id":1,"name":"page one","labels":{},"created":"%s"}],
                     "meta":{"pagination":{"next_page":2}}}"""
                                        .formatted(NOW))
                        .answering(
                                "/servers?label_selector=porelo=ci&page=2&per_page=50",
                                """
                    {"servers":[{"id":2,"name":"page two","labels":{},"created":"%s"}],
                     "meta":{"pagination":{"next_page":null}}}"""
                                        .formatted(NOW))) {
            final List<Hetzner.Server> servers = serversAt(stub).list();
            assertThat(servers)
                    .extracting(Hetzner.Server::name)
                    .containsExactly("page one", "page two");
        }
    }
}
