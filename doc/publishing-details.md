# Publishing in detail

What `porelo-release artifactory` sends, refuses and answers.

## The commands

### `artifactory put FILE REPOSITORY/PATH[/] [KEY=VALUE[;KEY=VALUE...]]`

- **Checksums:** it uploads the file, its SHA-1 and SHA-256 with it, so Artifactory refuses bytes that do not match
  them.
- **Target:** a target ending in `/` takes the file's own name.
- **Properties:** the properties are set with the upload. A Debian package needs `deb.distribution`, `deb.component`
  and `deb.architecture`, or it is stored and never indexed.
- **Refused:** a link in place of the file, and a file that changes while it is sent.
- **Characters:** a target holds letters, digits and `._+~@,=-` in its segments. A property `KEY=VALUE` has a key of
  letters, digits and `._-` and a value of letters, digits and `._+~:@,-`. Nothing is escaped or taken apart.

### `artifactory api METHOD /PATH`

- A call to the REST interface under `/artifactory`, a query included. It prints the answer.
- A 404 fails.
- A path with a `.` or `..` segment, escaped or not, is refused, so a call never leaves `/artifactory`.

### `artifactory ping`

Fails unless Artifactory answers `OK` with the token.

### `artifactory unreleased FILE...`

The one rule for "released or not". It reads the name and the architecture of each `.deb` with `dpkg-deb` and looks for
`Filename: pool/main/p/<name>/<file>` in the `releases` index of `porelo-dist-deb` for that architecture, in amd64's
for a package marked `all`.

- **No token:** everybody may read the index, so it needs `JF_URL` alone and sends no token, even where one is set.
- **Released:** each package an index lists is named, and the answer is 1.
- **No package:** a file `dpkg-deb` cannot read, and a package for an architecture other than `amd64`, `arm64` and
  `all`, are refused before any call.
- **No index:** arm64's index comes with the first arm64 release, so a 404 means that nothing of it is released.
  amd64's index is always there and read in every call: a missing or an empty one is a fault, never "not released".

## The token

- `JF_URL` is the platform's https address, without `/artifactory`.
- `JF_ACCESS_TOKEN` comes from the step's environment into the Java process, and goes only into the `Authorization`
  header of calls to that address.
- It never goes on a command line, into a file or into a log.
- A redirect to another host does not carry it.

## Asked again

- What did not answer, or answered a 5xx, is asked again by the rule of
  [pinned downloads](pinned-downloads-details.md#tried-again-by-one-rule): the same pauses, and no attempt later than
  15 minutes after the first. An upload sends the same bytes each time.
- A 4xx fails at once, as do a refused certificate and a file that could not be read.

## Exit codes

| Code | When |
|---|---|
| 0 | done |
| 1 | Artifactory refused, a file is missing or no package, or a package is released already |
| 2 | unanswered within the rule, a releases index that stays unread, stopped from outside, or `JF_URL` or `JF_ACCESS_TOKEN` is missing or not of its form |
