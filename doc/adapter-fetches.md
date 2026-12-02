# An Agent Adapter's Outside Fetches

An agent adapter takes the shared fetch mechanism over from porelo-codex. This page names the files to copy, the lines
each repository fills in itself, and the order of the steps. What each mechanism does is described where it is
defined, beside the shared scripts.

## What is copied unchanged

| File | Held by |
|---|---|
| `.github/actions/porelo-fetch/` | `check-shared`, byte for byte |
| `.github/actions/pinned-jdk/action.yml` | the pattern; it calls `wrapper-dist.sh maven` |
| `.github/scripts/artifactory.sh` | the pattern; its calls run under `pinned_retry --attempt` |
| `.github/scripts/package-list.sh` | the pattern |
| the two `-Daether.connector.*` lines of `.mvn/jvm.config` | the pattern |

## What each repository fills in

- `packages/ubuntu-24.04.list`: the pinned packages the Build's tools step needs, resolved by `package-list.sh` with
  the same package names the update workflow's `packages` job names.
- `downloads.yml`: its own hosts and pins, each pin named where it lives: `{definition}` for the agent's archives,
  `{pom}` for pins that are pom properties, the wrapper's properties file for Maven.
- The Build: the tools step (only what the runner lacks), `check-fetches` beside `check-actions`, the conditional
  publisher check, `pinned-mirror` after the upload, and every read of an index under `pinned_retry`.
- The update workflow: the `packages` job, the only one beside `update` that writes.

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
2. `pinned-jdk`, `.mvn/jvm.config`, `artifactory.sh`.
3. The package list, the tools step; delete `runner-apt`.
4. `downloads.yml`, `check-fetches`, `pinned-mirror`.
5. The conditional publisher check, the update workflow's job.
6. The whole run, then the GitHub part after the push.
