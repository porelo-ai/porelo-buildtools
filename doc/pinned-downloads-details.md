# Pinned downloads in detail

Every file a Build fetches by a pinned digest - the GraalVM, shfmt, the wrapper's Maven, the musl toolchain and its
zlib, and fd, ripgrep or Node in a script - follows the same two rules: it is kept by its digest, and it is tried again
by one rule.

## Kept by its digest

A pinned download is cached with `actions/cache`, keyed by its digest:

- The cache is restored before the fetch and saved right after it with `actions/cache/save`, so a job that fails later
  still keeps it.
- A cached file is checked against the digest again before it is used. One that does not match is deleted and fetched
  anew, never unpacked or run.
- `porelo-machines jdk --print-sha256` prints the GraalVM's digest for the key. `jdk --cache <dir>` keeps the archive
  there as `<sha256>.tar.gz`, or `<sha256>.zip` on Windows.

## One entry of each cache

porelo-buildtools' own Build keeps one entry of each cache, the newest under its prefix.

### The local Maven repository

- **Maven's own requests** are bounded in `.mvn/jvm.config`: 30 s to connect and 60 s without an answer. The bound is per
  request, not per build: a build that asks a stalled host for several files waits for each.
- It is restored by its prefix in every job, and saved by the build job alone, on each processor its own, with
  `maven-cache-keep` as its last step.
- Before the save, this repository's own modules at its version go, and so does every version directory in which the
  job read no file. `pinned-jdk` marks each restored file unread, and the runner records the first read.
- A directory is kept whole, since Maven only asks whether a jar exists.
- A runner that records no reads, as a probe file shows, keeps the repository whole and says so.
- The steps are in `maven-cache-keep.sh`, which `MavenCacheKeepTest` holds.

### The other caches

- **The wrapper's Maven**, shfmt and the GraalVM keep their keys; the wrapper's is saved once
  `wrapper-dist.sh` placed it.

### The `prune` job

- **What it deletes:** build.yml's `prune` job deletes every older entry under each prefix, `maven-Linux-`,
  `maven-wrapper-Linux-`, `pinned-shfmt-` and `pinned-graalvm-`, under the same four with `arm64-` before them, and
  under `macos-maven-wrapper-macOS-` and `macos-pinned-graalvm-`, of the Build's own ref only.
- **What it keeps:** the key the build restored or saved. It deletes nothing of a prefix whose key is not stored for
  that ref.
- **Scope:** it takes only those prefixes, each with a key of its own.
- **A job of its own,** since no code it fetches runs beside a token that deletes.
- **Elsewhere:** on another forge it does not run; that forge ages its caches out by its own rule.
- **Failures:** a deletion that fails is a warning and the Build stays green.

## The GraalVM on Linux, Windows and macOS

### What `porelo-machines jdk` installs

- **The archive pinned for the system it runs on:** the tar.gz on Linux x86-64 and another on Linux arm64, the zip of
  the same release on Windows x86-64, its tar.gz on macOS arm64 (Apple silicon), each checked against its own digest
  before anything is unpacked.
- **Any other system or architecture** is refused, a Mac with an Intel processor too.
- **On macOS** the archive is a bundle, and the JDK's home is `Contents/Home` in it.
- **On Windows** the zip is unpacked by the command itself, and an entry that would land outside the JDK's directory is
  refused.
- **`--github`** sets `JAVA_HOME` and `GRAALVM_HOME` and puts its `bin` first on the `PATH` for the job's later steps,
  on every system.
- **What it prints:** one line, `GraalVM <version> in <directory>, from <source>, checked against <sha256>`, where the
  source is the pinned address, the mirror's or the cached archive, with
  `; JAVA_HOME and PATH set for the rest of the job` after it under `--github`.
- **`--print-sha256`** prints that system's digest alone.

### The `pinned-jdk` action on a Mac

- **`shfmt` must be `false`:** no shfmt is pinned for macOS, and the action refuses `true` there. A job on Linux checks
  the shell scripts, and the action's own Maven runs leave the style check out on macOS and Windows; a job's own Maven
  runs there pass `-Dspotless.check.skip=true`.
- **The Maven repository** is restored and never saved: `maven-cache-keep` runs on Linux alone.
- **Packages and images** are fetched on Linux alone; both steps stop on another system and say so.

### One pin for every build of a release

`porelo.release.pin.graalvm.also` names `linux-arm64 windows macos-arm64`, and `also.<build>.digest`, `.sha256` and
`.url` say where
each one's digest is read and which properties it is written to. The pin's update reads every build of the release
before it writes anything, so a release that lacks one moves none.

- `check-pin --pin <name>` checks each further build like the first: one artifact of the definition carries its digest,
  the address names the version, and the digest and the license are the published ones. A finding names the build.
- An `also.<build>.*` property whose build `also` does not list is refused by every command that reads the pin.

A vendor that publishes one JSON manifest per release is read by `manifest <url> <platform>`, with `{version}` in the
address: the digest is `platforms.<platform>.checksum`. A pin with one such line for `linux-x64` and one for
`linux-arm64` under `also` moves both together.

### The floor

The pin holds a floor, `porelo.release.pin.graalvm.floor`, at 25.6: GraalVM 25.1 to 25.5, built on a JDK below
25.0.5.1, carry CVE-2026-114938, a Base64 decoder intrinsic that writes past its buffer.

- `update --pin graalvm` refuses a version below the floor before it reads upstream.
- `upstream-version --pin graalvm` answers `update=no` with `floor=` for a release below it, and refuses one named by
  hand.
- The Build's tests fail when `machines/pom.xml` names a version below it or `porelo.yml` installs another archive or
  digest.
- Any pin followed by its version may hold a floor of its own; a pin followed by its digest takes none, and a floor
  declared blank is refused.
- For an agent's pin, `check-pin --pin <name>` fails a pom whose pinned version is below the pin's floor.

## Tried again by one rule

When a file must be fetched:

- **The pauses** double from 15 s, none longer than 5 min, until 15 min of pauses are spent: 15, 30, 60, 120, 240,
  300, 135 s, so eight attempts at most.
- **The deadline:** the same 15 min, counted from the start of the first attempt with the attempts' own time in it. No
  attempt starts later, and a pause is cut so the next one starts by then. A fetch so takes at most 15 min plus the
  one attempt then running, however long a failing attempt hangs. The time is a clock that only counts up, in whole
  seconds.
- **Only an answer that may be better next time** is tried again: a 5xx, or a connection that could not be made,
  timed out or broke off. A 4xx, a refused certificate, a full disk and a wrong digest are not asked again at the same
  source.
- **A command whose failure does not say why**, such as a tool that downloads on its first run, is run again on any
  failure by the same pauses and deadline. It runs in a subshell under `set -e`, so a function given stops at its first failing
  command, as long as `pinned_retry` is a statement of its own and not a condition.
- **One attempt ends** when no connection stands after 30 s, when less than 1 KiB/s comes for 60 s, or after 10 min, so
  a host that accepts and never answers costs an attempt, not the job's timeout. `PinnedRetry.ATTEMPT`, `STALL_BYTES`
  and `STALL` are the numbers in Java.
- **A command that outlasts its attempt** is ended, then killed with its whole process group: a process left behind that
  holds the step's output open would keep the job waiting.

### Where the rule is held

- in Java, in `PinnedRetry` of the module `porelo-pinned-rule`, which porelo-machines and porelo-release use;
- in shell, in `.github/actions/porelo-fetch/pinned.sh`.

A test holds the two to the same numbers. A script that fetches something pinned sources `pinned.sh` (bash) and calls:

- `pinned_fetch <url> <sha256> <file>`: keeps a file already in place that matches, fetches it otherwise, over HTTPS
  only;
- `pinned_retry [--attempt <seconds>] <what> <command>...`: for a fetch it does not make itself, such as a tool
  that downloads on its first run.

What the two say goes to standard error, so it reaches the log when the command's own output is discarded.

## The wrapper's distribution

`wrapper-dist.sh` fetches the distribution a wrapper pins by `pinned_fetch`, so it has the rule's pauses, its stall
limit and the mirror, and places it in one step where the wrapper looks:

- **Maven:** `mvnw` looks for the unpacked Maven in
  `<MAVEN_USER_HOME>/wrapper/dists/<name without -bin>/<hash>/`, the hash being the Java `String.hashCode` of
  the address in hex, computed as `mvnw` does, with `MVNW_REPOURL` put in.
  The archive, a zip or a tar.gz, is unpacked in a folder beside that place, and the folder holding `bin/mvn` is
  renamed into it with `mvnw.url`, as `mvnw` leaves it.
- **Gradle:** the wrapper looks in `<GRADLE_USER_HOME>/wrapper/dists/<name>/<hash>/` for the unpacked
  folder and the marker `<name>.zip.ok`, the hash being the base 36 of the address's MD5. Gradle deletes the archive
  once it is unpacked, so none is left. A `distributionBase`, `distributionPath`, `zipStoreBase` or `zipStorePath`
  other than the default fails, since the place would not be the one computed.
- **Whole or not at all:** the folder is built beside its place and renamed, so a failure leaves none of it. An entry
  that is absolute, holds `..` or is a link makes the archive refused.
- **Already there:** a distribution in place is kept and nothing is fetched. The cache of the `wrapper` folder there is kept as
  before.
- **A pin's address** may hold properties escapes, such as `https\://`, and spaces around `=`.

## From the mirror when the source fails

A pinned file has a second source, the organization's Artifactory, which keeps it by its digest:

```
https://fuinorg.jfrog.io/artifactory/porelo-files/pinned/<sha256>/<file name>
```

The file name is the last path segment of the pinned address. The repository `porelo-files` is read without a token,
so no pin names the mirror and nothing is configured to use it:

- **The budget split:** the pinned address is tried by the rule three times at most, and no attempt there starts later
  than 10 min after the first started. The mirror is then asked at once and tried by the same pauses until the 15 min
  are spent, counted from the same start. A Build once waited 630 s on a source's connect timeouts while the mirror held
  the file. Without a mirror, the pinned address has all eight attempts and the whole 15 min.
- **What moves on to the mirror:** anything the pinned address did not serve, such as a 5xx or no answer that lasts, a
  4xx from a release asset that moved, a refused certificate, or a file with a wrong digest, as zlib.net once served
  to GitHub's runner.
- **Checked the same:** the mirror's file is taken only when its digest matches the pin, and is moved into place only
  then. What the two say names each address, and the line of a file taken names the source that served it.
- **No token:** the job's GitHub token never goes to the mirror, whatever address it has.
- **Another mirror or none:** `PORELO_PINNED_MIRROR` names another mirror's base, an `https://` address without
  whitespace, a user, a query or a fragment; set empty, it turns the mirror off. Any other value fails before anything
  is fetched.

`pinned.sh` keeps the base in `pinned_mirror`, porelo-machines in `PinnedJdk.MIRROR`. The test that holds the two to
one rule holds both to the same base, the same 10 min, `PinnedRetry.FIRST_SOURCE`, and the same three attempts,
`PinnedRetry.FIRST_SOURCE_ATTEMPTS`.

### How the mirror is filled

`porelo-release pinned-mirror [<root>]`, run in a porelo-buildtools checkout, reads every file the checkout pins: the
GraalVM for Linux on both processors, for Windows and for macOS from `machines/pom.xml`, both shfmt files from `.github/actions/pinned-jdk/action.yml`, and the
musl toolchain and its zlib from the musl installer, and every image `machines/pom.xml` pins as `machines.image.*`
with its `.digest`; then every pin `downloads.yml` names. For each file:

- a file already under `pinned/<sha256>/<name>` is left alone;
- any other is fetched from its pinned address by the rule, checked against its digest, and uploaded by the code of
  `artifactory put`, which sends its SHA-1 and SHA-256, so Artifactory refuses bytes that do not match them.

For each image, by the Docker registry API at `JF_URL`'s `/artifactory/api/docker/porelo-images/v2/`, under the name
`<registry>/<path>`:

- an image whose manifest is already there by its digest is left alone and nothing is fetched;
- any other is fetched by `porelo-image.sh fetch` of the checkout, with no token in its environment and
  `PORELO_IMAGE_MIRROR` empty, so the copy never comes from the mirror itself; a missing script or `skopeo` ends
  the image unanswered;
- the OCI archive is read strictly (regular files `index.json`, `oci-layout` and `blobs/sha256/<hex>` only; a link,
  another name or a `..` is refused) and every blob is checked against its name before the first upload;
- the walk from the asked digest takes the index, the manifests, the configs and the layers, and refuses a media type
  it does not know and a layer marked foreign or non-distributable;
- then the blobs the registry lacks go up, the child manifests after them, the index last, each by its digest with its
  own media type. The token goes as a header to `JF_URL`'s host alone: a redirect is not followed and an upload
  address on another host is refused.

A refusal is said with the service's status and words, bounded and without the token. A 5xx or no answer is asked
again by the pauses of the files' copy. A pin that fails does not keep the others out.

| Code | When |
|---|---|
| 1 | a file did not match, or a source answered 404; an image's archive held something it must not, or the registry refused it |
| 2 | a source, Artifactory or the registry did not answer; `porelo-image.sh` or `skopeo` is missing or failed |

- **In the Build:** the Publish job runs it on `main` on github.com, with `JF_URL` and `JF_ACCESS_TOKEN`, after the
  jars are deployed.
- **For porelo-journeys:** the workflow *Prune snapshot packages* runs it daily, in a job of its own, on that
  repository's `main`. The checkout's links are deleted and its `.github` replaced by porelo-buildtools' own first, so
  no script of it runs beside the token.
- **The musl toolchain:** musl.cc does not answer GitHub's runners, so the musl toolchain reaches the mirror only by a
  run of the command from a machine musl.cc answers. Until then the Publish job ends with 2 on it, and the other files
  still go up.

## Images by digest

`porelo-image.sh` fetches a pinned image by the same rule and the same two kinds of source as a file:

- **The registry first,** the reference's own, up to 3 attempts within 10 min, each attempt ended after 10 min. skopeo
  does not stop a stalled transfer by its speed, so the 10 min alone bound it.
- **The second source at once** after that, or after a copy that holds another digest: the Artifactory repository
  `porelo-images`, read without a token, at `<mirror>/<registry>/<path>@sha256:<digest>`, tried by the same pauses until
  the 15 min are spent. `PORELO_IMAGE_MIRROR` names another mirror, a host with an optional port and path; set empty,
  it turns the second source off. A mirror on `localhost` or `127.0.0.1` is read without TLS, for a test's local
  registry.
- **The whole index** is kept: its bytes as the registry gives them (`skopeo inspect --raw`), and each image it lists by
  its own digest (`skopeo copy --preserve-digests`), since a copied list with zstd layers is rewritten. So the digest
  of the pin stays the digest of what is kept; one platform would carry another. Every blob is hashed as it is taken.
- **Checked by the archive itself,** never by skopeo's word: `index.json` must list the asked digest and no other, and
  the blob of that name must hash to it. The copy is made in a folder of its own beside the archive and renamed into
  place, so no reader sees half an archive.
- **Kept, not fetched again:** an archive already in the directory that checks is taken and nothing is reached, and
  skopeo need not be installed. A link in its place is no archive: it is replaced by the fetched file, and what it
  pointed at is left alone.
- **No credential** is read or passed (`--src-no-creds`).

`load` checks the archive again and then loads it:

- **podman** keeps the index's digest, so `<repository>@sha256:<digest>` answers, which `load` checks and fails
  without. The loaded image has no name of its own, so `--tag` gives it the one a task asks for.
- **docker** keeps it only where its image store is containerd's. In its classic store the load keeps the platform's
  image under that image's own digest, so the digest reference does not answer; `load` says so and does not fail.

Inside a snapshot, the recipe fetches each base image as root, loads it as the build user and removes the archives. The
fetch goes through the machine's pull-through cache, which then holds every platform of the image, not only the
machine's, since the whole index is copied.

## Packages by the shared mirror lists

`porelo-packages.sh` installs pinned packages of Ubuntu, Debian and Fedora through lists of mirrors that are the same for
every repository (`mirrors/ubuntu.list`, `ubuntu-arm64.list`, `debian.list`, `debian-security.list`, `fedora.list`).

- **The machine's own distribution only:** `<distribution>` must be what `/etc/os-release` says; another is refused
  before anything is written. x86_64 and aarch64 have lists; any other processor is refused too.
- **arm64:** Ubuntu's arm64 packages lie in the ports archive, so an arm64 machine reads `ubuntu-arm64.list`; Fedora's
  mirrors serve both under paths of their own, and Debian's archive serves both. The key of the package cache names
  arm64; x86-64's has no word for it and does not depend on the arm64 list.
- **apt** reads each list as `mirror+file:` in order of the priority on each line, in a deb822 source of its own
  (`ubuntu.sources`, or `debian.sources` with a second one for Debian's security archive). With `Acquire::Retries "2"`
  and a 30 s timeout, a mirror that refuses or stalls is left for the next; a mirror that does not
  answer one request within 10 s is put last beforehand, so a dead one costs seconds and not those retries. The distribution's own lines in
  `/etc/apt/sources.list` are removed; any other source stays.
- **dnf** reads `/etc/dnf/porelo-mirrors/*.list` as the mirror list of two repositories in one `.repo` file, with
  `timeout=30`, `minrate=1024` and `retries=2`, and signatures checked. The distribution's own two repository files are
  emptied, since dnf takes an id named twice from either.
- **Every call under `pinned_retry`:** the index, the download and, on a miss, the install. The Porelo repository
  `AgentLeg` adds stays its own source, with its own file unchanged, under the same limits.
- **A pin the index does not name** is found after the index is read and before anything is downloaded: each such pin is
  named with the version the index serves, or with none, and nothing is installed or cached.
- **The cache** is a folder per distribution, pinned list and mirror lists, holding the packages and what they need on
  the machine that filled it, and `SHA256SUMS`. A cache made where more was installed lacks what another machine needs,
  which is a miss and is filled again.
- **What a cache hit checks:** each file against the cache's own `SHA256SUMS`, that the folder holds exactly the files
  that list names, and that none is a link. A file with other bytes, an added file or a link is no hit: the cache is
  filled again, and nothing of it is installed. On Fedora dnf checks each rpm's signature again when it installs from
  the cache. **Nothing re-authenticates a deb**: apt installs a local file without a signature, so the cache's writers
  are trusted with what it holds, as with every cache of `actions/cache`.
- **A hit reaches no mirror:** apt installs the files with no source and no list, so a package the cache lacks fails
  there instead of reaching one.
- **Root:** the files of `/etc` are written as root, through `sudo` where the caller is not root. `PORELO_PACKAGES_ROOT`,
  empty by default, names a folder they go under instead, for a test.

`porelo-packages.sh` and the mirror lists are in the folder a snapshot ships to `/usr/local/lib/porelo-fetch`, beside
`pinned.sh`, which lies there once: the recipe, the agent leg and a lease source it from there. The recipe runs
`mirrors` before its first package call and each `apt-get` and `dnf` call under `pinned_retry`.

## With the job's token

On GitHub, a download from `https://github.com` goes with the job's token, so GitHub counts it against the job's own
limit and not against the shared runner's address:

- **Only to `https://github.com`:** only when `GITHUB_SERVER_URL` is exactly `https://github.com`, the address asked
  for is on it, and the token has a token's form. On a host's forge the job's token is the forge's own, and goes
  nowhere.
- **Never along a redirect:** a release download is sent on to a signed address, which is fetched without it, as is
  any address a redirect leads to.
- **Never told:** `pinned.sh` hands it to curl on its standard input, never as an argument; Java sends it as a header.
  Neither puts it in a message.
- **A 401 or 403 is not asked again,** as any 4xx is not; the mirror is asked next.

The token comes from the step's environment, `PORELO_PINNED_GITHUB_TOKEN`, which each step that downloads sets:

```yaml
env:
    PORELO_PINNED_GITHUB_TOKEN: ${{ github.server_url == 'https://github.com' && github.token || '' }}
```

Without it, a download goes without the token, as before.

### The release commands

- `check-pin` reads GitHub's API by the same rule when an address does not answer or answers a 5xx, each address read
  up to 15 minutes.
- The other release commands read once.
- They all send `GITHUB_TOKEN`, when the step sets it, to `https://api.github.com` alone, and not on a host's forge.

**A job that fetches** something pinned needs `timeout-minutes` of at least its usual time plus 15, or the job is
stopped while the rule still waits.

## The action in a repository

The `pinned-jdk` action exists once, in porelo-buildtools, and a repository's Build calls it by a pinned
`uses: porelo-ai/porelo-buildtools/.github/actions/pinned-jdk@<40-digit-commit> # vX.Y.Z`; porelo-buildtools' own
workflows call it by `./.github/actions/pinned-jdk`. It finds the folder `porelo-fetch` beside itself through
`GITHUB_ACTION_PATH` and uses only what the runners of GitHub and of Forgejo set alike: `GITHUB_ACTION_PATH`,
`RUNNER_TEMP`, `GITHUB_SERVER_URL`, `github.token` and the runner's `JAVA_HOME_25_X64`, besides the job's own
environment. A host's Forgejo resolves the `uses:` from github.com, which needs that address reachable and the
commit pushed.

What a repository chooses is the action's inputs, on the [user page](pinned-downloads.md#use-the-pinned-jdk-in-a-job).
