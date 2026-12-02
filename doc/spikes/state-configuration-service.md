# Spike — State Configuration Service

Status: **in progress.** Questions 4 (round trip), 5 (TLS and token) and 6 (SCS unreachable) are
answered as far as one machine allows. Questions 8 (OpAMP) and 9 (sharing the client with the
Quarkus extension) are answered, and question 9's prototype was run inside Quarkus. The rules for
managed nodes and fleet state (S4 and S6) are agreed and prototyped, including two additions to #12
from the Quarkus run (the first is not built). Question 3 is partly answered: the images are checked, the platforms are
not. Question 7 (hosting) is agreed (Q7.1–Q7.10). Q7.5, Q7.6, Q7.9 and Q7.10 are prototyped
locally. A rehearsal on Azure, with the nodes on a regular App Service plan instead of an App Service
Environment, passed on 2026-12-02. Questions 1 and 2 are open.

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

Decisions S1–S5, agreed on 2026-11-28, are inputs to this spike. S6 is the maintainer's model, added
on 2026-11-30 after questions 3–6, 8 and 9 were written up. In short:

- **S1.** Connecting out is opt-in, to one configured SCS. The agent never listens.
- **S2.** Agents trust the SCS and verify it by a pinned server key over TLS. The command format
  reserves a signature field.
  - **S2.1 (revised by the maintainer on 2026-11-30).** All nodes of an SCS use **one join token for
    that SCS**. It shows that a node may join the SCS. It does not prove which node it is or which
    fleet it belongs to. This replaces a token for each fleet, so that fleets can be created on
    demand (#16). Client certificates for each node can still come later.
- **S3.** Logger names, levels and counts go through the SCS. Message text needs a capability that
  is off unless granted.
- **S4.** A node starts at its configured levels, never waits for the SCS, and takes the fleet
  state once connected. Fleet state is not cached locally.
- **S5 (revised by the maintainer on 2026-11-30).** **One SCS serves several independent fleets from
  the first release.** A **fleet** is one group of nodes that share the same settings, normally all
  the nodes of one service. Five `KeywordService` nodes are one fleet, and ten `SMTPService` nodes
  are another. Fleets are like tenants of the SCS: a change to one never affects another. The fleet
  id is in registration, every command and every reply. Stored state and audit records are kept per
  fleet, but the join token is not (S2.1). `logctl` needs a way to choose a fleet (#17). The original S5 allowed
  one fleet per SCS at first, next to that fleet, with several fleets and `--fleet` to come later.
  Per-fleet operator permissions still come later (#18). **The operations team chooses how many SCSs
  to run and which fleets share one.** One organisation may run a shared SCS for `KeywordService`
  and `SMTPService`, and another may give each its own. Both are fully supported.
- **S6.** A node is assigned to an SCS **when it starts**, for example with
  `-javaagent:logaperture-agent.jar=--scs=https://<host>/?fleet=KeywordService`. On such a
  **managed node**:
  - **S6.1.** `logctl` cannot connect directly. It is refused with an error.
  - **S6.2.** There is no local state file. The only state file is the fleet's shared one, which the
    SCS maintains.

  A node started without `--scs` works as it does today. `--scs` is a placeholder, like the name.

## Questions

Numbered as in the issue, which has the full wording.

| # | Question | State |
|---|---|---|
| 1 | Connecting out from an App Service Environment instance | Open; outbound HTTPS is assumed as a requirement (question 7); to be confirmed on Azure |
| 2 | Connecting out from an AKS pod, including under a NetworkPolicy | Open; outbound HTTPS is assumed as a requirement (question 7); to be confirmed on Azure |
| 3 | `java.net.http` availability; long-poll or WebSocket | **Partly answered** (2026-11-30): the module is in all nine images checked; long-poll chosen provisionally; timeouts and proxies need Azure |
| 4 | Full round trip through a minimal SCS to two or more nodes, and its latency | **Answered locally: it works** (2026-11-30); network latency needs Azure |
| 5 | TLS with a pinned server key and a fleet token | **Mechanism answered locally: it works** (2026-11-30); Kubernetes secrets and App Service settings not tested |
| 6 | Behaviour when the SCS is unreachable | **Answered locally** (2026-11-30), except taking the fleet state on reconnect (S4) |
| 7 | Hosting the SCS, and how an operator reaches it | **Agreed from documentation** and a local prototype (Q7.1–Q7.10, 2026-12-01); Q7.5, Q7.6, Q7.9 and Q7.10 prototyped locally, then on an Azure VM (2026-12-02); outbound HTTPS from the nodes is assumed; not yet run with an App Service Environment |
| 8 | OpAMP: adopt the protocol, or borrow its shape? | **Answered: borrow the shape** (agreed 2026-11-30) |
| 9 | Whether the Quarkus extension ([#267](https://github.com/ddeuchert/logaperture/issues/267)) can share the client | **Answered: yes** (2026-11-30); run in Quarkus, in production, dev and test mode |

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
- **Changed later by S2.1:** this test used one token and one fleet. The design now uses one join token
  per SCS, for all its fleets. The results above still apply, but changing or revoking the token
  affects every fleet on that SCS. The server must therefore accept both the old and new tokens
  during a change. Use of one token by several fleets has not been tested.
- **A shared token proves membership, not which node is calling** (S2.1). From reading the prototype:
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
  timed overrides still revert. In this test, `logctl` on the node still worked, but S6 rules that out
  for managed nodes. Changes made meanwhile must be
  reconciled with the fleet state on reconnect. The prototype has no fleet state, so this part of S4
  was not tested.

### Question 7. Where the SCS runs, and how an operator reaches it

**Status: the maintainer agreed to Q7.1–Q7.8 on 2026-12-01. Q7.5 and
Q7.6 were then prototyped on one machine. Q7.9 and Q7.10 came from that and were also
agreed on 2026-12-01, and Q7.10 was prototyped the same day. A rehearsal on Azure passed on
2026-12-02, with the SCS on a VM and the nodes on a regular App Service plan (see "Rehearsal on a B1
plan").** The checks with an App Service Environment could still change them. The
platform facts come from Microsoft's and Kubernetes' documentation, read on 2026-12-01 (links under
"Sources"). One small local check is described under Q7.4.

#### What a host must provide

| Need | Why |
|---|---|
| **TLS goes all the way to the SCS** | Agents pin the SCS's own key (S2). If a proxy ends TLS, agents see the proxy's key instead. |
| **At most one running SCS for each set of stored state** | #8. Two with different states could switch nodes back and forth. |
| **Durable storage with a lock that works** | #4 and #8. This is the only lasting copy of the fleet state (S6.2). |
| **A stable private address** | It is fixed in each node's start-up options (S6). |
| **A shell as the SCS's own account, or root, with a JDK to run `logctl`** | `logctl` attaches locally (§9.8), once, not on each node. |

Short outages are acceptable: nodes keep their settings (#5). **So the SCS needs to be safe more than
highly available. The first release should run one SCS, with no standby.**

**Network assumption (the maintainer, 2026-12-01): nodes on AKS or ASE must have outbound HTTPS access
to the SCS.** This is a requirement for using an SCS. It is not yet a test result. From S1 and Q7.2, it
also means:

- **Nodes open every connection.** The SCS never connects to a node, so nodes need no new inbound
  rule. The SCS's side must allow the inbound connection. DNS (if a name is used) and routing must
  also work.
- **The TLS connection must reach the SCS unchanged.** A firewall or proxy that decrypts and
  re-encrypts HTTPS presents its own key, so the pin check fails. Reaching the SCS through an HTTP
  proxy (`CONNECT`) has not been tested. The assumption does not require proxy support.
- **The operations team chooses the host and port.** One SCS can serve nodes on both platforms if all
  of them have this access. AKS and ASE do not need to reach each other, unless the SCS runs on AKS
  and serves ASE nodes. Those nodes must then be able to reach its address there.

#### How the options compare

| Option | TLS to the SCS | Only one running | Storage and lock | Operator access | Verdict |
|---|---|---|---|---|---|
| **Linux VM** in the virtual network | Yes, if nothing in between ends TLS | One service; a second on the same VM is stopped by the lock | Managed disk with a local file system | SSH, for example through Azure Bastion, which needs no public IP | **Supported. Simplest for the App Service Environment.** |
| **AKS, StatefulSet with an Azure Disk** | Yes, with a `Service` and no TLS-ending ingress or service mesh | One replica; see the limits below | Azure Disk, attached to one node at a time | `kubectl exec` | **Supported. Simplest for AKS.** |
| AKS with Azure Files | As above | No protection from the storage | Shared between nodes; see below | `kubectl exec` | **Not supported** |
| App Service app, including in an App Service Environment | **No.** Clients' TLS connections go to the front ends | **No guarantee,** see below | `/home` is shared across instances by default on Linux containers | `az webapp exec` (preview) or the portal | **Not supported under S2 and #8** |
| Azure Container Apps | HTTP ingress ends TLS. For TCP ingress, the pages read do not say. | **No.** By default, the old revision stays active until the new one is ready | The persistent option is Azure Files (SMB or NFS) | `az containerapp exec` | **Not supported** |
| Azure Container Instances | Not reviewed | Not reviewed | Not reviewed | Not reviewed | Not considered for now |

This differs from the issue in two ways. It suggested an AKS **Deployment**, but a StatefulSet is
safer. It also suggested an App Service app for the App Service Environment, but a VM is needed, or an
SCS on AKS that the environment can reach. A custom container on App Service has the same front end.

#### The facts that decide it

- **App Service and TLS.** Clients connect to the front ends over TLS. The link from the front end to
  the worker is a **separate** connection. The "end-to-end TLS" setting encrypts that second
  connection. It does **not** give the client a TLS connection straight to the app. Agents could pin
  the front end's key instead, but they would then trust the platform's endpoint, not the SCS's key,
  and a certificate renewal could change that key. This would weaken S2, and the points below would
  still apply.
- **App Service and a single instance.** `WEBSITE_DISABLE_OVERLAPPED_RECYCLING=1` affects only worker
  recycling on one VM instance. Microsoft says that it does **not** guarantee a single instance
  during scaling or platform maintenance.
- **Azure Files and locks.** Microsoft's table says that SMB shares do **not** support advisory
  byte-range locks but do support mandatory ones. NFS shares are the other way round. Microsoft's AKS
  examples for SMB mount the share with **`nobrl`**, which stops lock requests from reaching the
  server. **A lock could then succeed on two nodes at once and protect nothing,** although this has
  not been tried. NFS locks might work, but they depend on the network and lease recovery. Azure Disk
  is a simpler choice for the first release.
- **AKS, Deployment or StatefulSet.** A Deployment's default rolling update can run both versions at
  once. `Recreate` stops the old pods first, but only for upgrades. If a pod is deleted by hand, its
  replacement starts at once, even while the old one is still stopping. For an "at most one" guarantee,
  Kubernetes points to a StatefulSet. It is not absolute: **force-deleting a pod can leave two
  running.**
- **Azure Disk access.** `ReadWriteOnce` limits the disk to one **node**, not one pod, so two pods on
  the same node could both use it. Our file lock should stop the second one. `ReadWriteOncePod` limits
  it to one pod. It has been stable since Kubernetes 1.29, for CSI volumes, but the AKS pages read do
  not mention it, so it must be tested.
- **If an AKS node fails,** a StatefulSet pod can stay in `Terminating` until the node comes back, its
  `Node` object is deleted, or an operator steps in. Once they have **confirmed that the node is
  off**, they can mark it `out-of-service`, so that the pod and its disk can move. Kubernetes can also
  **force-detach** the disk if a pod's deletion has not finished after 6 minutes and the node is
  unhealthy at that point. The old process may still be running then, and neither a file lock nor
  Azure Disk would stop it from **answering nodes from memory** (reasoned, not tested). Q7.5 covers
  this.
- **Availability zones.** From Kubernetes 1.29, AKS's built-in storage classes use zone-redundant
  disks in multi-zone clusters, except Premium SSD v2. A locally redundant disk does not protect
  against losing its zone.
- **Network.** An AKS internal load balancer gives the SCS a private address. It can be reached from
  the same virtual network or a peered one, so ASE nodes could use it if routing and rules allow. Its
  idle timeout is another reason for 25–30 s polls (question 3).

#### Decisions (agreed)

**Q7.1. Support two hosts in the first release: a Linux VM and an AKS StatefulSet with an Azure Disk.**
Both use the same program, stored format and commands. Neither is preferred (#18). Choose whichever
one the nodes can reach. One SCS can serve both platforms, if their networks connect. *Alternative:*
also support App Service, which would mean weakening S2 and #8.

**Q7.2. TLS must end at the SCS itself, with no ingress, gateway, service mesh or other proxy ending
it.** Agents can use a certificate that is self-signed or has a different host name, because they
check the pinned key (question 5). **Back up the SCS's private key, and give nodes a spare key's pin
from the start.** Keep the spare key somewhere else. Otherwise, if the SCS loses its key, every node
needs new start-up options and a restart.

**Q7.3. On AKS, use a StatefulSet with one replica, an Azure Disk and `ReadWriteOncePod`** (if the
cluster supports it; otherwise `ReadWriteOnce`). Set the volume's reclaim policy to `Retain`, so that
deleting the claim does not delete the disk. Never scale above one replica, and never force-delete the
pod until its node is confirmed to be off. Use a `ClusterIP` service inside the cluster, or an
internal load balancer for nodes outside it. *Alternative:* a Deployment with `Recreate`, which is
more familiar but gives less protection when a pod is deleted by hand.

**Q7.4. Refuse to use known network file systems** (such as `cifs`, `smb3`, `nfs` and `nfs4`), with a
clear error. A lock test within one SCS cannot show whether the lock works between nodes. Java can
report the type: `Files.getFileStore(path).type()` gave `ext4`, `tmpfs` and `proc` on JDK 17, 21 and
25. **It was not checked on a network mount.** The spec must decide how to handle types that it does
not know, such as FUSE. *Alternative:* a warning, which is easy to miss.

**Q7.5. An SCS that can no longer use its storage stops answering nodes.** At startup it takes the
lock, and then saves a random owner id. Before each save, and regularly in between, it checks that id
and makes a small durable write. If either fails, or is too slow, it stops answering nodes, which keep
their settings (#5). This is meant to **limit** how long an old SCS keeps answering after its disk is
detached. A read alone is not enough, because it may come from memory (reasoned, not tested). **It is not a second lock:**
checking an id and then saving is not one atomic step, so it does not make shared storage safe. There
is still a gap until the next check. If storage calls can hang, the time limit must be checked on a
separate thread. *Alternative:* rely only on the lock and Kubernetes, which leaves the case above
uncovered.

**Q7.6. Start in a maintenance state instead of refusing to start, so the SCS can be repaired. This
changed #16.** The earlier rule was safe, but hard to use on AKS. If the process exits, the pod keeps
restarting, so `kubectl exec` and `logctl` have nothing stable to connect to. First-time setup has the
same problem. Now, if storage is not set up, or the fleet list is missing or does not match the
state files, the SCS starts **without answering nodes**. It allows only local `logctl` commands that
show the problem, set up storage, or restore or repair state. Nodes see an outage and keep their
settings.

- **It never sets up storage by itself.** That would hide the loss of a volume. An operator must ask
  for setup, after seeing a warning about what an empty SCS means for nodes that still hold settings.
- **It still exits** if another SCS holds the lock, or if the file system is refused (Q7.4).
- **It can also be asked to start this way,** to see an outside restore, such as a disk snapshot,
  **before** any node follows it. *Corrected (2026-12-01):* this said that it would show what would
  change. **It cannot know what nodes hold now,** because it does not talk to them. It can only show
  the settings it has loaded, or compare them with a backup the operator supplies. This helps with #8's trade-off, but only if the
  operator remembers to do it. It has to be turned on before the restored SCS starts.
- **On AKS, do not let a health check restart it in this state.** The liveness check should pass, so
  the pod stays up, and the readiness check should fail. One unavailable fleet (#8) must not fail
  either check, because the other fleets still need the SCS.

*Alternative:* keep refusing to start, and use a separate repair pod. With `ReadWriteOncePod`, the SCS
must first be scaled to zero.

**Q7.7. Operators reach the SCS host, not the nodes.**

| | VM | AKS |
|---|---|---|
| How | SSH, then run `logctl` as the SCS's account, for example with `sudo -u` | `kubectl exec` into the pod, where `logctl` runs as the container's user |
| Who can control **every fleet** on it | Anyone who can become the SCS's account or root | Anyone with `pods/exec` on it, or who can otherwise control its pod, node or storage |
| What it needs | A JDK (`jdk.attach`) | An image with a JDK, `logctl` and a shell, and a writable `/tmp` for attach |

**On AKS, put the SCS in its own namespace with its own access rules.** Otherwise, anyone who can
`exec` into pods in an application's namespace might also control every fleet (#18). Anyone who can
create pods in the SCS's namespace may be able to mount its secrets or storage. Kubernetes secrets
belong to one namespace, so the join token must be copied to each application's namespace, but **the
SCS's private key must not be**. *Limit:* LogAperture's audit records show the SCS's account, not the
person (question 4). Azure or Kubernetes logs may show who connected if they are turned on, but not
always what they ran.

**Q7.8. Ship a Java program with examples, and don't publish a container image yet.** The examples are
a `systemd` unit, a Dockerfile, and AKS manifests that follow Q7.2–Q7.7. The SCS needs a JDK where
`logctl` runs, not just a JRE. Publishing an image would also mean keeping its base image patched. That
can come later. *Alternative:* publish one from the first release.

**Backups.** Back up the state, the fleet list and the private key, and protect the key more strictly
than the state. Prefer the SCS's own backup and restore commands, because its restore shows what
would change (#8). Files copied while it runs, or a disk snapshot, might contain changes to one file
but not another. Such a copy might need repair, or might be valid but out of date. The spec must add a
**backup** command, because only restore has been described so far.

#### What the hosting prototype found

Run on 2026-12-01 on one machine, with JDK 21. Q7.4's type check, Q7.5 and Q7.6 were added to the
prototype SCS. The nodes were unchanged. For most Q7.5 tests, the SCS's storage was a disk image
mounted with `fuse2fs`. **Killing `fuse2fs` made the storage fail, like a detached disk. Pausing it
made storage calls hang.** A separate probe recorded about every 50 ms whether the SCS was answering,
and levels were checked in **what the application logged**. The SCS checked its storage every second,
with a 3 s limit. The limit counts from the **start** of the last good check. "Control" means the same
test with the protection turned off. Each case was run once unless the text says otherwise.

**An SCS that loses its storage does keep answering nodes from memory. Q7.5 stopped it.**

| Case | Control | With Q7.5 |
|---|---|---|
| Storage detached | Still answering when the test ended, 10 s later. **A new node took the old `DEBUG`.** | Last answer 0.13 s later. The new node stayed at its baseline, and the existing node kept `DEBUG`. |
| Storage hung | The same | Last answer 2.1 s later, and the same result for the nodes. The process exited while storage was still hung. |
| A second SCS takes over (the lock turned off in both) | Not run | Last answer 0.54–0.88 s after the new SCS saved its owner id (3 runs). |
| SCS paused, another takes over and resets `DEBUG`, then the first resumes | **It kept answering, gave a new node the old `DEBUG`, and its next change overwrote the new SCS's saved state.** | No answers after it resumed. Its change was refused, and the saved state was not touched. |
| A change while storage hung | Not run | It was never saved. `health` still answered meanwhile. The SCS then exited, and the test client showed only a Java error. |

When the SCS stopped, it closed its listener and exited with code 3 a second later. The platform then
restarts it, and it reads its state again. The exact times depend on when the last check ran. **The
limits here are for tests only.** The spec must set them from real disk timings (A8). If they are too
short, a slow disk would cause needless outages.

**Four details matter:**

- **Take the lock again after a disk is mounted.** If the disk is missing at startup, the SCS sees only
  the empty folder underneath, and locks a file there. In the control, the disk was mounted later and
  the SCS started serving **without holding the lock on it**. A second SCS could start on the same
  disk. The first stopped within about a second, but only because Q7.5 saw the new owner. With the
  lock taken again at each check in maintenance, the second SCS could not start.
- **Each check should overwrite one small file in place.** On a full 1 MB `tmpfs`, checks that wrote a
  new file stopped the SCS, and so stopped **every fleet**. Overwriting in place kept it running. A
  change on the full disk failed cleanly, and worked once space was freed. **This was not tested on
  ext4.** On the `fuse2fs` image, even overwriting in place failed on a full disk, which may be a
  limit of `fuse2fs`. The SCS should also warn when space is low.
- **Add a fleet to the list in memory only after the list is saved.** The earlier prototype did it
  first. If that save failed, a retry succeeded, but **the fleet was not in the saved list**. The
  control then went into maintenance at its next restart. With the fix, the list was right and it
  started normally.
- **A save can fail after the new file is already in place.** See Q7.9.

**Maintenance (Q7.6) worked.** In this state, `/live` returned 200, and `/ready` and joins returned
503. No nodes joined until the operator ran `serve`. Connected nodes kept their settings. Commands
were run with the prototype's small test client, and their names are placeholders.

| Case | Result |
|---|---|
| Storage never set up | Stayed in maintenance, including after a restart. `setup` first showed the path, the disk and a warning. `setup --yes` worked, but only `serve` let nodes join. Once serving, `setup` was refused. |
| List missing, with two fleets | Changes and `serve` were refused. `rebuild-list` showed the new list and changed nothing. After `--yes` and `serve`, both fleets were in sync. |
| A state file not in the list | The same repair worked, and both nodes kept `DEBUG`. |
| **List lost, and one fleet's state file too** | The SCS cannot know that the fleet existed. **When it was not named in `rebuild-list`, it looked new and its node removed `DEBUG`.** When it was named, it was unavailable and its node kept `DEBUG`. `/live` and `/ready` stayed at 200. |
| Asked to start in maintenance after an outside restore | The node did not follow the old `DEBUG`. The SCS listed its loaded settings and compared them with a backup. After restoring that backup and running `serve`, the node stayed at its normal level. |
| A second SCS, while the first was serving and then in maintenance | Exited with code 2 both times. |
| Network file system (type simulated as `cifs` and `nfs4`) | Exited with code 2. |
| Storage directory missing | Stayed in maintenance, and `setup` was refused. |
| Storage lost, then the SCS restarted | Stayed in maintenance, and the node kept `DEBUG`. Once the disk was back, it needed `recheck` and `serve`. Q7.10 changed this (below). |

**For the spec:**

- **`rebuild-list` cannot find a fleet that has lost both its list entry and its state file.** Its
  preview must say so and suggest restoring the list from a backup first. It must also let the
  operator name missing fleets, which become unavailable.
- **An unmounted disk can look like storage that is not set up.** The `setup` warning must show the
  disk and file system, and tell the operator to check that the right disk is mounted.
- **If the SCS exits during a change, `logctl` must say that the change is not confirmed,** not show a
  Java error. The operator can check once the SCS is back.
- `health` must not wait for a save that is in progress. The final check before each answer must not
  wait for one either.

**Two more decisions (agreed on 2026-12-01):**

**Q7.9. If a save might have happened, report it as not confirmed and restart the SCS.** A save writes
a temporary file, renames it, and then syncs the folder. If the rename or the sync fails, the new state
may be in place. In the control, an error was injected after the rename. The operator saw a plain
error, and the node stayed at `INFO`, but **after a restart the "failed" `DEBUG` took effect**. With
this rule, the operator saw `NOT CONFIRMED`. The SCS stopped and, after a restart, followed what was
saved: `DEBUG`. Earlier failures, such as a full disk, leave the old file in place and do not stop the
SCS. *Alternative:* keep running with the old state in memory, which might not match what is saved
until a restart.

**Q7.10. Leave maintenance automatically only if the problem goes away without a repair.** In the
prototype, the SCS waited for an operator after any problem, even a disk that was briefly missing.
*Agreed, and prototyped (results below):* it keeps checking. If the problem goes away with no setup or repair, it takes
the lock again, runs every startup check, reads its state again, and then starts answering. A process
restart would do the same. It still waits for `serve` after a setup or repair, or if it was asked to
start in maintenance. *Trade-off:* as at any start, it cannot tell that the mounted disk is the wrong
one if its state is valid. *Alternative:* always wait for an operator, which makes a short disk problem
last until someone acts.

**Q7.10 prototype (2026-12-01, one machine, JDK 21).** The SCS looked again every 0.5 s in
maintenance (a test value). A restore or `start-empty` in maintenance also counts as a repair, so it
waits for `serve` too. The lock is now taken again only when the storage folder itself has changed (a
different device or inode), not at every look. Each case was run once, then rerun after a mistake in the
test script (below).

| Case | Without Q7.10 (control) | With Q7.10 |
|---|---|---|
| Disk lost while serving, SCS restarted, disk mounted again | Stayed in maintenance. **A second SCS then started on the same disk,** because the first still held its lock on the empty folder underneath. | Answered nodes again within one look. The node kept `DEBUG` throughout. A second SCS exited with code 2. |
| Storage folder missing at start, then a set-up disk mounted | Not run | Answered nodes within 0.2 s, holding the lock on the disk. A second SCS exited with code 2. |
| Asked to start in maintenance, with nothing wrong | Not run | Did not answer nodes for 4 s, until `serve` |
| Storage never set up | Not run | Did not set it up. After `setup --yes`, it still waited for `serve`. |
| Fleet list missing | Not run | Waited before the repair, and again after `rebuild-list --yes` until `serve`. The node kept `DEBUG`. |
| **A different disk with valid state mounted** | Not run | **Answered nodes in 0.5 s. That disk had no settings for the fleet, so its node removed `DEBUG`.** This is the agreed trade-off. |

**For the spec:**

- **Files must be put back all at once** (reasoned, not tested). If an operator copies files back one at
  a time while the SCS is in maintenance, it might look between the copies. It could see the list
  before a state file, find no problem, and load that fleet as unavailable until a restart. Put a
  prepared folder back with one rename, or ask for maintenance first.
- The wrong-disk case is the same as at any start, but now needs no operator at all. The `setup`
  warning does not help, because the disk looks set up. A storage id checked against something kept
  off the disk would catch it. That was not prototyped.

**Rerun:** the first run expected two joins in a log that is cleared at each restart, so it reported
"only 1 joined" when the node had joined. The script was fixed and rerun. Only the rerun is reported,
and its results matched.

**Not tested:** Azure, a container or `systemd`; a real detached or slow disk; a process stuck in a
storage call that the kernel cannot interrupt; a disk that becomes read-only; a full ext4 disk; a
paused or suspended VM (the pause test stopped only the process); `/live` after the SCS stops (its
listener closes at once); a network mount; a crash during a repair; unknown file system types; a JDK
other than 21; and shared storage. The lock-off tests ran on one machine, so they do not show how shared
storage behaves.

**Reruns:** the first takeover time was wrong, because a helper overwrote the script's start time. Its
timing comes from three later runs. The first full-disk tests used `fuse2fs`, where the check failed
before the list bug could happen. Both were rerun on `tmpfs`. In the first late-mount test, the disk did
not mount. The rerun stops if it does not, and only its result is reported.

#### What must be checked on Azure

Use a test environment and a fleet that does not matter. **Do not simulate a node failure in
production.** These checks also give questions 1–3 somewhere to connect to. "Pass" is what to expect
if the decision holds.

| # | Check | Pass |
|---|---|---|
| **A1** | From each node platform, can nodes open an outbound HTTPS connection to the SCS's address and port? Check egress rules (NSGs, NetworkPolicy, firewall), routes, DNS, and the inbound rules on the SCS's side. | Yes, as the network assumption requires. Nodes need no new inbound rule. |
| **A2** | From an ASE instance and an AKS pod, get the SCS's certificate with a tool such as `openssl s_client`, and compare its **public key** with the pin | It is the SCS's own key, so nothing in between ended TLS (Q7.2) |
| **A3** | Poll for at least 30 minutes, with 25–30 s polls, from both platforms. Include quiet periods, and Always On both on and off. | No unexpected disconnects. Always On's effect is known (question 3). |
| **A4** | AKS version, and whether an Azure Disk claim with `ReadWriteOncePod` binds and a second pod using it is refused | Refused; otherwise use `ReadWriteOnce` (Q7.3) |
| **A5** | On a `ReadWriteOnce` disk, start a second SCS on the **same node** | The lock stops it |
| **A6** | Update and delete the pod normally, and drain its node. Log when each SCS starts and stops answering. | Never two at once. Record how long nodes are without an SCS. |
| **A7** | In a disposable cluster: make a node unreachable while its SCS is still running, then follow the recovery steps. Run it with Q7.5 off and then on (the prototype can do both). | The old SCS stops answering within the agreed time. Record how long recovery takes and any time both answer. |
| **A8** | Check the disk's redundancy and zones, its reclaim policy, and `fsync` times, including slow ones. On a full ext4 disk, check that overwriting a file in place still works. | They match the docs and the availability needed, and Q7.5's limits can be set from them. The overwrite works. |
| **A9** | On Azure Files mounted over SMB, with and without `nobrl`, and over NFS if it is an option: take the lock from two nodes. Check the file-system type in Java. | Q7.4 refuses each type. The lock results are only evidence, because these are not supported. |
| **A10** | Who can use `pods/exec`, create pods or read secrets in the planned namespace? Who can use SSH and `sudo` on the VM? What do the platform's logs record? | Only the intended operators have access, and the audit gap is understood |
| **A11** | Will the cluster's Pod Security rules allow the pod to run as a non-root user, with a writable `/tmp` and a JDK image? Can `logctl` attach? | `logctl` works from `kubectl exec` |
| **A12** | Start with storage that is not set up, with the list missing, and after restoring a snapshot | The pod stays up, nodes are not answered, and `logctl` can show and repair the problem |

Reviewing the rules for A1, the cluster version and its Pod Security rules, and A10 need only read
access. Connecting for A1 can use the same small test server as A2 and A3. The rest need a
test deployment. A2 and A3 can use a small test server. A5–A7 and A12 need an SCS, and the prototype
is enough for a first run. It is throwaway code that is not committed, so it would need packaging.

**The network assumption settles what the design needs, so host choice no longer waits for A1.** A1
and A2 still check each environment: A1 checks that nodes have the access, and A2 that TLS reaches the
SCS unchanged.

#### First Azure test: nodes on ASE, SCS on a Linux VM

**Chosen by the maintainer on 2026-12-01 as the simplest setup to support:** nodes on an App Service
Environment, with the SCS and `logctl` on a Linux VM. AKS stays a supported host (Q7.1), but is not in
this test, so A4–A7 wait. It will run in a personal subscription, so the environment is created for each
test and deleted afterwards. **A rehearsal on a regular B1 plan passed on 2026-12-02 (below). The
App Service Environment run has not been done.**

- **Scope:** the kit covers A1, A2, A3 and a two-fleet test. One app uses the agent, and the other
  uses the extension. `logctl` cannot use an SCS yet, so a small test client stands in for it.
- **Tests on the VM (added 2026-12-01):** `fsync` timings and an in-place overwrite on a full ext4 disk
  (A8). Q7.5 with the disk frozen, so that writes hang, and with the disk **detached in Azure while in
  use**. Then Q7.10 once it is mounted again. A12 with the list missing, with storage that is not set up,
  with maintenance requested, and after swapping in a disk made from an Azure snapshot. The full-disk test
  uses a separate small disk image, never the state disk. The storage-check timings are test values.
- **Cost:** at East US list prices on 2026-12-01, one Linux I1v2 instance costs $0.386 an hour. An
  **empty** ASE v3 is billed as one Windows I1v2 instance, at $0.547. Microsoft says that an ASE "can
  take more than one hour" to create. The kit therefore sets up the VM and SCS, and checks them, before
  it creates the ASE. It can also be rehearsed on a regular B1 plan ($0.017 an hour). That is not a
  test of ASE. Actual bills, and the time to create and delete an ASE, have not been measured.
- **Inbound access:** the test ASE has a public entry point, limited to the operator's address, so the
  kit can deploy from outside the network. In both types, outbound traffic starts in the ASE's subnet, but
  another environment may have different firewalls, routes and DNS.
- **For the spec (host setup):**
  - Put the SCS's state in a **folder on** the mounted disk, not at the mount point. If the disk is
    missing, the folder is too, so it cannot look like storage that has not been set up (Q7.6).
  - Let the SCS's account use port 443 with `net.ipv4.ip_unprivileged_port_start`. Giving the JVM extra
    capabilities might stop `logctl` from attaching (not tested).

The kit's app packages worked against an SCS on one machine: both routes joined, each saw the SCS's key,
and `DEBUG` changed only one fleet. The scripts were tested only with stand-ins for `az`, `ssh`, `scp`
and `curl`, including failures during setup and teardown. Their `az` options are all in Microsoft's
reference. The VM install script and the part of the VM tests that runs on the VM were checked only for
syntax, because they need root, `systemd` and a real disk. Microsoft says to unmount a data disk before
detaching it ([detach a disk](https://learn.microsoft.com/en-us/azure/virtual-machines/linux/detach-disk)).
The detach test deliberately does not, to act like a lost disk.

Sources, read on 2026-12-01:
[ASE overview and pricing](https://learn.microsoft.com/en-us/azure/app-service/environment/overview),
[creating](https://learn.microsoft.com/en-us/azure/app-service/environment/creation) and
[using](https://learn.microsoft.com/en-us/azure/app-service/environment/using) an ASE, and the
[retail prices API](https://prices.azure.com/api/retail/prices).

#### Rehearsal on a B1 plan (2026-12-02)

The kit ran once, end to end, with the nodes on a regular B1 App Service plan instead of an App Service
Environment. Both apps used regional VNet integration to reach the SCS. The SCS ran on a
`Standard_D2s_v4` VM with Ubuntu 24.04, with its state on a 4 GB Standard SSD. The region was West US 3.
The rehearsal **passed every check it ran**. It took about 45 minutes, including two slow deploys,
cost about $0.10 at list prices, and the teardown was confirmed. It ran `check.sh --quick`, so **A3
(the 30-minute polls) was not run**. The storage-check timings were test values: a check every
second, a 5-second limit, and a recheck every 2 seconds.

| Check | Result on Azure |
|---|---|
| A1, A2 | Both apps, one with the agent and one with the extension, connected to the SCS over HTTPS through the VNet, and each saw the SCS's own key. Both nodes joined their fleets. |
| Fleets | `DEBUG` turned on for KeywordService only, and a reset turned it off. |
| `systemd` install | The install script worked on Ubuntu 24.04: the JDK, the disk formatted and mounted, port 443 for a non-root account, and the service. Setting up storage and then `serve` worked. |
| A8: `fsync` | An in-place write with `fsync` (the storage check), 300 times: median 3.8 ms, 99th percentile 31.9 ms, slowest 35.4 ms. A save (write, `fsync`, rename, folder `fsync`): median 7.4 ms, 99th percentile 31.6 ms. A check every 200 ms for 60 s: slowest 7.5 ms. |
| A8: full disk | On a full ext4 disk, the SCS kept answering nodes, and overwriting a file in place with `fsync` worked. A change failed with "No space left on device", the SCS kept answering, and the change worked once space was freed. |
| Q7.5: frozen disk | With `fsfreeze`, the SCS stopped answering nodes 4.7 s after the freeze and exited. The process stayed a zombie until the thaw. `systemd` restarted it once, and it answered nodes 3.7 s after the thaw. The node kept `DEBUG` throughout. |
| Q7.5, Q7.10: disk detached in Azure | Detached while mounted and in use. The SCS hit an I/O error, exited, and `systemd` restarted it in maintenance (`/live` 200, `/ready` 503). The node kept `DEBUG` during the outage. Once the disk was attached and mounted again, the SCS answered nodes by itself within 0.5 s, and every node joined again. |
| A12, Q7.10 | Fleet list missing: the service stayed up, was not restarted, and showed the problem. After the repair, it waited for `serve`. Storage not set up: it did not set itself up, and answered by itself 0.3 s after the right files came back. Maintenance requested: it waited for `serve`. |
| A12: Azure snapshot | A disk made from a snapshot that had `DEBUG` on was attached with maintenance requested. The node did **not** follow the snapshot's old `DEBUG` before `serve`. `review` and `compare` showed the difference. After restoring the copy saved before the snapshot and `serve`, the node stayed without `DEBUG`. |

**Findings about Azure, for the spec's setup guide:**

- **Quotas on a new subscription.** On a free trial, the B1 App Service limit was 0. After the upgrade
  to pay-as-you-go, the quota API showed 30 in East US, but creating a B1 plan there still failed with
  "limit 0". West US 2 passed the quota check but had no B1 capacity at the time. West US 3 worked. In
  West US 3 this subscription could not use `Standard_D2as_v4`, and several small VM families had a
  limit of 0, so the VM size had to change too. **The I1v2 limit for an App Service Environment does
  not appear in the quota API**, so it can only be checked by creating one.
- **The Azure CLI and Java 21.** `az` 2.88 rejects `--runtime JAVA:21-java21`, because its own list
  has only Java 8 and 11. App Service's own list has Java 21 and 25. The kit creates the app as
  Java 11, then sets `linuxFxVersion` to `JAVA|21-java21`, which worked.
- **Order of deploy steps.** If an app's startup command is set before its files are deployed, App
  Service starts the app, the app exits, and App Service stops the site. The first deploy then waits
  10 minutes and fails, and a retry works. The kit now sets the startup command after the deploy. That
  order has not been run yet.
- **A frozen disk leaves a zombie.** The JVM exited, but its process stayed a zombie until the thaw,
  and `systemd` did not start the new process until then. Nodes were not answered meanwhile, which is
  the intended outcome. How long a real stuck disk takes to clear is not known.

**Not shown by the rehearsal:** an App Service Environment (questions 1 and 3 need it); A3; real
network latency figures; a VM size or disk type other than those above; a stuck disk other than
`fsfreeze`; and AKS (A4–A7). The scripts' own checks used a 3-second limit instead of the
SCS's 5 seconds, because the script on the VM could not read the SCS's settings file. The SCS used
5 seconds, and every result passes with either limit. The script was then fixed.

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

From reading the code and a small test of stopping a client. A prototype was then run inside
Quarkus; see "Run inside Quarkus" below.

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

**Changed by S6:** a managed node does not register its MBean on the platform server or set
`logaperture.version`. The shared starting point in `EngineStartup` still works, but the client needs
another start signal and must reach the engine inside the JVM (see "S4 and S6").

For the spec to settle:

- Whether a reload keeps the node's id. If each start creates a new one, the goodbye message keeps
  the old one from lingering until it expires.

Native image is not a factor, because the extension doesn't support it.

#### Run inside Quarkus

Run on 2026-11-30 on one machine. The prototype client was added to the extension, which a standalone
Quarkus application used as a packaged jar. The application was built for Quarkus 3.39.5 and 3.33.4.
It used the same prototype SCS and rules as the second S4 and S6 run, over TLS. Levels and rules were
checked in **what the application logged**, except in test mode, which checked only the markers, joins
and goodbyes. Each case was run once unless the text says otherwise.

**The shared client works on both routes.** Only starting and stopping it differ.

| Check | Result |
|---|---|
| One fleet with four nodes: the extension on Quarkus 3.39.5 (JDK 21 and 25) and 3.33.4 (JDK 17), and the agent on 3.39.5 (JDK 21) | All joined and showed `applied`. Sticky `DEBUG`, `drop` (8 matching lines in 2 s, then 0), reset, and a 5 s `DEBUG` that expired all worked on all four. None wrote a file under the test home folder. |
| Direct access, on JDK 21 | On both routes, the new `logctl` was refused (exit 6), including `attach`. Released 1.1.0-alpha.1 (extension only): `--pid` found no agent (exit 3). `attach` loaded nothing, but exited 0 and said that LogAperture was starting up. |
| Token | Not in any log. Not in the system properties of either JDK 21 node checked. |
| Dev mode, SCS configured but not opted in | Not managed, with a warning. `logctl` worked. No joins at start or over 6 reloads. |
| Dev mode, opted in with `%dev.`, 6 reloads (JDK 21, and again on JDK 17) | After the reloads: 1 node, 1 connection, 1 client, 4 client threads, and `DEBUG` still on. On JDK 21 there were 7 joins and 6 goodbyes, all answered, and a reset restored the normal level. The number of Quarkus class loaders (4, then 7) was the same on both JDKs. A JDK 21 run without the client also ended with 7. |
| **Control:** client not stopped, 3 reloads | **4 clients, 4 connections and 16 client threads. The SCS listed all 4 as separate nodes.** |
| SCS frozen during a reload | Stopping the client took 507 ms, at its 500 ms goodbye limit. The reload worked, but `DEBUG` was off until the SCS answered again. This follows S4: there is no cached fleet state. |
| Application fails to start on a reload, then is fixed | While it had failed: no node, client or markers. After the fix: one node, with `DEBUG` on. |
| Opting out, then back in, by reloading | It became an ordinary node at its normal level, with no client left. Then it became managed again, with `DEBUG` on. |
| `@QuarkusTest` (Quarkus 3.39.5, JDK 21) | Not opted in: not managed, no joins. Opted in with `%test.`: 1 join and 1 goodbye. |

**Settings (the extension's version of #12).** The prototype used `quarkus.logaperture.scs.url`,
`.pins`, `.token-file` and `.dev-and-test`. These names are placeholders.

- **A blank address turned managed mode off without a warning.** Quarkus treats a blank value as
  missing. In the control, the node ran **unmanaged**, open to `logctl`, with a local state file. The
  prototype now checks whether the property is there at all. It then stayed managed when the address
  was blank (as a property or an environment variable), came from `${VAR:}`, or came from `${VAR}`
  with `VAR` not set. In each case, the application still started and kept logging.
- **The address alone is not enough to check.** With pins and a token file but **no** address, the
  node was unmanaged, with no warning. With the address misspelled as `scs.ulr`, it was also
  unmanaged; Quarkus warned about an unrecognized key, but LogAperture did not. *Agreed
  (2026-12-01), not built:* any `quarkus.logaperture.scs.*` property except `dev-and-test` makes the node
  managed, even if it is misspelled. A missing address is then a setting problem under #12. It may
  not catch a misspelled environment variable or a mistake earlier in the name.
- **With missing pins,** the node stayed managed.
- **`dev-and-test=maybe`** was read as `false`, with a warning from Quarkus. Outside dev and test
  mode, this setting has no effect, so the node was managed.
- **`quarkus.logaperture.enabled=false` still starts nothing,** even with an SCS configured.

**The agent and the extension together.** The agent always starts first and wins. With `--scs` on the
agent and none in the extension, the node was managed. But if the agent has **no** `--scs`, the
extension's SCS settings are ignored, and **the node is unmanaged and open to `logctl`**. The
prototype warns on standard error. By then the agent is running, and refusing to start the
application would break the fail-open rule. *Agreed (2026-12-01):* keep the warning, also report it
in `doctor`, and tell users to choose one route.

**Stopping added time that the first version did not need.** Time from `SIGTERM` to exit, three runs
each on Quarkus 3.39.5 (plain = no LogAperture):

| JDK | Plain | Managed but not usable, before → after | Connected, before → after |
|---|---|---|---|
| 17 | 73–99 ms | 153–194 → 83–99 ms | 490–510 → **425–444 ms** |
| 21 | 72–97 ms | 214–237 → 73–87 ms | 560–607 → 95–146 ms |
| 25 | 85–87 ms | 183–245 → 59–116 ms | 538–556 → 123–135 ms |

- **`withdrawControlSurface` started the platform MBean server at shutdown,** only to check for a bean
  that a managed node never registers. Thread dumps and class loading showed this. A managed node
  now skips the check. In five earlier runs each on JDK 21, an unmanaged extension node (71–99 ms)
  took about as long as plain Quarkus (84–86 ms).
- **An open `HttpClient` added about 300 ms after Java had finished shutting down.** Its selector
  thread was still running. Calling `shutdownNow()` and `awaitTermination` on JDK 21 and 25 removed
  most of it. JDK 17 has neither method, and the delay remained. The likely reason is that the JVM
  waits briefly at exit for threads in native code, but **this was not confirmed**. The prototype
  finds these methods by reflection, because the build targets JDK 17.
- **With the SCS down or frozen** (JDK 21, before these fixes), stopping the client took 3 ms with the
  SCS killed and 508 ms with it frozen, at the goodbye limit.
- **The agent says no goodbye,** because it has no stop step. Its node stays listed until it times
  out. In one run on JDK 21, before the fixes, it took 394 ms to exit, so the `HttpClient` delay
  probably affects it too. A shutdown hook could fix both, but could run while the application is
  still logging. Whether to add one is for the spec.

**Other findings:**

- **The node's name was `null` outside Kubernetes.** The prototype uses `logctl env`'s instance name,
  which was not set there. Every node needs a name to show, as well as its unique id.
- **Each reload is a new node.** It gets a new id, and the goodbye removes the old one. If the
  goodbye isn't answered, the old node may stay listed until it times out. This answers the question
  above for the prototype, but the spec still has to choose.
- **During a reload, neither marker is set for a short time.** A `logctl attach` then could load the
  agent, which would own the JVM and leave it unmanaged. This comes from the code and was not tested.

**Reruns:** the first dev-mode run stopped early and is not reported. The script's process search
also matched the shell running it, and then stopped that shell. Some edits were also too close
together for Quarkus to notice. The rerun matched only Java processes and checked that the new
version was running after every reload.

### S4 and S6. Managed nodes and the fleet state: agreed rules

**Status: all the rules below were agreed by the maintainer on 2026-11-30, and then prototyped the
same day. Later that day, the maintainer agreed to make the SCS the single source of truth. That
replaced #8 and changed #4, #16 and #18 to match. The changes were then tested, except as listed in
"Not established". The tests led to three more protections, also agreed, in #4, #8 and #16 (see
"What the second prototype run found"). The earlier versions are in commit `64ff30b0`.** "Recommended" marks the option that was agreed, and each "Alternative" was not chosen. The
first draft assumed that managed nodes kept direct `logctl` access and local state, which S6
removes. Rule numbers are kept: **#1, #2 and #11 are retired**. #12–#15 came with S6, and #16–#18
with the revised S5. These numbers are not GitHub issues.

#### What follows from S6 (from reading the code, before the prototype)

- **No local state.** Both container modules choose the store when they start. They already fall
  back to `StateStore.noOp()` if `FileStateStore` cannot be used, so a managed node would use that
  from the start. It loads and saves nothing. This also fixes the conflict with S4: the test nodes
  in question 4 saved relayed changes to their own state files and would have restored unexpired
  timed changes and sticky ones at the next start.
- **No separate fleet layer is needed.** Every override on a managed node comes from the SCS, so
  fleet settings can use the engine's existing override slot. Applying a snapshot must be able to
  replace and remove overrides, with the expiry rule in #6 and the source of each setting.
- **Refusing `logctl`.** A managed node would not register `org.logaperture:type=LevelControl` on
  the platform MBean server, so JConsole and similar tools would not find it either. It would not set
  `logaperture.version`. A separate marker would let a new `logctl` stop **before** it starts the
  JVM's management agent, say that the node is managed by an SCS, and exit non-zero. The message can
  name the fleet and SCS address, but never the token. `logctl` from before this change would also be
  refused, but less clearly: discovery would not find the node, and `--pid` would say that it has no
  agent. Such a `logctl` would already have started the management agent by then.
- **This prevents accidental local control; it is not a security boundary.** The operating system
  still lets the JVM's own account and root attach (§9.8). Someone with that access could load
  another agent or restart the JVM without `--scs`.
- **`logctl attach` needs the new message too.** The released version already loads nothing, because
  it sees the `logaperture.delivery` marker. But it exits 0 and says that LogAperture "is starting
  up" (run in the prototype). A new version should refuse, as for other direct access. Attaching can't make a
  running JVM managed: the mode is set at startup and then fixed, in line with §9.4.
- **The client calls the engine inside the JVM.** The prototype called the platform MBean, which a
  managed node won't have. One option is the same MBean on a private `MBeanServer`, which would keep
  its operations and data types. The client can still start where `EngineStartup` publishes the
  control surface today, but it must not use `logaperture.version` as its signal (question 9).
- **`logctl` on the SCS host becomes the only way in.** It covers reading (`status`, `doctor`,
  `list`) as well as changes. Anything the SCS does not support is **not available on managed nodes
  at all** (#10). If a node can't reach the SCS, its own diagnostic output on stderr is the main
  evidence. It must say clearly what is wrong, without repeating the same message on every retry.
- **A restart during an SCS outage loses every override,** including `sticky` ones. A drop rule
  holding back a log flood would be lost as well. The node runs at its configured levels, including
  any vendor defaults, until it connects. This follows from S4 and S6.2. Vendor defaults still come
  from the node's own file or, in Quarkus, from the application.
- **The SCS has the only lasting copy of the fleet's overrides.** It needs durable storage and
  backups (question 7).
- **An SCS outage affects every fleet it serves.** Every node needs a network route to it, including
  when one SCS serves both an ASE and AKS (questions 1, 2 and 7). The SCS needs limits per fleet, so
  that a fleet whose nodes keep restarting cannot use up its connections or threads. It must be
  sized for all the nodes of all its fleets, because each waiting long-poll holds a thread
  (question 3).
- **Issue #259 does not apply to managed nodes,** because they have no state file. It still applies
  to nodes without an SCS.
- **Exec fan-out (#429) does not work on managed nodes.** It runs `logctl` on each node, which is
  refused. That conflicts with the agreed plan to keep it as the fallback when the SCS is down
  (#13).

**The example option:**

- The standard JVM option is **`-javaagent:`**, with one dash.
- Today's parser splits each option at its first `=`, and separates options only at a comma followed
  by `--`. It would therefore keep `https://…/?fleet=KeywordService` as one value. Quote the whole
  option in a shell, because `?` is a wildcard (and `&` is special if the URL ever contains one).
- `172.168.65.10` is **not a private address**. Only `172.16.0.0`–`172.31.255.255` is private in that
  range. If it was only an example, use an address from the real network. Otherwise, check it before
  use. The pinned key (question 5) would stop an agent from sending its token to the wrong server.
- **An older agent ignores an unknown `--scs` with a warning and starts unmanaged.** A misspelled
  option name has the same effect. The agent cannot detect either case, so a rollout should check
  that every expected node appears on the SCS. #12 covers a recognised `--scs` with a bad value.

**Quarkus.** The extension needs an equivalent runtime setting. In dev and test mode, the agreed rule
is that the client stays off unless it is turned on explicitly. While it is off, the application is
an ordinary unmanaged node, even if an SCS is configured, so local `logctl` works.

#### Decisions

A **fleet setting** applies to every node in one fleet (S5). Every setting on a managed node is a
fleet setting, kept only by the SCS. The **baseline** is as in §6.6.

**#1, #2 and #11: retired.** They covered local overrides that conflict with fleet settings, clearing
those overrides, and resetting them on the node. Managed nodes have no local overrides. A reset
through the SCS removes the fleet setting it names.

**#3. Every change applies to the whole fleet. AGREED (2026-11-30).** No setting can be made for only
some of a fleet's nodes. Every node is therefore meant to have the same settings, and any difference
is a problem to report: a node that is out of date, disconnected or partly applied. `DEBUG` for one
node means `DEBUG` for its whole fleet, but not for other fleets. Results and `status` still show a
row per node. Nodes still need unique ids, so that the SCS can match each reply to its node.
**Also agreed:** commands that only read, such as `doctor` or `top`, may be limited to
one node, because they change nothing.

**#4 (agreed; ordering revised and agreed). Send the settings as complete, numbered snapshots.** A
change creates the fleet's next revision. The SCS saves it durably before confirming it, and then
offers a snapshot to the fleet's nodes. Each fleet has its own revisions. In the first release, every
node in a fleet gets the same settings, and only the time left (#6) depends on when the snapshot is
sent. Settings missing from the snapshot are removed. Applying the same snapshot again changes
nothing. Each node reports the snapshot it processed and the result for each setting. If the SCS does
not confirm a change, its revision shows whether the change was saved, unless the state has been
restored since.
**Order snapshots within a connection session, not by fleet revision.**

- Each join starts a new session with its own sequence numbers. The node takes that session's first
  complete snapshot, **whatever its revision**. After that, it ignores lower sequence numbers and
  anything from an older session. A late delivery is harmless, but a restored state is accepted.
- The SCS **always sends a snapshot after a join, even an empty one** for a fleet with no saved
  settings. If it cannot load the fleet's state, it sends none (#8). The prototype sent nothing for a
  never-changed fleet, so a node returning to a deleted fleet would have kept its old settings.
- The revision is for operators and audit records. Nodes do not use it for ordering, and it can
  repeat after a restore.
- Sessions do not survive an SCS restart. Every node joins again and gets a complete snapshot.
- **A node compares each whole setting, not only its id.** Ids are random and never reused.

*Alternative:* replay each missed command, which needs a full history and a rule for duplicates.

**#5 (agreed). During an outage, a node keeps its settings** until they expire or its JVM stops. If
a setting is removed on the SCS meanwhile, the node keeps it until it reconnects. **Nobody can change
it on the node either,** so a sticky `DEBUG` could stay on a disconnected node until it reconnects or
restarts.
*Alternative:* drop settings after a set time without contact. That limits the problem, but a long
SCS outage would then change logging on every node. It could be added later as an option.

**#6 (agreed). Send the time left, not an expiry time.** The SCS keeps each expiry time and sends the time
left. The node counts it down with a clock that is unaffected by changes to the system time.
Resending a snapshot does not restart the full period. Time in transit can make a setting last
slightly longer, and the 30-second check can delay the revert. An error in the SCS host's clock still
matters, for example after a restart. Today's expiry check uses the node's system clock, so the
engine needs a change.
*Alternative:* send an expiry time and rely on every node's clock.

**#7 (agreed). Fleet settings can be `for` or `sticky`, not `session`.** A session ends when one JVM stops,
and a fleet has no single JVM. A `session` change is refused, with a message suggesting `for`.
*Alternative:* let `session` mean "until the SCS restarts". An SCS restart would then unexpectedly
change logging.

**#8 (revised and agreed). The SCS is the single source of truth.** Whatever state the SCS has loaded
for a fleet, **and however it got there** (a change, a restored backup or an older volume), connected
nodes work towards it. A node that was away does so when it reconnects. Nodes never judge whether the
state is the right one. There is no history id, `MISMATCH` status or confirmation step for nodes.
Settings that cannot be applied are reported as in #9. Each fleet's state is still stored separately.

**"No settings" and "state unavailable" are different.** An empty state that the SCS has loaded is
the truth, so nodes remove their fleet settings. If a fleet's saved file is missing or unreadable,
the SCS **does not know** the truth. It reports the fleet as **unavailable**, sends no snapshot and
refuses changes. Nodes carry on as in an outage (#5): connected nodes keep their settings until they
expire, and newly started nodes use their baseline. Once an operator restores the state or chooses an
empty one, nodes follow it. #16 covers how the SCS detects missing files and lost storage.

Protection against mistakes belongs in the SCS, not in the nodes:

- **The SCS's restore command** shows what would change and asks before it saves. The restored
  settings become the fleet's next revision, with an audit record. Timed settings keep their original
  expiry times, and any that have expired are dropped.
- **Each state file has a checksum.** If it does not match, the fleet is unavailable. A file edited
  by hand needs a new checksum.
- **The SCS reads its files only when it starts or when told to restore one.** To replace a file
  by hand, stop the SCS first.
- **Only one SCS may use a set of stored state at a time.** Otherwise, two SCSs holding different
  states, such as during a rolling update, could switch nodes back and forth. The spec needs a lock
  that works on the storage used. This must be tested on Azure (question 7).

*Trade-off:* restoring a volume snapshot outside the SCS's tools takes effect as soon as the SCS
starts, with no preview. An old sticky `DEBUG` or `drop` rule could come back on the whole fleet. A
deleted setting can also return. A valid but wrong file cannot be detected. Nodes will follow it, and
operators can see and correct it in one place.
*Alternative (agreed earlier on 2026-11-30, in `64ff30b0`):* nodes keep their settings when the
history id differs or the revision is lower, until an operator confirms. It needed the first
correction below and still missed some restores. Newly started nodes took the SCS's state at once, so
a fleet could be split until someone confirmed.

**What this leaves room for (not planned).** The SCS could later send a setting to some of a fleet's
nodes, or to a random sample of them. Two choices in the first release keep that possible:

- **The SCS works out each node's complete settings.** A snapshot means "your settings", not "the
  fleet's settings". A node never evaluates selectors or decides whether it is in a sample, so new
  ways to choose nodes may not need a node upgrade. New kinds of setting still would.
- **The SCS decides whether each node is up to date** by comparing what it reports with what was
  meant for that node. Sequence numbers belong to a session, so one node's settings can change
  without sending anything to the others.

Nothing else is built for this now, and **#3 still applies: every change is for the whole fleet.**
Sampling would need its own rules, such as whether the sample is saved and what happens when a
sampled node is replaced.

**#9 (agreed). If one setting fails, apply the rest and report the failure.** The node reports **partly
applied**, with a coded reason for each failure, such as a policy refusal (§9.2). If replacing an
older value fails, it keeps the older one if it can and reports what is in effect. With no logging
context yet, settings are reported as **waiting**.
*Alternative:* all or nothing, so one bad setting would block every other change to that node.

**#10 (agreed). What is in the first release?** Recommended: **levels of exactly named loggers,
`drop` and `trim` rules, and every read command**, including `status`, `doctor`, `top` and the
`list` commands. Reads of message text stay behind S3's separate capability. Levels include the
handler changes made when the default handlers follow a logger
([`default-handlers-follow.md`](../specs/default-handlers-follow.md)). The first draft left rules
until later, partly because their ids could clash with local ones. Now the SCS assigns every id, so
that can't happen. Leaving rules out would also leave managed nodes with **no way to add a rule
during a log flood**. Rules still do nothing on Logback
([#440](https://github.com/ddeuchert/logaperture/issues/440)), so each node must report that rather
than success. Patterns and `--force` are refused at first, because nodes can know different loggers.
`reset --to-native` is refused too, because it is another kind of state. Direct handler changes
(names can differ between nodes), storm detection, recipes and exporting vendor defaults come later.
**Until then, they are not available on managed nodes.**
*Alternative:* levels and reads only, which is smaller but leaves out rules.

**#12 (agreed). What if `--scs` is recognised but the node can't use it?** Examples are a malformed URL,
no fleet, a missing pin or token, or a runtime without `java.net.http`. Recommended: **the node stays
managed.** Direct `logctl` is refused, no state file is opened, and the application's logging works
normally. The agent states the problem once on stderr. It keeps retrying if the problem can be fixed
while it runs, such as a missing token file. This differs from other bad options, which are skipped
with a warning, because skipping this one would silently allow local control.
**Added (agreed 2026-12-01), from running it in Quarkus (question 9; the setting names are
placeholders):**

- **Any `quarkus.logaperture.scs.*` property except the dev and test opt-in makes the node managed,**
  even if it is blank or misspelled. A missing address is then one of the problems above. The dev and
  test rule still applies. This may not catch a misspelled environment variable.
- **If the agent has no `--scs` but the extension has SCS settings, the node is unmanaged,** because
  the agent always wins. LogAperture warns at startup and in `doctor`, and the guide tells users to
  choose one route. It does not stop the application from starting.

*Alternative:* start as an ordinary node, which is easier to diagnose but goes against S6.

**#13 (agreed). Is there emergency access when the SCS is down?** Recommended: **no.** Restore the SCS,
or restart the node without `--scs`. That also ends its settings and gives it a local state file.
Exec fan-out (#429) would then be **only for nodes without an SCS**, and no longer the fallback
agreed on 2026-11-28: **this decision replaces that part of Q6 in #429**. Both can still share a
result format, but the selector syntax agreed as Q7 needs another look, because SCS changes always
apply to a whole fleet (#3). The issue has not been updated yet. It can still ship first, but it's worth rechecking its value if the target
fleets will move to an SCS.
*Alternative:* a local override for emergencies, such as `logctl --force-local`. That makes local
control possible again, so S6.1 would become only a default. It would also need new rules for
conflicts with the SCS.

**#14 (agreed). How does a node get its pinned key and token?** Recommended: **as separate options, not
in the URL.** The pins are not secret, so they can be given directly, for example
`--scs-pin=<hash>`, with more than one allowed for a key change. Give the token as a **file path**,
for example `--scs-token-file=/run/secrets/…`, or in an environment variable on platforms that
supply it that way, such as App Service. Any user on a machine can often read a process's command
line (question 5), and URLs end up in logs. The fleet name can stay in the URL.
*Alternative:* put all of it, with the URL, in one file named by a single option. That keeps the
command short, but means managing another file on every node.

**#15 (agreed). What happens to an existing state file when a node becomes managed?** Recommended:
**leave it alone.** The node does not open, read, lock, change or delete it, and says at startup that
it isn't used, if it can work out the path without opening the file. If the node later starts
without `--scs`, sticky changes and any timed changes that haven't expired in that file **would take
effect again**.
*Alternative:* import it into the fleet's state. With many nodes, several different files would
have to be combined, so an operator should choose the fleet settings instead.

**#16. Fleets are created on demand. AGREED (2026-11-30).** The first node to join with a new name
creates the fleet, with no setup for each fleet. The operations team chooses its naming convention.
A misspelled name, such as `fleet=KeywordServce`, therefore creates a separate fleet. Its node looks
healthy but does not get the intended fleet's settings. These safeguards make that visible:

- **Only a node can create a fleet.** `logctl --fleet` with an unknown name is an error that suggests
  similar names.
- **Results warn about similar names.** After each change, `logctl` shows how many of the fleet's
  connected nodes were updated. It also names any similar fleet, with its node count and when it was
  first seen. `list fleets` and the SCS log give the same warning. Names such as
  `KeywordService-prod` and `KeywordService-test` can be intentional, so it is only a warning. It
  cannot catch every mistake, such as using another real fleet's name, so node counts still matter.
- **Upper and lower case do not matter** in names, and the comparison does not depend on the locale.
  Names allow a limited set of characters and have a maximum length. They are used in file names, so
  a name must never be able to point outside the state directory.
- **The state file is created by the first change.** Until then, the fleet exists only while the SCS
  has at least one of its nodes. Once such a fleet's last node disconnects or times out, it is gone.
  After the first change, the file stays even if every setting is reset. It holds the revision (#4)
  and shows that the state is empty, not missing (#8). If a node returns after its fleet was deleted,
  it creates the fleet again, gets an empty snapshot and removes its old settings. Deleting the fleet then takes an explicit command, which is
  refused while the fleet has nodes.
- **There is a limit on the number of fleets,** so that a bad deployment script cannot create
  thousands. At the limit, a node asking for a new fleet is refused and existing fleets are not
  affected.

A node cannot switch to another fleet within a session. If production and non-production share an
SCS, they need different fleet names (#18).

**Storage is set up once for each SCS, by an operator.** The SCS never sets it up by itself.
Otherwise, if it lost its storage, every fleet would look new, and nodes would remove all their fleet
settings (#8). The SCS also keeps a durable list of the fleets with saved settings, and reports any
whose file is missing. The list and the new file must be saved so that a crash between the two steps
can be detected. Set-up creates an empty list. Deleting a fleet removes its file before its list
entry. **If storage is not set up, the list is missing, or a state file is not in the list, the SCS
starts in a maintenance state and does not answer nodes** (revised and agreed on 2026-12-01, Q7.6).
Until then, the rule was to refuse to start. One bad list still stops every fleet on a shared SCS,
but nodes keep their settings meanwhile.

**Because of the join token (S2.1), each SCS is the security boundary.** Anyone with the token can
join any fleet on that SCS, see its settings (including any text in its rules), pose as a new node,
send false status reports and create fleets. Replying for another node's existing session also needs
that session's secret, if the spec adds one (question 5). The token cannot be used to **change**
settings. That still takes access to the SCS itself (§9.8). If the token leaks, it must be replaced
for every fleet on that SCS. Teams that need more separation run separate SCSs with different join
tokens.

**Later, not in the first release: a locked mode** that refuses any fleet not on an approved list. It
would catch a misspelled name unless it matched another approved one. It would not limit which
approved fleet a node with the token can join.

**#17 (agreed). How does an operator choose a fleet?** Recommended: **with `--fleet <name>`, required
for every change, even if there is only one fleet.** A script then cannot change the wrong fleet
after a second one is added. The `--fleet` part of a command also stays the same on a shared or a
separate SCS (#18). Commands that read one fleet need it too. On a terminal, `logctl` may ask
which fleet, as it already does for JVMs. With `--json` or `--yes`, leaving it out is an error.
Every result names the fleet. A command such as `list fleets` shows each fleet's name, connected
nodes and any that are out of date. No command changes several fleets at once.
*Alternative:* use the only fleet when there is just one. That is quicker, but the same command stops
working, or starts asking, once a second fleet is added.

**#18. The operations team decides which fleets share an SCS. AGREED (2026-11-30).** LogAperture
supports one fleet or many on an SCS in the same way and does not favour either setup. **Control is
separated by SCS, not by fleet:** anyone who can attach to an SCS can control all its fleets, because
access comes from the operating system (§9.8). The maintainer's own organisation has one operations
team for all its services, so it can share one. A team that needs control kept apart runs separate
SCSs under separate accounts, with different join tokens (root can still reach them all on one host).
Within an SCS, fleets still have their own settings, state and audit records, but **share its join
token** (S2.1), so a node with that token can join any of them. Per-fleet operator permissions are
not in the first release. They need a verified operator identity, as does the audit finding in question 4.

| | Shared SCS | One SCS per fleet |
|---|---|---|
| Who can control a fleet | Anyone who can attach to the shared SCS | Anyone who can attach to that fleet's SCS |
| Join token | Shared by every fleet on it | Used by one fleet |
| An SCS outage affects | Every fleet on it | One fleet |
| To run and back up | One service | One for each fleet |

**For the spec (agreed):**

- Nothing may depend on the number of fleets. Commands, output and stored state have the same form
  with one fleet or several.
- **Several SCSs on one host.** Today `logctl` asks which JVM to use on a terminal, and otherwise
  needs `--pid` ([`pick-jvm.md`](../specs/pick-jvm.md)). A PID changes at every restart, so scripts
  need a stable way to name an SCS as well as a fleet.
- **Moving a fleet to another SCS.** Storing each fleet separately makes this possible: copy its
  state and restart its nodes with the new address, pin and token.
  During a rolling restart some nodes use each SCS, so changes to that fleet must be stopped on both
  until the move is done. Timed settings must keep their original expiry time. Tools for this can
  come later, but the stored format must allow for it.

#### Example, using the agreed rules

One SCS serves two fleets: `KeywordService` (5 nodes, including node B) and `SMTPService` (10 nodes).
Their baseline is `INFO`. Revisions belong to one fleet. Only node B loses its connection.

| Time | What happens | Node B: `com.acme` | Node B: `com.acme.db` | `SMTPService` nodes: `com.acme` |
|---|---|---|---|---|
| 10:00 | `--fleet KeywordService`: `com.acme` to `DEBUG` for 2 h (revision 41) | `DEBUG` (fleet) | `DEBUG` (inherited) | `INFO` |
| 10:10 | B loses its connection | `DEBUG` (kept, #5) | `DEBUG` | `INFO` |
| 10:15 | `--fleet KeywordService`: reset `com.acme` (revision 42) | `DEBUG` (out of date) | `DEBUG` | `INFO` |
| 10:20 | Someone runs `logctl` on B. **It is refused** (S6.1). | `DEBUG` | `DEBUG` | `INFO` |
| 10:25 | `--fleet KeywordService`: `com.acme.db` to `WARN`, sticky (revision 43) | `DEBUG` | `DEBUG` | `INFO` |
| 10:30 | B reconnects and takes revision 43. All five nodes now match. | `INFO` (baseline) | `WARN` (fleet) | `INFO` |
| 10:40 | `--fleet SMTPService`: `com.acme` to `DEBUG` for 30 min (its revision 8) | `INFO` | `WARN` | `DEBUG` (fleet) |
| 11:10 | That setting expires (reverted by the next 30-second check) | `INFO` | `WARN` | `INFO` |

#### What the prototype found

Run on 2026-11-30 on one machine, with throwaway changes to the agent, engine and `logctl`, and a
prototype SCS. See "Harness". Levels and rules were checked in **what each application logged**, not
only in what the SCS reported. Each case was run once unless the text says otherwise.

**The rules worked, but the prototype found two problems with #8 as it was then agreed.** The revised
#8 removes the history checks behind both, so neither correction is needed. **The
second run, below, tested the revised rules.** The proposals below are kept only as a record:

1. **A "confirmed" mark is not enough. A confirmed state must list the exact histories it may
   replace.** #8 says that confirming "tells the nodes to accept" the state. If that is only a mark
   on the state, the state keeps it for good, including in copies. The test put back an older
   **confirmed** fleet file outside the SCS's tools while nodes held a newer history. A node that
   trusted the mark **went back to the old `DEBUG` setting without anyone confirming it**. Nodes that
   checked a list of replaceable history ids kept their settings and showed `MISMATCH`. After an
   operator confirmed the older state, they took it.
   *Proposed then:* confirming creates a new history id. With it, the SCS saves the history ids that it
   may replace: its own previous one, and any that connected nodes reported as mismatched. A node
   accepts a different history only if the history it holds is in that list. If a node that was away
   holds an unlisted history, it shows `MISMATCH` when it returns, and the operator must confirm
   again.
2. **The SCS, not the node, must decide whether there is a mismatch.** #4 tells a node to ignore an
   older revision, while #8 tells it to report a mismatch. When an old snapshot arrived late, nodes
   kept the right settings. But they then **showed `mismatch` although they had the current
   revision**, until the next change.
   *Proposed then:* a node keeps its settings and reports the history and revision it holds and the last
   offer it refused. The SCS compares what the node holds with its own state. It shows a mismatch
   only if the node's history cannot be replaced, or the node has a higher revision in the same
   history. With this change, the late snapshot left both nodes showing `applied`.

**Managed nodes (S6, #12, #15):**

| Check | Result |
|---|---|
| New `logctl`: by PID, discovery and `attach` | Refused with exit code 6. The message names the fleet and address. The JVM's management agent was not started. |
| Released `logctl` (1.1.0-alpha.1) | Discovery finds no LogAperture JVM (exit 3). `--pid` says there is no agent (exit 3), but **does start the management agent**. `attach` loads nothing, but exits 0 and says LogAperture is "starting up". |
| A JMX client connected through that management agent, as JConsole would be (JConsole itself was not run) | No `org.logaperture` beans. The control MBean was reachable only inside the JVM, on a private `MBeanServer`. |
| 11 bad settings (#12), including an unsafe fleet name, and a secret placed in the address or query | All stayed managed, refused `logctl`, created no state file and kept logging. The secret did not appear in any log. |
| No `java.net.http` module | The same, with one clear warning. |
| Misspelled option name (`--scss`) | Starts unmanaged with a warning, as expected. |
| `--scs` given when attaching to a running JVM | The agent does not start. |
| Existing state file with a sticky `DEBUG` (#15) | Not applied. Its contents, times (including last-read), size, inode and folder were unchanged. A control showed that the check detects a read. In a separate run, an ordinary restart applied the `DEBUG` again. #15's startup message was not built. |
| Token file missing, then created | Connects without a restart. |

To handle #12, the agent must look for `--scs` **before** it parses its other arguments. Today, an
unexpected parsing error makes it continue with the defaults, which would leave the node open to
local control.

**Fleets and snapshots (#3–#10, #16–#18):**

| Check | Result |
|---|---|
| Two fleets on one SCS: 5 `KeywordService` nodes (one using lower case) and 3 `SMTPService` nodes, with one node disconnected during changes | All 5 were in one fleet. The disconnected node kept `DEBUG`, refused `logctl`, and took the latest revision when it returned. A change or expiry in one fleet never affected the other. |
| Late joiner, 14 s setting, joined 7 s after the change | Got only the time left: its last `DEBUG` line was within 20 ms of the first node's, about 14 s after the change. |
| Repeated snapshot; old snapshot with no settings | Settings did not change (see correction 2 for the status). |
| `drop` rule on one JUL node and one Logback node | On JUL, the matching lines went from 8 to 0 in 2 s, and back to 8 after a reset. Logback reported **partly applied** (`rules-unsupported`), and a level in the same snapshot still applied. |
| Misspelled fleet | Created with a warning in the log, `list-fleets` and change results. It was removed after its last node timed out, because it had never been changed. |
| `logctl` with an unknown fleet, an unsafe one or none; a `session` change | Refused, and no fleet was created. An unknown name suggested similar ones. |
| Raw requests | Unsafe name: 400. Over the fleet limit: 429. Wrong token: 401. Another fleet in the same session: 403. |
| Deleting a fleet | Refused with a node connected. Allowed with none, and its file and index entry were removed. |
| One fleet on each of two SCSs on one host | The same `--fleet` option worked on each SCS. A token for the other SCS was refused (401). A node with the wrong pin refused the server before sending its token. |
| Changing the join token with two fleets connected | While the server accepted both tokens, nobody was disconnected. Once it stopped accepting the old one, only the node that still had it was refused. It reconnected when it got the new token file, without a restart. |

**Losing and restoring state (#16, and #8 as it was then agreed).** Under the revised #8, nodes would
follow the restored state in each restore case below, without waiting for anyone to confirm:

| Check | Result |
|---|---|
| SCS killed and restarted, with its state intact | Both nodes still in sync. |
| Backup restored with the SCS's tool | Got a new history id. Nodes showed `MISMATCH` until it was confirmed, then took it. |
| Fleet file missing | Shown as `UNAVAILABLE`, and changes were refused. A connected node kept `DEBUG`, and a newly started one used its baseline. After an empty state was confirmed, all three nodes took it. |
| Older confirmed file put back outside the tools | See correction 1. |
| Older file from the same history put back outside the tools | The node held a higher revision, showed `MISMATCH` and kept its settings. |
| **The same, then three more changes while the node was away** | **The node accepted the different state with no warning.** This was a known limit of #8 as then agreed. Detecting it needs a chain of hashes. Under the revised #8, following the restored state is intended. |
| Storage lost, or never set up | The SCS refuses to start. In the lost-storage case, the connected node kept its settings. |
| Crash after the fleet list was saved, but before the fleet's file | The operator got no confirmation. After a restart, the fleet was `UNAVAILABLE`, not new. |
| Node restarted while the SCS was down | Ran at its baseline, then took the fleet's settings when the SCS returned. |

**Other findings for the spec:**

- **Show nodes that are behind as out of date.** At first, the SCS showed a disconnected node as
  `applied`, although that described its older revision. The fixed prototype shows `OUT OF DATE`.
  Until a node times out, it still counts as connected, so a result can say "4 of 5 connected nodes".
- **The engine needs an expiry that does not use the system clock (#6).** The prototype set every
  override as `sticky` in the engine (with the store that saves nothing), and the client timed them
  with `System.nanoTime`. The real engine should do this itself, so that the tier and expiry it
  reports are right.
- **Rule ids:** the engine still gives each rule its own local id, so the client kept a map from SCS
  ids to local ones. The real engine should use the SCS's id.
- **The SCS must send every argument that `logctl` would.** The first drop test failed on the JUL
  node with `IllegalArgumentException`, because the client left `--below` empty and sent a
  sample-full interval of 0. With `logctl`'s defaults for both (`ERROR` and 5 minutes), it worked.
  The two were changed together, so it is not known which one caused the failure. The SCS should
  check each change before saving it, because a bad one fails on every node.
- **Audit:** on each node, changes still show the JVM's account and `source=jmx`, as in question 4.

#### What the second prototype run found

Run later on 2026-11-30 with the revised #4 and #8, in the same way: one machine, JDK 21, and results
checked in **what each application logged**. The nodes used Logback, except for the rule test, which
used JUL. "Control" means the same test with the protection turned off. Each case was run once unless
the text says otherwise.

**The revised rules worked. They also make three protections necessary,** because nodes now follow
whatever the SCS sends. **The maintainer agreed to all three on 2026-11-30:**

1. **A node must compare the whole setting, not only its id, and ids must never be reused (#4).** The
   prototype built rule ids from the revision number. An outside restore made the next change reuse a
   number, and so a rule id. In the control, the node kept its **old** rule but reported `applied` for
   the same revision. The new `drop` rule had no effect (8 matching lines in 2 s). When nodes compared
   the whole setting, the lines stopped (0), even though the id was still reused. *Agreed:* do both:
   compare the whole setting, and use random ids.
2. **State files need a checksum (#8).** A file cut short can still load, with some settings missing.
   In the control, the SCS loaded one of two settings, and **the node removed its sticky `DEBUG` and
   reported `applied`**. With a checksum, the fleet was unavailable and the node kept `DEBUG`. A file
   edited by hand also becomes unavailable unless its checksum is updated. A checksum cannot detect an
   older, valid file. Under #8, nodes should follow that file.
3. **Check the fleet list against the state files at startup (#16).** In the controls, when the list
   was missing or emptied but the state files were still there, the fleet looked new and **the node
   removed its `DEBUG`**. *Agreed then (Q7.6 later replaced
   refusing to start with a maintenance state):* refuse to start if the list is missing, or if a state file is
   not in it. Set-up creates an empty list, and deleting a fleet removes its file before its list
   entry. Both checks worked. Once the list was put back, the node was in sync again.

| Check | Result |
|---|---|
| Older file put back outside the tools (revision 4 to 1), with two nodes connected and one new | All three turned `DEBUG` back on when they joined, with no one confirming. All showed `applied`. |
| The same, then three more changes while a node was away (the first run's known limit) | The returning node held revision 3 and the SCS was at 5. The node removed the old `DEBUG`, which the SCS no longer had. |
| Late messages, sent by the SCS on purpose: a repeat, a lower number, and an earlier session's snapshot **with a higher number** | All were ignored, and `DEBUG` stayed on. Nodes still showed `applied`. |
| Restore command | The preview changed nothing. With `--yes`, the restored state became the next revision, with a log entry. `DEBUG` came back but ended at its **original** expiry time. The setting that had expired did not return. |
| Restoring another fleet's file | Refused. |
| Returning to a deleted fleet | Control (no empty snapshot): the node kept `DEBUG` and showed status `none`. With the empty snapshot: it removed `DEBUG` and showed `applied`. |
| State file cut short, empty, unreadable (no permission) or missing | Unavailable each time, and the connected node kept its sticky `DEBUG`. A change was tried only with the file cut short, and was refused. With the file missing, a new node used its baseline. After a restore, both nodes had `DEBUG`. |
| Timed setting while the state was unavailable | It still expired on both nodes. |
| Starting empty (`start-empty` in the prototype) | Both nodes removed the sticky `DEBUG` without confirming. |
| SCS killed and restarted with the same state | No gap in the node's `DEBUG` lines, which it logs every 500 ms. A shorter gap would not show. |
| Whole volume put back from before the fleet's first change | The fleet looked new, and the node **removed its settings**. This follows #8: the files agree with each other, so the SCS cannot tell. The only sign was `NEW FLEET` in its log. |
| Second SCS on the same storage, on a local disk | Refused to start. Once the first was killed, it started. **This says nothing about network storage.** |

**For the spec:**

- **Keep a copy of a damaged file** before a restore or an empty start replaces it. The prototype
  overwrites it.
- **Save the fleet's display name in the list too.** In the prototype, an unavailable fleet appeared
  in lower case, because its name was saved only in its state file. It stayed that way after an empty
  start.
- **Retry settings that failed.** The prototype does not retry a setting that it could not apply or
  remove until the next snapshot, so a node may not fully match the SCS until then. The code shows
  this, but it was not tested.

**Reruns:** the first run could not test an earlier session's snapshot, because restarting the SCS
had cleared the one to send. It was rerun without a restart. The first restore preview said that it
would remove a setting that had already expired. That prototype bug was fixed, and the preview passed
when rerun. The first fleet-list and whole-volume tests were not valid: old lines in a shared log made
the script continue before the node had joined, so `DEBUG` was never on. They were rerun with a new
log for each start, and the script now stops unless `DEBUG` is on first. Only the reruns are reported.

## Not established

- Questions 1 and 2.
- **From question 7:** everything on Azure except what the B1 rehearsal showed (see "Rehearsal on a
  B1 plan"), and everything with an App Service Environment or AKS. Only Java's file-system type was
  checked, and only on local file systems. See also "Not tested" under "What the hosting prototype
  found".
  Azure Container Instances was not reviewed properly.
- **From question 3:** real timeouts and proxies in an App Service Environment and on AKS, including
  WebSocket idle limits; the image App Service runs for the real app; the app's actual image if it
  is not one of those tested; custom `jlink` runtimes and applications started as modules; a
  WebSocket connection in the images; several commands in one poll; many waiting polls.
- **From the second S4 and S6 run:** the storage lock on network storage, including Azure's, and
  during a rolling update; moving a fleet to another SCS (#18); a crash while deleting a fleet or
  restoring; a late message caused by a real network (the tests had the SCS send old snapshots); a
  restore preview that is out of date by the time it is accepted; and retrying a setting that a node
  could not apply or remove. Most first-run tests that the new rules did not affect were not repeated.
- **From S4 and S6:** changing a node's system clock or the SCS host's (the design uses
  `System.nanoTime` on nodes, but no test changed a clock); a node with no logging context yet
  ("waiting"); a setting that fails while replacing an older one; policy refusals; `trim` rules;
  handler changes that follow a logger; reading from one node (question 4 covered the relay only
  without S6); limits per fleet on connections; moving a fleet to another SCS; a stable name for an
  SCS; managed nodes on WildFly or Log4j 2, and on Windows; any JDK but 21 outside Quarkus; fleets of
  more than 5 nodes; power loss (only a process crash was tested); several operators at once.
- **From question 9:** Quarkus in a container or on Azure; any real production Quarkus application
  (the test application is small); dev mode with the agent, which is not supported; uber-jars and
  other packaging; stopping the client over WebSocket or while it applies a snapshot; a `logctl
  attach` during a reload, when neither marker is set; handler changes that follow a logger, and
  `trim` rules; the extension's own unit tests (not compiled in this build); and the module of its
  own proposed above (the prototype is in `logaperture-startup`).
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

For S4 and S6, the agent, engine and `logctl` were changed in a separate Git worktree and built with
`package`, not `install`. The prototype SCS was about 170 lines of Java, using `jdk.httpserver` over
HTTPS on `127.0.0.1` with long-poll, plain `Properties` text for messages and state files, and file
and directory `fsync`. Nodes were Logback or `java.util.logging` apps on Temurin 21.0.12. The long-poll
hold was 3 s, nodes timed out after 9 s, and expiry was checked every 250 ms instead of every 30 s.
Operators used a small test client that attached to the SCS, not `logctl`. Four results come from
reruns, because of faults in the first runs:

- The first check of the old state file reported changed last-read times, but the check itself had
  read the file after recording them.
- The first rule test had Logback on the JUL app's class path, so the agent waited for Logback. The
  second stopped on the arguments described above.
- The late joiner's expiry was read from its saved log, because the script checked it too late.
- The old-snapshot test was repeated after correction 2.

For question 9, the changed extension was installed into a scratch Maven repository, with `~/.m2`
only read (`maven.repo.local.tail`). LogAperture's artifacts there were checked by checksum and did
not change. Tests were neither compiled nor run. Dev mode ran with Quarkus analytics off.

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

Read on 2026-12-01 for question 7:

- App Service: [TLS](https://learn.microsoft.com/en-us/azure/app-service/overview-tls),
  [app settings](https://learn.microsoft.com/en-us/azure/app-service/reference-app-settings) and
  [shell access](https://learn.microsoft.com/en-us/azure/app-service/configure-linux-open-ssh-session)
- Azure Files: [planning, with the lock table](https://learn.microsoft.com/en-us/azure/storage/files/storage-files-planning),
  [SMB on Linux (`nobrl`)](https://learn.microsoft.com/en-us/azure/storage/files/storage-how-to-use-files-linux)
  and [on AKS](https://learn.microsoft.com/en-us/azure/aks/create-volume-azure-files)
- AKS: [storage concepts](https://learn.microsoft.com/en-us/azure/aks/concepts-storage),
  [Azure Disk](https://learn.microsoft.com/en-us/azure/aks/azure-csi-disk-storage-provision) and
  [internal load balancer](https://learn.microsoft.com/en-us/azure/aks/internal-lb)
- Azure: [disk redundancy](https://learn.microsoft.com/en-us/azure/virtual-machines/disks-redundancy)
  and [Bastion](https://learn.microsoft.com/en-us/azure/bastion/bastion-overview)
- Container Apps: [ingress](https://learn.microsoft.com/en-us/azure/container-apps/ingress-overview),
  [revisions](https://learn.microsoft.com/en-us/azure/container-apps/revisions),
  [storage](https://learn.microsoft.com/en-us/azure/container-apps/storage-mounts) and
  [console](https://learn.microsoft.com/en-us/azure/container-apps/container-console)
- Kubernetes: [Deployments](https://kubernetes.io/docs/concepts/workloads/controllers/deployment/),
  [force-deleting StatefulSet pods](https://kubernetes.io/docs/tasks/run-application/force-delete-stateful-set-pod/),
  [node shutdown](https://kubernetes.io/docs/concepts/cluster-administration/node-shutdown/),
  [access modes](https://kubernetes.io/docs/concepts/storage/persistent-volumes/) and
  [RBAC good practices](https://kubernetes.io/docs/concepts/security/rbac-good-practices/)
