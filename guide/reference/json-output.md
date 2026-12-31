# JSON output

Every `logctl` command except `export vendor-defaults` takes `--json`, and then prints one line of
JSON on standard output instead of text. With `--json`, `logctl` never asks a question, even on a
terminal: a command that would need an answer fails instead, as it does off a terminal. `--json`
doesn't imply `--yes`; give both to apply a pattern or a recipe and get JSON back.

The examples below are formatted for reading. They were captured from WildFly 26.1.3.

## What stays the same

From 1.0.0, within a major version:

- A field is never removed or renamed, and never changes its type or meaning.
- New fields can appear in any release. **Ignore fields you don't know.**
- New values can appear in fields that hold a name from a fixed set, such as a severity or a tier.

The same promise covers the agent's management interface; see the
[versioning rules](https://github.com/ddeuchert/logaperture/blob/main/DEVELOPMENT.md#versioning-semver-and-what-forces-a-major-bump).

## Conventions

- Times are UTC, in ISO-8601: `2026-10-09T05:42:12.441226621Z`.
- Levels are names: `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR`, `OFF`, `ALL`.
- Tiers are `SESSION`, `FOR` or `STICKY`. `expiresAt` is set for `FOR` and `null` otherwise.
- A field that doesn't apply is `null`, not left out.
- `source` names where a change came from: `jmx` for a change made with `logctl`, `resume` for a
  `sticky` change restored at startup, `expiry-sweep` and `verification-sweep` for LogAperture's
  own periodic work, `vendor-defaults` and `recipe` for changes from those.
- `context` names the logging context a row belongs to; on WildFly the server's own is `system`. A
  rule applies to the whole JVM, so a rule's `context` is always `system`, and its `hitCount` adds up
  every context.
- On a failure, the exit code says what went wrong (below) and the message goes to standard
  error, as text.

## Exit codes

| Code | Means |
|---|---|
| `0` | Done. |
| `1` | Unexpected error. |
| `2` | The command line is wrong. |
| `3` | No JVM with the agent was found. |
| `4` | Several JVMs were found, and `logctl` couldn't ask which: pass `--pid` (for `attach`, the process id). |
| `5` | `logctl` couldn't attach to the JVM: run it as the user running the JVM. |
| `6` | The agent's policy doesn't allow this operation. |
| `8` | With `--target`: some instances succeeded and some failed, or they failed in different ways. |
| `9` | With `--target`: `logctl` couldn't list the target's instances (`az` or `kubectl` is missing, not signed in, or can't see the target), or none of them is running. Nothing ran. With `--fleet`: the fleet is unavailable, or the hub is in maintenance. Nothing changed. |
| `10` | With `--fleet` or `logctl hub`: the hub may have saved the change but couldn't confirm it. |

With `--target`, `0` means every instance succeeded. When every instance failed with the same code
(for example `5` on each), that code is the exit code.

## Loggers

### list loggers

The loggers shown, one object per logger, under `loggers`.

```sh
logctl list loggers io.undertow --json
```

```json
{
  "loggers": [
    {
      "name": "io.undertow.request",
      "configuredLevel": null,
      "effectiveLevel": "DEBUG",
      "overrideActive": true,
      "overrideSource": "jmx",
      "overrideReason": "demo",
      "tier": "FOR",
      "expiresAt": "2026-10-10T04:32:09.361891539Z",
      "vendorDefaultLevel": null,
      "resetToNative": false,
      "recipe": null,
      "forcedBy": null
    }
  ]
}
```

### status

The loggers with an override (same fields as `list loggers`), the handlers with one, the rules
(same object per rule as [`add rule`](#add-rule), leaving out vendor rules nobody has changed), the
vendor defaults file if any, and storm detection's state.

```sh
logctl status --json
```

```json
{
  "loggers": [
    {
      "name": "com.example.kept",
      "configuredLevel": null,
      "effectiveLevel": "DEBUG",
      "overrideActive": true,
      "overrideSource": "jmx",
      "overrideReason": null,
      "tier": "STICKY",
      "expiresAt": null,
      "vendorDefaultLevel": null,
      "resetToNative": false,
      "recipe": null,
      "forcedBy": null
    }
  ],
  "handlerOverrides": [],
  "rules": [
    {
      "id": "r1",
      "loggerName": "io.undertow.request",
      "action": "drop",
      "levelAtMost": "INFO",
      "messageContains": "Matched default",
      "messageIgnoreCase": false,
      "throwableType": null,
      "throwableMessageContains": null,
      "anyCause": false,
      "reason": "health checks",
      "tier": "FOR",
      "expiresAt": "2026-10-10T07:33:38.543016798Z",
      "createdAt": "2026-10-10T03:33:38.543016798Z",
      "context": "system",
      "hitCount": 0,
      "frames": null,
      "collapseCauses": null,
      "origin": null,
      "toNative": false,
      "altered": false,
      "recipe": null,
      "sampleFullEnabled": true,
      "sampleFullEveryMillis": 300000,
      "expression": "--message-contains \"Matched default\" --below WARN --sample-full 5m",
      "notAppliedIn": []
    }
  ],
  "vendorDefaults": null,
  "stormDetection": {
    "enabled": false,
    "changedAt": null,
    "tier": "SESSION",
    "expiresAt": null
  },
  "instance": null,
  "instanceSource": null,
  "instanceId": null
}
```

`instance` and `instanceSource` name the instance of a clustered application, as in
[`env`](#env); both are `null` when there is none.

### set logger

The overrides made (several for a pattern target or `--force`), the handlers whose level would
hide the new output (`warnings`), the descendants `--force` reached, the default handlers that
now follow the change (`following`; see [Raise a log level](../how-to/raise-a-level.md#the-console-follows)),
and any logger whose new level the application's logging cannot emit (`belowFloor`: on Quarkus, a level
below the build's `quarkus.log.min-level`; each entry has `loggerName`, `requested`, `lowest` and a `hint`).
A handler in `following` has `carriesOn: true` when your own setting on it still applies, with that
setting's tier and deadline in `ownTier` and `ownExpiresAt`; it follows the change once that ends.
`followDenied` names the capability that kept the default handlers from following, if one did.

```sh
logctl set logger io.undertow.request DEBUG for 30m --reason demo --json
```

```json
{
  "overrides": [
    {
      "loggerName": "io.undertow.request",
      "level": "DEBUG",
      "reason": "demo",
      "appliedAt": "2026-10-17T05:41:00.098475751Z",
      "source": "jmx",
      "tier": "FOR",
      "expiresAt": "2026-10-17T06:11:00.098475751Z",
      "forcedBy": null
    }
  ],
  "warnings": [],
  "descendants": [],
  "following": [
    {
      "handlerRef": "CONSOLE",
      "previousLevel": "INFO",
      "level": "DEBUG",
      "follows": [
        "io.undertow.request"
      ],
      "carriesOn": false,
      "ownTier": null,
      "ownExpiresAt": null
    }
  ],
  "followDenied": null,
  "belowFloor": []
}
```

### reset

`reset logger` prints the logger after the reset, plus what it did to rules and forced
descendants under it. `reset loggers` and `reset handlers` print what was reverted and which
`sticky` overrides were skipped. `reset rule` prints the rule's fate.

```sh
logctl reset logger io.undertow.request --json
```

```json
{
  "name": "io.undertow.request",
  "configuredLevel": null,
  "effectiveLevel": "INFO",
  "overrideActive": false,
  "overrideSource": null,
  "overrideReason": null,
  "tier": null,
  "expiresAt": null,
  "vendorDefaultLevel": null,
  "resetToNative": false,
  "recipe": null,
  "forcedBy": null,
  "removedRuleIds": [],
  "skippedStickyRuleIds": [],
  "vendorResetRuleIds": [],
  "forcedRevertedLoggerNames": [],
  "forcedSkippedStickyLoggerNames": []
}
```

```sh
logctl reset handlers --json
```

```json
{
  "revertedHandlerRefs": [
    "CONSOLE"
  ],
  "skippedStickyHandlerRefs": []
}
```

```sh
logctl reset rule r1 --json
```

```json
{
  "id": "r1",
  "removed": true,
  "vendorReset": false,
  "toNative": false
}
```

## Handlers

### list handlers

```sh
logctl list handlers --json
```

```json
{
  "handlers": [
    {
      "ref": "CONSOLE",
      "level": "DEBUG",
      "persistent": false,
      "targetPath": null,
      "autoFlush": true,
      "overrideActive": true,
      "overrideLevel": "DEBUG",
      "overrideMode": "AUTO",
      "overrideTier": "FOR",
      "overrideExpiresAt": "2026-10-17T06:11:00.098475751Z",
      "membersSummary": null,
      "context": "system",
      "vendorDefault": null,
      "resetToNative": false,
      "recipe": null,
      "follows": [
        "io.undertow.request"
      ],
      "thenFollows": []
    }
  ]
}
```

### set handler

```sh
logctl set handler CONSOLE DEBUG for 10m --json
```

```json
{
  "handlerRef": "CONSOLE",
  "level": "DEBUG",
  "mode": "FIXED",
  "reason": null,
  "appliedAt": "2026-10-09T05:12:26.576398427Z",
  "source": "jmx",
  "tier": "FOR",
  "expiresAt": "2026-10-09T05:22:26.576398427Z",
  "warnings": [],
  "follows": [],
  "thenFollows": []
}
```

## Rules

### add rule

The rule as created. `levelAtMost` is the most severe level it acts on: `--below ERROR` makes it
`WARN`. `expression` is the rule's options in the form `alter rule` takes. `notAppliedIn` lists the
applications the rule is in but does nothing in, because their logging framework can't apply it (Logback,
or `trim` on Log4j 2.25.0 to 2.25.3): one `{"context", "framework", "reason"}` object each, and `[]` when
it acts everywhere. A rule nothing in the JVM can apply is refused instead, with exit code `2`. `list rules`
prints `{"rules": [...]}` with the same object per rule.

```sh
logctl add rule drop io.undertow.request --message-contains "Matched default" --json
```

```json
{
  "id": "r1",
  "loggerName": "io.undertow.request",
  "action": "drop",
  "levelAtMost": "WARN",
  "messageContains": "Matched default",
  "messageIgnoreCase": false,
  "throwableType": null,
  "throwableMessageContains": null,
  "anyCause": false,
  "reason": null,
  "tier": "FOR",
  "expiresAt": "2026-10-09T09:12:24.572167230Z",
  "createdAt": "2026-10-09T05:12:24.572167230Z",
  "context": "system",
  "hitCount": 0,
  "frames": null,
  "collapseCauses": null,
  "origin": null,
  "toNative": false,
  "altered": false,
  "recipe": null,
  "sampleFullEnabled": true,
  "sampleFullEveryMillis": 300000,
  "expression": "--message-contains \"Matched default\" --below ERROR --sample-full 5m",
  "notAppliedIn": []
}
```

### alter rule

The rule after the change, with every field `add rule` prints (shortened here), plus what it was
before and whether anything changed.

```sh
logctl alter rule r1 --below WARN --json
```

```json
{
  "id": "r1",
  "levelAtMost": "INFO",
  "expression": "--message-contains \"Matched default\" --below WARN --sample-full 5m",
  "previousExpression": "--message-contains \"Matched default\" --below ERROR --sample-full 5m",
  "previousTier": "FOR",
  "previousExpiresAt": "2026-10-09T09:12:24.572167230Z",
  "changed": true
}
```

## Diagnostics

### doctor

`check` is one of the [check ids](doctor-checks.md). `checksRun` counts the checks that ran. Two
of the findings are shown here.

```sh
logctl doctor --json
```

```json
{
  "findings": [
    {
      "check": "handler.unbounded-growth",
      "severity": "WARNING",
      "subject": "FILE",
      "summary": "FILE has no size cap — writes are unbounded.",
      "detail": "no size-based rotation is configured",
      "suggestedFix": "configure a size-based rotation policy on FILE.",
      "context": "system"
    },
    {
      "check": "disk.headroom",
      "severity": "OK",
      "subject": "overlay:overlay",
      "summary": "/opt/jboss/wildfly/standalone/log/server.log is stable — no writes observed during the sample window.",
      "detail": null,
      "suggestedFix": null,
      "context": "system"
    }
  ],
  "checksRun": 5
}
```

### top

Byte counts since `measurementStartedAt`, worst first. The text output's rates and daily
projections are worked out from these.

```sh
logctl top --limit 2 --json
```

```json
{
  "loggers": [
    {
      "loggerName": "org.logaperture.sample.work.Worker",
      "totalBytes": 1170,
      "stackTraceBytes": 0,
      "context": "system"
    },
    {
      "loggerName": "org.wildfly.extension.undertow",
      "totalBytes": 864,
      "stackTraceBytes": 0,
      "context": "system"
    }
  ],
  "measurementStartedAt": "2026-10-09T04:56:07.092712548Z",
  "trackedCount": 14
}
```

`persistentHandlers` is the number of file-backed handlers the application has. It is `0` when
nothing writes to a file, so `top` has nothing to measure, and above `0` when a file handler exists
but has not written anything yet. Output from a Quarkus application that logs to the console only:

```json
{"loggers":[],"measurementStartedAt":"2026-10-25T04:31:07.929750874Z","trackedCount":0,"persistentHandlers":0}
```

The field is left out when `logctl` could not get the handler list (an older agent, or a framework
that lists no handlers), so treat a missing `persistentHandlers` as "unknown".

### storms

```sh
logctl storms --json
```

```json
{
  "storms": [
    {
      "loggerName": "io.undertow.request",
      "level": "DEBUG",
      "throwableClass": null,
      "normalizedMessage": "Matched default handler path %s",
      "topFrames": null,
      "status": "ONGOING",
      "firstEventAt": "2026-10-10T02:41:22.667701316Z",
      "lastEventAt": "2026-10-10T02:41:26.038228375Z",
      "endedAt": null,
      "eventCount": 1500,
      "firstOccurrence": "2026-10-10T02:41:24.990134470Z DEBUG [io.undertow.request] Matched default handler path /x997",
      "sampleEventNumber": 1000,
      "context": "system"
    }
  ],
  "trackedCount": 1,
  "ongoingCount": 1,
  "measurementStartedAt": "2026-10-10T02:41:21.497247862Z",
  "notRetainedCount": 0,
  "detectionEnabled": true,
  "detectionChangedAt": "2026-10-10T02:41:21.486477057Z"
}
```

`firstOccurrence` is the storm's sample: the event that took it over the threshold, with its
message as logged and its stack trace, if any. `sampleEventNumber` says which event of the storm
that was, counted from `firstEventAt`; it is `0` from an older agent that doesn't report it.

### enable storms, disable storms

```sh
logctl enable storms --json
```

```json
{
  "enabled": true,
  "previous": false,
  "changedAt": "2026-10-09T05:12:31.219692216Z",
  "tier": "SESSION",
  "expiresAt": null
}
```

### env

```sh
logctl env --json
```

```json
{
  "agentVersion": "1.0.0",
  "cliVersion": "1.0.0",
  "javaVersion": "17.0.5",
  "javaVendor": "Eclipse Adoptium",
  "osName": "Linux",
  "osVersion": "7.2.10-200.fc44.x86_64",
  "osArch": "amd64",
  "backendName": "JBoss LogManager",
  "backendVersion": "2.1.18.Final",
  "containerName": "WildFly",
  "containerVersion": "26.1.3.Final",
  "diagnosticsLevel": null,
  "stateFilePath": "/opt/jboss/wildfly/standalone/tmp/logaperture/instances/af001a751ad6462d-jboss.state.yaml",
  "vendorDefaultsPath": null,
  "vendorDefaultsStatus": "not configured"
}
```

From 1.1 the object ends with `delivery`: `agent`, or `extension` when LogAperture runs as the
[Quarkus extension](../get-started/install-quarkus.md). A 1.0 agent doesn't send it, and `logctl`
reports `agent` for it. From the extension on Quarkus:

```json
{
  "agentVersion": "1.1.0-alpha.1",
  "cliVersion": "1.1.0-alpha.1",
  "javaVersion": "21.0.12",
  "javaVendor": "Eclipse Adoptium",
  "osName": "Linux",
  "osVersion": "7.2.10-200.fc44.x86_64",
  "osArch": "amd64",
  "backendName": "JBoss LogManager",
  "backendVersion": "3.2.2.Final",
  "containerName": "Quarkus",
  "containerVersion": "3.39.5",
  "diagnosticsLevel": null,
  "stateFilePath": "/tmp/logaperture/instances/e7e1b29c1dd098b2-cap.state.yaml",
  "vendorDefaultsPath": null,
  "vendorDefaultsStatus": "not configured",
  "delivery": "extension",
  "instance": null,
  "instanceSource": null,
  "instanceId": null
}
```

From 1.1 the object ends with `instance`, `instanceSource` and `instanceId`: which instance of a
clustered application this is, where the name came from, and its id. `instanceSource` is
`azure-app-service` (the App Service host name), `kubernetes` (the pod name) or `configured`
([`-Dlogaperture.instanceId`](agent-options.md#system-properties)). `instanceId` is the App Service
instance id, which `az webapp ssh --instance` takes, and `null` anywhere else. All three are `null` on
a server with no instance name, and from an agent older than 1.1. From a Logback application in a
Kubernetes pod:

```json
{
  "agentVersion": "1.1.0-alpha.1",
  "cliVersion": "1.1.0-alpha.1",
  "javaVersion": "21.0.12",
  "javaVendor": "Eclipse Adoptium",
  "osName": "Linux",
  "osVersion": "7.3.4-300.fc45.x86_64",
  "osArch": "amd64",
  "backendName": "Logback",
  "backendVersion": "1.5.38",
  "containerName": null,
  "containerVersion": null,
  "diagnosticsLevel": null,
  "stateFilePath": "/tmp/logaperture/instances/32e75fc8b88244df-app.state.yaml",
  "vendorDefaultsPath": null,
  "vendorDefaultsStatus": "not configured",
  "delivery": "agent",
  "instance": "orders-7d9f6c5b8-x2lqp",
  "instanceSource": "kubernetes",
  "instanceId": null
}
```

## Several instances

### --target

A command run with `--target` ([Run a command on several instances](../how-to/several-instances.md))
prints one document for all the instances. Each instance's `result` is exactly what that instance's
`logctl ... --json` printed, as described on this page, embedded unchanged. Captured on a local
Kubernetes cluster:

```sh
logctl list loggers org.acme --target k8s:shop/deploy/orders --instance orders-7568fbc66b-gpntz --json
```

```json
{
  "target": "k8s:shop/deploy/orders",
  "instances": [
    {
      "instance": "orders-7568fbc66b-gpntz",
      "exitCode": 0,
      "result": {
        "loggers": [
          {
            "name": "org.acme.orders",
            "configuredLevel": null,
            "effectiveLevel": "DEBUG",
            "overrideActive": true,
            "overrideSource": "jmx",
            "overrideReason": "incident 4412 (via logctl --target, by kubernetes-admin)",
            "tier": "FOR",
            "expiresAt": "2026-12-05T05:07:33.289449476Z",
            "vendorDefaultLevel": null,
            "resetToNative": false,
            "recipe": null,
            "forcedBy": null
          }
        ]
      },
      "error": null
    }
  ],
  "skipped": [],
  "succeeded": 1,
  "failed": 0
}
```

A failed instance has `"result": null`, its exit code in `exitCode`, and its message in `error`. A pod
that isn't `Running` is listed in `skipped`, with its phase as `reason` (for example `"Pending"`).

- `instances` are in the order the platform lists them.
- `exitCode` is the instance's own `logctl` exit code. It is `null` when the command never got that far
  or never finished (the tunnel didn't open, the pod went away, no reply within `--instance-timeout`), or when the reply wasn't
  JSON. `error` then says what happened.
- `error` is the instance's message on a failure, and `null` on success.
- `skipped` lists the pods that weren't `Running`, with their phase (or `Terminating`). They count as
  neither succeeded nor failed.

## Fleets

The commands of [Manage a fleet](../fleets/index.md), run on the hub's host. Captured against a hub
serving one fleet of two instances.

### A change

```sh
logctl --json --fleet orders set logger com.acme.orders.Payments DEBUG for 30m --reason "INC-4127 payment retries"
```

```json
{
  "fleet": "orders",
  "revision": 1,
  "saved": true,
  "request": "cab288df-a075-46bf-8bea-0e5436608bf0",
  "changes": [
    "com.acme.orders.Payments → DEBUG (for 30m)"
  ],
  "notes": [],
  "nodes": [
    {
      "node": "orders-1",
      "id": "eb27805e5618aa024fbbf1494083c49d",
      "state": "applied",
      "detail": "",
      "connected": true,
      "revision": 1
    },
    {
      "node": "orders-2",
      "id": "30941fb1d528a3297f682bd49f87f55d",
      "state": "applied",
      "detail": "",
      "connected": true,
      "revision": 1
    }
  ]
}
```

- `revision` is the fleet's revision the change was saved as, and `saved` is `true`. A change that
  wasn't saved exits with 9 or 10 and prints no document.
- `changes` says what the change did, as the text output does; `notes` holds anything else worth
  saying, such as an audit record the hub couldn't write.
- `nodes` has one row per instance, connected or not. `state` is `applied`, `partly` or
  `out-of-date`; `detail` says what didn't apply, or since when an instance is disconnected.
  `revision` is the latest revision the instance reported, or `-1` before it reported one.

### A read

```sh
logctl --json --fleet orders list loggers com.acme --node orders-1
```

```json
{
  "fleet": "orders",
  "instances": [
    {
      "instance": "orders-1",
      "node": "eb27805e5618aa024fbbf1494083c49d",
      "exitCode": 0,
      "result": {
        "loggers": [
          {
            "name": "com.acme.orders.Payments",
            "configuredLevel": null,
            "effectiveLevel": "DEBUG",
            "overrideActive": true,
            "overrideSource": "hub",
            "overrideReason": "INC-4127 payment retries",
            "tier": "FOR",
            "expiresAt": "2026-12-06T07:31:43.968130269Z",
            "vendorDefaultLevel": null,
            "resetToNative": false,
            "recipe": null,
            "forcedBy": null
          }
        ]
      },
      "error": null
    }
  ],
  "skipped": [],
  "succeeded": 1,
  "failed": 0
}
```

The same shape as [`--target`](#several-instances), with `fleet` in place of `target`. Each instance's `result`
is what `logctl --json` prints for that command on one JVM, and `node` is the instance's id on the hub.
An instance that didn't answer has `exitCode` `null` and the reason in `error`. `skipped` is always
empty.

### list fleets

```sh
logctl --json list fleets
```

```json
{
  "hub": "prod-hub",
  "fleets": [
    {
      "name": "orders",
      "available": true,
      "revision": 1,
      "settings": 1,
      "nodes": 2
    }
  ],
  "warnings": []
}
```

An unavailable fleet has `"available": false` and why in `reason`. `warnings` holds the warning
about fleets with similar names.

### hub status

```sh
logctl --json hub status
```

```json
{
  "name": "prod-hub",
  "version": "1.1.0-alpha.2-SNAPSHOT",
  "state": "serving",
  "waitingForServe": false,
  "problems": [],
  "storage": {
    "path": "/var/lib/logaperture-hub/disk/state",
    "device": "/dev/sdb2",
    "fileSystemType": "ext4",
    "freeBytes": 567561441280,
    "totalBytes": 2956339462144
  },
  "listen": "0.0.0.0:8443",
  "keyPins": [
    "sha256/ZGQGxOfEJYQX9tmBXPnjLZWihRy17XIHgiDORq4h69I="
  ],
  "startedAt": "2026-12-06T07:01:30.624Z",
  "fleets": [
    {
      "name": "orders",
      "available": true,
      "revision": 1,
      "settings": 1,
      "nodes": 2,
      "reason": ""
    }
  ],
  "warnings": []
}
```

`state` is `serving` or `maintenance`. `problems` lists why the hub isn't serving, or what
is wrong while it serves, each with a `code`, a `message` and a `repair`. `waitingForServe` is `true`
once a setup or repair is done and the hub waits for `logctl hub serve`. A size the hub couldn't read
is `-1`.

### Backup and repair

`compare`, `restore`, `rebuild-list`, `start-empty` and `delete-fleet` print the same document:

```sh
logctl --json hub restore backups/hub-2026-12-06.json --yes --reason "undo the reset"
```

```json
{
  "done": true,
  "waitingForServe": false,
  "serving": true,
  "items": [
    {
      "fleet": "orders",
      "action": "add-setting",
      "detail": "level DEBUG on com.acme.orders.Payments (for 29m 56s)"
    },
    {
      "fleet": "orders",
      "action": "saved",
      "detail": "revision 3"
    }
  ],
  "warnings": []
}
```

- `done` is `false` for `compare`, which changes nothing, and for a preview.
- `waitingForServe` is `true` when the repair was made in maintenance and the hub now waits for
  `logctl hub serve`. `serving` is `true` when the hub answers nodes, so a fleet the repair saved
  reaches its connected nodes at once.
- Each item names a fleet (`""` for the fleet list itself), an `action`, and a `detail` for people.
  The actions: `add-setting` and `remove-setting` (what a restore would change), `unchanged`,
  `new-fleet`, `replace-unavailable`, `only-on-hub`, `unavailable-in-backup`, `list` (the fleet list
  is written, or a fleet is added to it), `missing` (a fleet named with `--missing`), `start-empty`,
  `delete`, `kept-copy` (a damaged file copied aside; `detail` is its path), `saved` (the fleet's
  new revision) and `stray-file` (a file in `fleets/` whose name isn't a fleet name, which
  `rebuild-list` leaves out of the list).

`backup` prints where it wrote the backup and what it holds:
`{"file":"…","fleets":1,"unavailable":0,"bytes":867}`.

## Attaching

### attach

```sh
logctl attach 1344371 --json
```

```json
{"pid":1344371,"state":"active","version":"1.1.0","backend":"java.util.logging (JUL)","delivery":null,"agentJar":"/home/dev/.logaperture/agent/logaperture-agent-1.1.0-47ad08a130b3.jar","agentJarSource":"embedded"}
```

`state` is `active`, `loaded` (the agent is in the JVM but waiting for the application to log) or
`already-running`. For `already-running`, `delivery` is `agent` or `extension` and `agentJar` is
`null`. `agentJarSource` is `explicit` (`--agent-jar`), `beside-cli` or `embedded`. `backend` is
`null` when the agent has not started or does not name one. Without a process id, `--json` never
asks which JVM: it exits with code 4.
