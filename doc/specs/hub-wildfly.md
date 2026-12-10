# Managing a WildFly server from a hub

Status: **Implemented** (signed off 2026-12-09, decisions W1 to W8 below, every recommendation taken). Release `1.1.0`.

Parent specs: [`hub.md`](hub.md) (C12, which this replaces for WildFly; S6; #10),
[`wildfly-support.md`](wildfly-support.md) (standalone only, one `system` context, the verification sweep),
[`default-handlers-follow.md`](default-handlers-follow.md) (H9), [`instance-identity.md`](instance-identity.md)
(I1, I2).
Tracking issue: [#473](https://github.com/ddeuchert/logaperture/issues/473).

## Functional summary

After this feature, the user will be able to:

- Start a standalone WildFly server with `--hub=…` on the agent line in `standalone.conf`, and have it join
  its fleet like any other instance, instead of ignoring `--hub`.
- Change a WildFly fleet's logger levels and `drop` and `trim` rules with `logctl --fleet`, and have the change
  reach the server's own logging and every deployment that brings its own logging framework.
- Keep a fleet's settings when someone changes the server's logging through the management model
  (`jboss-cli.sh`, the console) or runs `:reload`, as on one server today.
- Tell several WildFly servers on one host apart in `logctl --fleet` output by their `jboss.node.name`.
- Read `status`, `list`, `doctor`, `top` and `env` from WildFly instances through the hub.

Guide pages this changes: `fleets/index.md` (WildFly is no longer refused), `fleets/managed-instances.md` (a
WildFly section), `fleets/troubleshooting.md`, and the changelog.

Not part of this feature: domain mode, which the agent doesn't support at all (`wildfly-support.md`); the
commands managed nodes don't offer yet ([#474](https://github.com/ddeuchert/logaperture/issues/474)).

## What we found (2026-12-09)

Before writing this spec, the refusal was turned off behind a test-only property, and the WildFly dev
environment (WildFly 26.1.3, JDK 17, the sample WAR and two WARs with their own Log4j 2) was run as a
managed node of a real hub from the release zip, in a container on the same Docker network.

**Worked with no change beyond removing the refusal:**

- **Joining.** The node joined over TLS with the pinned key on the first try. WildFly's Elytron security
  provider didn't get in the way of the client's own `SSLContext`. The banner and the `connected` line went
  to the console as on a plain JVM.
- **Managed mode.** `logctl status` inside the container was refused with exit 6 and the fleet's name. No
  state file was opened, although `-Dlogaperture.home` was set.
- **Changes.** A fleet `set logger … DEBUG for 10m` was applied in all three logging contexts (`system` and
  each WAR's Log4j 2 context), with one audit line per context carrying `source=hub` and the fleet fields.
  A fleet `drop` rule was applied in all three.
- **The management model.** `jboss-cli.sh` adding the same logger at `WARN` was undone by the
  verification sweep within the sweep interval, as on one server.
- **`:reload`.** The node stayed connected (a reload keeps the JVM), and the WARs' Log4j 2 contexts, which a
  reload replaces, took the fleet's settings again as they came back.
- **Stop and start.** `docker stop` let the agent's goodbye through: the hub logged the node leaving at once.
  On the next start the node joined again and took both settings.
- **Reads.** `status`, `list loggers`, `list handlers`, `list rules`, `env` and `doctor` answered through
  the hub, with the `hub.*` checks in `doctor`.

**Found wrong:**

- **The default handlers didn't follow** a fleet `set logger`, on WildFly or on any managed node:
  [#478](https://github.com/ddeuchert/logaperture/issues/478). The DEBUG line reached `server.log` (FILE at
  `ALL`) but not the console (CONSOLE at `INFO`). This matters most on WildFly, whose console handler is the one
  people watch.
- **A `drop` rule let a `java.util.logging` record through** from a deployment, while dropping the same record
  logged through SLF4J and Log4j 2. It happens without a hub too, so it isn't part of this feature:
  [#479](https://github.com/ddeuchert/logaperture/issues/479).
- **Re-applied settings lose their fleet fields in the audit.** When the verification sweep puts a fleet
  setting back, or a context that comes back after `:reload` takes it, the audit line says
  `source=verification-sweep` or `source=resume` with none of `fleet`, `revision`, `request` or `operator`. A
  reader can't tell a fleet setting from a local one there. Any managed node does this; on WildFly, where the
  management model changes levels under the agent, it is common.
- **The node's name was the host name** (the container id in the test). Several WildFly servers on one host,
  which is how WildFly is often run with port offsets, would all show the same name.

**Not tried:** a current WildFly (only 26.1.3); `--hub-token-env`; WildFly on Kubernetes or OpenShift; a
bootable JAR; JBoss EAP.

## Design

1. **Remove the refusal.** `AgentBootstrap.manage` treats a WildFly server like any other: `--hub` makes it
   managed (S6). The `WILDFLY_UNMANAGED` message and its test go. Domain mode is still declined earlier, by
   `detect()`, so a domain-mode server never gets this far.
2. **The node's name** (W3): after the platform names and `logaperture.instanceId` (I1, I2), and before the
   host name, use `jboss.node.name` when it is set. WildFly sets it to the host name unless told otherwise, so
   a single server shows the same as now. Only the name a hub shows changes; `InstanceName` and the state
   file's identity are untouched.
3. **Audit re-applies with the fleet's fields** (W4). A re-apply of a fleet setting (sweep, context adopted
   after a reload or a redeploy) writes the same `fleet`, `revision`, `request` and `operator` fields as the
   change that made it, keeping its own `source`. This applies to every managed node.
4. **Depends on [#478](https://github.com/ddeuchert/logaperture/issues/478)** (W5): the default handlers
   follow a fleet change. It lands first, in its own PR; this feature's tests check the console.

## Decisions

All agreed on 2026-12-09, as recommended. The last column is what was agreed.

| # | Decision | Options | Agreed |
|---|---|---|---|
| W1 | Which WildFly servers can be managed | (a) Standalone only, as the agent supports; domain mode stays declined. (b) Also domain mode. | **(a).** The agent doesn't support domain mode at all; managing it is a separate feature. |
| W2 | Where the spec lives | (a) A spec of its own, `doc/specs/hub-wildfly.md`, with C12 in `hub.md` pointing to it. (b) A new section of `hub.md`. | **(a).** `hub.md` is signed off, closed and already 950 lines. C12 gets a line saying WildFly is managed since #473. |
| W3 | A WildFly node's name | (a) As now: platform name, `logaperture.instanceId`, then host name. (b) `jboss.node.name` before the host name. | **(b).** It is WildFly's own per-server name, unique per server where it matters (it must be, for clustering), and costs nothing where it is the default. |
| W4 | Re-applies in the audit | (a) Carry the fleet's fields on every re-apply of a fleet setting. (b) Leave it; file it separately. | **(a).** Small, and WildFly is where it shows. Without it, an audit reader can't tell a fleet setting from a local one. |
| W5 | Handler following ([#478](https://github.com/ddeuchert/logaperture/issues/478)) | (a) Fix it first, in its own PR, for every managed node. (b) Fix it in this PR. | **(a).** It is a bug in the Hub as shipped on develop, not part of WildFly support, and plain JVMs need it too. |
| W6 | The JUL `drop` bug ([#479](https://github.com/ddeuchert/logaperture/issues/479)) | (a) Not a blocker: it happens without a hub. Schedule it on its own. (b) Fix it before WildFly is managed. | **(a)**, and give it a milestone of its own (filed on `1.x`). The guide's WildFly section doesn't promise more than one server does. |
| W7 | Tests | (a) `WildFlyHubIT` in `logaperture-it`: the WildFly container joins a `TestHub` in the test JVM through Testcontainers' host access, with the checks in "Testing". Plus `wildflyctl up --hub`, which starts a hub container beside the dev WildFly for hands-on use. (b) The IT only. | **(a).** The dev-environment option is a small script change, and it is how this was found. |
| W8 | WildFly versions tested | (a) The IT's image (26.1.3) and a current WildFly, by hand, before merging. (b) Add a current WildFly to CI. | **(a).** Matches how WildFly support is tested today; the agent's WildFly code doesn't change here. |

## Testing

- **Unit:** `manage` makes a WildFly server managed; the name order with and without `jboss.node.name`; a
  re-apply's audit line carries the fleet's fields.
- **`WildFlyHubIT`** (W7), on the IT's WildFly image with a WAR logging through SLF4J and a WAR with its own Log4j 2:
  join and the banner; direct `logctl` refused with exit 6; a fleet level change in every context, seen in
  `server.log` **and on the console** (needs #478); a `drop` rule through SLF4J (#479 excluded); a
  `jboss-cli.sh` change undone by the sweep, with the fleet's fields in the audit; `:reload` keeps the node and
  the WAR's context takes the settings again; stop sends the goodbye; a restart takes the fleet's settings;
  `status` and `doctor` through the hub.
- **By hand** (W8): the same on a current WildFly, and once with `--hub-token-env`.

  Done 2026-12-10: `WildFlyHubIT` passed on WildFly 26.1.3 (JDK 17) and 42.0.1 (JDK 21), and
  `wildflyctl up --hub` ran the dev environment as a managed node. A WildFly 42.0.1 server joined the same
  fleet with `--hub-token-env` and showed as `server-two`, its `jboss.node.name`.
