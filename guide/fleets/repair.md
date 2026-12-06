# Repair a hub

The hub checks its storage when it starts, and keeps checking it. When something is wrong it says
what and how to repair it, in `logctl hub status`. Each repair shows what it will do and asks; without
a terminal, or with `--json`, it needs `--yes`. A damaged file is copied aside, never overwritten, as
`<file>.damaged-<time>`, which the hub never reads.

Two kinds of trouble:

- **One fleet is unavailable**: its file is missing or damaged. The hub serves the other fleets.
  Changes to that fleet are refused (exit 9), and its instances keep the settings they have.
- **The hub is in maintenance**: its fleet list is missing or damaged, or a fleet file isn't in the
  list. It doesn't answer any instance until it is repaired, because it couldn't tell a new fleet from
  one whose settings were lost. Instances keep their settings and retry. A repair made in maintenance
  waits for `logctl hub serve`, so you can look at the result first.

Start the hub with `--maintenance` to look at restored storage before any instance connects.

## A fleet is unavailable

```
Hub prod-hub 1.1.0-alpha.2-SNAPSHOT: serving
Started 2026-12-05 23:45, listening on 0.0.0.0:8443
Key pin: sha256/ZGQGxOfEJYQX9tmBXPnjLZWihRy17XIHgiDORq4h69I=
Storage: /var/lib/logaperture-hub/disk/state on /dev/sdb2 (ext4), 528.6 GB free

FLEET   NODES  REVISION  SETTINGS  STATE
orders  1      -         -         UNAVAILABLE: orders.json is not valid: unexpected end at offset 35
```

```
Fleet orders is unavailable, so nothing was changed: orders.json is not valid: unexpected end at offset 35
```

Restore it from a backup:

```
Fleet orders:
  unavailable on the hub (orders.json is not valid: unexpected end at offset 35); the restore replaces it, keeping a copy of its file
  + level DEBUG on com.acme.orders.Payments (for 29m 29s)
  + level WARN on com.acme.orders.Checkout (sticky)

Fleet orders's old file is kept as /var/lib/logaperture-hub/disk/state/fleets/orders.json.damaged-20261206-054533
Fleet orders saved as revision 7; its connected nodes take it now.
Done.
```

Without a backup, start it **empty**. Its instances remove the settings they hold for it:

```
FLEET    REVISION  SETTINGS  NODES  STATE
orders   7         2         0      available
billing  -         0         1      unavailable: billing.json is not valid: unexpected 'g' at offset 0
```

```
Fleet billing:
  unavailable (billing.json is not valid: unexpected 'g' at offset 0); it starts again with no settings, and its nodes remove the settings they hold for it

Warning: If its settings matter, restore them from a backup instead: 'logctl hub
  restore <backup> --fleet billing'.

Start fleet billing empty? [y/N]
> y

Fleet billing's old file is kept as /var/lib/logaperture-hub/disk/state/fleets/billing.json.damaged-20261206-054554
Fleet billing saved as revision 1; its connected nodes take it now.
Done.
```

`start-empty` is only for an unavailable fleet. To clear an available one, reset its settings:

```
Fleet orders is available (revision 7), so its settings aren't lost. To clear them, reset them: logctl --fleet orders reset loggers --include-sticky.
```

## The fleet list is missing or damaged

```
Hub prod-hub 1.1.0-alpha.2-SNAPSHOT: maintenance, not answering nodes
Started 2026-12-05 23:45, listening on 0.0.0.0:8443
Key pin: sha256/ZGQGxOfEJYQX9tmBXPnjLZWihRy17XIHgiDORq4h69I=
Storage: /var/lib/logaperture-hub/disk/state on /dev/sdb2 (ext4), 528.6 GB free

Why it isn't serving:
  The fleet list fleets.json is missing.
    Until it is back the hub can't tell a new fleet from one whose settings were
    lost. Restore it from a backup: logctl hub restore <backup>. Or rebuild it
    from the fleet files: logctl hub rebuild-list

No fleets yet.
```

While the hub is in maintenance, fleet commands are refused:

```
Hub prod-hub is in maintenance, not answering nodes, so nothing was done. 'logctl hub status' says why.
```

**From a backup.** Restoring the whole backup writes the list again: the backup's fleets, then any
fleet whose file the backup doesn't name. Fleet files are compared with the backup as usual:

```
Fleet orders:
  + level DEBUG on com.acme.orders.Payments (for 29m 41s)
The fleet list:
  written again, with 1 fleet: orders

Warning: The fleet list is missing or damaged. Restoring the whole backup writes
  it again, keeping a copy of a damaged one; fleets with a file that the backup
  doesn't name stay listed.

Fleet orders saved as revision 6.
Done. The hub answers nodes again once you run: logctl hub serve
```

```
Hub prod-hub is serving 1 fleet.
```

**From the fleet files.** `rebuild-list` lists every fleet that has a file:

```
The fleet list:
  written again, with 2 fleets
Fleet billing:
  from its file
Fleet orders:
  from its file

Warning: A fleet that lost both its list entry and its file can't be found from
  the files. Its nodes would join it as a new, empty fleet and remove their
  settings. Name each such fleet with --missing, or restore the list from a
  backup instead: 'logctl hub restore <backup>'.

Write this fleet list? [y/N]
> y

The old fleet list is kept as /var/lib/logaperture-hub/disk/state/fleets.json.damaged-20261206-054619
Done. The hub answers nodes again once you run: logctl hub serve
```

A fleet that lost both its list entry and its file can't be found that way. When it next connects,
its instances would join it as a new, empty fleet, and remove their settings. Name each such fleet with
`--missing <fleet>`: it is listed unavailable, and its instances keep their settings, until you
restore it or start it empty. `rebuild-list` is refused when the list is fine:

```
The fleet list is fine: it names every fleet file, and nothing is missing. There is nothing to rebuild.
```

`rebuild-list` also repairs a fleet file the list doesn't name, for example one copied in by hand:
the list keeps every fleet it names and gains the new file's. If the file doesn't belong to this hub,
move it out of the folder instead.

A file in `fleets/` whose name isn't a fleet name, such as `orders copy.json`, is never listed: `status`
reports it as `stray-file`, and the hub stays in maintenance until you move it out of the folder.

## Delete a fleet

A fleet you no longer need can be deleted once none of its instances is connected:

```
Fleet staging has 1 connected node. Stop it, or point its --hub at another fleet, first: a node that joins a deleted fleet creates it again, empty.
```

```
Fleet staging:
  revision 0, 0 settings; its file and its list entry are deleted, and its audit file is kept

Warning: A deleted fleet can only come back from a backup: 'logctl hub backup
  --out <file>' first if it may be needed.

Delete fleet staging? [y/N]
> y

Done.
```

Its file and its entry in the list are deleted; its audit file is kept. Only a backup brings it back.

## Storage the hub can't trust

The hub stops, to be restarted by your service manager, when its storage stops answering in time,
when another hub uses the same folder, or when a save may have happened but couldn't be confirmed.
A command that was saving says `Not confirmed` and exits with 10; check with `logctl hub status` once
the hub is back. A hub whose storage folder is missing (a disk that isn't mounted) waits in
maintenance and serves by itself once the folder is back.
