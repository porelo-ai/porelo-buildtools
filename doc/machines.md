# Test machines

Renting a test machine, talking to one, and cleaning up what is left.

In detail: [Test machines in detail](machines-details.md).

## Choose the kind of machine

You want a machine that fits the job. `snapshot`, `acceptance` and `lease` take `--kind <kind>`:

- `amd64`: for one acceptance account, or a lease;
- `amd64-build`: for several accounts, or a native-image build;
- `amd64-snapshot`: to build a boot image, a snapshot.

Without `--kind`, `acceptance` takes `amd64` for one account and `amd64-build` for several, `lease` takes `amd64`, and
`snapshot` takes `amd64-snapshot`. Local VMs and every entry of a local pool (`porelo-machines-pool/1`) serve the first
two kinds; they cannot build a snapshot.

## Give the credentials

You want the command to reach the provider and log in to the machine. Set these in the environment, never as an
argument:

- `PORELO_MACHINES_API`: the provider's API token;
- `PORELO_MACHINES_SSH`: the private key; `--key` takes a key file instead;
- `PORELO_POOL_SSH`: the key for a local pool, which needs no API token.

## Rent a machine from Java

You want a machine for a test, and you want it gone afterwards, whatever happens. **A server that is not destroyed
costs 81 EUR a month**, against 3 cents for the fifteen minutes it is meant to live. So you rent it in a
try-with-resources block:

```java
try (Machines machines = Machines.setup(token, runId);
     Lease lease = machines.acquire(Spec.of("porelo-ci-1", "ubuntu", Kind.AMD64_BUILD, "build", credential))) {
    lease.awaitSsh();
    lease.ssh().run("./mvnw -B verify");
}
```

When the block ends, the server is deleted, whether the test passed or failed.

## Clean up what was left

You want to find and delete servers a killed job left behind:

```
java -jar porelo-machines.jar sweep [--mine | --from <file>] [--now] [--including-in-use]
```

1. Run `sweep` with no option. It lists what would go and deletes nothing.
2. Run it again with `--now` to delete those servers.

Choices:

- `--mine` deletes what this run created, and `--from <file>` what the run a `lease --write` file names: a job
  clearing up after itself.
- `--including-in-use` also deletes servers still within their time.

A server's time comes from `--for <minutes>` on `snapshot`, `acceptance` and `lease`: 60 by default, at most 360.

## The time a leg's tests have

`acceptance` counts `--for <minutes>` from the moment its machine is there. A leg that is not done by then fails, gives
its machine back and says so. The wait for a free machine is not counted: it ends after 60 minutes of its own, with an
error that names the wait. On the host's pool it ends after `--for <minutes>`.

A workflow's `timeout-minutes` starts before the wait, so a step that calls `acceptance` gets the longest wait (60
minutes, on a pool those of `--for`), the minutes of `--for` and some 10 more; its job gets the time of its other steps
on top.
