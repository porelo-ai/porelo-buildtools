# Test machines in detail

How requests by kind, credentials, deletion and the sweep work, and what the client holds.

## Requests by kind

Callers request `amd64` for one acceptance account or a lease, `amd64-build` for several accounts or a native-image
build, and `amd64-snapshot` to build a boot image.

- **Who supplies them:** the central setup supplies machines by kind. Local VMs and every entry of a
  `porelo-machines-pool/1` pool meet the first two kinds and refuse snapshot builds because their disks are already
  installed. The pool format has no kind field.
- **Defaults:** `snapshot`, `acceptance` and `lease` accept `--kind <kind>`. Acceptance defaults to `amd64` for one
  account and `amd64-build` for several; lease defaults to `amd64`, and snapshot to `amd64-snapshot`.
- **Several accounts:** the setup chooses build capacity when several accounts share an `amd64` request.
  `Spec.forAccounts` carries that count to the setup.
- **The deprecated `--type`:** the `--type` option and type-based Java overloads remain adapters to these requests,
  retaining the explicit type order as an override. A command refuses both options together.
- **Snapshots:** snapshot provisioning requires `amd64-snapshot` and refuses reusable kinds before acquisition. A
  previous snapshot type option retains its explicit type while requesting the snapshot lifecycle.

## Credentials

- **The variables:** the API token comes from `PORELO_MACHINES_API`, and private key material from
  `PORELO_MACHINES_SSH`; `--key` can supply a key file instead. The local pool uses `PORELO_POOL_SSH` and requires no
  API token.
- **Previous names:** when a current environment variable is missing, empty, or blank, its previous name remains a
  fallback. A nonblank current value wins. Missing credentials name both accepted variables.
- **Never an argument:** `PORELO_MACHINES_API` is read from the environment, never from an argument, because
  `/proc/<pid>/cmdline` is world readable and neither supported distribution mounts `/proc` with `hidepid`.

## Deletion is structural

A server that is not destroyed costs 81 EUR a month, against 3 cents for the fifteen minutes it is meant to live. So
destruction is structural rather than a step at the end:

- **`Lease.close()` deletes**, and it is not conditional on success. The expensive mistake is a server that outlives a
  script which failed on line three, not one that is deleted twice.
- **`sweep` is the net under that**, because a process killed between two statements cannot clean up after itself.
- **Labels:** everything created here is labelled `porelo=ci` plus the run that made it, so the sweep finds it without
  a list of names to keep in step with reality.

## Sweeping

```
java -jar porelo-machines.jar sweep [--mine | --from <file>] [--now] [--including-in-use]
```

### The expiry label

Every server a lease creates is labelled `porelo-expires` with the end of the time it was made for:

- its creation, plus the job's time limit (`--for <minutes>` on `snapshot`, `acceptance` and `lease`, 60 by default,
  at most 360), plus 15 minutes for the clean-up after the step and the clocks;
- the value is the UTC minute as `20261018T0528Z`, since a label value cannot hold an ISO instant's `:`.

### What goes

- **With no option** `sweep` lists what would go and deletes nothing; `--now` deletes it.
- **Deleted:** a server whose `porelo-expires` has passed, and a `porelo=ci` server with no such label, which nobody
  can attribute.
- **Kept:** one still within its time, however old, and the sweep says so with its expiry. Only `--including-in-use`
  deletes those as well.
- **Unreadable label:** a label it cannot read keeps the server and fails the sweep, naming it.
- **`--older-than` is refused:** the expiry decides, not the age
  ([the decision][sweep-decision]).
- **`--mine` and `--from <file>`:** `--mine` deletes what this run created, and `--from <file>` what the run a
  `lease --write` file names, whatever their expiry: a job clearing up after itself does so while its servers are
  still within their time.

## What is here and what is not

Seven endpoints, not a client library: create a server, wait for it, delete it, list what was left behind, and find an
image, a location and a key.

- **Paging is followed to the end** rather than assumed away. The API returns 25 entries a page, and a sweep that
  reads one page finds fewer leaked servers than exist and then reports that it cleaned up.
- **`Ssh` is the other half**, and the acceptance kit's `Machine` is built on it. Connecting, authenticating and
  running a command are the same problem whether the caller is renting the machine or testing on it; the kit adds what
  only a scenario needs.
- **Host keys:** every caller says which host key `Ssh` accepts: the one a rented machine was created with, or any key
  with a reason, for a local virtual machine
  ([the decision](https://github.com/porelo-ai/porelo-buildtools/blob/main/doc/decisions.md)).

## Tests

- `StubApi` stands up a real HTTP server on a real socket, because what is being checked is paging, status codes and
  headers - the layer a mocked client would replace with an assumption.
- The fingerprint is checked against what `ssh-keygen -E md5` says, since the API agrees with that rather than with
  us.

[sweep-decision]: https://github.com/porelo-ai/porelo-buildtools/blob/main/doc/decisions.md#a-sweep-deletes-by-expiry-not-by-age
