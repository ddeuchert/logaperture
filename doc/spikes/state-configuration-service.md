# Spike — State Configuration Service

Status: **in progress.** Question 8 (OpAMP) is answered. Questions 1–7 and 9 are open.

Parent spec: [`doc/logaperture-spec.md`](../logaperture-spec.md) §9.2 (restrictions compose), §9.9
(no outbound connections, to be amended with the SCS spec and code, not by this spike), §9.10 (the
agent's supply chain), §18.6 (container and Kubernetes story).
Related: [`doc/specs/instance-identity.md`](../specs/instance-identity.md) (#260), exec fan-out
([#429](https://github.com/ddeuchert/logaperture/issues/429)), which ships first.
Issue: [#428](https://github.com/ddeuchert/logaperture/issues/428).

This is a spike per [`CONTRIBUTING.md`](../../CONTRIBUTING.md): the deliverable is this findings
document, which feeds a spec in `doc/specs/`. Prototype code is not committed.

## Starting point

Each node's agent opens an outbound connection to a State Configuration Service (SCS). `logctl`
attaches to the SCS locally, and the SCS relays commands to the nodes and holds the fleet's state.
The issue has the full description.

**"State Configuration Service" and "SCS" are working names** (2026-11-30). The component's name is
not decided. The spec must settle it before it appears in anything a user sees or anything that
would be hard to rename, such as a command, an option, a property, an artifact or the protocol.

Decisions S1–S5, agreed on 2026-11-28, are inputs to this spike. In short:

- **S1.** Connecting out is opt-in, to one configured SCS. The agent never listens.
- **S2.** Agents trust the SCS and verify it by a pinned server key over TLS. The command format
  reserves a signature field. Nodes identify themselves with a fleet token (S2.1).
- **S3.** Logger names, levels and counts go through the SCS. Message text needs a capability that
  is off unless granted.
- **S4.** A node starts at its configured levels, never waits for the SCS, and takes the fleet
  state once connected. Fleet state is not cached locally.
- **S5.** One fleet per SCS at first, with a fleet id in registration, every command and every
  reply from the start. Stored state, node credentials and audit records carry it too.

## Questions

Numbered as in the issue, which has the full wording.

| # | Question | State |
|---|---|---|
| 1 | Connecting out from an App Service Environment instance | Open; needs Azure |
| 2 | Connecting out from an AKS pod, including under a NetworkPolicy | Open; needs Azure |
| 3 | `java.net.http` availability; long-poll or WebSocket | Open; image check is local, platform checks need Azure |
| 4 | Full round trip through a minimal SCS to two or more nodes, and its latency | Open; local |
| 5 | TLS with a pinned server key and a fleet token | Open; mechanism is local, App Service settings need Azure |
| 6 | Behaviour when the SCS is unreachable | Open; local |
| 7 | Hosting the SCS, and how an operator reaches it | Open; draft locally, confirm on Azure |
| 8 | OpAMP: adopt the protocol, or borrow its shape? | **Answered: borrow the shape** (agreed 2026-11-30) |
| 9 | Whether the Quarkus extension ([#267](https://github.com/ddeuchert/logaperture/issues/267)) can share the client | Open; code reading |

## Findings

### Question 8. OpAMP: borrow the shape, do not adopt the protocol

OpAMP (Open Agent Management Protocol) is OpenTelemetry's protocol for managing a fleet of agents
from a server. Like the SCS, it has agents connect out to a server, report their status and accept
configuration. This answer comes from reading the spec and the Java client's README and build file.
Nothing was run. Section names below are those in OpAMP's `specification.md`.

#### Why not adopt it

1. **It has no general command and reply.** `ServerToAgentCommand` has one command type,
   `Restart`. Everything `logctl` does beyond that would have to be carried in `CustomMessage`,
   whose fields are `capability`, `type` and opaque `data`. "Custom Messages" is marked
   Development. The protocol defines no request id to match a reply to its command and no
   command deadline, so both would have to go inside our own payload.
2. **So adopting it gains little compatibility.** A general OpAMP server could show our agents'
   status and offer them configuration, but it would not understand our commands without support
   written for them. `logctl` would still need our SCS.
3. **Plain HTTP is slow for an interactive command.** On that transport the server can only answer
   a client's request, and an idle client polls every 30 seconds by default. The interval is
   configurable. OpAMP points to its WebSocket transport when the server needs to reach the agent
   without waiting for a poll. The spec doesn't define a long-poll mode.
4. **It brings dependencies, or an encoder to maintain.** Both transports carry binary protobuf.
   The Java client's `implementation` dependencies are OkHttp, a UUID library and the
   OpenTelemetry API, and its message classes are generated with Wire. That works against §9.10.
   Shading would keep them off the application's classpath (§2) but not out of the agent's supply
   chain. A small hand-written protobuf codec is possible, but point 2 leaves little reason to
   maintain one.
5. **It is not stable yet.** The spec as a whole is Beta, and custom messages and the heartbeat
   capability are Development. The Java client is published as `-alpha`, and its README warns of
   breaking changes without notice. It builds against spec v0.14.0, while the latest is v0.20.0.

The decision doesn't depend on how active the project is, which is covered next.

#### Is the project active?

Yes, though work on the spec by people is slow. Checked on GitHub on 2026-11-30. Commits are counted
on the default branch since 2026-06-01, and bots are identified by author name.

| Repository | Archived | Activity |
|---|---|---|
| [`opamp-spec`](https://github.com/open-telemetry/opamp-spec) | No | v0.20.0 on 2026-08-12. 44 commits, 14 not from bots, the latest of those on 2026-09-29. |
| [`opamp-go`](https://github.com/open-telemetry/opamp-go) | No | v0.25.0 on 2026-09-29. 85 commits, 28 not from bots, the latest two (CI changes) on 2026-11-30. |
| [`opamp-client`](https://github.com/open-telemetry/opentelemetry-java-contrib/tree/main/opamp-client) in `opentelemetry-java-contrib` | No | Several fixes in November, the latest on 2026-11-09. 1.62.1-alpha is on Maven Central. |
| [`opamp-java`](https://github.com/open-telemetry/opamp-java) | **Yes** | Last push 2023-10-23. Not the current Java client, despite its name. |

OpenTelemetry's community page also still lists an OpAMP meeting every other Tuesday.

#### What to borrow

These are proposals for the prototype and the spec to work out.

| From OpAMP | Use in the SCS protocol |
|---|---|
| `instance_uid`: a unique id that should last for the life of the agent process | An id per running agent, for routing. The #260 instance name stays the name people see; it isn't guaranteed to be unique. |
| Capabilities declared by both sides in their first messages; neither uses one the other lacks | The same. A declared capability grants nothing: §9.2 still decides what is allowed. |
| Status reports that leave out unchanged parts; `sequence_num` reveals a gap, and `ReportFullState` asks for everything again | The same, so an SCS that restarts can rebuild its view of the nodes. |
| `config_hash` on the offered configuration; the agent reports back the last hash, a status and any error | The same for fleet state: which version a node last received and whether it was applied. |
| Effective configuration reported separately from the offered one | Report a node's actual levels separately from the fleet state. |
| Heartbeats, every 30 seconds by default; any message counts as one | The same idea. The interval depends on the platforms' idle timeouts (question 3). |
| Reconnect with exponential backoff and jitter; honour the server's retry delay | The same, without the client's errors going through the logging the agent controls (question 6). |
| `agent_disconnect` before a clean shutdown | The same, so a planned stop and a lost node look different. |
| Message size limits on both sides, also applied after decompression | The same, with much lower limits than OpAMP's recommended 64 MiB default. |
| Local restrictions that remote configuration cannot override; remote configuration is opt-in | Already required by §9.2 and S1. |

#### What OpAMP leaves us to add

- **A request id** on every command, repeated in each reply, and **a deadline**, so `logctl` can
  report which nodes did not answer. A missed deadline doesn't prove that a command wasn't
  applied, so the spec must define what happens on a retry.
- **The fleet id** in registration, every command and every reply (S5).
- **A reserved signature field** in the command format (S2).

#### What to leave out

- **Package delivery and updates, and the restart command.** The SCS doesn't need them, and
  installing code remotely would greatly increase what a compromised SCS could do.
- **Connection settings sent by the server.** These can change an agent's OpAMP server or
  credentials, or tell it to send telemetry elsewhere. S1 allows one destination, configured
  explicitly by the operator.

#### What this does not decide

The transport (question 3) and the message encoding stay open. Not adopting OpAMP means protobuf
isn't required; it doesn't select JSON or any other format.

## Not established

- Questions 1–7 and 9.
- **The other prior art named in the issue:** Elastic APM central configuration and Datadog remote
  configuration. Neither design has been reviewed. Datadog's use of signed configuration is worth
  reading before S2's reserved signature field is specified.
- How OpAMP's Java client behaves in practice (size, startup cost, reconnects). It was not run, and
  the decision doesn't depend on it.

## Sources

Read on 2026-11-30:

- OpAMP specification at
  [`a7cdbc9`](https://github.com/open-telemetry/opamp-spec/blob/a7cdbc9d10d77dc4255a7250b635788095ec3477/specification.md)
  (after v0.20.0), and the changelog and README in the same repository.
- Java client README and `build.gradle.kts`, on the default branch, whose latest commit to
  `opamp-client` was
  [`a6646b9`](https://github.com/open-telemetry/opentelemetry-java-contrib/tree/a6646b92df31c64f0f9ff3b03059ae3f717836c8/opamp-client).
- Maven Central metadata for `io.opentelemetry.contrib:opentelemetry-opamp-client`.
- The [OpenTelemetry community README](https://github.com/open-telemetry/community) (meeting
  schedule).
