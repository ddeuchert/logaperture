# Change and read a fleet

Run `logctl` on the hub's host, as the hub's account. `--fleet <name>` sends a command to a fleet
instead of a JVM on this host:

```sh
sudo -u logaperture-hub logctl --fleet orders set logger com.acme.orders.Payments DEBUG for 30m --reason "INC-4127 payment retries"
```

The examples below leave out `sudo -u logaperture-hub`. `--hub <name>` picks a hub when several run on
one host.

## See the fleets

```
FLEET   REVISION  SETTINGS  NODES  STATE
orders  0         0         2      available
```

`REVISION` counts the fleet's saved changes; `NODES` is how many instances are connected now.

## Change a fleet

The changes are the ones you make on one JVM: `set logger`, `reset logger`, `reset loggers`,
`add rule drop|trim`, `alter rule`, `reset rule` and `reset rules`. A tier is `for <duration>` or
`sticky`; without one it is `for 4h`. `session` doesn't exist for a fleet. As on one JVM, `set logger`
lets the records through the default handlers too, such as a console that would drop them, until the
setting ends ([Raise a level](../how-to/raise-a-level.md)); `--keep-handlers` isn't available for a fleet.
Where an instance's handlers can't follow, its row is still `applied`, and its detail says why.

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

Every change is recorded on the hub, in the fleet's audit file, and on each instance
([Audit log](../reference/audit-log.md)). The operator is the account that ran `logctl`, or the user
behind `sudo -u`. Where several people share one account, as with `kubectl exec`, put a name in
`--reason`.

## Read from a fleet

`status`, `list loggers`, `list handlers`, `list rules`, `doctor`, `top` and `env` run on every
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
