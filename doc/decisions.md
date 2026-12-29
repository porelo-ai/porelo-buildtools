# Decisions

The choices the build tools are built on, each with why it holds and, for an accepted risk, the exposure, why it stays
and what would change the answer.

| Subject | What holds | Link |
|---|---|---|
| **Machines** | | |
| A rented machine answers with its own key; a local one with any | a host key made per machine in its `user_data`, pinned by every connection to it; a local virtual machine accepts any key, its caller saying why | [entry](#a-rented-machine-answers-with-its-own-key-a-local-one-with-any) |
| A leg's time counts from its machine | `porelo-machines acceptance` ends a leg `--for <minutes>` after its machine was there; the wait for one ends on its own and is named in the error | [Why](#a-legs-time-counts-from-its-machine) |
| A sweep deletes by expiry, not by age | every server a lease creates is labelled `porelo-expires` from its job's time limit plus 15 minutes; `sweep` deletes only servers past it or without one, `--including-in-use` alone those within it, and `--older-than` is refused | [entry](#a-sweep-deletes-by-expiry-not-by-age) |
| A pool VM goes back to its snapshot after each run | each pool VM holds one run account; given back with `sudo porelo-pool-give-back`, it is reverted to its base snapshot on the host before anyone rents it again | [entry](#a-pool-vm-goes-back-to-its-snapshot-after-each-run) |
| A snapshot is built only from new inputs | a push builds a system's image only when the newest snapshot's `inputs` label, a hash of its pinned recipe, installer and code, differs; a dispatch always builds | [Why](#a-snapshot-is-built-only-from-new-inputs) |
| A Build on `main` takes its legs from a run that proved the same tree | `proven-legs` answers yes only for this repository's own push, dispatch or schedule run, no older than its bound, of the same tree, with every job of a named group green; a tag always runs its own legs | [Why](#a-build-on-main-takes-its-legs-from-a-run-that-proved-the-same-tree) |
| A rented server takes no IPv6 address | every server is created with an IPv4 address and no IPv6 one, so it holds one primary IP and the project's quota of 16 primary IPs allows 16 servers | [Why](#a-rented-server-takes-no-ipv6-address) |
| **Releases** | | |
| A tool takes the newest release that has stood | the newest release at least `porelo.release.min-age` old, even where newer, younger ones exist; prereleases stay out | [Why](#a-tool-takes-the-newest-release-that-has-stood) |

## A rented machine answers with its own key; a local one with any

A rented machine is created with an Ed25519 host key made for it on the runner, its private half in the server's
`user_data` and installed by cloud-init at first boot, the keys the image came with deleted and none generated. Every
`Ssh` to it accepts that key alone, compared on its wire encoding, and refuses any other naming the host and the
SHA-256 fingerprint it showed; `lease --write` records the public half as `hostkey=`, and an agent leg hands it to its
suite as `porelo.acceptance.hostkey`. A local virtual machine has no key anybody made for it: `porelo`'s acceptance
kit accepts whatever it shows, with `HostKey.any` and a reason, and so does `porelo`'s `deploy`. No call gets either by
default.
**The exposure:** whoever can answer at a local machine's address can pose as it, take what a leg or a deploy sends
there, and answer as passed; key authentication cannot be relayed, so it reaches neither the machine nor anything
behind it. **Why it stays:** only the operator uses this host, and answering at that address needs a place on its
libvirt bridge, which is the host itself or a guest on it. **What would change the answer:** a second person on the
host, a local machine reached across a network the operator does not hold alone, or a local machine whose host key is
made the way a rented one's is.

## A leg's time counts from its machine

`porelo-machines acceptance` ends a leg itself once `--for <minutes>` have passed since its machine was there. **Why:**
a workflow step's `timeout-minutes` starts before the machine is asked for, so a long wait for a free one took the
tests' time, and the build server ended the step before anything could say that it was the wait. Only the program knows
when the machine is there. The step's own limit stays as a net above both, so it is the wait's 60 minutes longer. **What
would change the answer:** a build server that lets a step start its limit later.

## A sweep deletes by expiry, not by age

Every server the central setup creates carries `porelo-expires`, the UTC minute its time ends (`20261018T0528Z`): its
creation, plus the time limit the renting command was given (`--for <minutes>`, 60 by default, at most 360), plus 15
minutes. The sweep of everyone's servers deletes a server past that minute and a `porelo=ci` server with no such label;
it keeps one still within its time, whatever its age, and deletes it only with `--including-in-use`. `--older-than` is
gone, and refused with a message saying what replaced it. `--mine` and `--from` delete their own run's servers
whatever the label. **Why:** an age threshold cannot tell a forgotten server from a long test's: an hourly sweep at 60
minutes took the machine of any job that ran longer, and `--older-than 0 --now` deleted every server in use. Only the
job that rents knows how long it may run, so it writes that down where every sweep can read it. GitHub does not hand a
job its `timeout-minutes`, so a workflow whose job runs longer than an hour passes `--for` beside it. The margin covers
the clean-up step after the renting one - the snapshot job gives its 60-minute step 75 minutes - and clocks that
differ; minutes are fine enough against it, and that form is readable in the console without converting. Keeping
`--older-than` beside the label would have been a second rule for the same question, and the one that does the harm.
**What would change the answer:** a provider that ends a server at a time it is given, which would make the label the
provider's own; or jobs whose length cannot be known before they start, which would need a lease that renews its
label while it runs.

## A pool VM goes back to its snapshot after each run

`porelo-machines acceptance --pool` holds one run account of the host's local VM pool per run, and each pool VM holds
one run account. When the run gives it back, or a run that died left it, `porelo-machines` connects as that account and
runs `sudo porelo-pool-give-back`, the one root-owned command the account may run; the VM writes `resetting` and powers
off, and porelo-host's role on the host, outside every job, reverts it to its base snapshot and starts it, which says
`ready` again. A run account installs packages through sudo and is therefore root on its VM; only the revert makes sure
that nothing a run did reaches the next. No key that reaches the host or another VM is in a job, since the builds that
rent from the pool include task branches nobody reviewed. One account per VM costs a small VM for each account the pool
offers, and a revert per run.

The run key reaches a job as a forge Actions secret in `PORELO_POOL_SSH` (or `--key <file>` on a developer's machine),
never as a file in CI, and the pool file holds nothing secret.

## A snapshot is built only from new inputs

What a system's image is made from is one hash, `SnapshotRecipe.inputs(os)`: 16 hex digits of a SHA-256 over the recipe
with every pin filled in, the toolchain's installer and the code that runs them. Each snapshot carries it as its label
`inputs`. On a push, `porelo-machines snapshot --unless-current` asks before anything is rented whether the newest
snapshot of the system carries the same hash, and if so says so and builds none; a dispatch always builds. A diff of
the push said what the push changed, not what the newest snapshot was made from, so a push after a failed snapshot
built nothing, and a moved line that kept its pin's value built again.

## A Build on `main` takes its legs from a run that proved the same tree

A squash merge of a branch that is up to date with `main` gives `main` the tree the branch's run, or an agent's update
run, has just proved on rented machines, so renting them again proves nothing new. `porelo-release proven-legs` takes
a run as proof only when it is this repository's own, with its head here too, started by a push, a dispatch or a
schedule and never by a pull request, of the same tree (or, for a dispatched or scheduled run, carrying the artifact
`porelo-verified-tree-<tree>`, which only the run itself can make), no older than `--max-age`, not the asking run,
and with every job of one named group green. A tag always runs its own legs, and a question that cannot be answered
is no proof, so the legs run then too. Build, unit tests and Publish always run.

## A rented server takes no IPv6 address

The one place that builds the body of every server create (legs, leases, agent legs and the snapshot builds) asks for
an IPv4 address and no IPv6 one. **Why:** the project may hold 16 primary
IPs, and with two per server that capped it at 8 servers while the dedicated vCPUs stood at 20 of 32 (2026-10-18).
Nothing a leg does needs IPv6: the tools read only `public_net.ipv4.ip` and every ssh goes there, and porelo's legs, an
agent leg, a lease and the snapshot builds were green on such servers (2026-10-26). A full primary-IP quota answers
`403 resource_limit_exceeded`, the code the wait loop already retries. **What would change the answer:** a test that
must reach a server over IPv6, or a provider whose quota counts otherwise.

## A tool takes the newest release that has stood

A tool that picks an upstream version takes the newest release at least `porelo.release.min-age` old, even where
newer releases exist that are younger; prereleases stay out, and a release public that long without being withdrawn
counts as standing. Taking only the newest, and waiting while it is too young, never moved a pin for an upstream that
releases several times a day. Where a source lists no history, a pointer or an image tag, the newest is taken once it
is old enough, and none otherwise.

A tool that picks an upstream version with no age given, by `--min-age` or by the pom's
`porelo.release.min-age`, refuses with exit code 1 instead of taking a release the hour it appears; a version named by
hand waits for nothing and needs none. An age below three days is refused with exit code 1 as well, from either
place and for a version named by hand too, since the wait is the reason for the rule; a tool sets the floor, not each
pom.
