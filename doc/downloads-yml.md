# `downloads.yml`

Every Porelo repository has one `downloads.yml` at its root. It names each outside host the repository's builds,
tests and runners fetch from, how that fetch is made, where its pins live, and which files `porelo-release
check-fetches` lets through. `porelo-release pinned-mirror` reads the pins through it, and `check-fetches` reads
`check:` and `exempt:` from it.

The reader is `Downloads` in `porelo-release`. It is strict: a key that is not named below, a missing key, a path
that is absolute, contains `..` or leads out of the repository through a link, an address that is not https, a digest
that is not 64 lower case hex digits, and an image reference without `@sha256:` all end the read, and the message
names the file and the key (`downloads.yml: hosts[2].pins[0].file is required`). A tag alone is never an image
reference.

## The form

```yaml
hosts:            # required, a list
  - host:         # required: lower case host name
    kind:         # required: file | image | package | registry | api
    mechanism:    # required: pinned_fetch | pinned_retry | porelo-packages | porelo-image | none
    pins: []      # optional: where the pins live, see below
    reason:       # required with mechanism none, or with pinned_fetch/porelo-image and no pins
check: []         # optional: directories searched beyond the four
exempt: []        # optional: files check-fetches lets through
  # - file: <path>
  #   reason: <why it may fetch bare, or pin a file with no second copy>
```

Rules between the keys:

- `mechanism: none` needs a `reason`: the host is the only source. A registry (`kind: registry`: Maven, Gradle, npm,
  PyPI, pub) is always `mechanism: none`, and its reason is that GitHub's cache holds what a build resolved and no
  second source exists.
- `pins` belong to `pinned_fetch` (files) and `porelo-image` (images) alone. `pinned_retry` bounds and retries a call
  whose answer has no digest to check; `porelo-packages` has its list and cache; neither names a pin.
- `porelo-image` needs `kind: image`, `porelo-packages` needs `kind: package`.
- A host appears once per kind and mechanism; one host may be fetched two ways.
- A host that only a variable names (an address a script builds from its arguments) is left out, with a comment in the
  file saying so.
- A `pinned_fetch` or `porelo-image` entry names its pins. With none, it needs a `reason` (porelo-buildtools' own pins
  are read from its pom, installer and Java by its `Pin` classes, which `pinned-mirror` reads beside this file) and
  is refused without one.
- A `git clone` is `kind: api`, `mechanism: none`. A JDK fetched by `porelo-machines` is `kind: file`, `mechanism:
  pinned_fetch` with no pins and the reason that `porelo-machines` holds the pin.
- The second sources, `porelo-files` and `porelo-images`, are not named: a host is named where it is asked first.
- `pins` may list several `{definition}` entries, one per module.

## The seven forms of a pin

A pin is named where it already lives and never written a second time. Paths are relative to the repository, written
with `/`, never absolute, never `..`, and never a link that leads out.

| Form | Where the pin lives |
|---|---|
| `{file, key}` | A YAML file. `key` is dotted (`image.from`, `tools.shfmt`). The value is a mapping with `url` and `sha256`, or an image reference pinned by digest. |
| `{file}` | A text file that holds exactly one pin: a line `<url> <sha256>`, or one image reference by digest, alone on a line or as a `FROM <image>@sha256:...` line of a Dockerfile or Containerfile. Blank lines, `#` comments and every line that is none of these (a `RUN`, say) are ignored; none found is refused too. A `FROM` of an earlier stage of the same file or of `scratch` is no pin. Two or more pins are refused, naming each with its line. |
| `{file, url, sha256}` | A Java properties file; `url` and `sha256` name the two properties (`distributionUrl` and `distributionSha256Sum` in `.mvn/wrapper/maven-wrapper.properties` and `gradle-wrapper.properties`). The reader unescapes `https\://` as `java.util.Properties` does. |
| `{pom, url, sha256}` | A pom whose properties make the address: `url` is the address with each `${property}` of that pom, `sha256` names the property holding the digest. At least one `${property}`; an unknown one, or one whose value holds another, is refused. |
| `{pom, image}` | The same for an image: `image: "${check.image}@${check.image.digest}"`, pinned by digest once filled in. |
| `{definition: <module>}` or `{definition: <module>, file: <path>}` | The module's directory, `.` for the root module. Every artifact with a digest in the module's filtered agent definition (`porelo.release.definition` in its pom, under `target/classes`; or, for a module whose pom has no such property, the optional `file`, a path relative to the module that names the filtered definition itself, under the same path rules), read by the reader `check-pin` uses, so a pin an update workflow moved is copied as moved. The definition must be built first; otherwise the command is unanswered, never empty. |
| `{url, sha256}` | The pin itself, only where no other file holds it (a constant in Java, for example). |

A file name in an address must be what the mirror stores: `[A-Za-z0-9][A-Za-z0-9._~+-]*`. `pinned.sh` asks the mirror for
no name with a `~`, says so, and takes such a file from its own address alone.

## Example

```yaml
# Every outside host this repository's builds fetch from.
hosts:
  # A tool downloaded by pinned_fetch; its digest lives in the action that installs it.
  - host: github.com
    kind: file
    mechanism: pinned_fetch
    pins:
      - file: tools.yml                    # a mapping {url, sha256} at tools.shfmt
        key: tools.shfmt
      - file: .mvn/wrapper/maven-wrapper.properties
        url: distributionUrl
        sha256: distributionSha256Sum
      - definition: agent                  # every digest in the built agent definition
      - url: https://example.org/key.asc   # no other file holds this one
        sha256: e6e1f9f0bfd76a816d12560937377926f5bfe3b48b58125337f8266915f2c280

  # The base image of the task, a single FROM line.
  - host: registry.example.org
    kind: image
    mechanism: porelo-image
    pins:
      - file: build/Containerfile

  # Maven Central: no second source, so the Build is red while a cold cache meets an outage.
  - host: repo.maven.apache.org
    kind: registry
    mechanism: none
    reason: GitHub's cache holds what a build resolved; no second source exists.

  # Porelo's own packages: one source by decision.
  - host: packages.example.org
    kind: package
    mechanism: none
    reason: No second copy, by decision.

# Searched beyond .github/workflows, .github/actions, build/, the Containerfiles and porelo.yml.
check:
  - roles
  - playbooks

# Let through, each with its reason.
exempt:
  - file: porelo.yml
    reason: Porelo's porelo.yml cannot COPY the checkout, so it cannot call the shared scripts.
  - file: build/probe-local.sh
    reason: Requests a local address, never an outside host.
```

## What `check-fetches` does

`porelo-release check-fetches [REPOSITORY ROOT]` reads `downloads.yml` (a missing or malformed one ends it, non-zero)
and refuses a bare fetch in these files, and a pin without a second copy, as told further below:

- `.github/workflows/`, `.github/actions/` and `build/`, every file;
- every Containerfile and Dockerfile (`Containerfile*`, `Dockerfile*`, `*.containerfile`, `*.dockerfile`) in the
  repository;
- `porelo.yml`, read as a Containerfile: its `image.run` is searched like any other lines;
- every `.yml`, `.yaml` and `.sh` file under a directory `check:` names (`roles` for Ansible, `.github/scripts` for a
  repository that keeps scripts there, with a script such as `.github/scripts/artifactory.sh` that calls its own
  address under `exempt:`). There it also refuses the Ansible modules
  `get_url`, `uri` and `apt`, with or without the `ansible.builtin.` prefix.

A bare fetch is a command that is `curl`, `wget`, `apt-get install|update` (also `apt`), `dnf install`,
`docker pull` or `docker image pull`, `podman pull` (likewise), or `skopeo copy`. It is found as a command, not as
text: a word in a comment, in a quoted string, as an argument of `echo`, in a heredoc, or as `pinned_fetch` or
`--curl` is not one. It is still found after a line continuation, behind `sudo`, `env`, `command`, `exec`, `nohup`,
`nice`, `time`, `timeout`, behind `/usr/bin/` or a backslash, after a pipe, `&&`, `||`, `;`, in `$(...)` and in
backticks, also inside double quotes, and as the value of a workflow's `run:` or a Containerfile's `RUN`.

Let through:

- every file under `.github/actions/porelo-fetch/`, the shared scripts themselves;
- every file named in `exempt:`, each with its reason; an exempt file that does not exist is refused;
- a call under `pinned_retry`: `pinned_retry <what> curl ...` is accepted, since the rule bounds and retries it, and so
  is any other program given directly. A function handed to `pinned_retry` is not looked into: a `curl` inside a
  function of a repository script is a bare `curl` there and needs an `exempt:` entry for that script.

In a git checkout only files git tracks are searched (`git ls-files`), so ignored output such as `target/` and a
Containerfile in it is never read; when git fails, the command ends unanswered (exit 2) and says why. A folder
without `.git`, such as an unpacked source archive, is searched by every file but build output, as check-citations
reads it: `target/`, `build/` below the top, `.git/`, `.idea/`, `.dart_tool/`, `node_modules/` and `.gradle/`.

It also reads every pin a checkout holds, all but the definitions, which need a build, so a pin that names nothing is
refused in a pull request and not first by the publish that copies it.

It refuses a pinned file `downloads.yml` does not name, since `pinned-mirror` copies only what is named: the first
outage of its host would break the build. It compares by the digest, never by the file alone, so a second pin in a
named file is found too, and says how many pins it compared. It searches every file git tracks but documents (`*.md`,
`*.adoc`, `doc/`, `docs/`), changelogs, tests' data (below `test/`, `tests/`, `testdata/` or `fixtures/`), the shared
folder and the files under `exempt:`, for an https address beside a digest of 64 lower case hex digits:

- a line `<url> <sha256>`, in any file;
- a mapping with `url` and `sha256`, in a `.yml` or `.yaml` file;
- `<name>Url` and `<name>Sha256Sum`, in a `.properties` file;
- two constants whose names differ by the ending alone, `idea` and `idea_sha256` or `MUSL_URL` and `MUSL_SHA256`, in a
  `.sh` or `.conf` file.

**It does not see an address put together from variables**, as the shfmt of the `pinned-jdk` action, nor a constant in
Java: such a host's entry keeps its `reason`. A YAML or properties file that holds an https address and a digest and
cannot be parsed is refused.

An empty set of searched files is a failure, not a pass, and so is a `check:` directory that holds nothing to search
or does not exist; a directory whose only files are exempt holds something to search. Every finding is one line naming the file, the line and the command; the exit code is 1 when there
is a finding or a fault in `downloads.yml`.
