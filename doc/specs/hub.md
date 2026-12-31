# LogAperture Hub: manage a fleet's logging settings centrally

Status: **implemented, final review done 2026-12-09.** Signed off 2026-12-04: C1 and C19 were agreed first, then C2–C18 and C20 as recommended. Built in slices 1–6b (#450–#455, #458) and checked on
Azure in slice 7 (#465, #472); fixes found on the way are listed under each slice. Everything
under "Agreed in the spike" was agreed in [#428](https://github.com/ddeuchert/logaperture/issues/428) and is
restated here as requirements, not reopened.
Issue: [#448](https://github.com/ddeuchert/logaperture/issues/448). Release `1.1.0` (prioritized on
2026-12-04). 1.1.0-beta.1 moves to mid-February 2027 and 1.1.0 to mid-March (C19).
Spike: [`doc/spikes/state-configuration-service.md`](../spikes/state-configuration-service.md) (#428,
closed 2026-12-04). Section and rule numbers below (S1–S6, #3–#18, Q7.1–Q7.10, A1–A12, questions 1–9)
are the spike's.
Parent spec: [`doc/logaperture-spec.md`](../logaperture-spec.md) §9.2 (restrictions compose), §9.8
(authorization is the operating system's), **§9.9 (no outbound connections: amended by this feature,
C18)**, §9.10 (the agent's supply chain), §11.1 (additive within a major), §18.6 (container and
Kubernetes story).
Related: [`instance-identity.md`](instance-identity.md) (#260, the name each node shows),
[`exec-fan-out.md`](exec-fan-out.md) (#429, `--target`, which managed nodes refuse),
[`quarkus-extension.md`](quarkus-extension.md) (#267, the second route that hosts the client),
[`persistence.md`](persistence.md) (a managed node has no local state file).

**The name is LogAperture Hub** (C1, agreed 2026-12-04). The spike called it the State Configuration
Service (SCS); that name is kept only in the spike.

## Functional summary

After this feature, the user will be able to:

- Start every instance of a service with one extra agent option (or Quarkus setting) that names a
  central service and a fleet, for example `--hub=https://10.1.0.4/?fleet=KeywordService`, so that the
  instances' logging is managed in one place.
- Run `logctl` on that service's host and change a logger's level, or add a `drop` or `trim` rule, for
  a whole fleet at once: `logctl --fleet KeywordService set logger com.acme DEBUG for 30m`.
- See one row per instance after each change, showing whether that instance applied it, and which
  instances are disconnected or out of date.
- Read `status`, `list loggers`, `doctor`, `top` and `env` from one instance or every instance of a
  fleet.
- Rely on new instances, and instances that restart, taking the fleet's current settings as soon as
  they connect, including `sticky` ones.
- Run several services as separate fleets on one central service, each with its own settings.
- Set up, back up and restore the central service's state, and repair it when its storage is lost.

Guide pages: a new [**Manage a fleet**](../../guide/fleets/index.md) section (setup on a Linux VM, setup
on AKS, starting managed instances, daily use, backup and restore, repair, troubleshooting), [`logctl` reference](../../guide/reference/logctl.md)
(generated), [agent options](../../guide/reference/agent-options.md),
[Quarkus extension configuration](../../guide/reference/quarkus-extension-config.md),
[JSON output](../../guide/reference/json-output.md), [doctor checks](../../guide/reference/doctor-checks.md),
[audit log](../../guide/reference/audit-log.md), [security](../../guide/concepts/security.md), and the
release zip layout on [Download](../../guide/get-started/download.md).

## Why

A clustered application runs many copies of one JVM. `--target` (#429) reaches them through the
platform's remote shell, but every change is a one-off: an instance that starts later doesn't get it,
`sticky` means one file per instance, and nothing shows which instances drifted. Developers running
services on AKS and an App Service Environment told us (2026-12-04) that a central service is how they
want to manage these fleets: one place that holds each fleet's settings, gives them to every instance
including new ones, and shows who has what.

## Scope

**In scope (1.1.0):**

- The service itself (the **Hub**): a Java program in the release zip, run on a Linux VM or as an AKS
  StatefulSet (Q7.1), with examples for both (Q7.8).
- **Managed nodes**: the agent and the Quarkus extension connect out to one configured hub (S1, S6),
  on a plain JVM (`java.util.logging`, Logback, Log4j 2) and in Quarkus JVM mode (C12).
- **Fleets**: several on one hub, created on demand (S5, #16), each with its own state, revisions and
  audit records.
- **Changes** (#10): levels of exactly named loggers (with the handler changes made when the default
  handlers follow a logger, or `--keep-handlers`), handler levels
  ([`hub-more-commands.md`](hub-more-commands.md)), `drop` and `trim` rules, their resets, and `alter rule`.
  Tiers `for` and `sticky` (#7).
- **Reads** (#10): `status`, `list loggers`, `list handlers`, `list rules`, `doctor`, `top`, `env`, from
  one node or every node of a fleet. No message text crosses the network (S3, C13).
- **Administration**: set up storage, maintenance, backup, restore, compare, rebuild the fleet list,
  start a fleet empty, delete a fleet (Q7.6, Q7.9, Q7.10, #16, C8).

**Out of scope (1.1.0):** `reset --to-native` and recipes (#10: **not available on managed nodes**;
recipes come in 1.2.0, [`hub-more-commands.md`](hub-more-commands.md) M8); changes to some of a fleet's nodes (#3); per-fleet operator permissions (#18);
a locked fleet list (#16); client certificates per node (S2.1); signed commands (S2's reserved field
only); WebSocket (C2); a published container image (Q7.8); an App Service app or Azure Container Apps
as the hub's host (Q7.1); emergency local access to a managed node (#13); moving a fleet between hubs
with a tool (#18); a storage id that catches a wrong disk (C14).

## Agreed in the spike

These are requirements. The spike has the reasoning and the evidence for each.

| Rule | Requirement |
|---|---|
| **S1** | Connecting out is opt-in, to one configured hub. The agent never listens. |
| **S2, Q5** | Nodes verify the hub by **pinned public keys** (SHA-256 of SubjectPublicKeyInfo, more than one allowed) over TLS. The pin replaces CA, host name and expiry checks. The command format reserves a signature field. |
| **S2.1** | One **join token per hub**, for all its fleets. It shows a node may join; it doesn't prove which node it is. Read from a file at each connection attempt (or an environment variable where the platform supplies secrets that way), never from an agent argument or `-D` property. The hub accepts two tokens during a change, and closes sessions that used a revoked one. |
| **S3** | Logger names, levels and counts go through the hub. Message text needs a capability that is off unless granted (C13). |
| **S4, #5** | A node starts at its configured levels and never waits for the hub. It takes the fleet state once connected. No local cache of fleet state. During an outage it keeps its settings until they expire or the JVM stops; nobody can change them on the node meanwhile. |
| **S5, #16, #17, #18** | One hub serves several independent fleets. A fleet is created by the first node that joins with a new name; names are case-insensitive, of limited characters and length, and a limited number of fleets is allowed. `logctl` needs `--fleet` for every change, and for reads of one fleet; on a terminal it may ask. Similar names are warned about. Control is separated by hub, not by fleet. |
| **S6, #12, #15** | A node started with `--hub` is **managed**: direct `logctl` (including `attach`) is refused with exit 6 and a message naming the fleet and address; it registers no platform MBean and sets no `logaperture.version`; it opens no local state file and leaves any existing one untouched. A recognised `--hub` that can't be used still makes the node managed, states the problem once on stderr and keeps retrying where that can help. `--hub` is looked for before any other argument is parsed. |
| **#3** | Every change applies to a whole fleet. Reads may be limited to one node. |
| **#4** | Settings go to nodes as **complete snapshots**, ordered by a per-session sequence; the node takes its session's first snapshot whatever its revision, and ignores lower sequence numbers and older sessions. The hub always sends a snapshot after a join, even an empty one. Each fleet has revisions, saved durably before a change is confirmed. A node compares whole settings, not ids; ids are random and never reused. |
| **#6** | The hub sends the **time left**, not an expiry time; the node counts it down on a monotonic clock. |
| **#7** | Fleet settings are `for` or `sticky`, never `session`. |
| **#8** | The hub is the **single source of truth**: whatever state it has loaded, nodes follow. "No settings" (empty, loaded) and "unavailable" (missing or unreadable file) differ: an unavailable fleet gets no snapshot and refuses changes. Each state file has a checksum. Only one hub may use a set of stored state (a lock). |
| **#9** | If one setting fails, the node applies the rest and reports **partly applied** with a coded reason; with no logging context yet, **waiting**. |
| **#10** | What managed nodes can do in this release: see Scope. Rules report `rules-unsupported` on Logback (#440). |
| **#13** | No emergency local access. Restore the hub, or restart the node without `--hub`. |
| **#14** | Pins and the token file are separate options, not in the URL. The fleet name is in the URL. |
| **Q3** | Clients connect only after the application's logging is ready, and their own errors go to stderr, never through the logging they control, and only when their state changes. Check for `java.net.http` before loading client code. |
| **Q7.1–Q7.3** | Hosts: a Linux VM, or an AKS StatefulSet with one replica, an Azure Disk (`ReadWriteOncePod` where supported) and `Retain`. TLS ends at the hub itself. Back up the private key and give nodes a spare key's pin from the start. |
| **Q7.4** | Refuse known network file systems for storage. |
| **Q7.5** | Regularly check ownership and make a small durable write (overwrite one file in place); stop answering nodes if that fails or is too slow. |
| **Q7.6, Q7.10** | Start in **maintenance** (answer no nodes, allow local repair) when storage isn't set up, the fleet list is missing or doesn't match the files, or when asked. Never set up storage by itself. Leave maintenance by itself only if the problem goes away without a repair. On AKS, live but not ready. |
| **Q7.7** | Operators reach the hub host, not the nodes; on AKS the hub has its own namespace and access rules. |
| **Q7.8** | Ship a Java program with a `systemd` unit, a Dockerfile and AKS manifests as examples. No published image yet. |
| **Q7.9** | If a save might have happened, report the change as **not confirmed** and restart the hub. |
| **Q8** | Borrow OpAMP's shape (an id per agent process, capabilities, status with sequence numbers, config hash, effective vs offered, heartbeats, backoff with jitter, goodbye, size limits); add a request id, a deadline and the fleet id to every message. No package delivery, no restart command, no server-sent connection settings. |
| **Q9** | One client for the agent and the Quarkus extension, in a module of its own that neither `core` nor the extension's runtime depends on beyond shading. The token never becomes a system property. The extension stops the client first, before withdrawing the surface. In Quarkus dev and test mode the client is off unless turned on for that mode. |

## Behaviour

### Starting a managed node

On the agent (names per C1):

```sh
java '-javaagent:logaperture-agent.jar=--hub=https://10.1.0.4/?fleet=KeywordService,--hub-pin=sha256/<base64>,--hub-pin=sha256/<spare>,--hub-token-file=/run/secrets/logaperture-join' -jar app.jar
```

- `--hub=<https URL>?fleet=<name>`: the hub's address and the fleet. `https` only.
- `--hub-pin=sha256/<base64>`: a pinned key. Repeat for a spare (Q7.2). At least one is required.
- `--hub-token-file=<path>`, or `--hub-token-env=<VARIABLE>` (C6): where the join token is read at each
  connection attempt.
- Quarkus: the same settings as `quarkus.logaperture.hub.url`, `.pins`, `.token-file`, `.token-env`, and
  `.dev-and-test` (Q9's opt-in). Any `quarkus.logaperture.hub.*` setting except `dev-and-test` makes the
  node managed (#12).

A managed node's name is its #260 instance name, or, where there is none, the host name (C9). Its
**node id** is random for each engine start (C9).

**Other JVMs in a node's container (#457).** Only a JVM whose agent line carries `--hub` joins. But
`JAVA_TOOL_OPTIONS` is read by every JVM started where it is set, so an agent line put there also
reaches a shell opened with `kubectl exec` or App Service's SSH console, and any other Java program in
the container. Such a JVM loads the agent with the hub settings. It joins only once its logging starts
(the control surface is published, and the client started, when the first logging context is
installed), so a tool that never starts logging (`jcmd`, `java -version`, `logctl`) never connects. A
second program that does log joins as a second node under the same name, with its own node id, and
leaves when it exits. Decided 2026-12-06 (David), from a local run: no code change.

1. *Keep such JVMs out by main class, or join lazily?* No. A JVM that logs under the agent is a JVM
   whose logging is managed, and the tools that prompted the question don't join.
2. *Name duplicates apart (`<pod>#2`)?* No. `status` and other reads already label each node with its
   id when names repeat, and `--node <name>` refuses a repeated name and lists the ids to give instead.
   A change's results do the same (#463). On App Service, the name is the worker's, so a restarted
   instance shares it with its replacement. It stays in a change's results, labelled with its id, until
   the hub forgets it, an hour after it left (slice 7, part 1).
3. *Is `logctl` affected?* No: it never starts logging, so it loads the agent and doesn't join.

The guide says to put the agent on the application's own command (on App Service, its startup command
or `JAVA_OPTS`, which the JVM itself doesn't read), never in `JAVA_TOOL_OPTIONS`, and why.

### The connection

- **Transport (C2):** HTTPS long-poll with `java.net.http`. Each poll is held at most 25 s by the hub
  (configurable, Q3); the node opens its next poll before running what it received, so commands wait at
  most one network round trip.
- **Messages (C3):** JSON, UTF-8, with a fixed list of message types and operations, size limits on
  both sides (C11), and the fleet id, node id, session id and protocol version in every message. A
  command carries a request id, a deadline (counted from receipt on the node, Q4) and a reserved
  `signature` field (S2).
- **Join:** the node sends its fleet, node id, instance name, versions, backend, container and
  capabilities, with the join token. The hub answers with a session id, a session secret that later
  requests in that session must carry (spike question 5), its capabilities, and the fleet's snapshot.
- **Heartbeats:** every poll is one. The hub drops a node after three missed polls (about 90 s, C10) and
  closes its session. The node treats a poll that gets no answer within its own limit as a lost
  connection and reconnects with backoff and jitter (250 ms doubling to 30 s; a refused token or key
  waits longer but never stops, Q6).
- **Goodbye:** on a clean stop the node sends a goodbye with a 500 ms limit, so a planned stop and a
  lost node look different (Q8, C9). A JVM that never gets a stop signal can't say it. App Service's
  built-in Java stack is one case: it runs the application under its own `/bin/init_container.sh` as
  PID 1, which passes no signal on, so its instances are dropped after about 90 s instead (#464,
  slice 7 part 1).
- **Status:** after each snapshot, the node reports the snapshot's session sequence, its revision, and
  per setting `applied`, `failed` (with a code), `waiting` or `unsupported`, plus its effective levels
  for the named loggers (Q8's effective vs offered). A failed setting is retried at the agent's next
  30-second sweep (C22).

### Settings on a managed node

- Every override on a managed node is a fleet setting, held in the engine's existing override slot, with
  `source=hub` (names per C1) instead of `jmx`.
- The engine gains an expiry that counts time left on `System.nanoTime` (#6), and uses the hub's rule
  ids as its own (spike, "Other findings").
- Applying a snapshot replaces the node's fleet settings: missing settings are removed, unchanged ones
  left alone (whole-setting comparison, #4), new ones added.
- The node's state store is `StateStore.noOp()` from the start (S6.2, #15).
- A level setting makes the default handlers that would drop its records follow it, as `set logger` does on
  one JVM ([`default-handlers-follow.md`](default-handlers-follow.md), H9), and they stop following when the
  setting is removed or expires. `-Dlogaperture.followHandlers=false` on the node turns this off (H13). When
  the handlers can't follow (H7, H13), the setting is still applied, and the node's row says why, as `set logger`
  says it on one JVM. Missing until [#478](https://github.com/ddeuchert/logaperture/issues/478): the console
  stayed at its own level.
- A node can join, and apply the fleet's levels, before the framework has set up its handlers: the agent on
  Quarkus, on a small machine. So the default handlers are checked again after every verification sweep, the
  early one at the end of Quarkus's logging setup included, and those that should follow and don't yet, do. One
  that follows already isn't touched or audited again. Missing until
  [#525](https://github.com/ddeuchert/logaperture/issues/525): after a restart the logger was at the fleet's
  level, and the console dropped its records.

### `logctl` on the hub host

`logctl` attaches to the hub locally, as it attaches to an agent today (§9.8), and finds it by the same
discovery. The hub registers its own MBean, `org.logaperture:type=Fleets` (C5), not `LevelControl`, so
an older `logctl` doesn't mistake it for an agent.

```sh
logctl list fleets
logctl --fleet KeywordService status
logctl --fleet KeywordService set logger com.acme DEBUG for 30m --reason "incident 4412"
logctl --fleet KeywordService add rule drop com.acme.noisy --message-contains "retrying" for 2h
logctl --fleet KeywordService reset logger com.acme
logctl --fleet KeywordService doctor --node orders-7d9f-x2lqp
```

- **`--fleet <name>`** is required for every command except `list fleets` and the administration
  commands (#17). On a terminal, `logctl` lists the fleets and asks; with `--json` or `--yes`, leaving
  it out is exit 2. An unknown name is exit 2 and suggests similar ones.
- **Missing parts** of a command are asked for on a terminal, as on one JVM
  ([`guided-commands-every-mode.md`](guided-commands-every-mode.md), #485).
- **`--node <name or id>`** limits a read to one node (#3). It is refused for a change. A name shared by
  two nodes is ambiguous (exit 2), listing their ids.
- **Changes** are saved as the fleet's next revision, then `logctl` waits for the connected nodes to
  report, up to `--wait <duration>` (default 10 s, C6), and prints one row per node:

  ```
  Fleet KeywordService, revision 42 (saved).
  NODE                      STATE        DETAIL
  keyword-5f8c9-2kq4z       applied
  keyword-5f8c9-8wn1d       applied
  keyword-5f8c9-x7p3m       partly       rule r-8f2a: rules-unsupported (Logback, #440)
  keyword-5f8c9-zz91a       out of date  disconnected 4m ago
  3 of 4 connected nodes applied it. 1 node disconnected.
  ```

  A name that two rows share, counting disconnected rows, is followed by the node id in brackets
  (#463). This makes a restarted instance distinguishable from its replacement.

- **Reads** run on every connected node, or `--node`, and print one section per node, like `--target`
  (#429 E2, the shared result shape of E13).
- **`--json`** gives one document per command: for a change, the fleet, revision and a row per node; for
  a read, the same `instances` array as `--target`, under `fleet` instead of `target` (C7).
- **Exit codes (C7):** `0` when the change was saved and every connected node applied it (or the read
  succeeded on every node); `8` when some nodes didn't; `9` when the fleet is unavailable or the hub is
  in maintenance (nothing changed); `10` (new) when the hub may have saved the change but couldn't
  confirm it (Q7.9).
- A command not available on managed nodes (#10) is refused before it is sent: exit 2, naming what is
  available.

### Administration (C8)

Through `logctl` on the hub host, against the same local attach:

| Command | What it does |
|---|---|
| `logctl hub status` | Serving or maintenance and why; storage path, device and file system; lock; fleets and node counts; join tokens accepted; free space |
| `logctl hub setup [--yes]` | Set up empty storage, after showing the disk, file system and a warning (Q7.6); refused once serving |
| `logctl hub serve` | Leave maintenance after a setup or repair, or when maintenance was asked for |
| `logctl hub backup --out <file>` | Write every fleet's state and the fleet list as one file, consistently |
| `logctl hub compare <file>` | Show how a backup differs from the loaded state |
| `logctl hub restore <file> [--fleet <name>] [--yes]` | Show what would change, then make it the next revision; keep a copy of a damaged file first (spike, second run) |
| `logctl hub rebuild-list [--missing <fleet>…] [--yes]` | Rebuild the fleet list from the state files; name fleets whose files are lost, which become unavailable |
| `logctl hub start-empty --fleet <name> [--yes]` | Make an unavailable fleet empty: nodes remove their settings |
| `logctl hub delete-fleet <name> [--yes]` | Delete a fleet with no nodes connected |

Starting the hub itself (C4):

```sh
bin/logaperture-hub --config /etc/logaperture-hub/hub.conf [--maintenance]
```

The config file names the listen address and port, the TLS key and certificate, the token file, the
storage folder (a folder on the mounted disk, not the mount point), and the timing and limit settings
(C10, C11). The hub needs a JDK where `logctl` runs (Q7.7). It sets `sun.net.httpserver.nodelay=true`
before the server classes load (Q4).

### Audit (C17)

- On the **Hub**: one append-only audit file per fleet in its storage, and a line on stdout, for every
  change, restore, empty start and deletion: time, fleet, revision, request id, operator, reason.
- On each **node**: the usual audit line, with `source=hub`, `fleet=<name>`, `revision=<n>`,
  `request=<id>` and `operator=<claimed>`. `principal` stays the JVM's account.
- The **operator** is a claim by the trusted hub (spike question 4): `SUDO_USER` when `logctl` was run
  through `sudo -u`, else `logctl`'s own `user.name`. On AKS through `kubectl exec` it is the container's
  account, so the guide says to put a name in `--reason` there.

### When things go wrong

| Situation | Node | `logctl` |
|---|---|---|
| Hub unreachable | Keeps its settings (#5); retries; one stderr line when its state changes | Can't connect, or shows nodes `out of date` |
| Hub in maintenance | As unreachable | `logctl hub status` says why; changes exit 9 |
| Fleet unavailable (#8) | Keeps its settings; a new node starts at its baseline | Changes exit 9 |
| Bad `--hub` settings (#12) | Managed, refuses `logctl`, logs normally, states the problem once | Node never appears; `list fleets` doesn't show it |
| Wrong pin | Refuses the server before sending the token | Node never appears |
| Wrong or revoked token | Refused (401), retries slowly | Node never appears; the hub log names the refusal |
| Node can't apply a setting (#9) | Applies the rest | `partly`, with the code |
| Restart during an outage | Baseline until it connects | Node shows as new when it joins |

### `doctor` on a managed node

New checks, run through the hub: `hub.connection` (connected, since when, last snapshot), `hub.settings`
(any setting not applied), `hub.http-client-log` (`jdk.httpclient.HttpClient.log` is set, so the
client's traffic appears in the application's logging, Q6), and `hub.routes` (the agent and the
extension both present, with hub settings only on the extension: unmanaged, #12).

### Exec fan-out on managed nodes

`--target` runs `logctl` on each instance, which a managed node refuses (#13). It shows those instances
as failed with exit 6 and the refusal's message, which names the fleet and hub. No change to #429.

## Decisions

All agreed on 2026-12-04: C1 and C19 first, then the rest as recommended. The last column is what was agreed.

| # | Decision | Options | Agreed |
|---|---|---|---|
| C1 | **The name. AGREED (2026-12-04): Hub.** It appears in options, properties, commands, the program, the module, the protocol and the guide, and is hard to change later. | (a) **Hub**: "LogAperture Hub", `--hub=`, `quarkus.logaperture.hub.*`, `logctl hub …`, `bin/logaperture-hub`, `source=hub`. (b) **Fleet service**: `--fleet-service=`, `logctl fleet-service …`. (c) **Control server**: `--control-server=`. (d) Keep **State Configuration Service** / `--scs`. | **(a) Hub.** Short to type and say, reads well in every place it appears (`--hub=https://…`, `logctl hub status`), and says what it is: where the nodes connect. "Fleet" stays the word for a group of nodes. (d) is accurate but an acronym users must learn. |
| C2 | **Transport.** | (a) HTTPS long-poll only, WebSocket later if the Azure checks need it. (b) WebSocket only. (c) Both from the start. | **(a).** The hub stays on the JDK's `jdk.httpserver` with no dependency, a revoked token takes effect at the next request, and each request finishes inside platform idle limits (spike Q3). Messages are independent of the transport, so WebSocket can be added. |
| C3 | **Message encoding.** | (a) JSON, with a small strict reader and writer in the shared protocol module (depth, size and number limits; no reflection; only the fixed message types). (b) A line-based key/value format. (c) Protobuf with a hand-written codec. | **(a).** Readable in logs and tests, enough for the open types the MXBean uses, and no dependency (§9.10). `logctl` already writes JSON; the reader is new code to fuzz in tests. (b) gets awkward for lists of rules. (c) costs an encoder for no interoperability (Q8). |
| C4 | **Modules and packaging.** | (a) Three new modules: `logaperture-hub-protocol` (messages, JSON, no dependencies), `logaperture-hub-client` (the node side; used by `logaperture-startup`, shaded into the agent and the extension), `logaperture-hub` (the server program, `jdk.httpserver`). The release zip gains `bin/logaperture-hub`, `lib/logaperture-hub.jar` and `examples/hub/` (systemd unit, Dockerfile, AKS manifests). The hub jar is published to Maven Central like the others (`org.logaperture:logaperture-hub`, the shaded jar the zip ships; issue #456). (b) One module for client and server. | **(a).** Keeps server code out of every application JVM (Q9, §9.11's absence beats configuration), and the client out of `core` so an embedder gets no network code. Names follow C1. *Launcher name confirmed 2026-12-04:* `bin/logaperture-hub`, not `logctl-hub`. "ctl" names the client, and `logctl-hub` would be one hyphen from the `logctl hub …` admin commands. |
| C5 | **How `logctl` reaches fleets.** | (a) The hub registers a new MXBean, `org.logaperture:type=Fleets`, with fleet-scoped operations that return a row per node; `logctl` detects it in discovery and uses it when `--fleet` or a `hub` command is given. (b) The hub impersonates `LevelControl` for one selected node, as the prototype did. | **(a).** Changes are for the whole fleet (#3), so the results are rows, and the selector travels with each call (spike question 4: shared selection isn't safe with several operators). A typed error code in each row keeps `logctl`'s exit codes right, which (b) lost for policy refusals. |
| C6 | **Defaults that `logctl` and nodes need.** | `--wait` default 10 s after a change; `--hub-token-env` alongside `--hub-token-file` for App Service (whose settings arrive as environment variables). | **As listed.** 10 s covers one poll round trip on every connected node with room to spare. App Service has no secrets file mount for a token without extra setup, so the variable is needed there; the guide prefers the file elsewhere. |
| C7 | **Results and exit codes.** | (a) Per-node rows; `--json` shares #429's document shape under `fleet`; exit `0` all applied, `8` some didn't, `9` fleet unavailable or maintenance, **new `10`** not confirmed (Q7.9). (b) Exit 0 once saved, whatever the nodes did. | **(a).** "Saved but 1 of 13 nodes failed" is what a script needs to see. A change is still saved when exit is 8; the message says so. `10` is the case the operator must check by hand. |
| C8 | **Where administration lives.** | (a) `logctl hub …` subcommands over the same local attach; the hub process runs in maintenance, so there is always something to attach to (Q7.6). (b) The hub program's own command line, run while it's stopped. | **(a).** One tool and one access path, the same OS-level authorization (§9.8), and repairs work on AKS through `kubectl exec` without scaling to zero. Only starting the hub uses its own launcher. |
| C9 | **Node identity across restarts and reloads.** | (a) A new random id for each engine start (a Quarkus reload is a new node); goodbye on stop: the extension's stop step, and a shutdown hook on the agent, both with a 500 ms limit. The display name is the #260 instance name, else the host name. (b) Keep the id across reloads. | **(a).** The prototype showed (a) working on six reloads; the goodbye keeps the old node from lingering. The agent's hook only sends the goodbye and never logs. A missing #260 name was `null` in the prototype, so the host name is the fallback. |
| C10 | **Timings** (all configurable on the hub; poll hold and backoff cap on nodes). | Poll hold 25 s; a node dropped after 3 missed polls; client backoff 250 ms doubling to 30 s with jitter; storage check every 5 s with a 15 s limit (Q7.5); maintenance recheck every 5 s (Q7.10). | **As listed.** 25 s stays under the 4-minute Azure load-balancer idle limit with a wide margin (Q3). On the Azure VM, `fsync` had a p99 of 32 ms and a slowest of 35 ms (A8), so 15 s won't trip on a slow disk while still bounding how long a detached hub answers. |
| C11 | **Limits.** | Fleets per hub, nodes per fleet and per hub, message size, settings per fleet. All configurable. | **100 fleets, 1,000 nodes per fleet, 5,000 per hub, 1 MiB per message, 1,000 settings per fleet.** Generous for the target fleets (13 instances in the first ASE), small enough that a bad deployment script can't exhaust the hub. Each is a setting. A refused join says which limit. |
| C12 | **Which nodes can be managed in 1.1.0.** | (a) Plain JVM (`java.util.logging`, Logback, Log4j 2) and Quarkus JVM mode, agent or extension; WildFly refuses `--hub` with a clear message and runs unmanaged. (b) Everything the agent supports, WildFly untested. | **(a).** These are the AKS and ASE targets, and what the prototype ran. WildFly's multi-context broadcast and its handler names need their own look. Refusing is safer than an untested managed mode; it can be added on request. **Superseded for WildFly** by [`hub-wildfly.md`](hub-wildfly.md) (#473): a standalone WildFly server is managed like any other node. |
| C13 | **Message text (S3).** | (a) Nothing that carries message text crosses in 1.1.0: `top` without message samples, storms not available (#10). The capability comes with the first command that needs it. (b) Add the capability now, off by default. | **(a).** No 1.1.0 command needs text, and an unused capability is a setting to get wrong. |
| C14 | **A wrong but valid disk (Q7.10).** | (a) Later. (b) Now: setup writes a storage id, and the config file names the expected one. | **(a).** Not prototyped, and the guide's setup steps (state in a folder on the disk, not the mount point) catch the common case of a missing disk. Filed as [#449](https://github.com/ddeuchert/logaperture/issues/449). |
| C15 | **Several hubs on one host.** | (a) Discovery lists each hub with its configured name; `logctl --hub <name>` picks one for scripts; on a terminal `logctl` asks. (b) `--pid` only. | **(a).** A PID changes at every restart (#18, "For the spec"). |
| C16 | **Protocol versions.** | (a) A protocol version in every message plus capabilities in the join (Q8). Within a major, any node and hub versions work together: each uses only what both declare. A node with a newer major is refused at join with a message naming both versions. (b) Require the same release. | **(a).** Matches §11.1's additive rule and lets a fleet be upgraded node by node. |
| C17 | **Operator identity.** | (a) A claimed operator from `logctl` (`SUDO_USER`, else `user.name`), recorded on the hub and on each node as `operator=`; the engine gains a per-call identity (Q9). (b) Nothing beyond `--reason`. | **(a).** Better than recording the hub's account on every change (spike question 4). It is a claim, documented as such: anyone who can attach can claim any name. A verified identity comes with per-fleet permissions (#18). |
| C18 | **§9.9's wording.** The parent spec says "the agent never transmits anything. No outbound network connections, ever." | (a) Amend: the agent never listens; it connects out **only** when the operator configures a hub, to that one address, verified by a pinned key, carrying logger names, levels, counts and diagnostics but no message text unless a capability is granted (S1, S3). The capture-bundle rules stay. (b) Leave §9.9 and treat the client as a separate product. | **(a).** The claim must stay verifiable by inspection, so it is restated precisely rather than dropped. The amendment lands with the code (CONTRIBUTING). |
| C19 | **The 1.1.0 dates. AGREED (2026-12-04): (a), dates moved in §17.1.** 1.1.0-beta.1 (feature freeze) was early January 2027 and 1.1.0 late January. This feature is the largest since 1.0. | (a) Move them: beta.1 when the hub is feature complete (estimated mid-February 2027), 1.1.0 about a month later. (b) Keep the dates and ship the hub as a preview in 1.1.0, finished in 1.1.x. (c) Keep the dates and cut scope to levels only. | **(a).** A preview of the component that holds the only copy of a fleet's settings is a hard thing to support. (c) drops rules, which leaves a log flood with no answer (#10). The estimate is refined after slice 1. |
| C20 | **Slices.** | See "Slices". | **As listed.** Each slice lands on `develop` behind nothing user-visible until slice 3, so 1.1.0 pre-releases can go out meanwhile. |

## Slices

The issue stays at **In progress** until the last slice's review (multi-slice rule).

1. **Protocol and the hub's storage.** The protocol module (JSON reader and writer, limits, names),
   the hub program with its config file, TLS, the lock, Q7.4–Q7.6, Q7.9, Q7.10, the fleet list and state
   files with checksums, the `Fleets` MXBean's administration operations, and `logctl hub status`,
   `setup`, `serve`. No nodes yet.
2. **Managed nodes.** The node messages and the client module; `--hub` parsed first; managed mode (no platform MBean, no
   markers but its own, `noOp` store, `logctl` and `attach` refused); join, poll, heartbeat, backoff,
   goodbye; the engine's monotonic expiry, hub rule ids and per-call identity; applying snapshots and
   reporting status.
3. **Fleet changes from `logctl`.** `--fleet`, `list fleets`, set and reset logger levels, `drop` and
   `trim` rules, `alter rule`, results and exit codes, audit on both sides, similar-name warnings.
4. **Reads.** `status`, `list`, `doctor` (with the `hub.*` checks), `top`, `env`, per node and per fleet.
5. **Quarkus.** The extension's settings, the client's start and stop, dev and test mode.
6. **Backup and repair, examples, guide.** `backup`, `compare`, `restore`, `rebuild-list`,
   `start-empty`, `delete-fleet`; the `systemd` unit, Dockerfile and AKS manifests; the guide section.
7. **On Azure.** The checks below, then the guide's captured examples.

### Slice 1, as built (2026-12-05)

What slice 1 settled that the sections above leave open. Nothing here changes an agreed decision.

- **Modules.** `logaperture-hub-protocol` holds the JSON reader and writer (`org.logaperture.hub.protocol`),
  the name rules, and the control interface `logctl` uses (`org.logaperture.hub.control`:
  `HubControlMXBean`, its data types and `HubRefusedException`, whose code picks `logctl`'s exit code).
  The node messages join it in slice 2. `logaperture-hub` is the program; its build refuses a dependency
  on the agent, the engine, `startup` or `logctl`. Neither is published yet (slice 6).
- **JSON (C3).** Only whole numbers that fit a `long`; duplicate keys, unpaired surrogates and text
  after the value are refused. Limits: 1 MiB of text, 32 levels, 64 KiB per string, 100,000 values. The
  writer has no whitespace and keeps map order, so the same value always gives the same text.
- **Names (#16, C15).** 1 to 64 ASCII letters, digits, `.`, `_` and `-`, starting with a letter or digit;
  compared and stored in lower case (`Locale.ROOT`).
- **Config file.** A properties file: `name` (default `hub`), `listen` (default `0.0.0.0:8443`),
  `tls.keystore` (PKCS#12 with exactly one key), `tls.keystore.password-file`, `storage`,
  `storage.check.every` (5 s), `storage.check.limit` (15 s, at least twice `every`) and
  `maintenance.recheck.every` (5 s). Relative paths are resolved against the file's folder. An unknown
  key is an error, and every problem is reported at once.
- **The process.** `logaperture-hub --config <file> [--maintenance]`. Exit 2 when it must not run (bad
  config, keystore or address; the storage locked by another hub or on a network file system); exit 3
  when it stopped answering nodes to be restarted (Q7.5, Q7.9). It logs one line per event on stdout,
  including its key pin at start.
- **Health checks (Q7.6).** On the HTTPS listener: `/live` is 200 while the process runs, `/ready` only
  while serving.
- **Storage layout.** In the `storage` folder: `hub-storage.json` (written last by setup), `fleets.json`
  (the list, with display names), `fleets/<name in lower case>.json`, `hub.lock` and `owner`. Every
  JSON file carries `"checksum":"sha256:<hex>"` over its other members as the writer writes them.
  Saves write a temporary file, sync, rename, then sync the folder; a failure at the rename or after is
  "may have happened" (Q7.9).
- **Network file systems (Q7.4).** Refused: `cifs`, `smb`, `smb2`, `smb3`, `smbfs`, `nfs`, `nfs4`, `9p`,
  `afs`, `ceph`, `glusterfs`, `lustre`, `gpfs`, `beegfs`, `davfs`, `ocfs2`, `gfs2`, and the FUSE
  `sshfs`, `s3fs`, `blobfuse`, `blobfuse2`, `glusterfs` and `davfs`. Any other type, including other
  FUSE file systems, is allowed.
- **Maintenance reasons**, as `status` codes: `storage-missing`, `storage-failed`, `not-set-up`,
  `storage-damaged`, `list-missing`, `list-damaged`, `unlisted-file`, `stray-file` (a `.json` file in
  `fleets/` whose name isn't a fleet's key, such as `orders copy.json`), plus `requested` and `repaired`
  while waiting for `serve`. A fleet whose file is missing or damaged is unavailable without stopping
  the others (#8).
- **Setup** needs the folder to exist and to be empty apart from the lock and owner files and an empty
  list (left by a setup that stopped before its marker). It shows the device, file system and free
  space, and warns before it asks.
- **Storage checks (Q7.5)** rewrite a 64-byte `owner` record in place, checking the id first; a
  watchdog on another thread stops the hub when no check has succeeded within the limit, counted from
  the start of the last good one. The lock is taken again only when the folder itself has changed (its
  file key: device and inode on Linux).
- **Hung storage outside the checks.** Every storage call the hub makes in maintenance, or for a
  `logctl hub` command, runs on its own thread and gets at most `storage.check.limit`; past it the
  hub exits 3, so neither `logctl` nor the platform waits on it. A save that runs out of time is
  reported as not confirmed. After a storage failure the hub leaves its lock for the process exit to
  release, and forces the exit if shutdown is still stuck 10 s later. A hub that is stopping refuses
  every command.
- **Never creating the folder.** Saves create `fleets/` when it is missing, but never the storage
  folder itself.
- **`logctl hub`.** `logctl hub status|setup|serve [--hub <name>] [--pid <n>] [--json] [--yes]`. Hubs are
  found by `logaperture.hub.version` and `logaperture.hub.name`, which the hub sets; agent discovery
  doesn't list them. Exit codes: 9 in maintenance or when the hub can't do it now, 2 for a request that
  doesn't apply (setup on a serving hub), 10 when a save may have happened or the connection was lost
  during setup.

### Slice 2, as built (2026-12-05)

What slice 2 settled that the sections above leave open. Nothing here changes an agreed decision.

- **Modules.** `logaperture-hub-client` holds the node side and depends only on the protocol module. It
  reaches the agent through `logaperture-startup`, which shades into the agent jar; `core` doesn't depend
  on it (Q9). The client's classes that use `java.net.http` are loaded only after the module is found.
- **Endpoints.** `POST /v1/join`, `/v1/poll` and `/v1/leave` on the hub's HTTPS listener, JSON bodies of
  at most 1 MiB. The join token travels in `Authorization: Bearer`, the session secret in a
  `LogAperture-Session-Secret` header, so message bodies hold no secret and can be logged. Refusals are
  an HTTP status with a JSON body naming a code: 400 `bad-message`, 401 `bad-token`, 403 `bad-secret`,
  409 `protocol`, 410 `session-ended` (join again), 429 `limit`, 503 `maintenance`. Every message has
  `protocol: 1`; readers ignore members they don't know (C16).
- **Settings on the wire.** A setting is a `level`, `drop` or `trim` on one logger, `for` or `sticky`
  (#7), with an id of letters, digits, `-` and `_`, a reason, the operator and when it was made. The hub
  stores `expiresAtMillis`; snapshots carry `timeLeftMillis` instead (#6). Nodes compare settings as a
  whole, ignoring the id and when each was made, and count two ends within 2 s as the same (#4).
  A snapshot holds at most 1,000 settings. No text in a message may hold a control character or a line or
  paragraph separator, since texts end up in log and audit lines (C17).
- **Hub settings.** New config keys: `tokens.file` (required), `poll.hold` (25 s), `nodes.drop-after`
  (90 s, at least twice `poll.hold`), `limits.fleets` (100), `limits.nodes-per-fleet` (1,000) and
  `limits.nodes` (5,000) (C10, C11). The token file holds one or two tokens of at least 16 characters, one
  per line. The hub keeps only their SHA-256 and compares in constant time. It reads the file again every
  `maintenance.recheck.every`, and a session whose token is gone gets 401 at its next request (S2.1). A
  file that can't be used (unreadable, empty, or with a bad token) changes nothing once tokens have been
  accepted: the problem is logged and the last good tokens stay, so a file caught half rewritten doesn't
  disconnect the fleet. A stored setting that doesn't read, or more than 1,000 settings, makes the fleet
  unavailable (#8), and a change that would leave more than 1,000 is refused.
- **Fleets created by a join (S5).** The fleet file is written first, then the list, as one timed
  storage call; one that may have happened is "not confirmed" (Q7.9) and the node is refused with 503.
  When the list certainly wasn't saved, the new fleet file is removed again, so the next start doesn't
  find a file the list doesn't name.
  `logctl hub status` gains a `NODES` column.
- **Sessions.** A join with a node id that already has a session replaces it; the old session's held
  poll gets 410. A poll is held until the fleet changes or `poll.hold` passes; a fleet change answers
  every held poll of that fleet at once. Replies to polls other than the request's own are written each
  on a thread of its own, so a node that stops reading its connection holds up no other node and no hub
  lock. Refusals are logged at most once a minute per address and code.
- **The client.** Backoff 250 ms doubling to 30 s with jitter; a refused token or key waits 60 s, a
  protocol mismatch 5 min, and neither stops (Q6). The token is read from its file or variable at each
  join. It writes one stderr line when its state changes (connected, not connected and why) and never
  logs through the logging it controls (Q3). A JVM shutdown hook sends the goodbye with a 500 ms limit
  and writes nothing (C9). Settings that failed or are waiting are tried again every 30 s (C22).
- **Why a node isn't connected, in plain words** ([#486](https://github.com/ddeuchert/logaperture/issues/486)).
  The "not connected" line names the cause in the reader's words and ends `Keeping the current settings and
  trying again.`, since every cause is retried and the node keeps what it holds. The causes, as the JDK's
  HTTP client reports them on Java 17, 21 and 25 (checked 2026-12-16):

  | Cause | The JDK says | The line says |
  |---|---|---|
  | Nothing listens at the address (hub stopped, host up) | `ConnectException` from a `ClosedChannelException` | `the hub isn't accepting connections` |
  | Nothing answers the connection (host off or unreachable) | `HttpConnectTimeoutException`, or `ConnectException` ← `NoRouteToHostException` (no route, or no ARP answer on the same subnet) | `nothing answered at that address: the host may be off or unreachable` |
  | The hub closed the connection (it stopped or restarted) | `EOFException` in the chain | `the hub closed the connection` |
  | Connected, no answer within the limit | `HttpTimeoutException` | `the hub didn't answer in time` |

  A firewall that rejects the connection answers like a closed port, so the first row can mean that too.
  Any other cause keeps the JDK's own message (or the exception's name when it has none); the hub's
  refusals and the pin check keep their own wording.
- **Applying a snapshot.** The client keeps the diff: settings it holds unchanged are left alone; new
  ones are applied first, then old ones removed, so a level that replaces another on the same logger
  never lets the logger fall back in between. Only settings that were applied are removed. The status
  names each setting's result and, for each level setting, the logger's effective level.
- **The engine.** A `for` setting made in this run of the engine ends on `System.nanoTime`: each expiry
  the engine computes also records a monotonic deadline, and the sweeps use it; what is shown and audited
  stays wall-clock time (#6). This is on wherever the containers' sweeper runs. A fleet rule keeps the
  hub's id in every context; ids of the engine's own form (`r<n>`, `vendor:…`) and ids already in place
  are refused, and a rule changed under the same id is removed before the new one is added. Each fleet
  change runs with source `hub`, so the override or rule shows `source=hub`; the audit line keeps the
  JVM's account as `principal` and adds `fleet=<name> revision=<n> operator=<claimed>` (C17). `request=`
  comes with slice 3, whose `logctl` changes carry a request id.
- **Managed mode (S6).** Any `--hub`, `--hub-pin`, `--hub-token-file` or `--hub-token-env` argument makes
  the JVM managed; the arguments are searched for before they are parsed. A managed node opens no state
  file, registers no MBean, and sets neither `logaperture.version` nor `logaperture.waiting`. It sets
  `logaperture.managed.fleet` and `logaperture.managed.hub` instead, and its startup line ends `managed by
  hub <address>, fleet <name>`. Settings that can't be used, or a runtime without `java.net.http`, are
  stated once and the node stays managed (#12). A standalone WildFly server is managed too
  ([`hub-wildfly.md`](hub-wildfly.md), #473, which replaced C12's refusal).
  Rules on a node with Logback report `unsupported` with code `rules-unsupported` (#10, #440).
- **`logctl` on a managed node.** A command with `--pid`, `logctl attach`, and discovery that finds only
  managed nodes exit 6, naming each node's fleet and hub. With other JVMs to choose from, managed nodes
  are left out of discovery; when none is ready, they are named beside the waiting ones.

### Slice 3, as built (2026-12-05)

What slice 3 settled that the sections above leave open. Nothing here changes an agreed decision.

- **The `Fleets` MXBean** gains `change(fleet, change)` and `results(fleet, revision)` (and, with #485,
  `settings(fleet)`: the fleet's settings now, for `logctl` to pick from). A change travels as
  one JSON document (a `FleetChange`: `set-level`, `reset-logger`, `reset-loggers`, `add-rule`,
  `alter-rule`, `reset-rule`, `reset-rules`), so new kinds don't widen the interface. Refusals keep their
  code across JMX: `not-applicable` (exit 2), `unavailable` (exit 9), `not-confirmed` (exit 10). A fleet
  the hub doesn't have is `not-applicable`, so exit 2 as the `logctl` section says.
- **The hub works out the next settings** from the change and the fleet's current ones, by `logctl`'s
  rules on one JVM: a logger has one level, set again in place; `reset logger` removes its level and the
  rules on it; a reset keeps `sticky` settings unless `--include-sticky`, and says so; `alter rule` changes
  only what it names and keeps the rule's id (the node removes the old rule first, as slice 2 provides).
  `logctl` fills in the defaults first (`--below ERROR`, the sample interval, `for 4h`), so the hub stores
  what was meant. A change that changes nothing saves no revision and is exit 0, saying so: a reset
  with nothing to reset, an `alter rule` that asks for what the rule already is, or a `sticky` level set
  again with the same reason (`for` again restarts its time, which is a change).
- **Ids** are `l-` or `r-` and 8 random hex digits, unique among the fleet's settings. Rule ids are what
  `alter rule` and `reset rule` take; `add rule` prints the new one (`ruleId` in `--json`).
- **Results.** Each node is `applied` (reported the revision, every setting applied), `partly` (reported
  it, with what didn't apply and why) or `out of date` (an older revision, nothing reported yet, or
  disconnected). The hub remembers a disconnected node for an hour, so a change shows nodes that just
  left. `logctl` asks the hub every 200 ms until no connected node is out of date or `--wait` ends;
  `--wait 0` saves and doesn't wait. Exit 8 needs a connected node that didn't apply it; with none
  connected the change is saved and exit 0. If the hub can't say how the nodes stand after saving (it is
  stopping, say), `logctl` shows the saved change with a note and exits 8, never 9.
- **Without `--fleet`** (#17). `--hub <name>` alone makes a line a fleet line. When discovery finds no
  LogAperture JVM of any kind (none ready, waiting, managed, or that it couldn't look at) and a hub runs
  on the host, the command goes to the hub; otherwise discovery's own message stands. Either way, on a terminal `logctl` lists
  the fleets and asks; with `--json`, `--yes` or no terminal it is exit 2 naming the fleets.
- **Similar names** (#17): the same once case, `.`, `_` and `-` are ignored, or at most two letters apart
  (one, for names of four letters or fewer). An unknown `--fleet` suggests them; `list fleets` warns about
  each similar pair; the hub logs a warning when a node creates a fleet that looks like another.
- **Not yet with `--fleet`:** reads (`status`, `list`, `doctor`, `top`, `env`) are exit 2 until slice 4,
  and so is `--node`, which is refused for a change in any case (#3). Commands not available on managed
  nodes (#10), `--to-native` and the `session` tier are exit 2, naming what is available.
- **Audit (C17).** After each save the hub appends one JSON line to `audit/<fleet key>.log` in its
  storage (time, fleet, revision, request id, operator, reason, the change and what it did) and writes the
  same line to stdout after `audit `. If the file can't be written, the change stays saved and `logctl`
  shows a note. A fleet holding a setting the hub can't read refuses changes as unavailable. Each
  setting carries the request id of the change that made it, and each snapshot the
  request id and operator of its revision, which the fleet file keeps, so a node audits `request=<id>`
  and a removal under the change that removed it: the snapshot's request when its revision is the one
  after the node's last and the setting hadn't ended by itself, the altering change's for a rule altered
  under its id, and otherwise none (the setting's own operator is audited).
- **Operator.** `SUDO_USER` when set, else `user.name`, as `logctl` runs.
- **`Setting.Match.below`** is the most severe level a rule applies to (`--below ERROR` is `WARN`), as
  the engine takes it.
- The guide's how-to for fleets comes with slice 6, with the hub in the release zip. The `logctl`
  reference gains the `fleet` topic now.

### Slice 4, as built (2026-12-05)

What slice 4 settled that the sections above leave open. Nothing here changes an agreed decision.

- **How a read runs.** `logctl` runs its own command, as it would against one JVM, once per node. Each agent
  operation the command calls goes to that node through the hub, so a node's section, text or `--json`, is
  what the same command prints on one JVM (#429 E2). The `Fleets` MXBean gains `nodes(fleet)` and
  `read(fleet, node, read)`.
- **What a node answers** (#10, C13): only the operations `status`, `list loggers`, `list handlers`,
  `list rules`, `doctor`, `top` and `env` call (`listLoggers`, `listHandlers`, `listHandlerOverrides`,
  `listRules`, `diagnose`, `topLoggers`, `environmentReport`). None changes anything, and none carries
  message text. Both `logctl` and the node refuse any other. Storm detection isn't asked for, so `status`
  leaves out its line and `doctor` its pointer. Any other command with `--fleet` is exit 2, naming the
  changes and the reads, and so is `--wait` on a read.
- **On the wire.** A read goes out in a poll reply (`reads`), only to a node that declared the `reads`
  capability: at once when the node's poll is held, else with its next poll. A node runs its reads one at a
  time on a thread of its own, so its next poll is already open, and answers at `POST /v1/answer` with the
  result or a code (`refused`, `invalid`, `denied`, `failed`, `too-large`). A read carries `timeLeftMillis` (10 s from `logctl`,
  at most 60 s), counted from when the node received it; a node skips a read whose time has passed. The
  hub keeps at most 64 reads waiting for one node, and a node that disconnects fails its reads at once.
  Reads work in a fleet that is unavailable (#8), since its nodes are still there; in maintenance there
  are none.
- **Results** cross as JSON of the operation's JMX open data: a composite is an object, a list an array,
  a fraction or big number a string, a date its milliseconds. `logctl` reads them back with its own copy
  of the interface's types, keeping the items both sides know, so a node of another version within the
  major reads as it does over JMX (§11.1).
- **Output.** One section per node, `=== <name> ===`, by name, with the id after the name when two
  connected nodes share it; then `N of M nodes done[, K failed].` With `--json`: `fleet`, then
  `instances` as `--target` gives them, each with the node's id in `node`, then `skipped` (always empty),
  `succeeded` and `failed`. A node that didn't answer (it disconnected, was too slow, is too old for reads,
  or its answer was too large) has `exitCode` `null` and the reason in `error`.
- **Exit codes** follow `--target` (E9): 0 when the read worked on every node, the nodes' code when
  every node failed with the same one, else 8. No connected node is exit 3, as no JVM is on one host.
- **`--node`** takes a node's name or its id. A name two nodes share is exit 2, listing their ids; a name
  no connected node has is exit 2, listing the connected ones.
- **`doctor`'s `hub.*` checks** come from the node's client: `hub.connection` (the fleet, the hub, since
  when, the last snapshot's revision), `hub.settings` (`WARNING` for a failed setting, `INFO` when the rest
  only wait or aren't supported there) and `hub.http-client-log`. `hub.routes` needs the Quarkus
  extension, so it comes with slice 5. The doctor checks page lists the three.
- **The node's side.** A managed node builds the same control surface as an unmanaged one, without recipes
  (#10), and registers it nowhere (S6); reads run against it, with the client's findings added to
  `diagnose`. So `doctor` through the hub has no `recipe-files` check.
- **Failures.** An operation that fails on the node is told apart as on one JVM: a refused argument (a bad
  filter) is exit 2, a policy refusal exit 6, anything else exit 1. A node that stops answering partway
  through a command fails that node's read at its first unanswered call, so its section never passes as
  done with a part missing, and the read doesn't wait again.
- **Reads the node can't take.** A node reads each read in a poll reply on its own. One it can't take (a
  newer hub's argument type or time limit, C16) is refused in its answer; the rest of the reply, the
  snapshot included, is applied as usual.
- **Time and size.** A read that waited for the node's next poll goes out with the time the hub still
  waits for it, and not at all once that has passed. A node checks its answer as the hub will (1 MiB of
  UTF-8, the reader's limits) and sends `too-large` when the hub would refuse it, so `logctl` says so
  rather than that the node didn't answer.
- The JSON output page's sections for fleets come with slice 6's guide work, captured from a real run.

### Slice 5, as built (2026-12-05)

What slice 5 settled that the sections above leave open. Nothing here changes an agreed decision.

- **Settings.** `quarkus.logaperture.hub.url`, `.pins` (a list: a spare key after a comma), `.token-file`,
  `.token-env` and `.dev-and-test` (default `false`). They are passed to the client as they are, never as
  system properties, so the token's path or variable is never a property either (Q9).
- **Which settings make a node managed (#12).** Any of the mapping's values, or any configuration name that
  is `quarkus.logaperture.hub.<anything>` or its environment variable, except the opt-in. A blank value,
  which Quarkus reads as none, and a misspelled name both count. A name for another profile (`%prod.…`,
  `_PROD_…`) doesn't: the active profile's come without the prefix. Names that can't be listed count as a
  hub setting, so a node never falls open because its configuration couldn't be read. A problem with the settings is
  stated once, naming the property as the extension calls it (`quarkus.logaperture.hub.url needs the
  hub's address…`), and the application starts and logs as usual.
- **Dev and test mode (Q9).** The build's launch mode decides. Without the opt-in, an application with hub
  settings is an ordinary node, open to `logctl`, with one warning that names the opt-in. With it, it is
  managed as in production.
- **Start and stop (Q9, C9).** The extension makes the node managed after it claims the JVM and before
  the container opens a state store, then starts the client where the agent does, once the surface would
  be published. It adds no shutdown hook: its stop step stops the client first (goodbye within 500 ms),
  then withdraws the surface and the rest, and leaves managed mode last, so a dev-mode reload decides
  afresh from its settings. Each start is a new node id, as agreed. Withdrawing the surface no longer asks
  the platform MBean server about a bean a managed node never registered, which started that server at
  shutdown (spike, "Run inside Quarkus"). The client's stop also shuts its `HttpClient` down on JDK 21 and
  later, by reflection since the build targets 17. The whole stop, goodbye included, shares the one
  500 ms limit (C9).
- **The agent and the extension together (#12).** The agent runs the JVM, and the extension's hub
  settings are ignored. The extension says so once on stderr, naming whether the agent's own `--hub`
  manages the JVM, and sets `logaperture.extension.ignoredHub` (the address as given, never secret,
  #14). `doctor` then reports `hub.routes`: `WARNING` when the JVM isn't managed, `INFO` when the agent's
  `--hub` manages it. It is process-wide, like the agent-order checks, and appears on a plain
  `logctl doctor` as well as through the hub. The same happens when a `logctl attach` takes the JVM in
  the moment before the extension claims it.
- **Tests.** The extension's unit tests start and stop a managed engine in one JVM (no MBean, no state
  file, the client's threads gone after the stop, an ordinary node at the next start), cover unusable
  settings, the dev and test rule, and the setting names. `ManagedQuarkusIT` runs the sample application
  as a packaged jar against a real hub: it joins, is refused by `logctl`, takes a fleet's `TRACE`, answers
  `doctor` through the hub, and says goodbye on `SIGTERM`; a blank address as the only hub setting
  still manages it, which only the scan of names finds; and with the
  agent too, the warning and `hub.routes` appear. Dev-mode reloads against a real hub were run in the
  spike (question 9) and are not repeated in CI.
- The guide's Quarkus extension configuration page lists the five settings; the doctor checks page lists
  `hub.routes`.

### Slice 6a, as built (2026-12-05): backup and repair

Slice 6 lands in two PRs. The first is **6a**, the backup and repair commands, with **6c**, the guide
section captured from real runs, and the release zip's `bin/logaperture-hub` and `lib/logaperture-hub.jar`
(C4), which the guide's setup pages start from. The second is **6b**: `examples/hub/` (the `systemd` unit,
Dockerfile and AKS manifests, checked on `kind`), the guide's AKS setup page, and the unit on the Linux
setup page. What the first settled that the sections above leave open. Nothing here changes an agreed
decision.

- **The backup file.** One JSON object, with a checksum like the storage's own files: `kind`
  `logaperture-hub-backup`, the hub's name and version, when it was made, and each fleet's stored state
  (revision, settings, the last request and operator). A fleet that was unavailable is named, with why,
  and no settings. It holds no join token and no key; the guide says to back those up apart from it, and
  more strictly. The hub takes it under the lock that changes take, so it is one moment's state. It is
  refused while the fleet list isn't loaded. `logctl hub backup --out <file>` never replaces a file.
- **Reading a backup.** All of it is checked before anything is taken from it: the checksum, every name,
  and every stored setting. One that fails any check is refused (exit 2), as is a file that isn't a hub
  backup. Its limits are far above the messages' (256 MiB), since a backup can hold 100 fleets of 1,000
  settings. A backup made by another hub is used, with a warning naming it.
- **Comparing.** Setting by setting, as nodes compare them (#4): the same setting whose ends are within
  2 s is the same. Settings that have ended on either side are left out. Per fleet: settings the backup
  adds or removes, unchanged, a fleet only in the backup (`new-fleet`) or only on the hub (`only-on-hub`,
  which a restore leaves alone), and a fleet unavailable on either side. It works in maintenance too,
  against what is loaded or, when the list is lost, against the fleet files themselves (spike, Q7.6).
- **Restoring.** Each fleet that would change gets the backup's settings as its next revision, after the
  higher of the hub's and the backup's (nodes are sent a fleet only when its revision differs from what
  they last received). A `for` setting keeps its original end, so one that has ended stays ended (spike).
  Unchanged fleets aren't written. A damaged file is copied aside first, as `<file>.damaged-<UTC time>`,
  which the hub never reads as state. `--fleet` restores one fleet and is refused while the list is
  lost; restoring the whole backup then writes the list again: the backup's fleets, then any fleet whose
  file the backup doesn't name. Serving, the restored fleets take effect at once; in maintenance it is a
  repair and waits for `serve` (Q7.10). Each restored fleet gets an audit record with `action`
  `restore`, the operator, the reason, and which backup.
- **`rebuild-list`** is for maintenance with the list missing, damaged or not naming every file; otherwise
  exit 2. It lists every fleet file (a damaged one under its file name, unavailable) and each
  `--missing` fleet (unavailable: its file is missing), and warns that a fleet whose entry and file are
  both lost can't be found from the files (spike). It keeps a copy of a damaged list.
- **`start-empty`** is only for an unavailable fleet; for an available one it is exit 2, pointing at
  `reset`. The fleet starts at revision 1 with no settings, its old file kept as a copy, and its nodes
  remove the settings they hold for it. **`delete-fleet`** is refused (exit 2) while any node of the fleet
  is connected. It deletes the file, then the list entry (a crash between leaves a listed fleet with no
  file: unavailable, never an unlisted file), and keeps the audit file. Both write an audit record.
- **`logctl hub`.** Each repair shows its preview, then asks on a terminal or takes `--yes`; with `--json`
  or without a terminal it needs `--yes`. A preview that would change nothing isn't asked about. Results
  as `--json`: `{done, waitingForServe, serving, items:[{fleet, action, detail}], warnings}`, with the action codes
  `add-setting`, `remove-setting`, `unchanged`, `new-fleet`, `replace-unavailable`, `only-on-hub`,
  `unavailable-in-backup`, `list`, `missing`, `start-empty`, `delete`, `kept-copy`, `saved` (a fleet's
  new revision, once done) and `stray-file`. `logctl` says a saved fleet reaches its connected nodes
  only when `serving` is true. A repair whose audit record couldn't be written says so in `warnings`,
  as a change does in its notes. Exit codes as for
  `setup`: 2 for one that doesn't apply, 9 when the hub can't do it now, 10 when a save may have happened.
- **Revisions only go up.** A restore's revision, and an empty start's, come after the highest the fleet
  is known to have reached: in the hub, in its file (read as text, so a damaged file still tells), in its
  audit file, or at a connected node. So a node never takes a repaired fleet for a revision it has, and an
  audit file never holds one revision twice. The audit file is read from its last 1 MiB only, since
  revisions are recorded in order and the file is never rotated: a long-lived fleet can't hold the hub's
  lock past the storage limit. A fleet created again by a node after it was deleted starts one past its
  kept audit file's last revision; a fleet never seen starts at 0.
- **A restore that fails partway** keeps what it saved in effect: the fleets written before the failure
  are served and sent to their nodes, and the refusal names them. A new fleet whose file was written but
  not yet listed is removed again, as when creating a fleet fails (Q7.9); a file that was there before,
  unlisted, stays, with the backup's settings, and still unlisted. On success, an unlisted file that already
  matched the backup is listed without being written, and a serving hub takes it up at once. A deletion whose list save
  fails leaves the fleet listed with no file: unavailable, as on disk.
- **Checks before a repair.** A restore that would add fleets past `limits.fleets` is refused (exit 2);
  `rebuild-list` only warns, since the files are there already. An unlisted file is checked setting by
  setting as a listed one is, so one bad setting makes it unavailable rather than failing the command.
  A fleet folder that can't be read refuses the repair (exit 9) with nothing changed.
- **`rebuild-list` with the list loaded** (only `unlisted-file`) keeps every fleet the list names, one
  whose file is gone too, and adds the unlisted files' fleets. A file whose name isn't a fleet's key is
  never listed, by `rebuild-list` or a whole restore: it shows as `stray-file`, to be moved aside.
- **In maintenance**, `logctl --fleet` is exit 9 naming maintenance, before it looks for the fleet,
  which the hub hasn't loaded; `list fleets` says the hub is in maintenance. `hub status` names
  `restore` and `rebuild-list` in its repair hints.
- **The launcher.** `bin/logaperture-hub` runs the jar in the foreground with `exec`, so a service
  manager's stop signal reaches the JVM; `JAVA_HOME` and `JAVA_OPTS` as for `logctl`. POSIX only, as the
  hub runs on Linux (Q7.1).
- **The guide** gains the "Manage a fleet" section: overview, set up a hub (Linux), start managed
  instances, change and read a fleet, back up and restore, repair, troubleshooting; and fleet sections
  on JSON output, audit log, security and Download. Its examples were captured from the release zip on
  one Linux host, two instances of a small `java.util.logging` application, with only the storage path
  and the addresses rewritten to the ones the pages describe.
- **Tests.** The hub's unit tests cover each command, including a restore that repairs a lost list in
  maintenance, a damaged file kept as a copy, settings that ended, a restore that fails partway, the
  fleet limit, revisions past a damaged file's and the audit file's, an unreadable fleet folder,
  `rebuild-list` keeping a listed fleet with no file, stray files, a failed restore keeping an unlisted
  file, a serving restore listing a matching file, a fleet created again after a delete, a long audit
  file read from its end, and a repair whose audit record couldn't be written. `HubRepairIT` runs `backup`,
  `compare`, `restore` and a refused `delete-fleet` through the real `logctl` against a real hub.

### Slice 6b, as built (2026-12-06): deployment examples

`examples/hub/` in the repository and the release zip (C4, Q7.8), the guide's AKS setup page, and the
`systemd` unit on the Linux setup page. Nothing here changes an agreed decision.

- **`systemd/logaperture-hub.service`.** Runs the launcher as `logaperture-hub`. `Restart=on-failure` with
  `RestartPreventExitStatus=2`: exit 3 (stopped to be restarted) and crashes restart; exit 2 (must not
  run) doesn't. `SuccessExitStatus=143` for the JVM's exit on SIGTERM. `LimitNOFILE=65536`, since every
  connected node holds a connection. `ProtectSystem=full`, `ProtectHome=yes`, `NoNewPrivileges=yes`, and
  deliberately not `PrivateTmp`, because `logctl` attaches through `/tmp`. No `RequiresMountsFor` on the
  storage disk: the hub waits in maintenance for a missing disk (Q7.6) rather than not starting.
- **`container/Dockerfile`.** `eclipse-temurin:21-jdk` (a JDK, since `logctl` runs in the container and
  attaches), user and group `10001`, the launcher as `ENTRYPOINT` so the JVM is PID 1, `logctl` on the
  `PATH`, config at `/etc/logaperture-hub/config/hub.conf`. Built from the unpacked release; no image is
  published (Q7.8).
- **`aks/hub/`** (kustomize). Namespace `logaperture-hub`; a StorageClass for `disk.csi.azure.com` with
  `reclaimPolicy: Retain` and `WaitForFirstConsumer`; the config as a ConfigMap with absolute paths to
  the secret `logaperture-hub-keys` (`hub.p12`, `hub.p12.password`, `join-tokens`), mounted as a volume
  so a token change is read without a restart; a StatefulSet with one replica, a `ReadWriteOncePod`
  4 GiB claim, `/live` and `/ready` HTTPS probes, non-root with `fsGroup`, a read-only root file system
  and an `emptyDir` `/tmp`; `podManagementPolicy: Parallel`, because with `OrderedReady` an update waits
  for the pod to be ready, which a hub in maintenance never is; the hub's heap
  (`-XX:MaxRAMPercentage=50`) set as `JAVA_OPTS` on its command through `env`, not in the container's
  environment, which `kubectl exec` would pass to `logctl`, and a 512 MiB limit with room for one
  `logctl`; a `LoadBalancer` Service with the internal-load-balancer annotation (for an ASE in the same
  network) that in-cluster nodes reach by its DNS name, and a headless Service governing the
  StatefulSet; and a Role granting `get` and `create` on `pods/exec` (WebSocket exec is checked as
  `get`) on `logaperture-hub-0` only, bound to an operators' group (Q7.7). The storage folder is created once
  by the operator through `kubectl exec`, since the hub never creates it.
- **`aks/example-node/`.** A Deployment in its own namespace with the agent on the application's own
  command, not in `JAVA_TOOL_OPTIONS`, which every JVM in the container reads (another Java program
  that logs would join as an extra node with the pod's name: #457, under "Starting a managed node"),
  and the join token from a secret volume; the pod name is
  the instance name.
- **`kind/`.** The AKS manifests with kind's `standard` class, `ReadWriteOnce` (kind's local volumes
  can't be `ReadWriteOncePod`), a `ClusterIP` Service, and a local image.
- **Checked on `kind`** (Kubernetes 1.37), with the image built from the release zip: the pod live but not
  ready in maintenance; `logctl hub status`, `setup` (through `kubectl exec -it`) and `serve` attaching
  to the hub as PID 1; ready once serving; two managed `java.util.logging` pods from the example
  Deployment joining by the Service's name and both applying a `for` change; audit lines naming the
  container's account as operator (so the guide says to name yourself in `--reason`); a backup copied out
  with `kubectl cp`, a restore copied back in; the pod deleted and serving again at once with both nodes
  back; and a join-token change through the secrets, read without a restart. Updating the nodes' secret
  at the same moment as the hub's got them refused once, until the hub's volume caught up, so the guide
  orders the steps. After the review, also on `kind`: the hub's JVM alone gets `MaxRAMPercentage`, and
  `kubectl exec` has no `JAVA_OPTS`; the headless Service gives the pod its DNS name; a user bound only
  through the operators' group can exec into the pod, and one who isn't can't (on 1.37 `create` alone
  would do; `get` is for older clusters); an image change replaces a not-ready hub with `Parallel`
  within seconds, and doesn't within a minute with `OrderedReady`; a bad config shows
  `CrashLoopBackOff`, exit code 2 and its reason through the commands the guide gives; and with the agent
  on the application's command, a `jcmd` in the pod doesn't load the agent. Nothing ran on Azure: the Azure Disk class, `ReadWriteOncePod` and the internal load
  balancer waited for slice 7 (part 2, below).
- **The `systemd` unit** was checked with `systemd-analyze verify`, and its settings were run as a
  transient user unit (no `User=`): `logctl` attaches with `ProtectSystem`, `ProtectHome` and a shared
  `/tmp`; setup, serve and `/ready` work; a stop is a success; a bad config exits 2 with no restart.
- **The guide** gains "Set up a hub on AKS", captured from the `kind` run, with only the image's
  registry name written for AKS; the Linux page gains what a service manager should do and the unit; the
  Download page lists `examples/hub/`.

### Slice 7, part 1: on an App Service Environment (2026-12-07)

Run with the release zip built from `5e859301`, in West US 3: an ASE v3 with one Linux `I1v2` worker
carrying two Quarkus apps, and the hub on a Linux VM (`D2s_v4`) in the same virtual network, set up as
the guide's Linux page says. Its storage was a separate 4 GB Azure disk at
`/var/lib/logaperture-hub/disk`, the release's `systemd` unit was used unchanged, the port was 8443, and
the apps got two pins (the hub's key and a spare) and a join-token file. `KeywordService` ran the agent
on the application's own command, and `SMTPService` the extension. Each instance's name was App Service's
`WEBSITE_INSTANCE_ID`, which names the worker, so both apps showed under the same name, in different
fleets. The storage-check timings were test values: every 1 s, a 5 s limit, a recheck every 2 s.
Nothing here changes an agreed decision.

- **A1, A2.** Both apps reached the hub over HTTPS and saw the hub's own key, so nothing in the ASE's
  network ends TLS. Both joined their fleets; a sticky `DEBUG` on `KeywordService` reached only that
  fleet, and a reset with `--include-sticky` removed it.
- **A3.** 35 minutes with Always On on and 35 with it off, with no requests to the apps: no node
  disconnected either way. A held long poll keeps an idle app's node connected on an ASE.
- **A8.** On the Azure disk, a save (write, `fsync`, rename, folder `fsync`) 300 times: median 12.4 ms,
  99th percentile 26.7 ms. An in-place write every 200 ms for a minute: slowest 12.3 ms. Slowest single
  write: 31.7 ms, in line with the 2026-12-02 rehearsal behind C10. On a full 64 MB ext4 image (a
  second hub, with a node joined to it), the hub kept serving and an in-place overwrite worked. A new
  file failed, so a change exited 9 with "couldn't be saved … No space left on device", and the hub
  kept serving. The same change worked once space was freed.
- **Q7.5, a frozen disk** (`fsfreeze`, 30 s). The hub stopped answering nodes 5.4 s after the freeze,
  against a 5 s limit. With the storage still hung, it exited 3 at 30 s and `systemd` restarted it, as
  the unit intends. It served again 7.1 s after the thaw, with no command. The node kept `DEBUG`
  throughout, joined again, and a reset worked afterwards.
- **Q7.10, a detached disk.** The Azure disk was detached while mounted, without unmounting, as a lost
  disk would be. The hub stopped answering nodes (`storage-failed`), exited 3 and was restarted. The
  node kept `DEBUG` through the outage. Once the disk was attached and mounted again, the hub served
  again by itself 0.7 s later, and the nodes joined again with `DEBUG` kept.
- **A12, on the VM.**
  - **Missing fleet list:** the hub stayed up in maintenance without restarts, with `/live` 200 and
    `/ready` 503. `logctl hub status` showed `list-missing`. After `rebuild-list`, it waited for
    `serve`.
  - **Empty storage folder:** it showed `not-set-up` and didn't set up storage by itself. It served
    0.3 s after the right files came back.
  - **`--maintenance`:** it showed `requested` and waited for `serve`.
  - **Snapshot:** a disk made from an older snapshot, taken while `KeywordService` had `DEBUG`, was
    started with `--maintenance`. The node didn't follow the old `DEBUG` before `serve`. After
    `logctl hub compare` and `hub restore` of a backup taken since, and `serve`, the node stayed
    without `DEBUG`.
- **Found** (both 1.1.0):
  - **#463:** a change's report showed only names, so two nodes with the same name couldn't be told
    apart. The reads add the id. Fixed: a change's report now adds it too.
  - **#464:** a node that App Service restarts or redeploys sends no goodbye. App Service starts the new
    container first, then stops the old one with a 5 s grace period, which it used up before being
    killed. The hub dropped the old node 90 s later, as designed. This happened with both the agent
    and the extension.
    - **The cause, confirmed on a B1 app on 2026-12-07:** PID 1 in the container is App Service's
      `/bin/bash /bin/init_container.sh`, with the JVM as its child (the startup script `exec`s Java).
      App Service signals PID 1 only, and bash as PID 1 neither passes the signal on nor acts on it.
      A shutdown hook added to the test app never ran in the stopped JVM, for the agent and the
      extension alike.
    - **No product change:** neither the node nor its startup script can receive the signal. The
      guide says what to expect. A custom container whose image runs Java as PID 1 is expected to
      get the goodbye, but that wasn't tested.
- The first run of the VM tests failed after the full-disk test, because of two bugs in the test kit,
  not the hub. The kit left its second hub running, so `logctl` asked which hub was meant. Once those
  were fixed, the rerun passed everything.
- **Left for part 2:** AKS (A1–A3 from a pod, A4–A7, A11, and A12 with the AKS manifests), and the
  guide's examples captured on Azure. The ASE was deleted after this run.

### Slice 7, part 2: on AKS (2026-12-08)

Run with the release zip built from `7c9184e2`, in West US 3: AKS 1.36.5 on the Free tier, two
`D2s_v4` nodes, Azure CNI overlay. The hub was set up as the guide's AKS page says: the image built
from `examples/hub/container`, the manifests from `examples/hub/aks/hub` with only the image changed
(storage class, `ReadWriteOncePod`, internal load balancer, `Parallel`, probes, the restricted
security context), `setup` and `serve` through `kubectl exec`. The nodes were the release's
`examples/hub/aks/example-node` Deployment, two replicas, with the image, the two pins and the jar
filled in; the application was a Quarkus test app with the agent on its own command. The hub kept the
example's default timings (a storage check every 5 s, a 15 s limit). Nothing here changes an agreed
decision.

- **A12, first start.** On a new disk the hub stayed live but not ready, in maintenance with
  `storage-missing`, and set nothing up by itself. It was ready 5 s after `serve`.
- **A1, A2.** Both pods reached the hub by the Service's name and saw its own key, and so did
  `openssl` from a pod of its own. The internal load balancer got an address in the cluster's network,
  and `openssl` there saw the hub's key too. That was from a pod, which kube-proxy answers inside the
  cluster, so a client in the network outside the cluster wasn't tried (the ASE was gone).
- **A3.** 35 minutes with no requests and no changes: no node joined, left or was dropped, and the hub
  didn't restart.
- **A4.** The Azure Disk claim bound as `ReadWriteOncePod`. A second pod using it stayed `Pending`:
  "PersistentVolumeClaim with ReadWriteOncePod access mode already in-use by another pod". So Q7.3's
  first choice works on AKS, and `ReadWriteOnce` isn't needed.
- **A5.** On a `ReadWriteOnce` disk, a second hub on the same node stopped at once with exit 2:
  "Another hub is using the storage folder". The first hub was unaffected.
- **A6.** A pod probed the Service's `/ready`, and the old hub pod's own address, twice a second.
  Never two hubs ready at once:

  | | No ready hub | Every node connected again |
  |---|---|---|
  | Update (`rollout restart`) | 13 s | 27 s |
  | Pod deleted | 16 s | 30 s |
  | Node drained (the disk moved to the other node) | 29 s | 49 s |

- **A7, a node cut off.** A firewall rule on the hub's node dropped its traffic to the API server, so
  the node went NotReady (after 71–79 s) while the hub kept running on it.
  - **Left alone:** the pod was marked for deletion at 378 s, but the disk was never detached from
    the node. **AKS's node auto-repair restarted the node** about 5 minutes after it went NotReady
    (the activity log names the cluster's own identity). The old hub answered at its own address until
    the restart took it down, at 520 s. After the reboot, without the rule, the old pod was removed
    and a new one started on the same node and disk, ready at 583 s. So the fleet had no ready hub
    for about 8.5 minutes and needed no operator. Auto-repair is on in every AKS cluster.
  - **With the recovery Q7.3 gives,** started as soon as the node was NotReady, before auto-repair:
    deallocating the node (the "confirmed off" step; the guest stopped at once, and Azure took 155 s
    to report the operation done), then the `node.kubernetes.io/out-of-service` taint. A new hub was
    ready on the other node 28 s after the taint, and every node was connected 191 s after the
    recovery started. The Service had no ready hub for 190 s.
  - Never two hubs ready at once, either way. Q7.5's check couldn't be turned off to compare, since the
    hub always runs it, and it wasn't what stopped the old hub: the disk stayed attached.
  - **Not checked:** whether nodes with a connection already open kept polling the cut-off hub while
    the Service had none. The guide's advice doesn't depend on it.
- **A11.** The API server reported no violation of the `restricted` Pod Security Standard for the
  hub's pod: user 10001, a read-only root, `/tmp` writable, no privilege escalation, all capabilities
  dropped. `logctl` worked through `kubectl exec`.
- **A12.**
  - **Missing fleet list, empty storage, `--maintenance`:** as on the VM. The pod stayed up, was never
    restarted and wasn't ready, `logctl hub status` named the problem, `rebuild-list` was followed by
    a wait for `serve`, and the empty folder was served 1.1 s after the right files came back.
  - **Snapshot:** a CSI `VolumeSnapshot` of the hub's disk, taken while the fleet had `DEBUG`, was
    restored as a new disk under the same claim, with `--maintenance` on the hub's command. The pods
    didn't follow the old `DEBUG` before `serve`. After `hub restore` of a backup taken since (copied
    out and back in with `kubectl cp`) and `serve`, they stayed without it. AKS installs the snapshot
    API but **no VolumeSnapshotClass**, so the run made one for `disk.csi.azure.com`; the guide says so.
- **The guide's AKS examples** were captured from this run, except the lines a node logs when it joins,
  which stay from `kind`: the test app was Quarkus, not the page's plain JVM.
- Slice 7 is done. The environment was kept, stopped, for any later check.

### Burn-in, 48 hours (2026-12-22 to 2026-12-24)

Issue [#518](https://github.com/ddeuchert/logaperture/issues/518). The App Service test environment in
`examples/azure/app-service` ran the release zip built from `develop` at `5f078d26` (1.1.0-alpha.2-SNAPSHOT),
with three `B1` instances of the sample shop and the hub on a `D2s_v4` VM. The harness is in
`dev/hub-burn-in` and its README. Each instance ran the shop's demo traffic, a steady trickle of mixed-level
lines with no storms, about 75 lines a minute per instance. An operator script on the hub's VM ran every
15 minutes against fleet `shop`: one `sticky` change for the whole run, a `for 20m` change every hour, a drop
rule and a trim rule `for 1h` every 6 hours, and `status`, `list loggers`, `list rules` and `top` every time.
The hub and every instance were sampled every 5 minutes. The run started at 02:49 UTC and was stopped after
49 hours. Nothing here changes an agreed decision.

- **Commands and drift.** All 863 commands exited 0: 51 level changes, 16 rule changes and 796 reads. No
  node disconnected after the start. The hub's log shows only the three joins and the three old nodes
  dropped when the instances restarted at the start. In all 199 `status` reads, the three instances held
  the same loggers, levels, tiers and rules. Every `for` change and rule expired on time on all three, and
  each console handler followed the timed change and went back.
- **The hub.** One process for the whole run, with 3 nodes throughout. Heap after GC and metaspace
  settled within about 12 hours, and RSS grew by 2 MB in the last 36:

  | UTC | RSS | Old gen | Metaspace | Threads | Open files |
  |---|---|---|---|---|---|
  | 12-22 02:50 | 137 MB | 3.8 MB | 15.1 MB | 35 | 22 |
  | 12-22 08:50 | 193 MB | 3.8 MB | 16.3 MB | 34 | 20 |
  | 12-22 14:50 | 198 MB | 5.5 MB | 16.5 MB | 35 | 20 |
  | 12-23 02:50 | 200 MB | 6.5 MB | 16.5 MB | 34 | 20 |
  | 12-23 14:50 | 200 MB | 6.6 MB | 16.5 MB | 35 | 20 |
  | 12-24 02:50 | 200 MB | 6.6 MB | 16.5 MB | 35 | 20 |

  CPU was about 7 s an hour, 0.2% of one core. No full GC was needed.
- **The hub's storage.** The fleet file stayed at 739 bytes: changes that expire leave nothing in it. The
  audit file grew by one line of about 500 bytes per change, to 33 KB, and it is never rotated. The guide
  says how to archive it: [#519](https://github.com/ddeuchert/logaperture/issues/519).
- **The instances.** Each kept one JVM for the whole run. Figures are for the three instances:

  | UTC | RSS | Old gen | Metaspace | Threads | Open files |
  |---|---|---|---|---|---|
  | 12-22 02:50 | 108–113 MB | 8.5–8.7 MB | 28.4–28.9 MB | 26–29 | 40–41 |
  | 12-22 08:50 | 88–93 MB | 9.8–10.3 MB | 31.8–31.9 MB | 29–30 | 41–42 |
  | 12-22 14:50 | 81–83 MB | 10.4–11.0 MB | 32.1–32.2 MB | 29 | 41–44 |
  | 12-23 02:50 | 74–81 MB | 11.6–11.9 MB | 32.6 MB | 29–30 | 41–42 |
  | 12-23 14:50 | 81–85 MB | 12.7–12.9 MB | 32.9 MB | 29 | 41–45 |
  | 12-24 02:50 | 72–80 MB | 13.5–13.8 MB | 33.3–33.4 MB | 29 | 41–42 |

  Old gen rose about 0.1 MB an hour with no full GC. The old generation had 17.8 MB committed, so a
  full GC would have come once that filled, about a day and a half later. A full GC forced at the end (`burnin.sh gc-check`) brought
  it down to 8.7–8.9 MB, below where it was after six hours, so the growth was uncollected garbage. In the
  live-object histogram afterwards, nothing of LogAperture's was near the top. That full GC paused the JVM
  for 2.6–3.8 s on the `B1`'s shared CPU.
- **Metaspace on the instances** kept rising, by about 0.8 MB a day over the last 36 hours, while the
  hub's stayed flat. The forced full GC freed only 0.25 MB of it. This run can't tell whether it is the
  shop, Quarkus or the agent, or whether it levels off later: there is no class histogram from the start
  to compare against. A longer run, with histograms of classes at the start and end, would answer it:
  [#520](https://github.com/ddeuchert/logaperture/issues/520). It levels off: "Burn-in, metaspace" below.
- **Running `jcmd` on App Service.** The shop's working folder is on `/home`, an Azure Files share, so
  `jcmd` can't attach until the JVM's attach listener is started with a trigger file in `/tmp` and
  `SIGQUIT`, as `logctl` does on such storage (#468). `burnin.sh gc-check` does this.

### Burn-in, metaspace (2026-12-24 to 2026-12-29)

Issue [#520](https://github.com/ddeuchert/logaperture/issues/520). The same environment, release zip, load
and operator script as the 48-hour run, with two additions to `dev/hub-burn-in`. A control app ran the
same shop with no agent, on the same `B1` plan and the same three instances, so whatever the agent adds
shows as the difference. Every shop JVM logged the classes it loaded and unloaded, and its class count was
sampled every 5 minutes with the rest. The run started at 04:33 UTC on 12-24 and was stopped after 118
hours.

- **Two restarts, neither LogAperture's.** At 06:03 UTC on 12-24 Ubuntu's unattended upgrades installed a
  `libc6` update on the hub's VM and restarted the services using it, the hub among them; the three nodes
  rejoined within 2 seconds. At 05:45 UTC on 12-25 App Service restarted all six shop JVMs, of both apps,
  at once. Every agent rejoined by itself, and the hub dropped the three old nodes after 90 seconds, as
  [#464](https://github.com/ddeuchert/logaperture/issues/464) describes. The figures below are by JVM
  uptime after that restart, which reached 93 hours.
- **Metaspace levels off.** Figures are for the three instances of each app:

  | Uptime | Agent: metaspace | Agent: classes | Control: metaspace | Control: classes |
  |---|---|---|---|---|
  | 6 h | 31.8–32.0 MB | 6,866–6,876 | 20.1–20.2 MB | 4,656–4,662 |
  | 24 h | 32.6–32.8 MB | 6,923–6,928 | 20.6 MB | 4,694–4,702 |
  | 48 h | 33.4–33.5 MB | 6,976–6,981 | 21.1 MB | 4,707–4,715 |
  | 72 h | 33.5–33.6 MB | 6,987–6,992 | 21.1 MB | 4,707–4,715 |
  | 93 h | 33.3–33.7 MB | 6,987–6,992 | 21.1–21.2 MB | 4,707–4,715 |

  The control app stopped growing after about 48 hours and the agent's app after about 72, with no class
  loaded by either in the last 21 hours. Both grew in the hours with no class loads too, most likely the
  JIT's profiling data, which lives in metaspace. The 48-hour run was stopped before the curve flattened,
  which is why it read as 0.8 MB a day. One agent instance unloaded 138 classes near the end and its
  metaspace fell by 0.2 MB. Before the restart the first JVMs had followed the same curve, to 33.3 MB
  after 24 hours.
- **What the agent costs.** About 12.5 MB of metaspace and about 2,300 classes a JVM, fixed. In the class-load
  logs of the first hour, the classes the agent's app loaded and the control didn't were mostly the
  connection to the hub (`sun.security.*` for TLS, about 590, and `jdk.internal.net` for the HTTP client,
  about 290), method handles and lambdas (about 380), and LogAperture's own (about 400).
- **Everything else held.** All 2,056 commands exited 0, 160 of them changes. The hub kept 3 nodes apart
  from the two restarts. Its RSS stayed at 197–202 MB from 12 hours in, metaspace at 16.3–16.5 MB and old
  gen at 5.7–7.4 MB with no full GC, and CPU was about 5.4 s an hour. The agent's JVMs ended at 65–78 MB
  RSS, 29–32 threads and 42–44 open files, the control's at 33–38 MB, 22 threads and 36–37 open files,
  none of them rising.
- **No end snapshot.** `gc-check end` failed on every instance: the tunnel to each one was refused with
  403, most likely because the operator's address had changed and the access rules no longer let it in.
  The check still exited 0, `collect` and `stop` ran after it, and `stop` restarted the JVMs, which lost
  the class histograms and the class-load logs of the last four days. The 5-minute samples settle the
  question without them. `gc-check` now refreshes the access rules first and exits non-zero when any
  instance fails.

## Testing

- **Unit:** the JSON reader (malformed, deep, huge, duplicate keys, numbers out of range, fuzzed);
  every message type round trip; snapshot application (add, remove, unchanged, whole-setting
  comparison, sequence and session ordering, late and repeated snapshots); expiry on the monotonic
  clock; #12's bad settings; fleet names (case, characters, length, path traversal); limits.
- **The hub, on one machine:** everything the spike's prototype ran, rerun against the real code:
  storage (lock, network file systems refused, full disk, detached and frozen storage with `fuse2fs`,
  maintenance and its exits, Q7.9's not-confirmed save), fleets (on demand, similar names, deletion,
  unavailable, restore, empty start, rebuild-list), tokens (wrong, rotated, revoked, two at once),
  pins (wrong, rotated, spare).
- **Integration:** real agents (JUL, Logback, Log4j 2) and Quarkus (agent and extension, dev, test and
  production mode, reloads) against a real hub: join, changes, expiry, reconnect, hub restart, node
  restart during an outage, `logctl` refused on managed nodes, `--target` refusal, the audit lines.
  Levels checked in what each application logged, as in the spike.
- **Kubernetes, locally:** a `kind` cluster with the hub as a StatefulSet and a Deployment of managed
  nodes, from the AKS example manifests.
- **On Azure, before 1.1.0 ships** (from the spike; tracked with #444): A1–A3 and questions 1–3 from an
  App Service Environment and from AKS (outbound HTTPS, the hub's own key seen through the network, 30
  minutes of polling with quiet periods and Always On both ways); A4–A7 and A11–A12 on AKS; A8 is done
  on the VM (2026-12-02). Done from the ASE, with A8, Q7.5, Q7.10 and A12 on the
  hub's VM: "Slice 7, part 1" above (2026-12-07). Done on AKS: "Slice 7, part 2" above (2026-12-08). A 48-hour burn-in with three App Service instances, light load and
  slow operator changes: "Burn-in, 48 hours" above (2026-12-24). Instance metaspace over 5 days, against a
  control app with no agent: "Burn-in, metaspace" above (2026-12-29).
  A9 and A10 were settled by review on 2026-12-09. **A9:** the hub refuses `cifs`, `smb*` and `nfs*`
  storage (Q7.4), and Java reported App Service's `/home`, an Azure Files share, as `cifs` (#468), so
  the lock on Azure Files was not run. **A10:** the AKS example has a Role whose members may exec into
  the hub's pod, the guide says to bind only operators to it, and the security page covers who can use
  `logctl` on the VM.

## Not settled by this spec

Filed at the final review (2026-12-09):

- Managed WildFly nodes (C12): [#473](https://github.com/ddeuchert/logaperture/issues/473), 1.1.0, specified in
  [`hub-wildfly.md`](hub-wildfly.md).
- The commands not available on managed nodes (Scope, #10): [#474](https://github.com/ddeuchert/logaperture/issues/474), 1.1.0.
- Per-fleet permissions and a verified operator identity (spike #18, C17):
  [#475](https://github.com/ddeuchert/logaperture/issues/475), 1.2.0.
- Everything in the spike's "Not established" list not covered by the tests above, notably real
  proxies and idle timeouts, fleets larger than a few nodes, and several operators at once:
  [#476](https://github.com/ddeuchert/logaperture/issues/476), 1.2.0.
- A wrong-disk check (C14): [#449](https://github.com/ddeuchert/logaperture/issues/449), 1.x.

Filed from the burn-in (2026-12-24):

- The hub's audit file grows without limit, and the guide didn't say how to archive it:
  [#519](https://github.com/ddeuchert/logaperture/issues/519), 1.1.0. Settled: the guide's "Back up and
  restore" page says how, while the hub runs: rename the file on the same disk, then append its last 100
  lines to the new one. No product change: the hub opens the file for each line, and a repair, or a fleet
  created again after a delete, only needs the highest revision near its end.
- The instances' metaspace kept rising, about 0.8 MB a day, from a source not yet known:
  [#520](https://github.com/ddeuchert/logaperture/issues/520), 1.1.0. Settled: it levels off after about
  72 hours ("Burn-in, metaspace" above).

Not filed until someone needs them: WebSocket (C2), message text (C13), a locked fleet list (spike
#16), client certificates (S2.1), signed commands (S2), moving a fleet between hubs (spike #18).
