# Build tools

The build and test tooling every Porelo repository builds and tests with; none of it ships to a person who runs Porelo.

- **Test machines**: rents the machines the acceptance tests run on, and the snapshots they boot from.
- **Release checks**: decides what a release may publish and checks the packages and documents before they go out.
- **Pins**: installs the pinned GraalVM and musl toolchain in a build and moves named pins.

A repository's build or a developer runs one as a Maven plugin's dependency, for example to install the pinned JDK in
a build:

```
./mvnw -B -s settings.xml -N exec:exec@machines -Dmachines.args=jdk
```

or to check that the shared rules and skills are copied byte for byte, with `porelo-release check-shared`.

**How a repository takes them.** `porelo` names the version in its root pom, `porelo.buildtools.version`, and
publishes it in `porelo-bom`, on Maven Central under `org.fuin.porelo`. Every other repository imports `porelo-bom` at
the `porelo` version it builds against, and so takes the build tools that `porelo` release names, without a version
of its own.

**What is in it.** The tools depend on nothing of `porelo`'s: `porelo`'s build runs them, so a dependency the other
way would make the two impossible to release one after the other.

| Artifact | What it does |
|---|---|
| `porelo-machines` | Rents test machines and the snapshots they boot from, runs the acceptance legs on them, and installs the pinned GraalVM and musl toolchain in a build. |
| `porelo-release` | Checks workflows, shared rules, commits, citations, documents, releases and packages, moves named pins and prunes old snapshot packages and old download folders. |
| `porelo-json` | The JSON reader and writer `porelo-release` and `porelo-machines` share, and `porelo`'s `dist/package-check` reads. |

| Repository | Uses |
|---|---|
| `porelo` | the machines its acceptance legs run on, `porelo-json` in its package check, `check-actions` and `check-shared` |
| the agent repositories (`claude`, `pi`, `omp`) | `porelo-machines` for their acceptance legs and the GraalVM; `porelo-release` for the pinned CLI, the bill and the shared rules |
| `frontend` | `porelo-machines` to lease a machine its integration tests reach; `porelo-release` for the shared rules |
| `sluice`, `matrix` | `porelo-machines` for the GraalVM; `porelo-release` for the shared rules |

Each part has a page of its own:

- [What the tools read and write](commands.md): every command in full, what it reads, refuses and writes.
- [Test machines](machines.md): requests by kind, credentials and cleanup.
- [Pinned downloads](pinned-downloads.md), [the form of `downloads.yml`](downloads-yml.md),
  [an agent adapter's fetches](adapter-fetches.md), [publishing](publishing.md) and [the stories library](stories.md).
