# Pinned downloads

Every file a Build fetches by a pinned digest - the GraalVM, shfmt, the wrapper's Maven, the musl toolchain and its
zlib, and fd, ripgrep or Node in a script - is checked against that digest, kept in a cache by it, and tried again by
one rule. When its own address fails, it comes from a mirror.

In detail: [Pinned downloads in detail](pinned-downloads-details.md).

## Install the pinned GraalVM in a job

You want the pinned GraalVM for the rest of a job, on Linux, on Windows or on a Mac with Apple silicon:

```
porelo-machines jdk --github
```

It installs the archive pinned for the system, checks it against its digest, and sets `JAVA_HOME`, `GRAALVM_HOME` and
the `PATH` for the job's later steps. It prints one line:

```
GraalVM <version> in <directory>, from <source>, checked against <sha256>; JAVA_HOME and PATH set for the rest of the job
```

Choices:

- `--print-sha256` prints the GraalVM's digest alone, for a cache key;
- `--cache <dir>` keeps the archive in that directory, so the next run takes it from the cache.

## Fetch a pinned file in a script

You want a script to download a file by its digest, by the same rule as every Build. Source
`.github/actions/porelo-fetch/pinned.sh` (bash) and call one of its two functions:

- `pinned_fetch <url> <sha256> <file>`: keeps a file already in place that matches, fetches it otherwise, over HTTPS
  only;
- `pinned_retry [--attempt <seconds>] <what> <command>...`: for a fetch it does not make itself, such as a tool
  that downloads on its first run. Each attempt is ended after the seconds, 600 unless you name others, with all it
  started.

A function you give `pinned_retry` runs in a subshell, so it sees your functions and variables. It stops at its first
failing command as long as `pinned_retry` is a statement of its own and not a condition. A secret it pipes into a
command comes from a variable, never from `pinned_retry`'s standard input, which the first attempt would use up.
When your standard input is a terminal, the command gets `/dev/null` as its input instead, and it ignores SIGTTOU and
SIGTTIN: it runs in a process group of its own, which is never the terminal's foreground, so a command that sets the
terminal goes on, and one that reads it gets end of input or an error at once instead of waiting until its attempt
ends. On a Mac this does not reach what a shell script starts: bash 3.2 there gives its children SIGTTOU back, so a
script whose child sets the terminal waits until its attempt ends.

`pinned.sh` lies in `.github/actions/porelo-fetch/`, a folder a repository copies whole and unchanged from
porelo-buildtools. It needs bash, curl and sha256sum, or macOS' own tools in
its place, so it runs on a runner of Linux, Windows or macOS, in a VM and in a container.

What the two say goes to standard error, so it reaches the log.

## Use the Artifactory helper in a job

You want a later step to call Artifactory through the shared helper. Pin the action to the release's forty-digit
commit and write its exact version beside it, replacing both placeholders:

```yaml
- id: artifactory
  uses: porelo-ai/porelo-buildtools/.github/actions/artifactory@<40-digit-commit> # vX.Y.Z
- name: Upload a package
  env:
      JF_URL: ${{ vars.JF_URL }}
      JF_ACCESS_TOKEN: ${{ secrets.JF_ACCESS_TOKEN }}
  run: |
      . "$PORELO_ARTIFACTORY"
      art_login
      art_put dist/example.zip packages/example/
```

The helper's path is also the action's `script` output, `${{ steps.artifactory.outputs.script }}`. The action names
the path; the calling step supplies the token. Its commit pins the helper and the `pinned.sh` it sources together.
Use it in a job that permits fetched actions; `release.yml`'s protected `publish` job permits only runner commands.

In detail: [An agent adapter's outside fetches](adapter-fetches.md).

## Place the wrapper's distribution

You want a Maven or Gradle wrapper to find its distribution already in place, fetched by the same rule and with the
mirror second, since a wrapper's own download has no retry, no mirror and no stall limit:

```
.github/actions/porelo-fetch/wrapper-dist.sh maven|gradle [<project directory>]
```

It reads `distributionUrl` and `distributionSha256Sum` from `.mvn/wrapper/maven-wrapper.properties` or
`gradle/wrapper/gradle-wrapper.properties`, and fails naming the file and the key when one is missing, given twice,
not an https address or not 64 hex digits. It fetches the archive with `pinned_fetch` and places it where the wrapper
looks, in Maven's user home (`MAVEN_USER_HOME`) and in Gradle's (`GRADLE_USER_HOME`). A distribution
already there is kept and nothing is fetched. It needs bash, curl, sha256sum or shasum, and unzip or tar;
on Windows, whose bash has no unzip, the system's own `tar.exe` unpacks the zip.

## Fetch a pinned image

You want a container image pinned by its digest, from its registry or, when that fails, from the organization's
Artifactory, kept for the next run. Name it `<registry>/<path>@sha256:<64 hex>`, with a tag before the `@` if you want
one beside it; a tag alone is refused before anything is fetched.

In a workflow, from your repository's copy of the `porelo-fetch` folder:

```yaml
- uses: ./.github/actions/porelo-fetch/image
  with:
      references: |
          docker.io/library/ubuntu:24.04@sha256:<64 hex>
      skopeo-version: <version>
- run: bash .github/actions/porelo-fetch/porelo-image.sh load docker.io/library/ubuntu:24.04@sha256:<64 hex> "$RUNNER_TEMP/porelo-images"
```

In a script (bash, with `skopeo`; `load` needs podman or docker):

- `porelo-image.sh fetch <reference> <directory>`: leaves `<directory>/<digest>.tar`, an OCI archive of the image's
  whole index, or fails naming the image and both sources;
- `porelo-image.sh load <reference> <directory> [--tag <name>]`: loads that archive into podman, else docker, and
  gives it the name. Without `--tag` the name is the reference's own tag, if it has one.

The action keeps the archives in `actions/cache`, keyed by the digests, and installs skopeo only where it is missing and
the cache did not already hold every archive. `skopeo-version` is the package version `porelo-packages.sh install`
installs.

## Install pinned packages

You want a job, a VM or a container to install operating system packages at the versions you pinned, from the shared
mirrors, so one stalled mirror does not stop it. Name each as `<name>=<version>` for the machine's own distribution,
`ubuntu-22.04`, `ubuntu-24.04`, `ubuntu-26.04`, `debian-13` or `fedora-<release>`; a star, an option or a name without a
version is refused before anything is called.

In a workflow, from your repository's copy of the `porelo-fetch` folder:

```yaml
- uses: ./.github/actions/porelo-fetch/packages
  with:
      packages: |
          skopeo=<version>
```

In a script, as root or with sudo, with bash, curl, coreutils and findutils:

- `porelo-packages.sh install <distribution> <name>=<version>...`: installs the pins from the cache, filling it first
  where it does not do;
- `porelo-packages.sh download <distribution> <name>=<version>...`: only fills the cache;
- `porelo-packages.sh mirrors <distribution>`: points the machine's own sources at the shared mirror lists and installs
  nothing, for a caller whose packages are not pinned. It needs nothing installed yet. Run each later `apt-get` or `dnf`
  call under `pinned_retry`.

A pin the index no longer names stops the run before anything is installed, naming each such pin and the version the
index serves now, so you move your list. The action keeps the cache in `actions/cache`, keyed by the distribution, the
pinned list and the mirror lists; on a hit no mirror is reached.

A machine that porelo-machines prepares carries the folder in `/usr/local/lib/porelo-fetch`, and its sources already
name the mirror lists. A lease or a leg fails naming that folder where the machine was made by an older snapshot.

## Move the pinned packages

You want a repository's `packages/<distribution>.list` to follow the archive without anybody editing it. Copy two files
whole and unchanged from porelo-buildtools' `.github/shared/packages/`; `check-shared` refuses a copy that is missing or
differs:

| In porelo-buildtools | In your repository |
|---|---|
| `workflows/packages.yml` | `.github/workflows/packages.yml` |
| `scripts/package-list.sh` | `.github/scripts/package-list.sh` |

The script calls your repository's copy of the `porelo-fetch` folder.

Beside each list put `packages/<distribution>.roots`, the packages you need, one name per line and nothing else. The job
resolves everything apt installs with them, once a day, on a runner of that distribution (`ubuntu-24.04`,
`ubuntu-26.04`). A list without its roots, or roots without a list, fails the job.

For arm64 add `packages/<distribution>-arm64.list` with `packages/<distribution>-arm64.roots`. The job resolves it on
GitHub's arm64 runner of that release and opens a pull request of its own from `update/packages-<distribution>-arm64`; a
name without that ending is x86-64's, and without such a list no arm64 runner starts.

Before it opens a request, the job installs the whole list in a fresh container of the distribution, so a version that
does not install stops the run there, named. A moved list becomes one pull request from
`update/packages-<distribution>`, and GitHub squashes it onto main once the checks main requires are green. The job
leaves a request with a failed check alone, and a branch that holds anybody else's commit until that branch is merged or
deleted.

It needs, on GitHub:

- the organization's GitHub App `porelo-update`, installed on the repository with Contents and Pull requests read and
  write, its App ID in the organization secret `PORELO_UPDATE_APP_ID` and its private key in
  `PORELO_UPDATE_APP_PRIVATE_KEY`;
- *Allow auto-merge* and *Allow squash merging* in the repository's settings;
- a ruleset on main that requires the checks which read the list, with *Require branches to be up to date before
  merging*. Without one the job opens the request and fails;
- where another ruleset asks for an approval, the app on that ruleset's bypass list as *Exempt*. With *Always allow* or
  *For pull requests only* the request waits for the approval.

In your repository:

- name `docker.io` in `downloads.yml` as an image with `mechanism: none`, for the container;
- name `.github/workflows/packages.yml` under `exclude-paths` of the github-actions entry in `dependabot.yml`, since
  porelo-buildtools moves its pins;
- let the commit check take `porelo-update[bot]` as from inside: `check-commits --event` does, and a workflow that
  decides it in its own shell names the app there.

## Download from github.com with the job's token

You want a download from `https://github.com` to count against the job's own limit, not the shared runner's. Set this
in each step that downloads:

```yaml
env:
    PORELO_PINNED_GITHUB_TOKEN: ${{ github.server_url == 'https://github.com' && github.token || '' }}
```

Without it, a download goes without the token.

## Give the job enough time

You want the job not to be stopped while a download is still being tried again. Give a job that fetches something
pinned `timeout-minutes` of at least its usual time plus 15.

## Use the pinned JDK in a job

You want a job to compile with the GraalVM porelo-machines pins, and Spotless to find the pinned shfmt, without a copy
of the action in your repository. Pin the action to the release's forty-digit commit and write its exact version beside
it, replacing both placeholders. On a host's Forgejo the same line resolves from github.com:

```yaml
- uses: actions/checkout@<40-digit-commit> # vX.Y.Z
- id: jdk
  uses: porelo-ai/porelo-buildtools/.github/actions/pinned-jdk@<40-digit-commit> # vX.Y.Z
  with:
      bootstrap: ci-tools
```

The action sets `JAVA_HOME` and puts the pinned shfmt on the `PATH` for the job's later steps. It needs the repository
checked out first, and finds `porelo-fetch` beside itself, so a repository copies no folder for it. Give the job
`timeout-minutes` of its usual time plus 15, for the rule's waiting.

On a Forgejo runner v13.2.0, the job's log shows the action's `Post` step failing with `symlink ../.agents/skills …
.claude/skills: file exists`, and the job still succeeds. It fails because porelo-buildtools holds `.claude/skills` as
a link: the message points to the runner creating that link over a copy it already made; the same action from a
repository without the link runs its `Post` cleanly. After the failure the `Post` of the action's nested cache does
not run. For `build-tool: maven` nothing is lost, since every cache of that path is restored and saved by steps of
their own. For `build-tool: gradle` that nested cache is the Gradle libraries', so on such a runner it is restored but
not saved by its `Post`.

Inputs, each defaulting to what porelo-buildtools' own Build does:

| Input | Choose it when |
|---|---|
| `bootstrap` | `build` (default) compiles the checkout's `machines` module; `ci-tools` lists the published porelo-machines' class path through the root pom's profile `ci-tools`; `exec` runs the published porelo-machines through the root pom's `exec@machines`, for a repository without that profile; `build-pom` lists it through `build/pom.xml` |
| `class-path-file` | a later step reads the class path; the output `class-path-file` names where it is |
| `update-snapshots` | `true` passes `-U` with `ci-tools`, for tools that are snapshots |
| `pom-files` | the Maven cache key hashes other poms than `**/pom.xml`, such as `pom.xml` or `build/pom.xml` |
| `shfmt` | `false` for a repository that does not run Spotless on shell scripts |
| `shfmt-pin-file` | the repository keeps the shfmt pin in a file of one line, URL and sha256, such as `pins/shfmt` |
| `snapshot-registry-check` | `true` where a forge other than github.com must name its snapshot registry in `MAVEN_SNAPSHOTS_URL` |
| `build-tool` | `gradle` for a repository built by Gradle: its libraries are cached, the wrapper's jar and distribution are checked and placed, and Gradle installs the GraalVM |

The action has no `maven-cache-key` output and writes no `maven-cache-restored` marker: it exports
`PORELO_MAVEN_CACHE_KEY` and `PORELO_MAVEN_CACHE_SINCE`, which `maven-cache-keep` reads. A repository that switches to it
uses `pinned-jdk` plus `maven-cache-keep` as the job's last step, in place of its `maven-cache-save`:

```yaml
- if: always()
  uses: porelo-ai/porelo-buildtools/.github/actions/maven-cache-keep@<40-digit-commit> # vX.Y.Z
  with:
      job-status: ${{ job.status }}
```

`job-status` is always `${{ job.status }}`; a value that is no status of a job stops the step with exit 1. The Maven
Wrapper's folder is kept by `pinned-jdk`, so a consumer whose `maven-cache-save` also saved the Maven Wrapper needs nothing
more.

The outputs `maven`, `wrapper`, `shfmt` and `graalvm` name the cache entries the job restored or saved, for the job that
prunes; the Maven repository is saved by the `maven-cache-keep` action as the job's last step.

## Fill the mirror

You want every pinned file in the organization's Artifactory, so a Build can take it from there when its source
fails. Run this in a porelo-buildtools checkout:

```
porelo-release pinned-mirror [<root>]
```

It uploads each pinned file and each pinned image the mirror does not hold yet; an image needs `skopeo` on the machine. The Build's Publish job runs it on `main` on github.com. The
musl toolchain reaches the mirror only when you run the command from a machine musl.cc answers.
