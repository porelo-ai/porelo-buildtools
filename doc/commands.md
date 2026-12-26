# What the tools read and write

Every command of the build tools in detail: what it reads, what it refuses and what it writes.

## The tools in full

| Artifact | Commands |
|---|---|
| `porelo-machines` | `sweep`, `snapshot`, `acceptance`, `lease`, `jdk`, `musl` |
| `porelo-release` | `check-actions`, `check-workflows`, `check-shared`, `check-citations`, `check-commits`, `check-doc-site`, `check-readmes`, `check-releases`, `check-deploy`, `check-linkage`, `check-snapshot-filter`, `check-upstream-snapshots`, `check-package-version`, `check-package-notices`, `third-party-notices`, `prune-snapshots`, `prune-folders`, `pinned-mirror`, `check-fetches`, `check-pin`, `check-providers`, `add-fetched-cli`, `compare-bills`, `update`, … |
| `porelo-json` | none: the JSON reader and writer `porelo-release` and `porelo-machines` share, and `porelo`'s `dist/package-check` reads |

See [test machines](machines.md) for requests by kind, credentials, and cleanup.

### `porelo-machines`

Rents test machines and the snapshots they boot from, runs the agent repositories' acceptance legs on them, and
installs the pinned GraalVM and musl toolchain in a build.

- **`musl --pins`** prints the toolchain's two digests for a cache key.
- **Snapshots:** a rebuilt snapshot deletes the older ones of its system labelled for CI, keeping the one before it as
  a fallback, and says each.
- **A snapshot proves itself by building `porelo`:** every module the tree's own `ci/leg-build.sh` names, on the JVM,
  then the stub agent's native image alone. It says where that build stands as it moves, and every five minutes while
  it does not. It stops the build after 40 minutes with the log's end, the load, the memory and the SELinux denials.
- **Legs:** a leg whose build is cancelled ends its suite and gives its machines back at once.
- **Channels:** a leg installs Porelo from the repository's `releases` on a tag run and from its `snapshots`
  otherwise. `--channel` on `acceptance` and `lease` names one, and `acceptance --candidate` needs no `--package`.
- **Expiry:** every server it rents carries the end of its job's time, and `sweep` deletes only servers past it or
  without one.

### `porelo-release`

Checks:

- that every workflow step is pinned by commit (`check-actions`);
- that a repository's shared rules, its shared skills, its `.editorconfig` and its `porelo-fetch` folder are copied
  byte for byte (`check-shared`); called with no file, it checks those of them the repository holds, and cannot
  answer (exit 2) when it holds none of them. A repository with a `packages/*.list` must also hold
  [the package job](pinned-downloads.md#move-the-pinned-packages), named or not;
- that no page or source cites an issue by its number (`check-citations`);
- that every commit message of a range keeps the shared rule (`check-commits`);
- that a release builds and packages with no snapshot (`check-releases`);
- that a repository asks Sonatype only about the snapshot groups it lists (`check-snapshot-filter`);
- that an agent repository's forge credential goes to the forge's registry alone and its snapshots are read only in
  their three profiles (`check-upstream-snapshots`);
- that a deploy dry run went through the publishing plugin in every module and sent nothing off the machine
  (`check-deploy`);
- that native binaries need no newer C library or zlib than their packages declare (`check-linkage`);
- that the built `.deb` and `.rpm` carry the project's version (`check-package-version`);
- that the built `.deb` and `.rpm` carry the license texts of every third-party component of the deb's bill
  (`check-package-notices`);
- that every page of a documentation chapter is in its navigation once and every link on it can be followed, a link's
  anchor included, which must name a heading, or an `id` or `name` attribute, on its target page
  (`check-doc-site`);
- that every Maven module has a README linking its submodules (`check-readmes`);
- that an agent's pinned CLI, each artifact of it by its own pin, is the one its download names;
- that no file outside the provider implementation names a cloud provider or its server types.

Writes and moves:

- writes a package's third-party notices from the jars compiled into it and its bill (`third-party-notices`);
- records an agent's pinned CLI artifacts in the package's bill;
- moves named pins;
- deletes old snapshot packages and old download folders from Artifactory (`prune-snapshots`, `prune-folders`);
- fills the organization's Artifactory with every file and image this repository pins (`pinned-mirror`), the pins named in `downloads.yml` and the images of `machines/pom.xml` included ([its form](downloads-yml.md); images go to `porelo-images` by the registry API, which needs `skopeo` and the repository's `porelo-image.sh`);
- refuses a bare fetch outside the shared scripts (`check-fetches`).

## What `check-citations` reads

Every committed text file: what `git ls-files` names in a checkout, every file in a tree exported from a commit.

- **Skipped and counted:** a binary file, one holding a NUL byte or bytes that are not UTF-8, and a file no person
  writes: an SVG image's path data, a lock file's hashes.
- **Not read:** build output, and anything outside the repository: no other repository's `project.yml`, no checkout
  beside it, nothing over the network. So another repository's state never decides this one's check.

Issues live in a tracker, so no file names one:

- **No issue number**: an old id of one or two capitals and two or three digits (`S256`, PKCE's challenge method,
  aside), or a reference GitHub links to an issue of the project: `porelo-ai/<repository>#<n>`, `GH-<n>` or the
  issue's address, with or without its scheme and `www.`, the owner in any case.
- **Not an issue number:** a bare `#<n>`, being far more often a colour, a stack frame or an anchor in a file, and
  another project's issue address. A number is told by its shape alone, so `IPv4`, `x86_64` or `SHA256` is none, and
  an id of another form - one digit, four, or three capitals - passes.
- **Every `issues/` and `stories/` directory**, at the root or below it, is read like any other directory; a test's
  fixture that holds issue numbers on purpose is named in `citations-exempt.txt`.
- **A line that holds an issue number's shape on purpose**, as test data for something that reads such text, says
  `not-a-citation` in its own text. A linter's codes after `noqa:` are not read.
- **A whole file of such text** is named in `citations-exempt.txt` at the repository's root, one path per line,
  relative to the root, with `#` starting a comment. A path there that is not a committed file is refused, so the
  list cannot outlive what it exempts.

## What `check-commits` reads

```
porelo-release check-commits RANGE [--outside]
porelo-release check-commits --event
```

The commits of a git range in the working directory, a repository's root: before a push over `origin/main..HEAD`,
in a Build over the pushed range. In this repository's own build it runs as
`./mvnw -B -s settings.xml -pl release exec:java@check-commits -Dcommits.range=<range>`, or `@check-commits-outside`.

### The range from the event

In a workflow, `--event` takes the range and the origin from the event alone - the runner's `GITHUB_*` variables and
the event file `GITHUB_EVENT_PATH`, which GitHub and Forgejo both write - so a workflow passes no field:

- **A push** reads from its `before` to `GITHUB_SHA`; a push without `before` is refused.
- **A tag** reads its own commit alone, `sha~1..sha`.
- **A start the checkout does not hold** is refused on `main`, which is never pushed over. Elsewhere, a new branch or
  one pushed over, the range starts at `origin/main`.
- **A pull request** reads from its base to its head. It comes from outside, held to `Signed-off-by:`, unless its head
  lives in this repository and it is opened by an `OWNER` or `MEMBER`, by `github-actions[bot]`, or on a server other
  than github.com, where only write access pushes a branch of the repository.
- **Every other event** is refused, and so is a hash that is not a full commit hash: no field reaches git as an option.

### The rule each commit is held to

Each fault is one line with the commit's short hash.

- **A subject of at most 72 characters**, every character counted, `[skip ci]` among them.
- **Below it, only a blank line and trailers** - `Assisted-by:` and `Signed-off-by:`, and on Porelo's own commits
  `Porelo-Change-Id:` and `Porelo-Signs-Anew:`. Any other line is a body and refused, `Co-authored-by:` among them,
  since an agent never writes one.
- **No issue number**, in the subject or in any trailer's value, told by its shape as `check-citations` tells it, or a
  GitHub reference, `#<n>` among them. Nothing is read from the repository's files or over the network, so the check
  answers alike with or without a `project.yml`.
- **One `Porelo-Issue:` trailer per issue** the commit was made for, the key in any case, the reference GitHub's
  `<owner>/<repository>#<number>`: `Porelo-Issue: octo-org/project#123`. It is the one place a number may stand, so the
  number rule does not read it; one of another form is refused, naming the line.
- **No closing keyword before an issue reference**, anywhere in the message: `close`, `fix` or `resolve` in any of
  their forms, an optional colon, then `#<n>`, `GH-<n>`, `<owner>/<repository>#<n>` or an issue's address, since a push
  must not close an issue whose Finished the person sets. The bare word stays allowed: "Fix the pin".
- **Nobody named as having asked for or made the change.** A heuristic: a match is refused, and a pass proves nothing.
  - It matches a party named: `operator`, `coordinator`, `Smith`, `Agent` and a capitalized name, an `@handle`, or the
    commit's own author or committer name.
  - It matches a phrase that gives credit, taken whole: "at X's word", "as X chose", "asked by", "found by",
    "decided by", "reported by", "accepted by", "per" and a name, "X's review", "X's test".
  - The lists are in `Who`. Every trailer but `Signed-off-by:`, which names its author by design, is read for it too.
- **With `--outside`**, for a pull request from outside, every commit also carries a `Signed-off-by:` naming its
  author's address, the Developer Certificate of Origin. Without it a sign-off is neither asked for nor refused.

### When a pull request is from outside

The pull-request step passes `--outside` unless the request comes from a branch of the repository itself and its
author is an `OWNER` or `MEMBER` there, or is `github-actions[bot]`.

- GitHub reports `MEMBER` only for a public membership of the organization: a member whose membership is private is
  reported `CONTRIBUTOR` and checked as from outside.
- On the host's forge, which names no author association at all, a pull request from a branch of the repository
  itself is from inside. The step tells that forge by `github.server_url`, which is not `https://github.com` there,
  and only a holder of write access pushes such a branch.

### Exempt commits

On a push and on a pull request from inside only, the commits authored by `dependabot[bot]` or `github-actions[bot]`,
and those GitHub committed in its web interface (committer `GitHub`), are exempt. They are told by the author and
committer the commit records, never by its message. With `--outside` no commit is exempt: anyone can record those
names, so every commit is held to every rule.

### Exit codes

| Code | When |
|---|---|
| 0 | no commit breaks the rule, an empty range among them |
| 1 | a commit breaks it |
| 2 | git cannot be read; the range starts with `-`, since git would read it as an option; or the log splits into another number of commits than `git rev-list --count` gives for the range, as a message holding git's record and field separators would make it |

### Measurements

No measurement is read from a commit's tree. A task's measurements are fields of its item in the tracker, and the
starting value per repository and size is `velocity.seed` in the project's `project.yml`. The planner reads both, and
`porelo-planner velocity median|p80 <size> --project <dir>` answers what a size took.

## What `check-pushes` reads

```
porelo-release check-pushes --since HOURS
```

The pushes to `main` of the last HOURS, read from GitHub's repository activity
(`GET /repos/{owner}/{repo}/activity`), each held to the shared rule by its own range, `before..after`, as
`check-commits` holds a range.

- A commit made long before its push is read with that push, whatever its date.
- The push that made `main` is read up to its head.
- Activity of another branch is not read.
- The scheduled step *Main's pushes of the last day* runs it with `--since 26`, two hours over the schedule's day,
  against a checkout of every commit.

It reads `GITHUB_REPOSITORY` and `GITHUB_TOKEN` from the environment, never from an argument. It sends the token to
GitHub's API alone, and takes it out of any message it prints. It names each push it reads, with its range and time,
then that range's result.

| Code | When |
|---|---|
| 0 | every push holds to the rule, a day without a push among them |
| 1 | a commit breaks it |
| 2 | the activity cannot be read, the token is missing, a push's range is not in the checkout, or a full page of 100 is still inside the window, since a second page is not followed; also `GITHUB_API_URL` other than GitHub's own: another forge's activity is not read |

## What `check-workflows` reads

```
porelo-release check-workflows [DIRECTORY, default .github/workflows]
```

Every `*.yml` and `*.yaml` file of the directory. A file is refused when it is a workflow GitHub would not run:

- it does not load as YAML;
- it holds no mapping;
- it names no trigger under `on` (or `true`, as YAML 1.1 reads a bare `on`);
- it names no job under `jobs`.

Exit 1 names each such file; 0 says how many were read.

## What `check-actions` reads about permissions

Besides the pins, `check-actions` reads each workflow's `permissions:`. A file under `.github/workflows` with a
`jobs:` line is held to three rules:

- **Its top says `permissions:`**: `read-all`, `{}`, or a map of `read` and `none` only. Without one, the token
  gets the repository's default, which may be write.
- **A job may write only what the check's list names for it**, by workflow file and job id. A write anywhere else
  is refused, naming the file, the job, the permission and what the list allows there.
- **`write-all` is refused everywhere.**

The list is in the check (`PermissionsRule.WRITES`), the same for every repository:

| Workflow file | Job | May write | Why |
|---|---|---|---|
| `delete-runs.yml` | `delete` | `actions` | deletes the repository's old runs |
| `build.yml` | `build` | `actions` | cancels the legs of a commit that failed its unit tests |
| `machines.yml` | `refresh` | `contents`, `pull-requests` | moves a pin on its own branch and opens the pull request |
| `update.yml` | `update` | `contents`, `pull-requests` | the same, for an agent's pinned CLI |
| `update.yml` | `packages` | `contents`, `pull-requests` | moves the pinned packages' versions the same way |
| `site.yml` | `publish` | `pages`, `id-token` | publishes the documentation site |
| `windows.yml` | `windows` | `id-token`, `attestations` | the Windows workflow's job attests the Windows packages it built |
| `build.yml` | `attest-macos` | `id-token`, `attestations` | attests the Mac's disk image, apart from the jobs that build and test |
| `release.yml` | `publish` | `contents` | creates porelo-host's release with the runner's `gh` alone |
| `site.yml`, `shared-rules.yml`, `workflows.yml`, `build.yml` | `prune` | `actions` | keeps only the newest entry of each cache, with the runner's `gh` alone |

A job that needs a write not in it is a change to the list, with its reason, in `porelo-buildtools`.

## What `check-actions` reads about checkouts

Every `actions/checkout` step sets `persist-credentials: false` under its own `with:`.

- One without it, or with `true`, is refused, naming the workflow file, the line and the step. Otherwise the job's
  token stays in the checkout's `.git/config`, where every later step can read it.
- No step is excepted: a step that pushes with git hands the token to that one command from the environment, as
  `machines.yml` does, and a repository that cannot names it in the channel.

## What `check-actions` reads about triggers

A commit is built once: `main` by its push, a task's branch by its pull request.

- **Refused, naming the file:** a workflow under `.github/workflows` that runs on `pull_request` and also on a `push`
  of every branch: a push without a branch filter, with `branches-ignore`, or with branches other than `main`.
- **What to write:** under `push`, give `branches: [main]`, with `tags:` where a release is built from one. A push of
  tags alone builds no branch.
- **Not touched:** a workflow on a schedule and on pull requests, as the Shared rules check runs.

## What `check-readmes` reads

```
porelo-release check-readmes [REPOSITORY ROOT, default .]
```

The reactor from the root `pom.xml` down, through every `<module>`, a profile's included, since a module only a
profile builds is a module all the same.

- Each module directory must hold a `README.md`.
- A module with submodules must link each of them in it - to its directory or to its `README.md`; a name in a code
  span is no link.
- Every fault is named; a root without a `pom.xml` is refused, never passed as an empty walk.

## What `check-deploy` reads

The log of the deploy a tag runs, run on every push with both of the publishing plugin's upload URLs at a port on the
runner where nothing listens:

```
./mvnw -B -s settings.xml deploy -Pcentral-sonatype-release -Dgpg.skip -DskipTests \
    -DcentralBaseUrl=http://127.0.0.1:9 -DcentralSnapshotsUrl=http://127.0.0.1:9/ > target/deploy-dry-run.log 2>&1
porelo-release check-deploy target/deploy-dry-run.log
```

The upload failing against the dead port is expected. Refused, each named:

- **a module deployed by `default-deploy`**: the release profile's publishing plugin did not reach it as an extension,
  so the real deploy fails there with "repository element was not specified";
- **a module where `injected-central-publishing` never ran**;
- **an upload aimed at any host but the loopback address**: both URLs must be set, since a snapshot goes to
  `centralSnapshotsUrl` and a release to `centralBaseUrl`, and a dry run must not be able to publish;
- **a run offline**, where the plugin skips its goal and proves nothing.

So a tag's deploy repeats what `main` already did, rather than being the first time the release profile meets the
build.

## What `check-snapshot-filter` reads

A repository's snapshots come from Sonatype, and on a forge from its registry too, the newest winning. The registry of
a host holds only what was built there and has not yet gone through the central forge. So that a private group's name
never reaches Sonatype, Maven's remote repository filter asks it only of the groups named in
`.mvn/rrf/groupId-central.sonatype.snapshots.txt`.

### What it refuses

With no file the filter asks everything, so the check refuses:

- a `settings.xml` profile holding Sonatype's repository that does not activate on both the switch and that file;
- a `.mvn/maven.config` without the switch and the filter's directory, written with `${session.rootDirectory}`: only
  that file expands it, and a relative path or `.mvn/jvm.config` leaves the filter asking everything;
- a missing filter file;
- a `pom.xml` that reads Sonatype's snapshots itself, by that id or address, which no switch or file holds; deploying
  there stays free;
- a deploy step of `-P"$PORELO_DEPLOY_PROFILE"` not held to `main` and tags, by its job or by itself, since a task
  branch's snapshot would become the newest for every build on the host.

A repository whose `settings.xml` names no snapshot repository has nothing to hold.

### On a forge

- The registry is read with `PORELO_PACKAGES_READ_TOKEN`, which can only read, by the server
  `porelo-forge-snapshots`.
- Only the step that deploys holds `PORELO_PUBLISHER_TOKEN`.
- A job on a forge that names no `MAVEN_SNAPSHOTS_URL` or holds no read token fails first, as Maven would only warn
  and read Sonatype alone.

### When central's snapshot wins

An empty filter file pins a repository to what the host built, while central's copy is newer than its own and not yet
brought in.

- **How to tell:** central's copy won when the build's log says `Downloaded from central.sonatype.snapshots: …`, and
  `_remote.repositories` beside a jar in the local repository names where each came from.
- **The remedy:** bring central's `main` into the host's through the usual pull and review. Its Build deploys a newer
  snapshot, which wins again.
- **Until then:** `-Daether.remoteRepositoryFilter.groupId.basedir=<dir>`, a directory whose file for that repository
  is empty, asks central nothing and takes the host's snapshot.

### Who runs it

Every repository that reads Sonatype's snapshots holds this shape and runs `check-snapshot-filter .` in its Build,
beside its other checks, as porelo-message-matrix and porelo-message-sluice do. Its one listed group is
`org.fuin.porelo`, which holds porelo-parent, these tools and Porelo's own artifacts.

## What `check-upstream-snapshots` reads

```
porelo-release check-upstream-snapshots [REPOSITORY ROOT, default .]
```

On a forge whose registry holds only its organization's packages, an agent repository reads other snapshots from a
second, anonymous repository the forge names, which never gets the forge's token. Maven sends a server's credential to
every repository and mirror of the same id, wherever its URL points. The check reads only the `settings.xml` and the
`pom.xml` in the root, not the poms of modules, and refuses:

- a `settings.xml` that gives credentials for any server but `central-sonatype` and `porelo-forge`, or for fewer;
- anything but exactly one `repository` and exactly one `pluginRepository` of id `porelo-forge`, each at
  `${env.MAVEN_SNAPSHOTS_URL}`;
- anything but exactly one `repository` and exactly one `pluginRepository` of id `porelo-upstream-snapshots`, each at
  `${env.MAVEN_UPSTREAM_SNAPSHOTS_URL}`;
- a repository or plugin repository of a server's id, other than the forge's at the forge's address, since it would be
  sent that credential;
- a mirror in `settings.xml`, which takes over a repository's id and address;
- an `id` of a server, repository, plugin repository or mirror in `settings.xml`, or of a deploy target in the pom,
  that holds `${`, since Maven interpolates it and it could name any server;
- a repository or plugin repository in `pom.xml`, in a profile or not, which no profile of `settings.xml` turns off;
- a `repository` or `snapshotRepository` under the pom's `distributionManagement` whose id is a server's, unless it is
  `porelo-forge` at `${env.MAVEN_SNAPSHOTS_URL}`: a deploy sends the credential too;
- snapshots read in any set of profiles but exactly `forge`, `standard` and `upstream`, so that a release is never
  built against a snapshot nobody released. A repository whose own `snapshots` says `enabled` false reads none.

Each refusal names the file and the rule, and the exit code is 1. A missing, unreadable or malformed `settings.xml` or
`pom.xml`, or one with a document type, is 2: the check could not answer.

## What `upstream-version` needs

It needs an age: `--min-age`, or `porelo.release.min-age` in the pom. With neither, and no version named by hand, it
refuses with exit code 1 and says how to give one. An age below `3d` (or `72h`) is refused with exit code 1,
from either the command line or the pom. Write whole numbers with `d` for days or `h` for hours. A version named
by hand with `--upstream` needs no age, but an age written below the floor is still refused.

## What `check-releases` reads

The effective pom Maven writes, taken on a release tag before the build:

```
./mvnw -B -s settings.xml help:effective-pom -Doutput=target/effective-pom.xml
porelo-release check-releases target/effective-pom.xml --requires org.fuin.porelo:porelo-release
```

So what is checked is what Maven resolved: every property interpolated, an imported BOM's versions merged in, plugins
and the dependencies they run with. A release depends only on releases, so every `-SNAPSHOT` it names is refused and
named with where it was found - parent, dependency, managed dependency, plugin, a plugin's dependency, extension. The
enforcer's rule for release dependencies does not look at a plugin's dependencies, and the Porelo tools are exactly
those.

- **The repository's own modules are outside the rule**: the same run builds them, and a repository whose Maven version
  is never published (`0-SNAPSHOT`, where another file carries the package version) is not refused for it. The tag's
  own version is checked where the release names its channel.
- **A profile that is not active is read too**: the effective pom keeps its declarations, and a snapshot named there is
  refused as well.
- **Write the effective pom with the profiles the release build uses**: a module a profile adds - a `.deb` or `.rpm`
  module under `dist` - is in the file only when the profile was active. A profile's module the file does not hold is
  refused, naming the profile to add.
- **`--requires GROUP:ARTIFACT`**, given once per artifact, refuses an effective pom that does not name it, and one that
  names no artifact at all is refused always - so a file written from the wrong directory fails rather than passes.
- **A published pom names no parent**: a module that opts in to Central is refused unless `flatten-maven-plugin`
  flattens its pom in a mode that leaves the parent out (`oss`, `ossrh`, `defaults`, `bom`) and no `pomElements` keeps
  it. A consumer then needs the module alone, and the root and grouping modules stay unpublished.
  - A module opts in by `skipPublishing` or `maven.deploy.skip` `false`: on `central-publishing-maven-plugin` or
    `maven-deploy-plugin` where the module sets it there, as a BOM does since its properties are published with it,
    else as the property.

## What `prune-snapshots` deletes

Every push to `main` of a repository that ships a package adds a snapshot to Artifactory's `porelo-dist-deb` and
`porelo-dist-rpm`, and nothing else removes one.

- **When it runs:** the workflow *Prune snapshot packages* runs `prune-snapshots` daily and deletes. Started by hand
  and left unticked, it lists what would go and deletes nothing.
- **What it reads:** `JF_URL`, the platform's address, and `JF_ACCESS_TOKEN` from its environment. The address must
  be `https`, and the token goes to it alone, as a header.
- **Which files:** `.deb` files for `amd64`, `arm64` or `all` under `pool/main/p/<name>/` whose `deb.distribution` is exactly
  `snapshots`, and `.rpm` files under `porelo-dist-rpm/snapshots/`; no other file there, such as a bill.
  - The Debian packages of both channels share the pool, so a file the `releases` index lists is refused whatever its
    property says.
  - Each architecture has an index of its own; amd64's lists the packages for `all`. arm64's may be missing as long as
    the pool holds no arm64 release.
  - A run deletes nothing when it cannot read an index, when an index misses a release the pool holds, or when a
    Debian file has no `deb.distribution`.
- **Which go:** per repository and package name, the three newest versions as dpkg orders them stay however old, counted over all
  architectures together, and so do the three stored last, since an older naming such as `0.5.1-snapshot.92` sorts above `0.5.1~snapshot.93`. Of the
  others, a version goes when every file of it was stored more than 2 days before the run.
- **First a probe:** a file put and deleted under `prune-probe/` of each repository, outside the pool and every
  channel's folder. A token that cannot put or delete stops the run before anything is read, naming the probe left.
- **Then the indexes:** after deleting, the run reads the `snapshots` Debian index and the RPM primary metadata until
  neither lists a deleted file, counting an index that is gone as one that has not followed.
  - Artifactory rewrites them by itself, a few files at a time, so the run waits as long as each look finds fewer.
  - It fails naming each file still listed once an index has listed as many for two minutes.
  - It never asks for a recalculation, so its token needs no right beyond deleting.

| Code | When |
|---|---|
| 0 | done |
| 1 | a deletion failed or an index kept a deleted file |
| 2 | something could not be read, before any deletion |

## What `prune-folders` deletes

The Windows, IntelliJ and host downloads lie in `porelo-dist-windows`, `porelo-dist-intellij` and `porelo-dist-host`, one
folder per version under `snapshots/`, and nothing else removes one. In `porelo-files` the versions of `porelo-client`
and `porelo-adapters` lie directly below the product, `<product>/<version>/`, snapshots and releases side by side. The
workflow *Prune snapshot packages* runs `prune-folders [--delete]` after `prune-snapshots`, with the same token and the
same dry-run switch.

- **What it reads:** `JF_URL` and `JF_ACCESS_TOKEN`, as `prune-snapshots` does.
- **Which folders:** directly below `snapshots/` of each product - the root, and `porelo-planner/` in the Windows
  repository, each ordered and kept on its own. Only a name that starts with a digit and holds letters, digits and
  `.+~-` is a version; any other (`latest`, say) is never deleted and does not count among the newest three. The
  `releases` channel is never listed.
- **In `porelo-files`** only those two products are ever listed, never the repository as a whole, so `pinned/` and
  `porelo-planner/` stay. A folder counts only when its name says that it is a snapshot, `<version>~snapshot.<number>`
  as the adapters have it or `<version>-snapshot.<number>` as the client does: a release, `snapshots`, `releases` and
  any other name are never deleted and do not count among the newest three.
- **Which go:** the three newest versions as dpkg orders them stay, and so do the three whose youngest file was stored
  last, since an older naming such as `0.5.0-SNAPSHOT.46` sorts above `0.5.0~snapshot.47`; a folder with no file takes no
  place. Every folder a pointer file names stays too. Of
  the others, a folder goes when it holds files and every file was stored more than two days before the run. A folder
  with a younger file, no file or a folder inside it stays, and each is looked at once more right before its delete; a
  folder that answers 404 to its listing fails the repository, or counts as a failed deletion at that second look.
- **Pointer files:** the IntelliJ repository's `snapshots/latest/updatePlugins.xml` names the version an IDE reads. It
  is read as XML without a DTD or an entity and is never deleted or rewritten. The `url` of every `plugin` element,
  relative ones taken from the pointer's own place, must yield a version folder, and at least one of them must be
  listed; every other `snapshots/<name>/` the file mentions is kept too. A pointer that is absent, unreadable or fails
  that stops its repository. In `porelo-files` each product has `snapshots/macos-arm64/latest.json` and
  `snapshots/windows-x64/latest.json`; the `version` each names stays. Both must be readable JSON and name a snapshot
  folder that is listed.
- **A fault stops its repository, not the others;** in `porelo-files` it stops its product alone. A listing that fails,
  a missing `snapshots` or product folder or a file that cannot be dated deletes nothing there, says the service's own
  answer and fails the run.

| Code | When |
|---|---|
| 0 | done |
| 1 | a deletion was refused |
| 2 | a repository could not be read whole, or Artifactory did not answer a delete, which ends that repository's deletes |

## What `check-linkage` reads

The native binaries a package carries, each with `readelf -d -V -W`, against what the packages declare by hand:

```
porelo-release check-linkage --declare libc.so.6=GLIBC:2.34 --declare libz.so.1=ZLIB:1.2.2 \
    --ceiling GLIBC=2.41 apps/app/target/porelo daemon/target/porelod
```

An agent package's call adds `--march x86-64`, or `--march armv8-a` for its arm64 build, to hold its image to the
oldest CPU of that processor as well.

jdeb and the rpm plugin do not read a binary to find what it links against, so the floor is written in the packages
and this holds it to the binaries. Refused, each named:

- **a library a binary needs that no `--declare` names**;
- **a symbol version above the declared floor**: installable, then not startable on a system at the floor;
- **a declared floor above its `--ceiling`**, the oldest system supported, so dropping one is a decision;
- **a CPU feature above the declared baseline (`--march`)**, or no embedded `required by the image: [...]` message;
- **`readelf` output that names no library and is not a static binary's**, a `readelf` that failed.

A statically linked binary, `static-pie` included, needs no shared libraries; with `--march`, its CPU requirements
are still checked.

**`--march x86-64`** allows only `CMOV`, `CX8`, `FXSR`, `MMX`, `SSE` and `SSE2` in the image's first
`required by the image: [...]` message. Every feature outside that set is refused and named with the binary.
Checking only for "no v3" would accept a v2 image that cannot start on a CPU without SSE4.2. The reader scans
in chunks and requires a complete message that names at least one feature and closes its list within 4096
characters. Without `--march`, no CPU check runs.

**`--march armv8-a`** does the same for arm64 and allows only `FP` and `ASIMD`, which every arm64 CPU has. arm64's loader
`ld-linux-aarch64.so.1` counts as declared wherever `libc.so.6` is, since glibc's own package holds it.

Exit 0 confirms the checks passed and names the CPU baseline when given. Exit 1 names every failed check;
an unknown `--march` name is the usage line (exit 2, as for every wrong call) and no binary is read. Exit 2
also means a binary could not be read.

**`--declared-only`** is for a package that derives its dependencies from its binaries, as one built with
`dpkg-shlibdeps` does:

- a library no `--declare` names is left to the package;
- only the declared ones are held to their floor and their ceiling.

The interface's bundle links twenty libraries besides the C library. Naming each by hand would undo the derivation, and
its C library's floor is still the one thing a newer build host can raise unnoticed.

## What `check-package-version` reads

The newest `.deb` and `.rpm` of a name in a directory, with `dpkg-deb -f` and `rpm -qp`:

```
porelo-release check-package-version porelo-build-github 0.4.2-SNAPSHOT 7 target
```

Both must carry the project's version as the packaging promises:

- `0.4.2-SNAPSHOT` built as run 7 is `0.4.2~snapshot.7`, below its release and above the run before;
- a release is its own version;
- the rpm's release is `1`, so the two say the same.

Tests against real `dpkg` and `rpm` hold this order and its agreement with the prune comparator.
The mapping's `~` puts a snapshot below its release in both package managers.

Refused, each named: a deb of another name or version, and an rpm whose name, version or release differs, such as the
timestamp release the rpm plugin gives a snapshot unless told not to.

## What `check-package-notices` reads

The newest `.deb` and `.rpm` of a name in a directory, with `dpkg-deb`, `tar`, `rpm2cpio`, `cpio` and `rpm`:

```
porelo-release check-package-notices porelo-agent-claude target [--own GROUP:ARTIFACT-REGEX] \
    [--require GROUP:ARTIFACT]...
```

It holds, from the packages themselves:

- the rpm lists `/usr/share/licenses/NAME/THIRD-PARTY-NOTICES` among its license files;
- that file has the SHA-256 of the deb's `./usr/share/doc/NAME/THIRD-PARTY-NOTICES`, so a mapping that drops or
  replaces it in one package shows;
- the deb's file has a section for each Maven component of the deb's own bill (`./usr/share/porelo/sbom/NAME.cdx.json`)
  whose `group:name` does not match `--own` (default `org\.fuin\.porelo:.*`, matched as `third-party-notices --own`
  is); a section of a classifier's jar counts for a component the bill names without one, a component the bill names
  with a classifier needs its own section, and a later version's section counts for none;
- the file is UTF-8 text and has a section `GraalVM runtime VERSION`;
- every Maven component of the bill names its group, name and version;
- the bill holds each Maven component `--require` names, so a bill that silently lost a shipped component is refused
  although every section it still asks for is there.

A section's heading is read by the rule `third-party-notices` writes it between, so the two cannot drift apart. Exit 0
when every claim holds, with one `OK` line naming both packages; 1 with one `FAIL` line per problem of both packages,
a bill without a third-party Maven component included; 2 when a package, its bill or a tool is missing or cannot be
read, and for wrong arguments.

## What `third-party-notices` writes

A package with third-party code compiled into a native executable ships the licenses of that code. One file holds
them, written from the jars of the runtime classpath, the build's CycloneDX bill and the JDK the executable is built
with:

```
porelo-release third-party-notices target/classpath.txt target/bom.json "$JAVA_HOME" target/THIRD-PARTY-NOTICES \
    --own 'org\.fuin\.porelo:porelo-planner.*'
```

The classpath is what `dependency:build-classpath -DincludeScope=runtime` writes, after `package`, so the reactor's
modules are jars; `--own` leaves out the project's own modules by `groupId:artifactId`.

### One section per jar

- **Headed by its coordinates**: from the `pom.properties` its file is named after, `<artifact>-<version>.jar` or
  `<artifact>-<version>-<classifier>.jar` with a classifier that begins with a letter and is not `SNAPSHOT`.
- **Otherwise from the bill:** a fat jar, or one Gradle built without, as Spring Boot's, is headed from the bill entry
  that carries its SHA-256.
- **A classifier heads the section too**, as the bill's purl names it, so netty's `linux-x86_64` and `linux-aarch_64`
  jars are two sections, each held to its own hash.

### What a section holds

- **The standard text of every license and exception the jar's bill entry names**, the effective POM's, a parent's
  included.
- **In full, every file of the jar named for a license, notice or copying** (`LICENSE.txt`, `NOTICE`, `LICENSES.txt`,
  `LICENSE-notice.md`, `FastDoubleParser-LICENSE`) and every file under a `license` or `licenses` directory, anywhere
  in the jar. That is where a jar names the licenses of what it embeds, such as jackson-core's FastDoubleParser or
  plexus-utils' Extreme! Lab code.
- **Never read:** a class, a source, a properties file or an image.
- **Expressions:** `A OR B` and `A AND B` give every text named, in any case; `A WITH exception` gives the license and
  the exception. LGPL-3.0-or-later gives the LGPL-3.0 and the GPL-3.0 text, whose permissions it adds to.

### The pinned license texts

- The standard texts are pinned in `porelo-release`, taken unchanged from one tag of the SPDX license list, and
  GPL-3.0-or-later's from gnu.org's `gpl-3.0.txt` and LGPL-3.0's from its `lgpl-3.0.txt`, as `licenses/SOURCE.txt`
  names. A test holds each to its SHA-256.
- A license named exactly `Bouncy Castle Licence` with the URL `https://www.bouncycastle.org/licence.html` reads as
  MIT; any other name or URL is refused as unknown.
- A license the set lacks is added there.

### The runtime and the file

- **The runtime is one more section**: the JDK's own license files and its whole `legal/` directory. Which of its
  modules an image reaches no build output says, and every one is never less than the image needs.
- **A text that stood once is named, not repeated**, and the same input gives the same bytes.
- **Permissions:** the file is readable by everyone where the file system has POSIX permissions, and elsewhere, as on
  Windows, keeps the access its directory gives.
- **Where it ships:** a package ships the file as `/usr/share/doc/<package>/THIRD-PARTY-NOTICES`, named in the Debian
  `copyright` file, and as `%license` in the rpm.

### What it refuses

Refused, each named, and nothing written:

- a jar the bill has no entry for, or one whose SHA-256 differs from the bill's;
- one jar twice on the classpath, or a bill naming one component twice differently;
- a classes directory instead of a jar;
- a jar whose bill entry names no license, a license or an exception the pinned set lacks, or a license by its URL
  alone.

## Release plans

`porelo-release` has no `plan` command: release plans are replaced by the stories, and `porelo-release plan` answers as
an unknown command.

The release module runs on the JVM, with no native image build or FFM check.
