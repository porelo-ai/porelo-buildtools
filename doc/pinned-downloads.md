# Pinned downloads

Every file a Build fetches by a pinned digest - the GraalVM, shfmt, the wrapper's Maven, the musl toolchain and its
zlib, and fd, ripgrep or Node in a script - is checked against that digest, kept in a cache by it, and tried again by
one rule. When its own address fails, it comes from a mirror.

In detail: [Pinned downloads in detail](pinned-downloads-details.md).

## Install the pinned GraalVM in a job

You want the pinned GraalVM for the rest of a job, on Linux or Windows:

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

`pinned.sh` lies in `.github/actions/porelo-fetch/`, a folder a repository copies whole and unchanged from
porelo-buildtools. It needs bash, curl and sha256sum, so it runs on a runner, in a VM and in a container.

What the two say goes to standard error, so it reaches the log.

## Use the Artifactory helper in a job

You want a later step to call Artifactory through the shared helper. Pin the action to the release's forty-digit
commit and write its exact version beside it, replacing both placeholders:

```yaml
- id: artifactory
  uses: porelo-ai/porelo-buildtools/.github/actions/artifactory@<40-digit-commit> # v0.x.y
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
already there is kept and nothing is fetched. It needs bash, curl, sha256sum, and unzip or tar.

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

## Move a repository's `pinned-jdk` action

You want your repository's copy of the `pinned-jdk` action to cache the GraalVM and retry by the one rule. Each
repository holds its own copy of the action; there is no single source.

1. Wait until the repository builds against a porelo-buildtools 0.5.2-SNAPSHOT that holds `--cache` and
   `--print-sha256`. With porelo-parent 0.2.2-SNAPSHOT, that is after the buildtools snapshot with this change is
   published.
2. Copy the folder `.github/actions/porelo-fetch` whole and unchanged from porelo-buildtools, and remove the
   `pinned.sh` beside the action. `check-shared` refuses a folder that differs, misses a file or holds another one.
3. Take the steps in `.github/actions/pinned-jdk/steps-for-build-pom.yml`, which replace the one installing the
   GraalVM in a repository that takes the tools from `build/pom.xml`. Put them into the action's `steps:`, indented as
   its other steps.
4. Adjust them as below.

What to adjust:

- **The class path line** in the steps is porelo-host's. Keep your repository's own class path line exactly as it is,
  with its `-s settings.xml` where it has one, so its snapshots still resolve, and change only the rest.
- **A line that captures a command's output**, such as the digest, says `::error::` when the command fails: `set -e`
  alone ends the step at the assignment without a word. A command run through Maven with `-q` writes even its
  `[ERROR]` lines to standard output, so the captured text is printed too.
- **The token:** each step that downloads sets `PORELO_PINNED_GITHUB_TOKEN` as above.
- **shfmt:** a copy that also installs shfmt takes porelo-buildtools' own steps for it:
  - `actions/cache/restore` keyed `pinned-shfmt-<sha256>`;
  - `pinned_fetch` into the home's `.cache/porelo-pinned/shfmt`;
  - `actions/cache/save` when there was no hit.

## Fill the mirror

You want every pinned file in the organization's Artifactory, so a Build can take it from there when its source
fails. Run this in a porelo-buildtools checkout:

```
porelo-release pinned-mirror [<root>]
```

It uploads each pinned file and each pinned image the mirror does not hold yet; an image needs `skopeo` on the machine. The Build's Publish job runs it on `main` on github.com. The
musl toolchain reaches the mirror only when you run the command from a machine musl.cc answers.
