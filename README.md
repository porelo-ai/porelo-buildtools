# porelo-buildtools

<img src="doc/images/crazy-chicken.svg" width="350" alt="Crazy chicken - just hatched">

> **Crazy chicken - just hatched.** Interfaces, formats and even the purpose may change any day. Use it only to try ideas, never to build on.

## What it is

The build and test tooling every Porelo repository builds and tests with; none of it ships to a person who runs Porelo.

- **Test machines**: rents the machines the acceptance tests run on, and the snapshots they boot from.
- **Release checks**: decides what a release may publish and checks the packages and documents before they go out.
- **Pins**: installs the pinned GraalVM in a build and moves named pins.

A repository's build runs one as a Maven plugin's dependency, for example to install the pinned JDK:

```
./mvnw -B -s settings.xml -N exec:exec@machines -Dmachines.args=jdk
```

## Installing

The tools are published to Maven Central under `org.fuin.porelo`. `porelo-parent` names their version,
`porelo.buildtools.version`, and manages `porelo-machines` and `porelo-release` at it, so every repository built on
`porelo-parent` takes the build tools at that version, naming only the property where a plugin's dependency needs
one. `porelo-host` and `porelo-ai.github.io`, whose builds stand outside `porelo-parent`, name the same version in
their `build/pom.xml`. `porelo-bom` carries none of the tools: it holds what `porelo` publishes to build against,
which `porelo-adapters` and the agents import.

## Overview

**Documentation: [porelo-ai.github.io/buildtools](https://porelo-ai.github.io/buildtools/)**, one chapter of
[all of Porelo's documentation](https://porelo-ai.github.io).

| Artifact | Directory | What it does |
|---|---|---|
| `porelo-machines` | [`machines/`](machines/README.md) | Rents test machines, builds the snapshots they boot from, runs the acceptance legs on them, and installs the pinned GraalVM in CI. |
| `porelo-release` | [`release/`](release/README.md) | Decides what an agent package may publish without a person, moves named pins, and checks that every workflow step is pinned by commit. |
| Not published | [`repo-checks/`](repo-checks/README.md) | Tests this repository's own workflows, settings, pins, and documents. |
| `porelo-json` | [`json/`](json/README.md) | The JSON reader and writer `porelo-release` and `porelo-machines` share, and `porelo`'s `dist/package-check` reads. |
| `porelo-pinned-rule` | [`pinned-rule/`](pinned-rule/README.md) | The one rule by which a pinned download or an upload is tried again. |

## Building

```
JAVA_HOME=<the pinned GraalVM> ./mvnw -B clean verify
```

JDK 25; the pinned GraalVM is the one CI uses. The tools depend on nothing of porelo's; `porelo-json` is
their own JSON reader, and `porelo-pinned-rule` their one rule for asking again. See [AGENTS.md](AGENTS.md) for the conventions.

[Contributing](CONTRIBUTING.md), and [reporting a vulnerability](SECURITY.md).

## License

GPL-3.0-or-later, see [LICENSE](LICENSE).
