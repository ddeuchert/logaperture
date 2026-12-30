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

## Archive the audit files

The hub's [audit files](../reference/audit-log.md#changes-made-through-a-hub), `audit/<fleet>.log` in
its storage folder, are not in the backup, and they **grow without limit**: the hub only adds to them,
and keeps a deleted fleet's file. Each change adds one line of about 500 bytes; a `for` setting that
ends by itself adds none. A fleet with a change or two an hour grows its file by about 6 MB a year, so
most hubs can leave the files alone. Look at them now and then if scripts change your fleets.

The same lines go to the hub's standard output, after `audit `. If you already collect its journal
or container log and keep it long enough, you need no archive: only trim the files.

**Don't just delete or empty a file.** The hub numbers each fleet's revisions, and reads the highest
one back from the last 1 MiB of the audit file when it repairs a fleet, or creates one again that was
deleted. Without those lines, it could use a revision number a second time. So keep the last 100
lines. One isn't enough: a deletion can be recorded with revision 0.

You can do this while the hub runs. Move the file to a folder on the **same disk**, outside the
storage folder, that the hub's account can write to; then put its last lines back:

```sh
sudo -u logaperture-hub sh -c '
  set -e
  cd /var/lib/logaperture-hub/disk
  mkdir -p audit-archive
  test ! -e audit-archive/orders-2026-12.log   # stop if this archive exists
  mv state/audit/orders.log audit-archive/orders-2026-12.log
  tail -n 100 audit-archive/orders-2026-12.log >> state/audit/orders.log'
```

- **The same disk**, so that `mv` only renames the file, and no line written meanwhile is lost. Compress
  the archive or copy it elsewhere afterwards.
- **`>>`, not `>`**: the hub may already have written a line to the new file.
- **As the hub's account**, or the hub can't write to the new file. The change is then still saved, and
  `logctl` says that its audit record couldn't be written.
- The 100 lines are in both files. Their `request` and `revision` tell you which are the same.

A `logrotate` rule that only renames or empties the files leaves out the last step, so don't use one
without it. On AKS, run the same `sh -c '…'` through `kubectl exec`, without `sudo`.
