# Back up and restore

The hub keeps each fleet's settings in its storage folder. Back them up with `logctl hub backup`, on
a schedule, to a place off the hub's disk.

## Back up

```
Backup of 1 fleet written to backups/hub-2026-12-05.json (867 bytes).
It holds no join token or key: back up the hub's TLS key and token file apart from it.
```

The backup is one file: every fleet's settings and the fleet list, taken at one moment, with a
checksum. `backup` never writes over a file, so give each backup its own name:

```
backups/hub-2026-12-05.json exists. A backup never replaces a file: choose another name.
```

The backup holds **no join token and no key**. Back up the hub's keystore, its password file and the
token file apart from it, and more strictly: whoever has them can pose as the hub, or join any of its
fleets. A fleet the hub couldn't read when the backup was made is named in it, without settings.

## Compare

`compare` shows how a backup differs from the hub's settings, setting by setting, and changes
nothing. Here, someone reset every logger after the backup was made:

```
Fleet orders:
  + level DEBUG on com.acme.orders.Payments (for 29m 54s)
  + level WARN on com.acme.orders.Checkout (sticky)
```

`+` is a setting the backup would add back, `-` one it would remove. A `for` setting shows the time it
would still have.

## Restore

`restore` shows the same, asks, then saves the backup's settings as each fleet's **next revision**.
Connected instances follow at once, as after any change:

```
Fleet orders:
  + level DEBUG on com.acme.orders.Payments (for 29m 54s)
  + level WARN on com.acme.orders.Checkout (sticky)

Restore this backup? [y/N]
> y

Fleet orders saved as revision 4; its connected nodes take it now.
Done.
```

- A `for` setting keeps the end it had. One that has ended since the backup stays ended.
- Fleets the backup doesn't name are left as they are; so are fleets whose settings already match it.
- `--fleet <name>` restores one fleet.
- Without a terminal, or with `--json`, `restore` needs `--yes`.

Each restored fleet gets a record in its audit file, with `"action":"restore"`, the operator, the
reason, and which backup it came from.

The [repairs](repair.md) use backups too: restoring the whole backup also writes the fleet list again
when it is lost.
