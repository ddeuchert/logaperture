# Audit log

Every change LogAperture makes is written to the audit trail: the changes you make with `logctl`,
and the ones LogAperture makes by itself, such as a timed change running out. A revert is recorded
as well as the change, so the trail shows when a change ended, not just when it started.

The audit trail goes to the JVM's standard error, so on WildFly it appears on the console. Send it
to a file of its own with `-Dlogaperture.audit.file=<path>`; LogAperture appends to the file.
Rules can't drop audit lines: they don't go through the application's logging.

### Audit lines can show as errors

An audit line has no level of its own. A log service that sets the level from the stream a line came
from shows audit lines as errors, because they are on standard error. Azure App Service does: in Log
Analytics, their `Level` in `AppServiceConsoleLogs` is `Error`, and the application's own lines on
standard output are `Informational`. LogAperture's other messages, which start with `[logaperture]`,
show as errors too, routine ones such as `connected to fleet orders` included. This is expected, and
doesn't mean that anything went wrong.

If you count errors or alert on them, leave these lines out. In Log Analytics, for example:

```
AppServiceConsoleLogs
| where Level == "Error"
| where not(ResultDescription startswith "[logaperture-audit]")
| where not(ResultDescription startswith "[logaperture]") or ResultDescription startswith "[logaperture] WARN" or ResultDescription startswith "[logaperture] ERROR"
```

This keeps LogAperture's own warnings and errors. Or send the audit trail to a file, as above.

## Format

One line per change:

```
[logaperture-audit] 2026-10-09T05:12:26.576398427Z action=MUTATION principal=jboss source=jmx handler=CONSOLE previous=INFO new=DEBUG reason=
```

| Field | Contains |
|---|---|
| timestamp | When, in UTC. |
| `action` | `MUTATION` for a change, `REVERSION` for undoing one. |
| `principal` | The operating-system user the JVM runs as, which is also the user `logctl` has to run as. |
| `source` | What made the change: `jmx` for `logctl`; `expiry-sweep` for a timed change running out; `verification-sweep` for re-applying a change the server undid; `resume` for `sticky` changes restored at startup; `vendor-defaults` for the vendor defaults file; `recipe` for a recipe; `follow` for a default handler going back to its own level when the logger change it followed ends; `auto-recompute` for an `AUTO` handler moving with the logger changes it tracks; `stop` for a change made for the session only, undone when the Quarkus extension stops while the JVM keeps running (a `quarkus dev` reload). |
| target | What changed, labelled by kind: `logger=<name>` for a logger's level or a rule on it; `handler=<name>` for a handler's level or `DEFAULT_HANDLERS`; `file=<path>` for a whole file, such as the vendor defaults file loaded at startup; `switch=storm-detection` for turning storm detection on or off. |
| `previous`, `new` | The value before and after. For a rule, its id, action and options. `<inherited>` means the logger has no level of its own. |
| `reason` | The `--reason` given, or empty. |
| `origin` | Only on a change made by a recipe (which one), or on a default handler that started following a `set logger` (`follows <logger>`). |
| `instance` | Only when the instance has a name: which instance the change was made on. The Azure App Service host name (the `Host` in Log Analytics), the Kubernetes pod name, or [`-Dlogaperture.instanceId`](agent-options.md#system-properties) when it is set, on a single server too. Always last on the line. |

The target labels let you search for one kind of change: `grep 'handler='` finds every handler
change without matching a logger that happens to share a name.

`instance=` lets you tell instances apart when audit trails from several of them end up together,
for example in one `-Dlogaperture.audit.file` on App Service's shared `/home`:
`grep 'instance=orders-7d9f6c5b8-x2lqp'` finds the changes made on that pod. `reason=` is free text
and may contain spaces, so a script that splits the line should take `instance=` from the end of the
line, not assume every field is one word. A script that took everything after `reason=` as the reason
now also gets ` instance=…` wherever the instance has a name.

## Changes made through a hub

On a [managed instance](../fleets/managed-instances.md), every change comes from its hub. Its audit
line has `source=hub`, and four more fields before `instance=`:

| Field | Contains |
|---|---|
| `fleet` | The fleet the change was made in. |
| `revision` | The fleet's revision that brought the change. |
| `request` | The id of the request that made the setting, the same as in the hub's record of it. A setting restored from a backup keeps the id of the change that first made it. |
| `operator` | Who ran `logctl` on the hub's host: the user behind `sudo -u`, or else `logctl`'s own account. It is what the hub says; `principal` is still the instance's own account. |

```
[logaperture-audit] 2026-12-06T05:45:03.163456450Z action=MUTATION principal=orders source=hub logger=com.acme.orders.Payments previous=INFO new=DEBUG reason=INC-4127 payment retries fleet=orders revision=1 request=5f2ca2c3-c9c5-4b65-83a6-95babd52ad0f operator=alice instance=orders-1
[logaperture-audit] 2026-12-06T05:45:04.055347372Z action=MUTATION principal=orders source=hub logger=com.acme.orders.Checkout previous=INFO new=WARN reason=quieter checkout fleet=orders revision=2 request=ffb06554-3b10-423f-a3dc-821d615cfcc9 operator=alice instance=orders-1
[logaperture-audit] 2026-12-06T05:45:07.393743187Z action=REVERSION principal=orders source=hub logger=com.acme.orders.Payments previous=DEBUG new=<inherited> reason= fleet=orders revision=3 request=ced1abea-d444-4350-b203-f57d4d6c110c operator=alice instance=orders-1
```

The hub keeps its own record of every change, restore, empty start and deletion: one file per fleet,
`audit/<fleet>.log` in its storage folder, one JSON object a line. It writes the same line to its
standard output, after `audit `. A change:

```json
{
  "time": "2026-12-06T05:45:02.761Z",
  "fleet": "orders",
  "revision": 1,
  "request": "5f2ca2c3-c9c5-4b65-83a6-95babd52ad0f",
  "operator": "alice",
  "reason": "INC-4127 payment retries",
  "change": {
    "kind": "set-level",
    "logger": "com.acme.orders.Payments",
    "level": "DEBUG",
    "tier": "for",
    "forMillis": 1800000,
    "reason": "INC-4127 payment retries",
    "operator": "alice",
    "request": "5f2ca2c3-c9c5-4b65-83a6-95babd52ad0f"
  },
  "result": [
    "com.acme.orders.Payments → DEBUG (for 30m)"
  ]
}
```

A restore, with `action`, and which backup it came from (`backupOf` names the hub that made it):

```json
{
  "time": "2026-12-06T05:45:11.375Z",
  "fleet": "orders",
  "revision": 4,
  "request": "ea4e1377-4794-4a99-8c1e-10c94f57b7c8",
  "operator": "alice",
  "reason": "undo the reset",
  "action": "restore",
  "backupOf": "prod-hub",
  "backupMadeAt": "2026-12-06T05:45:06.456Z"
}
```

`start-empty` and `delete` records have the same fields as a restore, without the backup's. The hub
only appends to these files, so they grow without limit, by about 500 bytes a change. It reads them
back only when it repairs a fleet, or creates a deleted one again, for the highest revision the fleet
reached, so a damaged line can't stop it. To trim them safely, see
[Archive the audit files](../fleets/backup-and-restore.md#archive-the-audit-files).

## Examples

A level change, and its reset:

```
[logaperture-audit] 2026-10-09T04:56:22.540201163Z action=MUTATION principal=jboss source=jmx logger=io.undertow.request previous=INFO new=DEBUG reason=
[logaperture-audit] 2026-10-09T05:12:29.297118383Z action=REVERSION principal=jboss source=jmx logger=io.undertow.request previous=DEBUG new=<inherited> reason=
```

A rule added, changed and removed:

```
[logaperture-audit] 2026-10-09T05:12:24.572167230Z action=MUTATION principal=jboss source=jmx logger=io.undertow.request previous=null new=r1 (drop) reason=
[logaperture-audit] 2026-10-09T05:12:25.905395437Z action=MUTATION principal=jboss source=jmx logger=io.undertow.request previous=r1 (drop) --message-contains "Matched default" --below ERROR --sample-full 5m [FOR until 2026-10-09T09:12:24.572167230Z, 0 hits] new=r1 (drop) --message-contains "Matched default" --below WARN --sample-full 5m [FOR until 2026-10-09T09:12:24.572167230Z] reason=
[logaperture-audit] 2026-10-09T05:12:28.630269369Z action=REVERSION principal=jboss source=jmx logger=io.undertow.request previous=r1 (drop) new=null reason=
```

A level change in a Kubernetes pod:

```
[logaperture-audit] 2026-11-29T04:06:50.240579002Z action=MUTATION principal=app source=jmx logger=org.acme previous=DEBUG new=TRACE reason= instance=orders-7d9f6c5b8-x2lqp
```

Storm detection switched on:

```
[logaperture-audit] 2026-10-09T05:12:31.219692216Z action=MUTATION principal=jboss source=jmx switch=storm-detection previous=off new=on reason=
```
