# ADR 0004: Railway Sandboxes for production execution

## Context

`DockerSandboxExecutor` needs a Docker daemon, which Railway services cannot
reach. Student code is untrusted and must run isolated, without network access.

On 2026-12-08 we tested Railway Sandboxes from outside Railway, over plain HTTP
and with a project token:

| Check | Result |
|---|---|
| Create a VM with `sandboxCreate` (GraphQL, `Project-Access-Token`) | `RUNNING` in 1.6 s |
| Run a command through `/http/exec` | 0.5 to 1.7 s per call |
| Network in an `ISOLATED` VM | Open to the internet |
| Network under `unshare -n` | Blocked |
| `setpriv` to uid 65534 | Works; `unshare` and `nsenter` are then denied |
| 300 KB through stdin and back through `/logs` | Complete, with an `exit` record |
| `sandboxDestroy` | VM reported as `DESTROYED` seconds later |
| Python | `/usr/bin/python3` is 3.14.4 |

## Decision

Run each submission in its own `ISOLATED` VM, wrapping the command in
`unshare -n` and `setpriv`. Keep Docker for local development and CI, with a
Python 3.14 image so both environments grade alike. Call `/usr/bin/python3`
explicitly, because the `python3` in root's PATH lives under `/root`.

## Consequences

Everything runs on Railway, and `ISOLATED` also keeps student code away from the
database, queue and cache. The network block depends on our wrapper, so a live
test must cover it. Railway's TypeScript SDK is in beta and the GraphQL mutations
may change. If they do, the fallback is a worker on a VPS with the Docker
executor, with no other changes.
