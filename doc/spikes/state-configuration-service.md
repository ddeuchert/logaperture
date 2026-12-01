# Spike — State Configuration Service

Status: **in progress.** Questions 4 (round trip, measured locally) and 8 (OpAMP) are answered.
Questions 1–3, 5–7 and 9 are open.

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
| 4 | Full round trip through a minimal SCS to two or more nodes, and its latency | **Answered locally: it works** (2026-11-30); network latency needs Azure |
| 5 | TLS with a pinned server key and a fleet token | Open; mechanism is local, App Service settings need Azure |
| 6 | Behaviour when the SCS is unreachable | Open; local |
| 7 | Hosting the SCS, and how an operator reaches it | Open; draft locally, confirm on Azure |
| 8 | OpAMP: adopt the protocol, or borrow its shape? | **Answered: borrow the shape** (agreed 2026-11-30) |
| 9 | Whether the Quarkus extension ([#267](https://github.com/ddeuchert/logaperture/issues/267)) can share the client | Open; code reading |

## Findings

### Question 4. A full round trip works, with `logctl` unchanged

A prototype SCS relayed commands to agents that had connected out to it, over long-poll and over
WebSocket. The agent and `logctl` were the released 1.1.0-alpha.1 build, unmodified. The outbound
client was separate code in each test app that called the agent's MBean in the same JVM. A real
client would be part of the agent. Everything ran on one machine over loopback. See "Harness".

#### `logctl` can talk to a relay without knowing it

`AgentConnection` looks for one MBean, `org.logaperture:type=LevelControl`, and every member of its
interface is an operation. The prototype SCS registered a `DynamicMBean` under that name, with **no
LogAperture class on its class path**. It forwarded each call's operation name, signature and
open-type arguments to one selected node, and returned that node's result.

| Check, for one selected node | Result |
|---|---|
| `status`, `list loggers` (text and `--json`), `list handlers`, `list rules`, `doctor`, `env` | Work. For all but `status`, a `diff` against a direct connection found no differences. `status` was compared by eye and looked the same. |
| `set logger … for 5m --reason`, `add rule drop`, `reset loggers`, over each transport | Work. A direct connection to the node confirmed each change. The rule was stored intact but has no effect on Logback ([`guide/concepts/rules.md`](../../guide/concepts/rules.md)), so its effect was not tested. |
| Invalid filter; trailing wildcard in `set logger` | Same message and exit code (2) as direct. |

This covers **one node at a time**. The existing operations return one node's result, so fan-out
needs an additional surface that returns a row per node, and `logctl` changes to use it and to
select nodes. The prototype used a separate fleet bean and a small test client, with the target
node for `logctl` chosen through that bean. Such shared selection is not safe with several
operators: one could change another's target. The selector must travel with each command.

**Errors need a typed code in the protocol.** `logctl` chooses its exit code from the exception's
class. The relay recreated `IllegalArgumentException` only. From reading the code,
`CapabilityDeniedException` (`logctl`'s "refused" exit code) would reach `logctl` through this relay
as a general failure. This case was not run.

#### Fan-out and identity

- One `setLogger` sent to five nodes (three long-poll, two WebSocket) returned five rows, each with
  its instance name (#260) and unique id. DEBUG output started in all five apps.
- **Instance names are not enough for routing.** Two nodes were deliberately given the same name.
  Selecting one node by that name was refused as ambiguous. Selecting by unique id changed only one
  of them, confirmed with direct connections.
- A node configured with a different fleet id was refused at registration and did not receive the
  fan-out. Commands and replies also carried the fleet id. Their mismatch checks were not
  exercised, and this is a consistency check, not authentication (question 5).

#### "No answer" does not mean "not applied"

One command with a 2-second time limit went to seven nodes, two of them made slow on purpose. The
five normal nodes answered, and both slow nodes were reported as `NO ANSWER`:

| Slow node | Reported | What happened |
|---|---|---|
| Applied the change, then replied 4 s later | `NO ANSWER` | **Applied** |
| Waited 4 s before starting | `NO ANSWER` | **Not applied**: the agent saw that the time limit had passed and did not run it |

The spec should therefore:

- call this outcome **unknown**, not failed, and offer a way to check it;
- have the agent refuse to start an expired command. The prototype's limit counts from when the node
  receives the command, so clocks need not agree, but time in transit isn't counted. The SCS also
  drops an expired command that it has not yet delivered (written, but not exercised);
- define what happens when a command is retried. Agents could remember recent request ids so that a
  repeat is not applied twice. The prototype does not do this.

**Lost nodes.** After `kill -9`, the WebSocket node was removed because its connection closed. The
long-poll node was still listed, and a command to it ended in `NO ANSWER` after the full 2 seconds.
The prototype had no expiry for long-poll nodes. Both transports need heartbeats, because an open
socket does not prove that a node is reachable.

#### Latency

Measured inside the SCS, from sending a command until every target had replied. It excludes
`logctl` and its connection to the SCS. The operation was `environmentReport`, with
`sun.net.httpserver.nodelay=true`. There were three rounds of 3,000 calls per case, each after
1,000 warm-up calls. Cells show the range across rounds, in milliseconds. No call failed.

| Transport | 1 node, p50 | 1 node, p99 | 3 nodes, p50 | 3 nodes, p99 |
|---|---|---|---|---|
| Long-poll | 0.51–1.05 | 1.08–3.39 | 0.83–2.09 | 3.63–6.77 |
| WebSocket | 0.19–0.61 | 0.46–1.08 | 0.41–0.82 | 1.44–3.51 |

Times fell from round to round, so the JVMs were still warming up. Long-poll always ran before
WebSocket in each pair, which may favour WebSocket. Read these as orders of magnitude, not as a
precise comparison. They describe warm JVMs: the first fan-out after start-up took 77–260 ms per
node, 51–99 ms of it running the command on the node.

| Further check | Long-poll | WebSocket |
|---|---|---|
| Proxy adding 20 ms each way, commands back to back, p50 (200 calls) | 43.3 ms | 42.7 ms |
| The same, with a 100 ms pause between commands, p50 (100 calls) | 43.3 ms | 42.5 ms |
| `logctl status` through the relay, median wall clock (20 runs) | 419 ms | 424.5 ms |

A direct `logctl status` to the WebSocket node had a median of 411 ms. The runs overlap (397–444 ms
direct, 401–492 ms relayed), so **`logctl`'s own start-up and attach time dominates, and the relay
adds little** on one machine.

With the delay proxy, both transports took about one network round trip. Long-poll needed no extra
round trip, even back to back, because the node opens its next poll before it runs the command. That
was with one command at a time. Each poll carries one command, so overlapping commands could wait
for another poll. That case was not measured.

**A trap in the JDK's HTTP server.** With its default, `sun.net.httpserver.nodelay=false`, long-poll
to one node had a p50 of **41.0–41.5 ms** (two rounds), against 0.5–1.0 ms with it set to `true`.
WebSocket, on its own sockets with `TCP_NODELAY` set, showed no such increase (0.30–0.61 ms, two
rounds). This is consistent with Nagle's algorithm meeting delayed acknowledgements, but no packets
were captured to confirm it. The run with `false` was stopped early once the pattern was clear, so
its other cases are incomplete. An SCS built on `jdk.httpserver` must set the property before the
server classes load.

#### What this means for the transport (question 3)

**Latency doesn't rule out either transport.** What will decide it is how each survives the
platforms' proxies and idle timeouts, and what it costs to build:

- **On the agent side,** `java.net.http` provides both clients, where the module is present.
- **On the SCS side,** the JDK has an HTTP server (`jdk.httpserver`) but no WebSocket server. The
  prototype's WebSocket server was hand-written and minimal, not fit for production. A real one
  means either maintaining a complete one or adding a dependency to the SCS. A dependency there
  would not be in the agent, but it would still be part of what we ship.

#### Side check: `java.net.http` did not start `java.util.logging`

Starting `java.util.logging` too early can break an application's log manager setup (#279). On
Temurin 17.0.20, 21.0.12 and 25.0.4, class-load logging showed **no `java.util.logging` class
loaded** for a successful HTTP request, a refused HTTP connection or a refused WebSocket
connection. A control that called `Logger.getLogger` did load `LogManager`, so the check can detect
it. It did not cover TLS, a successful WebSocket connection, the `jdk.httpclient.HttpClient.log`
property, or the client running inside WildFly or Quarkus.

#### Other findings for the spec

- **The audit trail does not name the operator.** On the node, a relayed change is recorded with
  `principal=` the node's own `user.name` and `source=jmx`. A direct change also records the JVM's
  account, but there the OS limits who can attach (§9.8). With the SCS, the operator's account is
  known, at best, on the SCS host. The spec must decide how that identity is established, recorded
  and passed on, and that a node treats it as a claim by the trusted SCS (S2). Each audit record
  also needs the fleet id (S5), and the request id would link the SCS and node records.
- **Do not use Java serialization as the message encoding.** The prototype used it, behind an
  `ObjectInputFilter`, only to avoid choosing an encoding. Deserializing Java objects from the
  network is an unnecessary risk inside an application's JVM. The real encoding must be plain data
  covering the MXBean's open types, with a fixed list of allowed operations. The prototype node ran
  whatever operation name it was sent.
- **Policy still applies on the node.** Relayed calls go through the same MBean operations as
  `logctl`'s do today, so they reach the same policy checks (§9.2). S3's limit on message text is
  not enforced by that and needs its own check.

### Question 8. OpAMP: borrow the shape, do not adopt the protocol

OpAMP (Open Agent Management Protocol) is OpenTelemetry's protocol for managing a fleet of agents
from a server. Like the SCS, it has agents connect out to a server, report their status and accept
configuration. This answer comes from reading the spec and the Java client's README and build file.
No OpAMP code was run. Section names below are those in OpAMP's `specification.md`.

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

- Questions 1–3, 5–7 and 9.
- **From question 4:** real network latency, proxies and idle timeouts; TLS or tokens (question 5);
  agents reconnecting or the SCS restarting (question 6); a network partition, as opposed to a
  killed process; fan-out to more than seven nodes; several operators or commands at once; WildFly, Quarkus
  and Log4j 2 nodes; Windows; the prototype on any JDK but 21; a result of realistic size (the test
  app has very few loggers); relaying a policy refusal.
- **The other prior art named in the issue:** Elastic APM central configuration and Datadog remote
  configuration. Neither design has been reviewed. Datadog's use of signed configuration is worth
  reading before S2's reserved signature field is specified.
- How OpAMP's Java client behaves in practice (size, startup cost, reconnects). It was not run, and
  the decision doesn't depend on it.

## Harness

Question 4 used about 360 lines of throwaway Java and a small Python delay proxy, run in a scratch
directory. They are not committed.

- One machine: AMD Ryzen 5 3400G (8 threads), Fedora, kernel 7.3.6, Temurin 21.0.12. It was not
  isolated or pinned, so these are not benchmark-grade numbers.
- **SCS:** one JVM with a long-poll endpoint on `jdk.httpserver`, a minimal RFC 6455 WebSocket
  server, the relay bean and the fleet bean. It listened on `127.0.0.1` only, without TLS or
  authentication.
- **Nodes:** small Logback 1.5.12 apps, each with the 1.1.0-alpha.1 agent and the prototype client,
  which used `java.net.http` over HTTP/1.1. `KUBERNETES_SERVICE_HOST` and `HOSTNAME` were set so
  that the real #260 code named them. Each JVM had its own `user.home`.
- **Up to seven registered nodes** for the behaviour checks, plus one that was refused. The latency
  runs had ten, with one or three targeted at a time.

## Sources

For question 8, read on 2026-11-30:

- OpAMP specification at
  [`a7cdbc9`](https://github.com/open-telemetry/opamp-spec/blob/a7cdbc9d10d77dc4255a7250b635788095ec3477/specification.md)
  (after v0.20.0), and the changelog and README in the same repository.
- Java client README and `build.gradle.kts`, on the default branch, whose latest commit to
  `opamp-client` was
  [`a6646b9`](https://github.com/open-telemetry/opentelemetry-java-contrib/tree/a6646b92df31c64f0f9ff3b03059ae3f717836c8/opamp-client).
- Maven Central metadata for `io.opentelemetry.contrib:opentelemetry-opamp-client`.
- The [OpenTelemetry community README](https://github.com/open-telemetry/community) (meeting
  schedule).
