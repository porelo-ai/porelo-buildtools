# The stories library

`porelo-stories` reads and writes the Markdown stories and issues a project kept before its tracker, for a program
that still reads them; no command of `porelo-release` uses it any more.

## Workflows

`stories/workflow.yml` in porelo-project defines the states of stories and issues, their board order, their
closed and measured flags, and their display phases. There is no default workflow. Missing files are refused by
path. A workflow is one YAML document with this shape:

```yaml
states:
  - {name: Idea, closed: false}
  - {name: Implementing, closed: false, measured: true}
  - {name: Finished, closed: true, measured: true}
  - {name: Rejected, closed: true}
phases:
  - {name: Complete, states: [Finished, Rejected]}
  - {name: Working, states: [Implementing]}
  - {name: Early, states: [Idea]}
```

YAML `#` comments are accepted, both on their own lines and after values. `states` is a nonempty list in board
order, earliest first. Each state requires `name` and boolean `closed`; omitted `measured` is false. Phase names and state names are unique within their lists and each is one nonempty line without
surrounding whitespace. Unknown keys, duplicate mapping keys, invalid types, unknown phase members, and a state
repeated within or across phases are refused with file and line. `phases` is a required list in display order. Colors follow phase order using
the existing palette. The stories index and generated issue-source headings use state order. The shared phases are Ideas, Analysis, Estimation, Backlog, Build, and Done, earliest
first. Reading and Reworking belong to Build; Finishing belongs to Done but remains open. The done count uses the
closed flag, rather than the phase name. An index heading or story state absent from the file is refused, naming
the workflow. Reading a handwritten issue index preserves its rows and metadata; it does not rewrite that file.

The project admin places and signs the workflow file once in each repository, as with `project.yml`.
In a Markdown tree each repository kept its own signed copy: `stories/workflow.yml` in porelo-project and
`issues/workflow.yml` elsewhere; the library reads only that local copy and refuses a missing or invalid file. The
stories library validates supplied issue indexes against the stories'
workflow, and its local source validates each checkout against that checkout's own copy. `IssueIndexes.read`
reads an issue index with this workflow. An ATX heading at any level from one to six is a state section when
an issue-table header (`| # | ...`) follows it before the next heading or blank-separated prose, or when its
text names a workflow state. Empty or unknown headings with issue tables are refused with their file, heading
line and workflow path, even if the tables have no issue rows. Tables without a state heading are refused at
the table header. Other headings are prose and are left alone; known states may have empty sections without
tables.

`Workflow.read(Path)` returns the immutable workflow or throws `IOException` for missing, unreadable or invalid
YAML. Its other methods are `states()`, `closed(String)`, `measured(String)`, `rejected(String)`, `phases()`, and `order(String)`;
`Workflow.Phase` exposes `name()` and `states()`. Unknown state queries throw `IllegalArgumentException` naming the
workflow; `order` is zero based. `rejected` identifies Rejected, the one closed state that is not done work.

A new head declares `"$schema": "story-2.json"`. It requires `state` when `issues` is empty and allows it beside
issues. It may name a `size`, one of XS, S, M, L and XL, which whoever estimated the story writes; a head without
it is as valid as before. Legacy heads without `$schema` use story-1. `StoriesIndex.write` upgrades each legacy head by inserting
`  "$schema": "story-2.json",` as the object's first property line and removing the `state` line only when the
story has issues. The other JSON bytes keep their indentation, colon spacing, key order, array layout, nulls,
and escaping; heads already in story-2 retain their bytes. When a legacy stated state differs from computation,
the operation returns one NOTE
naming the story and both states. A subsequent operation on the migrated head has no
legacy state to compare. No tested day is invented during migration.

## Stories library

`org.fuin.porelo:porelo-stories` exposes `org.fuin.porelo.stories.StoriesIndex.check(Path, IssueSource)` and
`write(Path, IssueSource)`. Both return `StoriesIndex.Result` with `faults()`, `written()` and `notes()`; a check writes nothing,
and a write checks every input before changing files. Symlinked story directories, stories and README.md are
refused before any writes. Changed files are published through temporary files in the same directory and atomic
moves; unchanged files are untouched and absent from `written()`. Unreadable inputs or failed writes throw `IOException`.
Invalid project configuration or unknown issue states throw `IllegalArgumentException`.

A program that reads a board without the index takes the index's own readers, so there is no second parser.
`Workflow.read(String text)` reads the text of `workflow.yml` as `Workflow.read(Path)` reads the file, and refuses it
with `IllegalArgumentException` in the same words, the file named `workflow.yml`. `Project.read(String text,
Set<String> ownPrefixes)` reads the text of `project.yml` into a `Project`: `own()`, the project's own repository,
and `repositories()`, every repository it names with its issue prefixes, the own one with the prefixes given, since
`project.yml` names none for it, and `centrals()`, each repository's central address by name in the same order, as
`project.yml` writes it under `central` or a not yet renamed `upstream`; each may be an `https://` or `ssh://` URL or a scp-like `user@host:path`, on any host and under any owner,
the repository's name the last part of its path without `.git`, and any other form is refused naming the key and the
value; `central(String name)` gives one and throws
`IllegalArgumentException` for a name the project does not hold. `Workflow.storyState(String stated, List<String>
issueStates)` is the rule the index gives a story its state by: the stated one (which may be null) without issues,
else the earliest open issue state in board order, else the first issue's state when all are rejected, else the
workflow's first closed state that is not rejected. `Story.read(String text, Workflow workflow)` reads a story's file into a `Story`:
`id()`, `title()`, `state()` (null where a story-2 head leaves it to its issues), `priority()`, `issues()` and
`body()`, the text between the heading and `## Data` with its leading and trailing blank lines dropped and every other
line kept as it stands, indentation included. Both refuse with `IllegalArgumentException` in the words the index
reports its faults with; a story's message is each fault without the file name, joined by `; `. `Project.read` throws
`NullPointerException` for null prefixes. The values are immutable, and their constructors refuse a missing field and
a project whose repositories do not hold its own or whose centrals name other repositories.

`IssueSource.index(String repository)` supplies an issue index as Markdown. `IssueSource.local(Path projectRoot)`
reads only the project's checkout and checkouts beside it, including linked indexes, and fails with the local path
when one is missing. Where an issue file of a directory has a head, it supplies that directory's index as the heads
give it, a file without a head keeping its row, and fails on a head the schema refuses. `IssueHead.read(String,
Workflow)` reads an issue file's head, null without one; `IssuesIndex.write`, `check` and `convert` take an issues
directory and return `IssuesIndex.Result` with `faults()`, `written()` and `notes()`. Callers may supply another source; the library opens no connection. `IssueIndexes.read(String
index, String repository, Workflow workflow)` reads the text into public `IssueIndex` records: number, state, size, title, index path,
source and blocked issue numbers. `location()` supplies the row's original `anchor()`, optional issue-file
link `file()`, one-based `line()`, and the character offset `numberEnd()` after its first-cell number and link.
The original seven-argument constructor remains available for rows constructed without a source location.
Location data is excluded from metadata JSON; prose examples supply no row, anchor or file link. A source can bundle pages by preceding each with
`<!-- porelo-issue-index {"path":"issues/base/README.md","source":"...","length":N} -->` and a newline. Replace `N`
with the integer number of UTF-16 code units in that page after normalizing CRLF to LF. The parser consumes exactly
that body before the next header; there is no unframed text between pages other than LF separators. JSON keys must
be unique and each header must contain exactly one JSON value. Paths must match
`^issues(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)*/README\.md$`, without `.` or `..` segments. A source must reject marker lines
in raw pages before framing; the parser also rejects them inside page bodies, even in code fences. A plain index
without framing cannot contain marker lines. `source` is only descriptive text for diagnostics and is never opened
or used in a link.

The head schemas ship as `org/fuin/porelo/stories/schemas/story-1.json` and `story-2.json`; validation is
hand-written and checked against both schemas in tests. State names are checked against the workflow after the
structural schema check. The only deliberate differences from the reference validator
are refusal of all undeclared properties, including hash-prefixed ones, and whole-value pattern matching that refuses
trailing line terminators. Jackson's reachability metadata ships with the jar.
`./mvnw -B -o -q -s settings.xml -pl stories -am -Pnative verify` builds a test executable with Native Build Tools
0.11.1 and compares every generated story and the index with the JVM, byte for byte; the plugin must be cached first.
The Build workflow enables this profile.
