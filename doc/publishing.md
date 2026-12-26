# Publishing to Artifactory

A Publish job uploads with `porelo-release artifactory`, the one helper every repository takes. No repository keeps
a script of its own for it.

In detail: [Publishing in detail](publishing-details.md).

## Upload packages from a Publish job

You want a workflow's Publish job to upload a package. Take the tools through the parent's `ci-tools` profile, at the
version the parent names, and call `artifactory put`:

```yaml
- name: The publishing tools
  run: ./mvnw -B -q -Pci-tools -s settings.xml dependency:build-classpath -Dmdep.outputFile="$RUNNER_TEMP/tools-cp.txt"
- name: Publish
  env:
      JF_URL: ${{ vars.JF_URL }}
      JF_ACCESS_TOKEN: ${{ secrets.JF_ACCESS_TOKEN }}
  run: |
      set -eu
      art() { java -cp "$(cat "$RUNNER_TEMP/tools-cp.txt")" org.fuin.porelo.release.Main artifactory "$@"; }
      art put target/porelo-x.rpm porelo-dist-rpm/snapshots/
      art put target/porelo-x_1.0.0_amd64.deb porelo-dist-deb/pool/main/p/porelo-x/ \
          "deb.distribution=snapshots;deb.component=main;deb.architecture=amd64"
```

- `JF_URL` is the platform's https address, without `/artifactory`.
- `JF_ACCESS_TOKEN` is the token; it stays in the step's environment.
- A job without the pinned GraalVM runs it with the runner's Java, `"$JAVA_HOME_25_X64/bin/java"`.

## The commands

You want to upload a file, call the REST interface, or check the token:

- `artifactory put FILE REPOSITORY/PATH[/] [KEY=VALUE[;KEY=VALUE...]]` uploads the file. A target ending in `/` takes
  the file's own name. A Debian package needs `deb.distribution`, `deb.component` and `deb.architecture`, or it is
  stored and never indexed.
- `artifactory api METHOD /PATH` calls the REST interface under `/artifactory`, a query included, and prints the
  answer.
- `artifactory ping` fails unless Artifactory answers `OK` with the token.
- `artifactory unreleased FILE...` fails when one of the `.deb` files is released already.

## Refuse a version that is released already

You want a release to stop before it replaces a package people have installed. Name the packages of every architecture
in one call, in a step of its own before the token is in reach; it needs `JF_URL` alone, and `dpkg-deb`:

```yaml
- name: Not released already
  env:
      JF_URL: ${{ vars.JF_URL }}
  run: |
      java -cp "$(cat "$RUNNER_TEMP/tools-cp.txt")" org.fuin.porelo.release.Main \
          artifactory unreleased target/porelo-x_1.0.0_amd64.deb target/porelo-x_1.0.0_arm64.deb
```
