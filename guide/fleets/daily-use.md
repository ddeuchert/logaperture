# Change and read a fleet

Run `logctl` on the hub's host, as the hub's account. `--fleet <name>` sends a command to a fleet
instead of a JVM on this host:

```sh
sudo -u logaperture-hub logctl --fleet orders set logger com.acme.orders.Payments DEBUG for 30m --reason "INC-4127 payment retries"
```

The examples below leave out `sudo -u logaperture-hub`. `--hub <name>` picks a hub when several run on
one host.

<div class="la-cast" data-cast="fleet-every-instance"></div>

## See the fleets

```
FLEET   REVISION  SETTINGS  NODES  STATE
orders  0         0         2      available
```

`REVISION` counts the fleet's saved changes; `NODES` is how many instances are connected now.

## Change a fleet

The changes are the ones you make on one JVM: `set logger`, `reset logger`, `reset loggers`,
`set handler`, `reset handler`, `reset handlers`, `set default-handler`, `reset default-handler`,
`add rule drop|trim`, `alter rule`, `reset rule` and `reset rules`. A tier is `for <duration>` or `sticky`; without one it is `for 4h`. `session` doesn't exist
for a fleet. As on one JVM, `set logger` lets the records through the default handlers too, such as a
console that would drop them, until the setting ends ([Raise a level](../how-to/raise-a-level.md));
`--keep-handlers` changes only the logger. Where an instance's handlers can't follow, its row is still
`applied`, and its detail says why.

On a terminal, leave parts out of any of them and `logctl` asks for them, as on one JVM. The loggers to pick
from are those of every connected instance:

```
$ logctl --fleet orders set logger
Fleet orders: 3 nodes connected.
Which logger? A name or pattern, e.g. Deployer or *.deployment.* (Enter to cancel, ? for recent)
> OrderService
2 loggers match '*.OrderService':
  1  com.acme.batch.OrderService  (INFO, native)
  2  com.acme.orders.OrderService (INFO, native)
Which? (e.g. 1,3 or 1-2 or all, Enter to cancel, or type to narrow)
> 2
Level? (i=INFO, d=DEBUG, t=TRACE, w=WARN, e=ERROR, o=OFF)
> d
How long? for <duration> (e.g. for 30m), or sticky [for 4h]
> 30m
Reason (optional)
> incident 4412

This is the command:
  logctl --fleet orders set logger com.acme.orders.OrderService DEBUG for 30m --reason "incident 4412"
console will follow it (AUTO) until the change ends.
Apply to fleet orders? [Y/n]
```

Where the instances differ, the list says so: `INFO, native on 2; DEBUG, override on 1`. An instance that
doesn't answer is named, and the list is made from the others; the change still goes to every instance.
With a pattern, `logctl --fleet orders set logger '*.OrderService' DEBUG` lists what it matches to pick from;
each logger you pick is saved as a setting, and a revision, of its own. In a script (with `--yes` or `--json`,
or without a terminal) nothing is asked: give the command in full. A pattern there needs `--yes`, as on one
JVM, and is matched against the loggers of every connected instance; every match is saved by its exact name,
in one revision:

```
$ logctl --fleet shop set logger '*.OrderService' TRACE for 10m --yes
Fleet shop, revision 21 (saved).
  com.acme.shop.OrderService → TRACE (for 10m)
NODE    STATE    DETAIL
shop-1  applied
shop-2  applied
shop-3  applied
3 of 3 connected nodes applied it.
```

If an instance doesn't answer, what the pattern matches isn't known, and nothing is changed (exit 8). At most
100 loggers can match. `reset logger` takes a pattern too, matched against the fleet's own settings, so it
needs no instance:

```
$ logctl --fleet shop reset logger 'com.acme.shop.*'
Fleet shop, revision 25 (saved).
  Removed level DEBUG on com.acme.shop (for 59m 52s).
  Removed level TRACE on com.acme.shop.OrderService (for 9m 51s).
NODE    STATE    DETAIL
shop-1  applied
shop-2  applied
shop-3  applied
3 of 3 connected nodes applied it.
```

`--force` sets the loggers under the logger that have a level of their own too, as on one JVM. Each instance
finds its own, also one that starts later, and says how many it set:

```
$ logctl --fleet shop set logger com.acme.shop DEBUG for 1h --force
Fleet shop, revision 20 (saved).
  com.acme.shop → DEBUG (for 1h), and the loggers under it
NODE    STATE    DETAIL
shop-1  applied  level on com.acme.shop: also set 2 loggers under it.
shop-2  applied  level on com.acme.shop: also set 2 loggers under it.
shop-3  applied  level on com.acme.shop: also set 2 loggers under it.
3 of 3 connected nodes applied it.
```

Resetting the logger, or setting it again without `--force`, puts the loggers under it back.

A complete change shows one row per instance:

```
Fleet orders, revision 1 (saved).
  com.acme.orders.Payments → DEBUG (for 30m)
NODE      STATE    DETAIL
orders-1  applied
orders-2  applied
2 of 2 connected nodes applied it.
```

The hub saves the change as the fleet's next **revision**, then sends it to every connected instance.
`logctl` waits for them (10 s, or `--wait <duration>`) and shows one row per instance:

- `applied`: the instance has it.
- `partly`: the instance applied some of the fleet's settings, and says which it couldn't, and why.
- `out of date`: the instance didn't confirm in time, or is disconnected. It takes the change when it
  next connects.

When two rows share a name, each shows its instance's id after the name, so they can be told apart. A
restarted instance can show as disconnected next to its replacement for up to an hour after it left.

A `sticky` setting stays until it is reset, also in instances that start later:

```
Fleet orders, revision 2 (saved).
  com.acme.orders.Checkout → WARN (sticky)
NODE      STATE    DETAIL
orders-1  applied
orders-2  applied
2 of 2 connected nodes applied it.
```

A reset leaves `sticky` settings unless `--include-sticky` is given:

```
Fleet orders, revision 3 (saved).
  Removed level DEBUG on com.acme.orders.Payments (for 29m 55s).
  Removed level WARN on com.acme.orders.Checkout (sticky).
NODE      STATE    DETAIL
orders-1  applied
orders-2  applied
2 of 2 connected nodes applied it.
```

On a terminal, `logctl --fleet orders reset` lists what the fleet has set, to pick from, and
`logctl --fleet orders alter rule` lists its rules. Both lists are the hub's own, so they are complete even when
no instance is connected:

```
$ logctl --fleet orders reset
Fleet orders: 3 nodes connected.
Currently changed:
  Loggers
    1  com.acme.orders.OrderService  DEBUG  reverts in 15m
  Rules
    2  r-f155e8fe  drop com.acme.orders.Payments  sticky
Which? (e.g. 1,3 or 1-2 or all; Enter to cancel)
> all
1 of these is sticky -- it is kept across restarts. Reset it too? [y/N]
> y

These are the commands:
  logctl --fleet orders reset rule r-f155e8fe --include-sticky
  logctl --fleet orders reset logger com.acme.orders.OrderService
Apply to fleet orders? [Y/n]
```

### Quiet or open a handler

`set handler` sets a handler's own level on every instance, as on one JVM: name it as `list handlers` names
it. Quieting it warns about the levels the fleet sets that it will now drop:

```
$ logctl --fleet shop set handler console INFO for 2h
Fleet shop, revision 11 (saved).
  handler console → INFO (for 2h)
WARN: handler console is now INFO and will drop DEBUG records from com.acme.shop.
      To keep seeing them: logctl --fleet shop set handler console DEBUG
NODE    STATE    DETAIL
shop-1  applied
shop-2  applied
shop-3  applied
3 of 3 connected nodes applied it.
```

A name no connected instance has is a mistake, and nothing is saved (exit 2):

```
$ logctl --fleet shop set handler CONSOLE INFO for 2h
No node of fleet shop has a handler named 'CONSOLE'. Its handlers: console, file (2 of 3 nodes). Nothing was changed.
```

A handler only some instances have is set on those, and the others say so; the command exits 8:

```
$ logctl --fleet shop set handler file DEBUG for 30m
Fleet shop, revision 12 (saved).
  handler file → DEBUG (for 30m)
NODE    STATE    DETAIL
shop-1  applied
shop-2  applied
shop-3  partly   handler file: failed (no-such-handler), this node has no handler file; it has console.
2 of 3 connected nodes applied it.
The change is saved: the nodes that didn't apply it say why above.
```

Later changes don't fail on that instance again: its row is `applied`, with the missing handler as a
note. An instance that has just started waits up to a minute for a handler that its application sets up
late, and applies it then; until it does, its row says `handler-not-yet`.

`reset handler <name>` removes the fleet's setting, and `reset handlers` all of them. The handler then
follows the loggers the fleet raises again, as on one JVM:

```
$ logctl --fleet shop reset handler console
Fleet shop, revision 13 (saved).
  Removed level INFO on handler console (for 1h 59m).
NODE    STATE    DETAIL
shop-1  applied
shop-2  applied
shop-3  applied  handler file: no-such-handler, this node has no handler file; it has console.
3 of 3 connected nodes applied it.
```

The same happens when a handler setting ends. A handler that only follows a raised logger has no setting
of its own to reset: `reset handler` says so, and to keep the handlers as they are, set the logger again
with `--keep-handlers`.

### Choose the default handlers

`set default-handler <name>...` chooses which handlers follow a raised logger on every instance, as on one
JVM, and `reset default-handler` goes back to the automatic choice. It is kept until it is reset. The names are
checked as for `set handler`. An instance that has some of the names uses those, and its row names the
others; one that has none of them says so, as for a handler it hasn't got:

```
$ logctl --fleet shop set default-handler file
Fleet shop, revision 23 (saved).
  default handlers → file
NODE    STATE    DETAIL
shop-1  applied
shop-2  applied
shop-3  partly   default handlers: waiting (handler-not-yet), none of the handlers file is there yet; waiting for their names.
2 of 3 connected nodes applied it.
The change is saved: the nodes that didn't apply it say why above.
```

The handlers that follow the loggers the fleet raises change with it: those that left stop following, and the
new ones follow.

Every change is recorded on the hub, in the fleet's audit file, and on each instance
([Audit log](../reference/audit-log.md)). The operator is the account that ran `logctl`, or the user
behind `sudo -u`. Where several people share one account, as with `kubectl exec`, put a name in
`--reason`.

## Read from a fleet

`status`, `list loggers`, `list handlers`, `list rules`, `doctor`, `top`, `env` and `storms` run on every
connected instance and show one section each, as on one JVM:

```
=== orders-1 ===
Instance: orders-1 (logaperture.instanceId)

LOGGER                    LEVEL  TIER    REVERTS            REASON
com.acme.orders.Payments  DEBUG  FOR     00:15:02 (in 29m)  "INC-4127 payment retries"
com.acme.orders.Checkout  WARN   STICKY  until reset        "quieter checkout"

=== orders-2 ===
Instance: orders-2 (logaperture.instanceId)

LOGGER                    LEVEL  TIER    REVERTS            REASON
com.acme.orders.Payments  DEBUG  FOR     00:15:02 (in 29m)  "INC-4127 payment retries"
com.acme.orders.Checkout  WARN   STICKY  until reset        "quieter checkout"

2 of 2 nodes done.
```

`--node <name or id>` reads from one instance:

```
=== orders-1 ===
LOGGER                    CONFIGURED  EFFECTIVE  OVERRIDE
com.acme.orders.Checkout  —           WARN       STICKY — "quieter checkout"
com.acme.orders.Payments  —           DEBUG      FOR, reverts 00:15:02 (in 29m) — "INC-4127 payment retries"

1 of 1 node done.
```

### Storms

`enable storms` and `disable storms` switch [storm detection](../how-to/storms.md) on every instance,
`for 4h` when no tier is given:

```
$ logctl --fleet shop enable storms --reason incident-7
Fleet shop, revision 26 (saved).
  storm detection → enabled (for 4h)
NODE    STATE    DETAIL
shop-1  applied
shop-2  applied
2 of 2 connected nodes applied it.
```

When the setting ends, each instance goes back to the position it started with: its
`--storm-detection` argument, or off.

`storms` shows each instance's storms. The message text and the sample stay on the instance, so a storm
is shown by its logger, level, exception and top frames:

```
$ logctl --fleet shop storms
=== shop-1 ===
[ONGOING]  com.acme.shop.PaymentService  java.io.IOException  ERROR
           at Shop.lambda$main$0(Shop.java:25)
           at java.base/java.lang.Thread.run(Thread.java:1583)
           started 2026-12-16T00:40:39.775618105Z (26s ago) — 3,912 events — ~8,781/min

1 storm tracked — 1 ongoing, 0 ended. measured since 2026-12-16T00:40:39.761382741Z.
Message text and samples are left out: they don't go through the hub. Open the log, or use --target, to read them.

=== shop-2 ===
[ONGOING]  com.acme.shop.PaymentService  java.io.IOException  ERROR
           at Shop.lambda$main$0(Shop.java:25)
           at java.base/java.lang.Thread.run(Thread.java:1583)
           started 2026-12-16T00:40:39.771596907Z (26s ago) — 1,306 events — ~2,931/min

1 storm tracked — 1 ongoing, 0 ended. measured since 2026-12-16T00:40:39.762272820Z.
Message text and samples are left out: they don't go through the hub. Open the log, or use --target, to read them.

2 of 2 nodes done.
```

To read the message, open the instance's log, or run `logctl --target … storms`.

### Export an instance's settings

`export vendor-defaults` writes one instance's [vendor defaults file](../vendors/vendor-defaults.md), as on one
JVM. Name the instance with `--node`; on a terminal, `logctl` lists them to pick from:

```
$ logctl --fleet shop export vendor-defaults --node shop-1
# Exported by logctl export vendor-defaults, 2026-12-16T00:42:33Z, agent 1.1.0-alpha.2-SNAPSHOT
# Started from: no vendor defaults file
schemaVersion: 1
loggers:
  - name: com.acme.shop.OrderService
    level: DEBUG
Exported from node shop-1 of fleet shop. The fleet's sticky settings are in it: once the file ships with the application, reset them on the fleet, or a rule in both places is applied twice.
```

The file holds the fleet's `sticky` settings as the instance applies them. Once it ships with the application,
reset those settings on the fleet.

## Exit codes

| Code | Means |
|---|---|
| `0` | Every connected instance applied the change, or the read worked on every one. |
| `2` | The command line is wrong, the hub has no such fleet, or the command can't be sent to a fleet. |
| `3` | No hub is running on this host as your account, or the fleet has no connected instance to read from. |
| `8` | Some instances didn't apply the change, or the read failed on some. |
| `9` | The fleet is unavailable, or the hub is in maintenance: nothing changed. |
| `10` | The hub may have saved the change but couldn't confirm it. Check with `logctl list fleets`. |

`--json` gives one document per command; see [JSON output](../reference/json-output.md#fleets).
