# An Agent Adapter's Outside Fetches

An agent adapter takes the shared fetch mechanism over from porelo-codex. This page names the files to copy, the lines
each repository fills in itself, and the order of the steps. What each mechanism does is described where it is
defined, beside the shared scripts.

## What is copied unchanged

| File | Held by |
|---|---|
| `.github/actions/porelo-fetch/` | `check-shared`, byte for byte |
| `.github/workflows/packages.yml`, `.github/scripts/package-list.sh` | `check-shared`, byte for byte |
| the two `-Daether.connector.*` lines of `.mvn/jvm.config` | the pattern |

## What each repository fills in

- `packages/ubuntu-24.04.roots`: the packages the Build's tools step needs, one per line; the package job writes
  `packages/ubuntu-24.04.list` from it, as [the user page](pinned-downloads.md#move-the-pinned-packages) says.
- `downloads.yml`: its own hosts and pins, each pin named where it lives: `{definition}` for the agent's archives,
  `{pom}` for pins that are pom properties, the wrapper's properties file for Maven.
- The Build: the tools step (only what the runner lacks), `check-fetches` beside `check-actions`, the conditional
  publisher check, `pinned-mirror` after the upload, and every read of an index under `pinned_retry`.

## Use the shared pinned JDK

Name the action by the commit of its release, with the exact version beside it, and choose its inputs; an agent
adapter takes the published porelo-machines through the root pom's profile `ci-tools`:

```yaml
- uses: porelo-ai/porelo-buildtools/.github/actions/pinned-jdk@<40-digit-commit> # vX.Y.Z
  with:
      bootstrap: ci-tools
      shfmt: 'false'
      snapshot-registry-check: 'true'
```

The action calls `wrapper-dist.sh maven` from its own commit, so the action needs no copy of the folder; a repository
that still holds the `porelo-fetch` folder keeps it whole, since `check-shared` refuses a folder that differs, misses a
file or holds another, whether the call names it or not. Its other inputs are on
[the user page](pinned-downloads.md#use-the-pinned-jdk-in-a-job).

The action exports `PORELO_MAVEN_CACHE_KEY` and `PORELO_MAVEN_CACHE_SINCE`, which the `maven-cache-keep` action reads;
it has no `maven-cache-key` output and writes no `maven-cache-restored` marker. A repository that switches to it
puts `maven-cache-keep` with `job-status: ${{ job.status }}` as the job's last step in place of its `maven-cache-save`.

## Use the shared Artifactory helper

Name the action by the commit of its release, with the exact version beside it. Replace the commit and version
placeholders with the release's forty hexadecimal digits and version:

```yaml
- uses: porelo-ai/porelo-buildtools/.github/actions/artifactory@<40-digit-commit> # vX.Y.Z
- name: Upload a package
  env:
      JF_URL: ${{ vars.JF_URL }}
      JF_ACCESS_TOKEN: ${{ secrets.JF_ACCESS_TOKEN }}
  run: |
      . "$PORELO_ARTIFACTORY"
      art_login
      art_put dist/example.zip packages/example/
```

The action exports `PORELO_ARTIFACTORY` for later steps of the job and exposes the same path as its `script` output.
The helper finds `pinned.sh` inside the pinned action checkout. Keep the token in the step that calls the helper;
the action's path step needs none. The protected `publish` job of `release.yml` accepts only runner commands and
cannot use this action.

The same file is also a command line, for a step that calls one thing and needs no functions:

```yaml
- run: bash "$PORELO_ARTIFACTORY" probe "$URL"
- run: bash "$PORELO_ARTIFACTORY" put dist/example.zip "$JF_URL/artifactory/packages/example/"
  env:
      JF_URL: ${{ vars.JF_URL }}
      JF_ACCESS_TOKEN: ${{ secrets.JF_ACCESS_TOKEN }}
- run: bash "$PORELO_ARTIFACTORY" get "$URL" example.zip
```

`probe` prints 200, 206 or 404 and fails on anything else; `put` makes one attempt and counts only a 2xx; `get` reads
without a token. A caller that wants a retry wraps the whole call in `pinned_retry`.

## Rules the steps keep

- `pinned_retry` is a statement of its own, never part of a condition: a function stops at its first failing command
  only then.
- A read of an index goes to a file and is searched there. In a pipe an early match ends `curl` and is taken for a
  failure.
- `pinned_retry` tries every failure again, a refused token too, for up to 15 minutes. A job's time limit leaves room
  for it.
- The publisher's digest is asked only when a pin moved against the base the commit is built on; otherwise the check
  runs with `--offline`, so the pin's other places are still compared.
- A list is resolved from the distribution's own source alone, with an empty package status.
- A pull request opened without `PORELO_UPDATE_TOKEN` starts no Build by itself; a person closes and reopens it.

## The order

1. Copy the folder, and move every `pinned.sh` source line to it.
2. The pinned `pinned-jdk` and `artifactory` actions, `.mvn/jvm.config`.
3. The package list and the tools step.
4. `downloads.yml`, `check-fetches`, `pinned-mirror`.
5. The conditional publisher check, the update workflow's job.
6. The whole run, then the GitHub part after the push.
