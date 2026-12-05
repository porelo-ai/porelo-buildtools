package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@code .github/actions/artifactory/artifactory.sh}, the one Artifactory helper of every
 * Porelo repository's Build: its guards, run as a Publish step runs it, traced, against a stand-in
 * for {@code curl} that records each call and answers from files the test writes. The token must
 * reach curl on standard input and nothing else: no file, no argument, no line of the trace.
 */
@Tag("integration")
class ArtifactoryTest {

    private static final Path SCRIPT = Path.of("../.github/actions/artifactory/artifactory.sh");

    private static final String TOKEN = "tok-3f9c1e7a-never-on-disk";

    private static final String INDEX = "Filename: pool/main/p/porelo-example/a.deb\n";

    private static final String URL = "https://artifactory.invalid";

    /**
     * Records its arguments and how it was given the token; hangs on its first call, fails a number
     * of calls, serves a file or answers a status, as the files in HOME say.
     */
    private static final String CURL =
            """
            #!/bin/bash
            printf '%s\\n' "$*" >> "$HOME/argv"
            echo called >> "$HOME/calls"
            config="" prev="" out="" write=""
            for a in "$@"; do
                [ "$prev" = "-K" ] && config="$a"
                [ "$prev" = "-o" ] && out="$a"
                [ "$prev" = "-w" ] && write="$a"
                prev="$a"
            done
            if [ "$config" = "-" ]; then
                if grep -qF "Authorization: Bearer $JF_ACCESS_TOKEN" -; then
                    echo stdin-token >> "$HOME/auth"
                else
                    echo stdin-without-token >> "$HOME/auth"
                fi
            elif [ -n "$config" ]; then
                echo "file:$config" >> "$HOME/auth"
            else
                echo none >> "$HOME/auth"
            fi
            if [ -n "${HANGS_FIRST:-}" ] && [ ! -e "$HOME/hung" ]; then
                touch "$HOME/hung"
                command -p sleep 20
            fi
            if [ -f "$HOME/fail" ]; then
                left=$(($(cat "$HOME/fail") - 1))
                if [ "$left" -gt 0 ]; then echo "$left" > "$HOME/fail"; else rm "$HOME/fail"; fi
                exit 7
            fi
            if [ -n "$out" ] && [ "$out" != /dev/null ] && [ -f "$HOME/serve" ]; then
                cp "$HOME/serve" "$out"
            fi
            if [ -f "$HOME/broken" ]; then
                # The transfer broke off after the status was known.
                [ -z "$write" ] || printf '%s\\n' "$(cat "$HOME/status" 2>/dev/null || echo 200)"
                exit 18
            fi
            if [ -n "$write" ]; then
                printf '%s\\n' "$(cat "$HOME/status" 2>/dev/null || echo 200)"
            fi
            """;

    @TempDir Path dir;

    // Prevents a token from reaching a file, a command line or a trace.
    @Test
    void theTokenReachesCurlOnStandardInputAndTouchesNoFile() throws Exception {
        final Path runnerTemp = Files.createDirectories(dir.resolve("runner-temp"));
        Files.writeString(dir.resolve("package.deb"), "bytes");

        final Result run =
                run(
                        """
                        set -x
                        . "$SCRIPT"
                        art_login
                        art_put package.deb porelo-dist-deb/pool/ "deb.distribution=snapshots"
                        art_api GET /api/storage/porelo-dist-deb
                        ART_TOKEN=1 art_ask answer "$JF_URL/artifactory/x"
                        artifactory_put package.deb porelo-dist-deb/pool/
                        echo after
                        """,
                        Map.of(
                                "RUNNER_TEMP", runnerTemp.toString(),
                                "TMPDIR", runnerTemp.toString(),
                                "JF_ACCESS_TOKEN", TOKEN));

        assertThat(run.exit()).as("exit of the helper's calls:%n%s", run.output()).isZero();
        assertThat(lines("auth"))
                .as("how each curl call got its credentials: on standard input, with the token")
                .containsExactly("stdin-token", "stdin-token", "stdin-token", "stdin-token");
        assertThat(read("argv"))
                .as("curl's arguments, which /proc/<pid>/cmdline shows")
                .doesNotContain(TOKEN);
        assertThat(run.output()).as("the traced output of the step").doesNotContain(TOKEN);
        assertThat(run.output()).as("tracing is on again after the calls").contains("+ echo after");
        assertThat(filesHolding()).as("files that hold the token, RUNNER_TEMP included").isEmpty();
    }

    // Prevents a call without a credential from going out as if it had one.
    @Test
    void aMissingOrEmptyTokenIsRefusedBeforeAnyCall() throws Exception {
        Files.writeString(dir.resolve("package.deb"), "bytes");
        final String step =
                """
                . "$SCRIPT"
                art_login || echo refused-login
                art_put package.deb porelo-dist-deb/pool/ || echo refused-put
                art_api GET /api/storage/x || echo refused-api
                ART_TOKEN=1 art_ask answer "$JF_URL/x" || echo refused-ask
                artifactory_put package.deb porelo-dist-deb/pool/ || echo refused-adapters-put
                """;

        for (final Map<String, String> env :
                List.of(Map.<String, String>of(), Map.of("JF_ACCESS_TOKEN", ""))) {
            final Result run = run(step, env);

            assertThat(run.output())
                    .as("what the step says, with the token %s", env)
                    .contains("secret JF_ACCESS_TOKEN is not set")
                    .contains(
                            "refused-login",
                            "refused-put",
                            "refused-api",
                            "refused-ask",
                            "refused-adapters-put");
            assertThat(dir.resolve("calls")).as("curl calls without a token").doesNotExist();
        }
    }

    // Prevents a token that is no token, such as one with a quote that would break out of curl's
    // configuration, from reaching curl, and keeps it out of the trace.
    @Test
    void aTokenWithNoTokensFormIsRefusedBeforeAnyCallAndNeverTraced() throws Exception {
        Files.writeString(dir.resolve("package.deb"), "bytes");
        for (final String bad : List.of("ab\"cd", "ab cd", "ab\ncd", "x".repeat(8193))) {
            final Map<String, String> env = Map.of("JF_ACCESS_TOKEN", bad);
            final Result run =
                    run(
                            """
                            set -x
                            . "$SCRIPT"
                            art_login || echo refused-login
                            art_put package.deb porelo-dist-deb/pool/ || echo refused-put
                            ART_TOKEN=1 art_ask answer "$JF_URL/x" || echo refused-ask
                            artifactory_put package.deb porelo-dist-deb/pool/ || echo refused-adapters-put
                            echo after
                            """,
                            env);

            assertThat(run.output())
                    .as("what the step says")
                    .contains("secret JF_ACCESS_TOKEN has no token's form")
                    .contains("refused-login", "refused-put", "refused-ask", "refused-adapters-put")
                    .contains("+ echo after")
                    .doesNotContain(bad.substring(0, Math.min(bad.length(), 64)));
            assertThat(dir.resolve("calls")).as("curl calls with a bad token").doesNotExist();

            final Result cli = cli(env, "put", "package.deb", URL + "/artifactory/r/");
            assertThat(cli.exit()).as("the command line's put").isNotZero();
            assertThat(cli.output()).contains("has no token's form");
            assertThat(dir.resolve("calls")).as("curl calls of the command line").doesNotExist();
        }
    }

    // Prevents the token from going to an address that is no https one.
    @Test
    void anAddressThatIsNoHttpsOneIsRefusedBeforeAnyCall() throws Exception {
        Files.writeString(dir.resolve("package.deb"), "bytes");

        final Result run =
                run(
                        """
                        . "$SCRIPT"
                        dpkg-deb() { echo porelo-example; }
                        art_login || echo refused-login
                        art_put package.deb porelo-dist-deb/pool/ || echo refused-put
                        art_api GET /api/storage/x || echo refused-api
                        artifactory_put package.deb porelo-dist-deb/pool/ || echo refused-adapters-put
                        art_unreleased index package.deb || echo refused-unreleased
                        """,
                        Map.of("JF_ACCESS_TOKEN", TOKEN, "JF_URL", "http://artifactory.invalid"));

        assertThat(run.output())
                .as("what the step says")
                .contains("JF_URL is not an https address")
                .contains(
                        "refused-login",
                        "refused-put",
                        "refused-api",
                        "refused-adapters-put",
                        "refused-unreleased");
        assertThat(dir.resolve("calls")).as("curl calls to a clear address").doesNotExist();
    }

    // Prevents any call from speaking http, or following a redirect to it.
    @Test
    void everyCurlCallAllowsHttpsAlone() throws Exception {
        Files.writeString(dir.resolve("package.deb"), "bytes");
        Files.writeString(dir.resolve("serve"), INDEX);

        final Result run =
                run(
                        """
                        . "$SCRIPT"
                        dpkg-deb() { echo porelo-example; }
                        art_put package.deb porelo-dist-deb/pool/
                        art_api GET /api/storage/x
                        art_read "$JF_URL/artifactory/x" "$HOME/read"
                        art_asked "$HOME/asked" "$JF_URL/artifactory/x"
                        art_unreleased "$HOME/index" package.deb || true
                        art_ask "$HOME/answer" "$JF_URL/artifactory/x"
                        artifactory_put package.deb porelo-dist-deb/pool/
                        index_read "$JF_URL/artifactory/x" "$HOME/index2"
                        """,
                        Map.of("JF_ACCESS_TOKEN", TOKEN));

        assertThat(run.exit()).as("exit:%n%s", run.output()).isZero();
        final List<String> calls = lines("argv");
        assertThat(calls).as("one call per function").hasSize(8);
        assertThat(calls)
                .as("curl's arguments")
                .allSatisfy(
                        call -> {
                            assertThat(call).contains("--proto =https");
                            // Every call that may be redirected forbids a redirect to a clear
                            // address.
                            if (call.contains("-L")
                                    || call.contains("-sSL")
                                    || call.contains("-fsSL")) {
                                assertThat(call).contains("--proto-redir =https");
                            }
                        });
        assertThat(calls.stream().filter(c -> c.contains("--proto-redir =https")).count())
                .as("calls with a redirect rule")
                .isEqualTo(8);
    }

    // Prevents an upload that Artifactory cannot check against the bytes.
    @Test
    void anUploadCarriesBothChecksumsAndItsProperties() throws Exception {
        Files.writeString(dir.resolve("package.deb"), "bytes");
        final byte[] bytes = "bytes".getBytes(StandardCharsets.UTF_8);
        final String sha1 = hex("SHA-1", bytes);
        final String sha256 = hex("SHA-256", bytes);

        final Result run =
                run(
                        """
                        . "$SCRIPT"
                        art_put package.deb porelo-dist-deb/pool/ "deb.distribution=snapshots;deb.component=main"
                        artifactory_put package.deb porelo-dist-deb/pool/ "deb.distribution=snapshots"
                        """,
                        Map.of("JF_ACCESS_TOKEN", TOKEN));

        assertThat(run.exit()).as("exit:%n%s", run.output()).isZero();
        assertThat(lines("argv"))
                .as("both uploads")
                .allSatisfy(
                        call ->
                                assertThat(call)
                                        .contains("-T package.deb")
                                        .contains("X-Checksum-Sha1: " + sha1)
                                        .contains("X-Checksum-Sha256: " + sha256)
                                        .contains(
                                                URL
                                                        + "/artifactory/porelo-dist-deb/pool/package.deb;deb.distribution=snapshots"));
        assertThat(run.output())
                .as("the target is named")
                .contains("put   porelo-dist-deb/pool/package.deb");
    }

    // Prevents a hung upload from holding the job, or a refused one from ending it at the first
    // try.
    @Test
    void anUploadThatHangsIsEndedAndTriedAgainWithTheToken() throws Exception {
        Files.writeString(dir.resolve("package.deb"), "bytes");

        final Result run =
                run(
                        """
                        . "$SCRIPT"
                        art_login
                        art_put package.deb porelo-dist-deb/pool/
                        """,
                        Map.of("JF_ACCESS_TOKEN", TOKEN, "ART_ATTEMPT", "1", "HANGS_FIRST", "yes"));

        assertThat(run.exit()).as("exit:%n%s", run.output()).isZero();
        assertThat(lines("auth"))
                .as("every attempt carries the token on standard input")
                .containsExactly("stdin-token", "stdin-token");
    }

    @Test
    void anUploadThatIsRefusedIsTriedAgainAndOnEveryAttemptFailsTheStep() throws Exception {
        Files.writeString(dir.resolve("package.deb"), "bytes");
        Files.writeString(dir.resolve("fail"), "2\n");

        final Result once =
                run(
                        """
                        . "$SCRIPT"
                        art_put package.deb porelo-dist-deb/pool/
                        """,
                        Map.of("JF_ACCESS_TOKEN", TOKEN));

        assertThat(once.exit()).as("exit after two refusals:%n%s", once.output()).isZero();
        assertThat(lines("auth"))
                .as("every attempt")
                .containsExactly("stdin-token", "stdin-token", "stdin-token");

        Files.writeString(dir.resolve("fail"), "1000\n");
        Files.delete(dir.resolve("calls"));
        final Result always =
                run(
                        """
                        set -x
                        . "$SCRIPT"
                        art_put package.deb porelo-dist-deb/pool/
                        echo reached
                        """,
                        Map.of("JF_ACCESS_TOKEN", TOKEN));

        assertThat(always.exit())
                .as("exit when every attempt is refused:%n%s", always.output())
                .isNotZero();
        assertThat(always.output())
                .as("the step ends there")
                .doesNotContain("reached")
                .doesNotContain(TOKEN);
        assertThat(lines("calls")).as("every attempt made").hasSize(8);
    }

    // Prevents an adapter's upload from counting a redirect or a client error as stored.
    @Test
    void anUploadThatIsNoTwoHundredIsRefused() throws Exception {
        Files.writeString(dir.resolve("package.deb"), "bytes");
        Files.writeString(dir.resolve("status"), "302\n");

        final Result run =
                run(
                        """
                        . "$SCRIPT"
                        art_put package.deb porelo-dist-deb/pool/ || echo refused-put
                        artifactory_put package.deb porelo-dist-deb/pool/ || echo refused-adapters-put
                        echo reached
                        """,
                        Map.of("JF_ACCESS_TOKEN", TOKEN));

        assertThat(run.output())
                .contains("answered 302 to the upload of package.deb, not a 2xx")
                .contains("refused-put", "refused-adapters-put");
        assertThat(lines("calls")).as("a redirect is no answer to try again").hasSize(2);

        final Result cli =
                cli(
                        Map.of("JF_ACCESS_TOKEN", TOKEN),
                        "put",
                        "package.deb",
                        URL + "/artifactory/r/");
        assertThat(cli.exit()).as("the command line's put:%n%s", cli.output()).isNotZero();
        assertThat(cli.output()).contains("not a 2xx");
    }

    // Prevents a release from replacing a package the index names, and an unreadable index from
    // reading as empty.
    @Test
    void aPackageTheIndexNamesIsRefused() throws Exception {
        Files.writeString(dir.resolve("serve"), INDEX);

        final Result run =
                run(
                        """
                        . "$SCRIPT"
                        dpkg-deb() { echo porelo-example; }
                        art_unreleased index target/b.deb target/a.deb
                        echo reached
                        """,
                        Map.of());

        assertThat(run.exit()).as("exit for a released package:%n%s", run.output()).isNotZero();
        assertThat(run.output()).contains("a.deb is released already").doesNotContain("reached");
        assertThat(read("argv"))
                .as("where the index is read")
                .contains("/artifactory/porelo-dist-deb/dists/releases/main/binary-amd64/Packages");
        assertThat(lines("auth"))
                .as("a public index is read without the token")
                .containsOnly("none");
    }

    @Test
    void aPackageTheIndexDoesNotNamePasses() throws Exception {
        Files.writeString(dir.resolve("serve"), INDEX);
        Files.writeString(dir.resolve("fail"), "1\n");

        final Result run =
                run(
                        """
                        . "$SCRIPT"
                        dpkg-deb() { echo porelo-example; }
                        art_unreleased index target/b.deb
                        """,
                        Map.of());

        assertThat(run.exit()).as("exit for a new package:%n%s", run.output()).isZero();
        assertThat(lines("calls")).as("the first read failed and was tried again").hasSize(2);
    }

    @Test
    void anIndexThatCannotBeReadOrIsEmptyRefusesTheRelease() throws Exception {
        final String step =
                """
                . "$SCRIPT"
                dpkg-deb() { echo porelo-example; }
                art_unreleased index target/b.deb
                echo reached
                """;
        final Result empty = run(step, Map.of());

        assertThat(empty.exit())
                .as("exit for an answer without an index:%n%s", empty.output())
                .isNotZero();
        assertThat(empty.output())
                .contains("the releases index is empty")
                .doesNotContain("reached");

        Files.writeString(dir.resolve("fail"), "1000\n");
        Files.delete(dir.resolve("calls"));
        final Result unreadable = run(step, Map.of());

        assertThat(unreadable.exit())
                .as("exit without an index:%n%s", unreadable.output())
                .isNotZero();
        assertThat(unreadable.output())
                .contains("the releases index failed")
                .doesNotContain("reached");
        assertThat(lines("calls")).as("every attempt made").hasSize(8);
    }

    // Prevents an index that does not exist from reading as an outage, or an outage as an empty
    // index.
    @Test
    void anIndexThatDoesNotExistIsEmptyAndAnOutageEndsTheStep() throws Exception {
        Files.writeString(dir.resolve("status"), "404\n");
        final Result missing =
                run(
                        """
                        . "$SCRIPT"
                        index_read "$JF_URL/Packages" "$HOME/index"
                        echo went-on
                        """,
                        Map.of());

        assertThat(missing.exit()).as("exit:%n%s", missing.output()).isZero();
        assertThat(dir.resolve("index")).as("the index read").isEmptyFile();
        assertThat(lines("calls")).as("calls for an index that does not exist").hasSize(1);

        Files.writeString(dir.resolve("status"), "503\n");
        Files.delete(dir.resolve("calls"));
        final Result outage =
                run(
                        """
                        . "$SCRIPT"
                        pinned_pause() { [ "$1" -lt 3 ] && echo 0; }
                        index_read "$JF_URL/Packages" "$HOME/index"
                        echo went-on
                        """,
                        Map.of());

        assertThat(outage.exit()).as("exit:%n%s", outage.output()).isNotZero();
        assertThat(outage.output())
                .contains(URL + "/Packages answered HTTP 503")
                .doesNotContain("went-on");
        assertThat(lines("calls")).as("attempts").hasSize(3);
    }

    // Prevents a 4xx from being tried again and a 5xx from being taken as an answer.
    @Test
    void aReadWithoutTokenAnswersItsStatusAndTriesAgainOnAServerError() throws Exception {
        Files.writeString(dir.resolve("status"), "404\n");
        final Result missing =
                run(
                        """
                        . "$SCRIPT"
                        art_read "$JF_URL/artifactory/x" "$HOME/read"
                        art_asked "$HOME/asked" "$JF_URL/artifactory/x"
                        """,
                        Map.of());

        assertThat(missing.exit()).as("exit:%n%s", missing.output()).isZero();
        assertThat(missing.output().strip()).as("the status read").isEqualTo("404");
        assertThat(lines("calls")).as("a 404 is an answer").hasSize(2);
        assertThat(lines("auth")).as("no token on a read").containsOnly("none");

        Files.writeString(dir.resolve("status"), "500\n");
        final Result refused =
                run(
                        """
                        . "$SCRIPT"
                        art_asked "$HOME/asked" "$JF_URL/artifactory/x"
                        """,
                        Map.of());

        assertThat(refused.exit()).as("a 500 is no answer:%n%s", refused.output()).isNotZero();
    }

    // Prevents a 404 from being tried again as an outage while a 5xx or 429 is not.
    @Test
    void anAskAnswersAFourOhFourAndTriesAgainOnAServerError() throws Exception {
        Files.writeString(dir.resolve("status"), "404\n");
        final Result missing =
                run(
                        """
                        . "$SCRIPT"
                        art_ask "$HOME/answer" "$JF_URL/artifactory/x"
                        cat "$HOME/answer.status"
                        """,
                        Map.of());

        assertThat(missing.exit()).as("exit:%n%s", missing.output()).isZero();
        assertThat(missing.output().strip()).isEqualTo("404");
        assertThat(lines("calls")).as("a 404 is an answer").hasSize(1);

        Files.writeString(dir.resolve("status"), "429\n");
        Files.delete(dir.resolve("calls"));
        final Result busy =
                run(
                        """
                        . "$SCRIPT"
                        pinned_pause() { [ "$1" -lt 3 ] && echo 0; }
                        art_ask "$HOME/answer" "$JF_URL/artifactory/x"
                        """,
                        Map.of());

        assertThat(busy.exit()).as("exit:%n%s", busy.output()).isNotZero();
        assertThat(lines("calls")).as("attempts").hasSize(3);
    }

    // Prevents the command line form from speaking http or sending the token anywhere but stdin.
    @Test
    void theCommandLineProbesPutsAndGetsOverHttpsAlone() throws Exception {
        Files.writeString(dir.resolve("package.deb"), "bytes");
        Files.writeString(dir.resolve("status"), "206\n");

        final Result probe = cli(Map.of(), "probe", URL + "/x");
        assertThat(probe.exit()).as(probe.output()).isZero();
        assertThat(probe.output().strip()).isEqualTo("206");

        Files.writeString(dir.resolve("status"), "500\n");
        final Result broken = cli(Map.of(), "probe", URL + "/x");
        assertThat(broken.exit()).as("a 500 is no probe answer").isNotZero();

        Files.writeString(dir.resolve("status"), "201\n");
        final Result put =
                cli(
                        Map.of("JF_ACCESS_TOKEN", TOKEN),
                        "put",
                        "package.deb",
                        URL + "/artifactory/r/");
        assertThat(put.exit()).as(put.output()).isZero();
        assertThat(lines("auth")).as("the put's credentials").endsWith("stdin-token");
        assertThat(read("argv")).doesNotContain(TOKEN).contains("X-Checksum-Sha256: ");

        final Result clear =
                cli(
                        Map.of("JF_ACCESS_TOKEN", TOKEN),
                        "put",
                        "package.deb",
                        "http://artifactory.invalid/r/");
        assertThat(clear.exit()).as("a clear address is refused").isNotZero();

        final Result get = cli(Map.of(), "get", URL + "/x", "got");
        assertThat(get.exit()).as(get.output()).isZero();
        assertThat(lines("argv"))
                .as("every call")
                .allSatisfy(call -> assertThat(call).contains("--proto =https"));

        final Result usage = cli(Map.of(), "nothing");
        assertThat(usage.exit()).as("an unknown subcommand").isEqualTo(2);
        assertThat(filesHolding()).as("files that hold the token").isEmpty();
    }

    // Prevents the command line's put from asking Artifactory without a token.
    @Test
    void theCommandLinePutWithoutATokenIsRefusedBeforeAnyCall() throws Exception {
        Files.writeString(dir.resolve("package.deb"), "bytes");

        for (final Map<String, String> env :
                List.of(Map.<String, String>of(), Map.of("JF_ACCESS_TOKEN", ""))) {
            final Result tokenless = cli(env, "put", "package.deb", URL + "/artifactory/r/");

            assertThat(tokenless.exit()).as("no token is refused").isNotZero();
            assertThat(tokenless.output()).contains("JF_ACCESS_TOKEN is not set");
            assertThat(dir.resolve("calls")).as("curl calls without a token").doesNotExist();
        }
    }

    // Prevents a failing command line put, traced, from showing the token.
    @Test
    void aFailingCommandLinePutAndAskShowNoTokenInATrace() throws Exception {
        Files.writeString(dir.resolve("package.deb"), "bytes");
        Files.writeString(dir.resolve("fail"), "1000\n");

        final Result put =
                cli(
                        List.of("-x"),
                        Map.of("JF_ACCESS_TOKEN", TOKEN),
                        "put",
                        "package.deb",
                        URL + "/artifactory/r/");

        assertThat(put.exit()).as("a refused put:%n%s", put.output()).isNotZero();
        assertThat(put.output())
                .as("the traced put")
                .doesNotContain(TOKEN)
                .contains("+ art_cli put");
        assertThat(lines("calls")).as("one attempt alone").hasSize(1);

        final Result ask =
                run(
                        """
                        set -x
                        . "$SCRIPT"
                        set +e
                        ART_TOKEN=1 art_ask answer "$JF_URL/artifactory/x"
                        echo "ask-status $?"
                        echo after
                        """,
                        Map.of("JF_ACCESS_TOKEN", TOKEN));

        assertThat(ask.output())
                .as("the traced ask, refused on every attempt")
                .doesNotContain(TOKEN)
                .contains("ask-status 1", "+ echo after");

        // A caller's condition switches errexit off inside the attempts; a refused ask still fails
        // there.
        final Result inCondition =
                run(
                        """
                        . "$SCRIPT"
                        ART_TOKEN=1 art_ask answer "$JF_URL/artifactory/x" || echo refused-ask
                        """,
                        Map.of("JF_ACCESS_TOKEN", TOKEN));

        assertThat(inCondition.output())
                .as("an ask refused inside a condition")
                .doesNotContain(TOKEN)
                .contains("refused-ask");
        assertThat(read("argv")).doesNotContain(TOKEN);
        assertThat(filesHolding()).as("files that hold the token").isEmpty();
    }

    // Prevents any address that is no https one from being asked, or waited on.
    @Test
    void anAddressThatIsNoHttpsOneIsRefusedByEveryReadBeforeAnyCall() throws Exception {
        final Result run =
                run(
                        """
                        . "$SCRIPT"
                        art_read http://artifactory.invalid/x "$HOME/r" || echo refused-read
                        index_read http://artifactory.invalid/x "$HOME/i" || echo refused-index
                        art_asked "$HOME/a" http://artifactory.invalid/x || echo refused-asked
                        art_ask "$HOME/answer" -sS http://artifactory.invalid/x || echo refused-ask
                        ART_TOKEN=1 art_ask "$HOME/answer" ftp://artifactory.invalid/x || echo refused-ask-token
                        art_read "" "$HOME/r" || echo refused-empty
                        """,
                        Map.of("JF_ACCESS_TOKEN", TOKEN));

        assertThat(run.output())
                .as("what the step says")
                .contains(
                        "refused-read",
                        "refused-index",
                        "refused-asked",
                        "refused-ask",
                        "refused-ask-token",
                        "refused-empty")
                .contains("an address is no https one");
        assertThat(dir.resolve("calls")).as("curl calls to a clear address").doesNotExist();
    }

    // Prevents a transfer that breaks off after its status from reading as an answer, in a
    // statement and in a condition.
    @Test
    void aTransferThatBreaksOffFailsAReadInAStatementAndInACondition() throws Exception {
        Files.writeString(dir.resolve("broken"), "");
        for (final String call :
                List.of(
                        "index_read \"$JF_URL/Packages\" \"$HOME/index\"",
                        "art_read \"$JF_URL/Packages\" \"$HOME/index\"")) {
            Files.deleteIfExists(dir.resolve("calls"));
            final Result statement =
                    run(
                            """
                            . "$SCRIPT"
                            pinned_pause() { [ "$1" -lt 3 ] && echo 0; }
                            %s
                            echo went-on
                            """
                                    .formatted(call),
                            Map.of());

            assertThat(statement.exit()).as(call + "%n%s", statement.output()).isNotZero();
            assertThat(statement.output()).as(call).doesNotContain("went-on");
            assertThat(lines("calls")).as("attempts of " + call).hasSize(3);

            final Result condition =
                    run(
                            """
                            . "$SCRIPT"
                            pinned_pause() { [ "$1" -lt 3 ] && echo 0; }
                            if %s; then echo went-on; fi
                            """
                                    .formatted(call),
                            Map.of());

            assertThat(condition.output()).as("in a condition: " + call).doesNotContain("went-on");
        }
    }

    // Prevents an index read that hangs from holding the job.
    @Test
    void anIndexReadThatHangsIsEndedAndTriedAgain() throws Exception {
        Files.writeString(dir.resolve("serve"), INDEX);

        final Result run =
                run(
                        """
                        . "$SCRIPT"
                        index_read "$JF_URL/Packages" "$HOME/index"
                        """,
                        Map.of("INDEX_ATTEMPT", "1", "HANGS_FIRST", "yes"));

        assertThat(run.exit()).as("exit:%n%s", run.output()).isZero();
        assertThat(lines("calls")).as("attempts").hasSize(2);
        assertThat(dir.resolve("index")).as("the index read").hasContent(INDEX);
    }

    // Prevents a read from losing its limits or leaving https.
    @Test
    void eachReadIsLimitedAndLeavesHttpsForNothingElse() throws Exception {
        final Result run =
                run(
                        """
                        . "$SCRIPT"
                        index_read "$JF_URL/Packages" "$HOME/index"
                        art_read "$JF_URL/Packages" "$HOME/read"
                        """,
                        Map.of());

        assertThat(run.exit()).as("exit:%n%s", run.output()).isZero();
        assertThat(lines("argv"))
                .as("curl's arguments")
                .hasSize(2)
                .allSatisfy(
                        call ->
                                assertThat(call)
                                        .contains(
                                                "-sSL",
                                                "--proto =https",
                                                "--proto-redir =https",
                                                "--connect-timeout 30",
                                                "--speed-limit 1024 --speed-time 60"));
    }

    // Prevents a server error on a read from being taken as an answer.
    @Test
    void aReadThatAnswersAServerErrorIsTriedAgainAndFails() throws Exception {
        Files.writeString(dir.resolve("status"), "503\n");

        final Result run =
                run(
                        """
                        . "$SCRIPT"
                        pinned_pause() { [ "$1" -lt 3 ] && echo 0; }
                        art_read "$JF_URL/artifactory/x" "$HOME/read"
                        echo went-on
                        """,
                        Map.of());

        assertThat(run.exit()).as("exit:%n%s", run.output()).isNotZero();
        assertThat(run.output()).contains("answered HTTP 503").doesNotContain("went-on");
        assertThat(lines("calls")).as("attempts").hasSize(3);
    }

    private record Result(int exit, String output) {}

    private Result cli(final Map<String, String> env, final String... args) throws Exception {
        return cli(List.of(), env, args);
    }

    private Result cli(
            final List<String> bashFlags, final Map<String, String> env, final String... args)
            throws Exception {
        final List<String> command = new ArrayList<>(List.of("bash", "--noprofile", "--norc"));
        command.addAll(bashFlags);
        command.add(SCRIPT.toAbsolutePath().normalize().toString());
        command.addAll(List.of(args));
        return start(command, env);
    }

    /**
     * Runs the step with {@code bash -eo pipefail}, as GitHub's {@code shell: bash} runs a step
     * (without {@code -u}), with the helper's path in SCRIPT.
     */
    private Result run(final String script, final Map<String, String> env) throws Exception {
        final Path step = dir.resolve("step.sh");
        Files.writeString(step, script);
        final Result result =
                start(
                        List.of(
                                "bash",
                                "--noprofile",
                                "--norc",
                                "-eo",
                                "pipefail",
                                step.toString()),
                        env);
        Files.delete(step);
        return result;
    }

    private Result start(final List<String> command, final Map<String, String> env)
            throws IOException, InterruptedException {
        final Path bin = Files.createDirectories(dir.resolve("bin"));
        stub(bin.resolve("curl"), CURL);
        // A pause between attempts costs no time here; the time an attempt may take is the helper's
        // own.
        stub(bin.resolve("sleep"), "#!/bin/bash\n");
        final Path out = dir.resolve("step.out");
        final ProcessBuilder builder =
                new ProcessBuilder(command)
                        .directory(dir.toFile())
                        .redirectErrorStream(true)
                        .redirectOutput(out.toFile());
        builder.environment().clear();
        builder.environment()
                .put("PATH", bin + ":" + System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
        builder.environment().put("HOME", dir.toString());
        builder.environment().put("LC_ALL", "C");
        builder.environment().put("JF_URL", URL);
        builder.environment().put("SCRIPT", SCRIPT.toAbsolutePath().normalize().toString());
        builder.environment().putAll(env);
        final Process process = builder.start();
        final boolean ended = process.waitFor(60, TimeUnit.SECONDS);
        if (!ended) {
            process.destroyForcibly();
        }
        assertThat(ended).as("the step ended within 60 s").isTrue();
        final String output = Files.readString(out);
        Files.delete(out);
        return new Result(process.exitValue(), output);
    }

    private static void stub(final Path file, final String text) throws IOException {
        Files.writeString(file, text);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"));
    }

    private List<String> lines(final String name) throws IOException {
        return Files.readAllLines(dir.resolve(name));
    }

    private String read(final String name) throws IOException {
        return Files.readString(dir.resolve(name));
    }

    private static String hex(final String algorithm, final byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
    }

    private List<Path> filesHolding() throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile)
                    .filter(
                            file -> {
                                try {
                                    return Files.readString(file, StandardCharsets.ISO_8859_1)
                                            .contains(TOKEN);
                                } catch (IOException ex) {
                                    throw new IllegalStateException(ex);
                                }
                            })
                    .toList();
        }
    }
}
