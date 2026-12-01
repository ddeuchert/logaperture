# Spike — State Configuration Service

Status: **in progress.** Questions 4 (round trip), 5 (TLS and token) and 6 (SCS unreachable) are
answered as far as one machine allows. Question 8 (OpAMP) is answered, and question 9 (sharing the
client with the Quarkus extension) is answered from the code. Question 3 is partly answered: the
images are checked, the platforms are not. Questions 1, 2 and 7 are open.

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
| 3 | `java.net.http` availability; long-poll or WebSocket | **Partly answered** (2026-11-30): the module is in all nine images checked; long-poll chosen provisionally; timeouts and proxies need Azure |
| 4 | Full round trip through a minimal SCS to two or more nodes, and its latency | **Answered locally: it works** (2026-11-30); network latency needs Azure |
| 5 | TLS with a pinned server key and a fleet token | **Mechanism answered locally: it works** (2026-11-30); Kubernetes secrets and App Service settings not tested |
| 6 | Behaviour when the SCS is unreachable | **Answered locally** (2026-11-30), except taking the fleet state on reconnect (S4) |
| 7 | Hosting the SCS, and how an operator reaches it | Open; draft locally, confirm on Azure |
| 8 | OpAMP: adopt the protocol, or borrow its shape? | **Answered: borrow the shape** (agreed 2026-11-30) |
| 9 | Whether the Quarkus extension ([#267](https://github.com/ddeuchert/logaperture/issues/267)) can share the client | **Answered from the code: yes** (2026-11-30); not run inside Quarkus |

## Findings

### Question 3. `java.net.http` is in the images checked; long-poll is the provisional choice

#### The module is there

Quarkus's source (3.33.4 and 4.0.1) shows two sources of a default JVM image:

- **The Jib container-image extension** uses `ContainerImages.getDefaultJvmImage`. In 3.33.4 that is
  `ubi9/openjdk-{17,21,25}-runtime:1.24`, and in 4.0.1 `ubi10/openjdk-{21,25}-runtime:1.24`.
- **A generated project's `Dockerfile.jvm`** falls back to `ubi8/openjdk-<version>:1.23` in both
  versions. The template lets other data override that. The resolved value was not checked.

The Microsoft images are an App Service Java image, `azure-app-service/java:21.0.13.1-r261118`, and
the distroless image of Microsoft's OpenJDK build. The registry does not say which tag App Service
runs for an app, so check the real one. All nine were pulled on 2026-11-30 and run as containers
with **no network**. The probe listed the modules, then made an HTTPS request over loopback with a
pinned elliptic-curve key, as in question 5.

| Image | JDK | `java.net.http` | `jdk.httpserver` | Pinned HTTPS (TLS 1.3) |
|---|---|---|---|---|
| `ubi8/openjdk-17:1.23` | 17.0.21.1 | Yes | Yes | Works |
| `ubi8/openjdk-21:1.23` | 21.0.13.1 | Yes | Yes | Works |
| `ubi9/openjdk-17-runtime:1.24` | 17.0.21.1 | Yes | Yes | Works |
| `ubi9/openjdk-21-runtime:1.24` | 21.0.13.1 | Yes | Yes | Works |
| `ubi9/openjdk-25-runtime:1.24` | 25.0.5.1 | Yes | Yes | Works, without a `jdk.crypto.ec` module |
| `ubi10/openjdk-21-runtime:1.24` | 21.0.13.1 | Yes | Yes | Works |
| `ubi10/openjdk-25-runtime:1.24` | 25.0.5.1 | Yes | Yes | Works, without a `jdk.crypto.ec` module |
| `azure-app-service/java:21.0.13.1-r261118` | 21.0.13.1 | Yes | Yes | Works |
| `openjdk/jdk:21-distroless` (Microsoft) | 21.0.13.1 | Yes | Yes | Works |

The `ubi*` images are from `registry.access.redhat.com`, and the last two from
`mcr.microsoft.com`. `java.management`, `jdk.management.agent` and `jdk.attach` were in all nine.
Creating a WebSocket builder also worked in each, but no WebSocket connection was made. As a
control, running the probe on this machine's JDK with
`--limit-modules java.base,java.management` reported the module missing and failed with
`NoClassDefFoundError`.

**A runtime can still lack it.** A custom `jlink` runtime includes only the modules it was built
with, and an application started as a module might not load this one (neither was tested). The agent
should check for it before loading any client code. If it is missing, the agent should say so once,
let `doctor` report it, and otherwise work normally.

#### What Azure's documentation says about timeouts

Read on 2026-11-30. Links are under "Sources".

- **App Service requests:** an app that doesn't respond in time causes a timeout at about **240
  seconds on Linux and 230 on Windows**. The page attributes this to Azure Load Balancer's default
  four-minute idle timeout. It mentions neither WebSockets nor App Service Environments.
- **Azure Load Balancer:** the default TCP idle timeout is four minutes, and by default it **drops
  idle flows silently**. TCP resets can be turned on per rule. Load-balancer rules allow 4–100
  minutes and outbound rules 4–120. The page recommends application-layer keepalives "when the
  connection is proxied somewhere in the path". Whether a load balancer is in our path, and how it
  is set up, depends on the environment.
- **App Service "Web sockets" setting:** the page doesn't say whether it applies to Linux or what
  its default is.
- **Always On:** it is off by default, and an app with no **incoming** requests for 20 minutes is
  then unloaded. Presumably an agent's outgoing polls don't count, so an idle app could be unloaded
  and its node would disappear. If the SCS runs as an App Service app (question 7), the nodes' polls
  are incoming requests to it.

Nothing was found for AKS ingress. Search results also included Q&A answers about a WebSocket idle
setting. They are not official reference documentation and are not relied on here.

For either transport:

- **Use heartbeats in the protocol.** A silently dropped connection looks like the frozen server in
  question 6: only a time limit of our own reveals it.
- **Keep each long-poll well under the limit.** About 25–30 seconds is a reasonable starting point,
  and it should be configurable.

#### Long-poll or WebSocket

**Provisional decision (2026-11-30): start with long-poll.** The Azure checks could still change it.

| | Long-poll | WebSocket |
|---|---|---|
| Latency, one command at a time (question 4) | About one network round trip | About the same |
| Server without dependencies | Yes: the JDK's `jdk.httpserver` | No: a full server must be written and maintained, or added as a dependency |
| Revoked token (question 5) | Refused from the next request | The server must track and close open connections |
| Platform timeouts | Each request can finish well inside the limit | One connection must stay open through every proxy; no official limit found |
| Costs | One command per poll in the prototype, so overlapping commands may wait; each waiting poll holds a thread on `jdk.httpserver` | Heartbeats and reconnects on a long-lived connection |

The long-poll costs look manageable: one response could carry several commands, and an SCS on JDK 21
or later could use virtual threads. Neither was tried. Keeping the messages independent of the
transport would let WebSocket be added later if the Azure checks call for it. An SCS on
`jdk.httpserver` needs `nodelay` set (question 4).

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

### Question 5. A pinned server key and a fleet token work with the JDK alone

The question 4 prototype, with TLS on both transports. The client used a custom
`X509ExtendedTrustManager`, passed to `java.net.http` in an `SSLContext`. It accepts a server only
if the SHA-256 of its public key (SubjectPublicKeyInfo) is in a configured list. The token went in
an `Authorization: Bearer` header, on every long-poll request and on the WebSocket handshake. The
server compared tokens in constant time. Neither side needed a library beyond the JDK. Each case
was run once.

| Case | Transports | Result |
|---|---|---|
| Right key and token; certificate name (`proto.invalid`) doesn't match the address | Both | Connects. A fan-out reached both nodes. `logctl`, unchanged, read the WebSocket node's status through the relay. |
| Server with a different key | Both | Handshake refused by the client. **No request reached the server's HTTP or WebSocket code, so the token was not sent.** |
| Wrong token | Both | 401. After the node's token file was corrected, it connected on a later attempt **without a restart**. |
| Nodes pin two keys; the server restarts with the second | Both | Both reconnect. |
| Same key in a renewed, already expired certificate | Long-poll | Connects. |
| Token removed from the server while nodes are connected | Both | Long-poll is refused within about 4 s. **The open WebSocket keeps working and accepted a new command.** |

For the spec:

- **Pin the public key, not the certificate, and allow more than one pin.** Renewing a certificate
  with the same key then needs no change on the nodes. To change keys, first give every node both
  pins, then move the server.
- **The pin replaces the CA, host name and expiry checks.** The prototype makes none of those
  checks. Expiry therefore cannot retire a lost key: its pin must be removed from every node. The
  spec should state this choice.
- **Revoking a token must also close connections that used it.** A WebSocket is authenticated only
  at its handshake. The server needs to link each connection to its token and close it when that
  token is revoked.
- **Read the token from a file, again at each connection attempt.** That is what allowed the fix
  without a restart. Let the server accept two tokens during a change. Its file format allows that,
  but a run with two tokens at once was not done. A process's environment variables cannot be
  changed from outside, so a new token supplied that way needs a restart.
- **Never accept the token as an agent argument or `-D` property.** On the Linux test machine
  `/proc/<pid>/cmdline` was readable by every user (mode 444), and `/proc/<pid>/environ` only by its
  owner (mode 400). With the token in a file, it was not on the node's command line or in any
  prototype log. App Service settings reach an app as environment variables, so that source is
  still needed.
- **A fleet token proves membership, not which node is calling** (S2.1). From reading the prototype:
  a token holder can register any id, and one that knows another node's id can poll or reply as that
  node over long-poll. A random secret issued at registration and tied to the id would protect an
  existing session. It wouldn't stop a token holder from joining as a new node under a chosen name.
  That needs an identity per node, such as the client certificates S2.1 leaves for later.

**TLS did not start `java.util.logging` either.** This repeats question 4's side check with HTTPS.
On Temurin 17.0.20, 21.0.12 and 25.0.4, no `java.util.logging` class loaded for an accepted or a
refused handshake. The JDK's security event helper (`jdk.internal.event.EventHelper`) did load. The
limits are the same, except that TLS is now covered: a successful WebSocket connection, and a client
inside WildFly or Quarkus, were not checked.

### Question 6. With the SCS unreachable, nodes carry on and reconnect

The client was now a second `-javaagent`, so its effect on start-up could be measured. It works on
daemon threads and waits for LogAperture's `logaperture.version` marker before it touches JMX. It
retries after a random delay of up to 250 ms, doubling to a cap of 4 s. A refused token or key adds
half the cap (2 s). The long-poll hold and the WebSocket heartbeat were both 3 s. These times are
short to keep the tests quick and are not proposals.

**Start-up does not wait.** Time from JVM start to `main()`, 10 interleaved runs each, with the
LogAperture agent always loaded:

| Client | Median | Range |
|---|---|---|
| None | 1003 ms | 981–1037 ms |
| Port refuses connections (long-poll) | 1034 ms | 991–1061 ms |
| Server frozen: the port is open but nothing answers (long-poll) | 1028 ms | 997–1063 ms |
| The same (WebSocket) | 1020 ms | 988–1059 ms |

The client's medians were 17–31 ms higher, with overlapping ranges. A frozen server did not slow
start-up compared with a refused connection, where a blocking client would have waited for its
5-second timeout. Every JVM also exited normally when `main()` returned. Host name lookups were not
tested, because every address was an IP address.

| Case | Result |
|---|---|
| Six nodes start before the server | All six connected 0.3–3.2 s after it was ready. |
| Server killed with `kill -9`, back about 18 s later | All six reconnected 1.1–2.9 s after it was ready, with the same ids. |
| Server frozen for 15 s (`SIGSTOP`) | Long-poll noticed after about 4 s and WebSocket after about 8 s, less than its limit of three missed heartbeats (9 s) because some of that time had passed before the freeze. Both were back within 50 ms of the server resuming, and a fan-out then reached both. |
| Nodes frozen for 13 s | The server dropped both after about 9 s. Both registered again within 0.2 s of resuming. |
| A `for 12s` override, with the server killed just after it was set | **It was still reverted.** Both nodes reverted it within 15 ms of a node with no client. The revert came about 15 s after the stated expiry, because the agent checks for expired overrides every 30 s. |

The random delays spread out the reconnections, but six nodes don't show how a large fleet behaves.
The fast return after the freeze was partly luck: a retry can be up to one delay away.

**Nothing looped through logging.** For about 11 s the client retried against a refused port, with
the cap lowered to 200 ms, Logback at `TRACE` and `java.util.logging` at `ALL`:

| Run | Connection attempts (last sample, at about 10 s) | HTTP client or TLS log lines |
|---|---|---|
| No client | – | 0 |
| Long-poll / WebSocket | 101 / 87 | **0 / 0** |
| The same, with `-Djdk.httpclient.HttpClient.log=all` | 91 / 95 | 2,906 / 3,081 |

- The client writes directly to stderr, and only when its state changes: one line in each run
  despite about 90–100 attempts. The thread count stayed at 13 in the first and last samples.
- **Turning on the JDK's HTTP client logging sends its output to the application's logging.** Total
  log output rose from 335 lines to more than 13,000. It did not loop, since logging doesn't cause
  more connection attempts. The property applies to the whole JVM, so an operator debugging the
  application's own HTTP calls would get the agent's too. The spec should document this, or
  `doctor` could report it. Avoiding it would take a client other than `java.net.http`.
- With the property set, the HTTP client does use `java.util.logging`, so the start-up checks in
  questions 4 and 5 don't cover that case. The client must not connect before the application's
  logging is ready.

For the spec:

- **Both sides need their own time limits.** An open connection is not proof of life: the frozen
  server's sockets stayed open. Clients also need a limit on each request, send and connection
  attempt.
- **Dropping a node must also close its connection.** From reading the prototype: it removes the
  node from its list but leaves the WebSocket open, and a later heartbeat doesn't add the node back.
  If the client had not noticed the break, it would think it was connected while the server ignored
  it. In the test, both sides noticed, so this did not happen.
- **Keep retrying after a refused token or key, but more slowly.** Stopping would mean restarting
  every node after a mistake is fixed.
- **Say how long an outage can hide changes.** Nodes keep their overrides while disconnected, and
  timed overrides still revert. `logctl` on the node still works. Changes made meanwhile must be
  reconciled with the fleet state on reconnect. The prototype has no fleet state, so this part of S4
  was not tested.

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

### Question 9. The agent and the Quarkus extension can share one client

From reading the code, plus a small test of stopping a client. The client was not built into
LogAperture or run inside Quarkus.

**Both routes already meet in one place.** The agent and the extension publish the control surface
through `EngineStartup` in `logaperture-startup`, which registers the MBean and then sets the
`logaperture.version` marker. A client started after that point would:

- work the same for both routes;
- start only after publication, including when `--wait-for-log-manager` delays it on the agent
  (#279). The extension publishes after Quarkus has set up logging;
- run only once per JVM, because `logaperture.delivery` lets only one route own it. If both are
  present at start-up, the agent wins.

The surface can also be published before any logging context exists
([`surface-on-bind-failure.md`](../specs/surface-on-bind-failure.md)). The client must treat that as
"connected, no logging context yet", and must not assume that commands will work.

**Proposed shape:**

- **A module of its own,** used by `logaperture-startup`, with no dependency on the agent or Quarkus.
  The build already stops `core` and `startup` from depending on the agent, and the new module
  should have the same rule. `core` should not depend on the new module either, so an embedder of
  the engine doesn't get network code. The extension shades engine modules into its jar and lists
  them as `optional` dependencies, so its packaging must include the new one. The module's name must
  not contain "SCS" (a working name).
- **Settings passed in as an object.** The agent fills it from its arguments and properties, and the
  extension from `quarkus.logaperture.*`. **The token must not follow the extension's usual path:**
  `applyAsSystemProperties` copies settings into `-Dlogaperture.*` system properties, which other
  code in the JVM and anyone allowed to attach can read. Pass the token file's path, or give the
  value directly to the client.
- **Commands go through the same control surface as `logctl`'s,** so they reach the same policy
  checks. **Naming the operator needs a change in the shared engine.** Today the principal and
  `source=jmx` are fixed when services are created, so one call cannot carry its own. The audit
  finding in question 4 therefore needs a per-call identity, for both routes.

**The extension also has to stop the client.** Quarkus dev mode runs the extension's stop and start
on each reload in one JVM, whereas the agent normally runs until the JVM exits. The client should be
stopped **first**, before `withdrawControlSurface`, so that no command arrives while the engine is
shutting down. Like the other steps, a failure must not prevent the rest. The goodbye message to the
SCS needs a short time limit, so shutdown never waits on the network.

**It can be stopped cleanly on JDK 17**, where `HttpClient` has no `close()` or `shutdownNow()`
(JDK 21 has both). The test loaded a client in a new class loader five times, each with a long-poll
request waiting, over plain HTTP:

| JDK | Left running: loaders freed, threads, open connections (after 15 s) | Stopped: the same (after 2 s) |
|---|---|---|
| 17 | 0 of 5, 24, 5 | 5 of 5, 0, 0 |
| 21 | 0 of 5, 23, 5 | 5 of 5, 0, 0 |
| 25 | 0 of 5, 24, 5 | 5 of 5, 0, 0 |

Stopping it means: signal and interrupt its thread, cancel the waiting request, shut down its
executor, and drop the reference to the `HttpClient`. All connections had closed by the first check
after the fifth reload. 5–7 client threads remained then, and were gone within 2 seconds with
garbage collection requested. The client must supply its own executor, use daemon threads, and not
keep the application's class loader as its threads' context class loader. The test set it to `null`.
If it isn't stopped, **every reload leaks threads, a connection and a class loader**, and a real
client could keep answering commands for an engine that has stopped.

**Decided (2026-11-30): in Quarkus dev and test mode the client stays off unless it is turned on
explicitly for that mode.** A developer's machine must not join a real fleet just because it shares
the application's configuration. The spec chooses the setting.

For the spec to settle:

- Whether a reload keeps the node's id. If each start creates a new one, the goodbye message keeps
  the old one from lingering until it expires.

Native image is not a factor, because the extension doesn't support it.

## Not established

- Questions 1, 2 and 7.
- **From question 3:** real timeouts and proxies in an App Service Environment and on AKS, including
  WebSocket idle limits; the image App Service runs for the real app; the app's actual image if it
  is not one of those tested; custom `jlink` runtimes and applications started as modules; a
  WebSocket connection in the images; several commands in one poll; many waiting polls.
- **From question 9:** the client inside a real Quarkus application, in production or through a
  dev-mode reload; stopping it over TLS or WebSocket, or in the middle of a command; packaging.
- **From question 4:** real network latency, proxies and idle timeouts; fan-out to more than seven
  nodes; several operators or commands at once; WildFly, Quarkus and Log4j 2 nodes; Windows; the
  prototype on any JDK but 21; a result of realistic size (the test app has very few loggers);
  relaying a policy refusal.
- **From question 5:** tokens from a real Kubernetes secret or App Service setting; a proxy that
  ends TLS, which would present its own key and so fail the pin (reasoned, not run); client
  certificates; signed commands (S2); latency over TLS; two tokens accepted at once.
- **From question 6:** taking or reconciling the fleet state (S4); a network partition, including
  one that blocks only one direction; slow or failing DNS; a large fleet reconnecting at once; an
  outage longer than about 20 s; a command in flight when the connection drops; the client inside
  WildFly or Quarkus.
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

Question 3 used a single-class probe, compiled for Java 17 and mounted read-only into each image
with Podman 6.2.1 and `--network none`. Question 9 used a small client and harness on Temurin
17.0.20, 21.0.12 and 25.0.4. Manifest digests of the images, in the order of the table in question 3
(first 12 hex digits): `a891115ec40d`, `72cab60d310a`, `7e54d9a7aba1`, `d79bcd0b2c52`,
`5d4dfb7d58e0`, `f6bbd27d73c4`, `3f1186e2a371`, `f5f06473969f`, `725846831f2a`.

Questions 5 and 6 reused question 4's setup. The relay and nodes ran on Temurin 21.0.12, with the client as
a second `-javaagent`. Only the `java.util.logging` checks also used JDK 17 and 25. Keys and tokens
were generated for the test and used only on loopback. Two script faults affected question 6, and
its results here come from reruns:

- A wait for "connected" also matched "disconnected", so the first late-start and outage runs
  continued too early. The first outage run set no override at all.
- A second outage run checked about 5 s after the override's expiry time, before the 30-second
  check had run. The expiry result comes from a third run, which waited for the revert and added a
  node with no client. The six-node reconnect times come from the second run.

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

For question 3, read on 2026-11-30:

- Quarkus [3.33.4](https://github.com/quarkusio/quarkus/tree/3.33.4) and
  [4.0.1](https://github.com/quarkusio/quarkus/tree/4.0.1): `ContainerImages.java`,
  `JibProcessor.java` and the `tooling/dockerfiles` codestart.
- [Web request times out in App Service](https://learn.microsoft.com/en-us/troubleshoot/azure/app-service/web-request-times-out-app-service),
  [Load Balancer TCP reset and idle timeout](https://learn.microsoft.com/azure/load-balancer/load-balancer-tcp-reset)
  and [Configure an App Service app](https://learn.microsoft.com/en-us/azure/app-service/configure-common).
- The public tag lists and images at `registry.access.redhat.com` and `mcr.microsoft.com`.
