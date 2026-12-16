# The same commands on a fleet

Status: **signed off 2026-12-14, decisions M1 to M14 all agreed as recommended.** Built in three pull requests (M14).
Issue: [#474](https://github.com/ddeuchert/logaperture/issues/474). Release `1.1.0`.
Parent spec: [`hub.md`](hub.md) (rule #10, Scope). Design spec: [`doc/logaperture-spec.md`](../logaperture-spec.md) §18.6.
Builds on: [`guided-commands-every-mode.md`](guided-commands-every-mode.md) (each command below arrives with its
questions), [`handler-floor-control.md`](handler-floor-control.md),
[`default-handlers-follow.md`](default-handlers-follow.md), [`set-logger-force.md`](set-logger-force.md),
[`pattern-selection-semantics.md`](pattern-selection-semantics.md),
[`storm-detection-toggle.md`](storm-detection-toggle.md), [`vendor-defaults-export.md`](vendor-defaults-export.md).

## Functional summary

After this feature, the user will be able to, with `--fleet`:

- Quiet or open a handler on every instance: `logctl --fleet shop set handler CONSOLE WARN for 2h`, also with
  `AUTO`, and undo it with `reset handler` and `reset handlers`.
- Choose which handlers follow a raised logger on every instance: `set default-handler FILE CONSOLE`.
- Raise a logger without touching the handlers (`--keep-handlers`), or together with the loggers under it that
  have a level of their own (`--force`).
- Use a logger pattern in a script: `set logger '*.OrderService' DEBUG --yes`, and `reset logger 'com.acme.**'`.
- Turn storm detection on or off everywhere, and see the storms of every instance, without their message text.
- Export one instance's settings as a vendor defaults file, to build into the next release.
- Be asked for the missing parts of each of these on a terminal, as on one JVM.

Guide pages changed: [Change and read a fleet](../../guide/fleets/daily-use.md),
[LogAperture Hub](../../guide/fleets/index.md) (the list of what a fleet can't do) and the
[`logctl` reference](../../guide/reference/logctl.md) (generated).

## Why

`logctl` should be the same command however the JVM is reached. With `--target` it already is, because each
instance's own `logctl` does the work. With `--fleet`, testing the 1.1 alpha ran into what is missing: the
console of a service can't be quieted, a log file can't be opened, and `--keep-handlers` is refused.

## Scope

| Command | With `--fleet` today | After this spec |
|---|---|---|
| `set handler <name> <level>\|AUTO`, `reset handler <name>`, `reset handlers` | refused | yes |
| `set default-handler`, `reset default-handler` | refused | yes |
| `set logger … --keep-handlers` | refused | yes |
| `set logger … --force` | refused | yes |
| Logger patterns in `set logger` and `reset logger` | `set`: on a terminal only | yes |
| `enable storms`, `disable storms`, `storms` | refused | yes, without message text |
| `export vendor-defaults` | refused | yes, of one instance (`--node`) |
| `list`, `show`, `apply` and `reset recipe` | refused | **1.2.0**, [#495](https://github.com/ddeuchert/logaperture/issues/495) (M8) |
| `reset … --to-native` | refused | **not planned** (M9) |
| `session` | refused | **never**: hub.md #7 |

**Out of scope:** changes to some of a fleet's instances (hub.md #3); message text through the hub (C13);
anything new in `logctl` on one JVM or with `--target`.

## What it looks like

Illustrative; the guide's examples are captured from a real run.

```
$ logctl --fleet shop set handler FILE DEBUG for 1h
Fleet shop, revision 14 (saved).
FILE → DEBUG (for 1h)
NODE         STATE     DETAIL
shop-1       applied
shop-2       applied
worker-1     partly    handler FILE: no-such-handler (this node has CONSOLE)
2 of 3 connected nodes applied it.
```

```
$ logctl --fleet shop set handler FIEL DEBUG
No node of fleet shop has a handler named 'FIEL'. Its handlers: CONSOLE, FILE, AUDIT (2 of 3 nodes).
Nothing was changed.
```

```
$ logctl --fleet shop set
What do you want to set? [1] a logger  [2] a handler  [3] the default handlers
> 2
Which handler?
  1  CONSOLE            INFO    3 of 3 nodes
  2  FILE               INFO    2 of 3 nodes
  3  DEFAULT_HANDLERS   CONSOLE
  4  ALL_HANDLERS
```

## Decisions

All agreed 2026-12-14, as recommended.

### M1: Which commands for 1.1.0

- **(a)** Everything in the Scope table marked "yes". Recipes go to 1.2.0.
- **(b)** Only handlers, `--keep-handlers`, `--force` and patterns. Storms and export go to 1.2.0 too.
- **(c)** Everything, recipes included.

**Agreed 2026-12-14: (a).** Handlers are what testing found missing. Storms and export are small, because the node
already does both and only the way there is missing. Recipes are a feature of their own on a fleet (M8).

### M2: A handler that some instances don't have

Handler names come from each instance's own configuration, so a name can be missing on some. On one JVM an
unknown name is an error.

- **(a)** If **no** connected instance has the name, refuse the change (exit 2) and list the names there are. If
  **some** have it, save it. An instance without it says `no-such-handler` in its row, and the command exits 8.
- **(b)** As (a), but the instance counts as `applied`, with a note, and the command exits 0.
- **(c)** Refuse unless every connected instance has it.

**Agreed 2026-12-14: (a).** A typing mistake never reaches the fleet, and the result says plainly where nothing
happened. With no instance connected there is nothing to check against; the change is then saved, with a
warning. `logctl` makes this check from the same read that the guided form uses; the hub itself doesn't know
the names.

### M3: Later commands, while an instance lacks the handler

A row shows how an instance stands with **all** of the fleet's settings. With M2 (a) alone, one worker without
`FILE` would make every later, unrelated command exit 8 for as long as the `FILE` setting lasts.

- **(a)** Settings that can never work on an instance (`no-such-handler`, `rules-unsupported`, handlers without a
  level on Logback) count against the command that made them, and not against later ones. Later rows show them as
  a note behind `applied`.
- **(b)** Leave it: exit 8 until the setting is gone.

**Agreed 2026-12-14: (a).** An exit code should speak about the command just typed. This also corrects the same effect
for `drop` rules on Logback today. `status` keeps showing every setting that isn't in effect.

### M4: An instance whose handlers have no name yet

An instance that joins gets the fleet's settings at once. On WildFly handler names are known only some seconds
after the start.

- **(a)** The setting waits (`waiting: handler FILE isn't there yet`) and is applied as soon as the name appears.
  A name still missing a minute after the settings arrived is reported as `no-such-handler`, and still tried
  every 30 s in case it appears later.
- **(b)** Report `no-such-handler` at once, and try again every 30 s.

**Agreed 2026-12-14: (a).** The node already tries again every 30 s (C22), so only the wording and the first tries are
new: for the first minute it tries every 2 s, so a quieted console isn't loud for half a minute after each
restart.

### M5: When a fleet has both a handler setting and a logger that handlers follow

On one JVM the result can depend on the order of commands: `reset handler CONSOLE` ends following for good, even
though the logger is still raised. On a fleet that can't work, because an instance that joins later only gets the
settings and not their history, and would follow again.

- **(a)** The result depends only on the fleet's settings. A handler setting decides its handler for as long as
  it lasts. When it ends or is reset, the handler follows any logger that is still raised.
- **(b)** Store the history too, so that each instance can repeat it.

**Agreed 2026-12-14: (a).** It is the only one where all instances are the same at any moment. The difference from one
JVM is small, and the output names it: `CONSOLE follows com.acme again`. To raise a logger and leave the console
alone, use `--keep-handlers`, which is stored with the logger's setting. `reset handler CONSOLE` when the fleet
has no setting for it says that it follows `com.acme`, and how to stop that. Between handler settings nothing
changes: the most specific one wins, whatever the order (#135).

### M6: `--force` on a fleet

`--force` also sets the loggers under the target that have a level of their own. Those can differ per instance.

- **(a)** It is stored with the setting. Each instance finds its own loggers when it applies the setting.
- **(b)** `logctl` finds the loggers on all instances first, and saves each as a setting of its own.

**Agreed 2026-12-14: (a).** It is one setting, undone by one reset, and an instance that joins later finds its own
loggers too. The limit is the one it has on one JVM: a logger that gets a level of its own afterwards isn't
included. The change report says how many loggers were set on each instance.

The guided form asks `Set them to DEBUG too?`, as on one JVM, with the loggers of all instances in one list.

### M7: Patterns in scripts

- **(a)** `logctl` reads the loggers of every connected instance, matches the pattern, and saves one setting per
  logger by its exact name. `--yes` is needed without a terminal, as on one JVM. If an instance doesn't answer,
  nothing is changed (exit 8) unless the loggers are named exactly.
- **(b)** Store the pattern in the fleet's state, and let each instance match it.
- **(c)** Leave patterns to the terminal.

**Agreed 2026-12-14: (a).** It is the meaning patterns have on one JVM: they select from the loggers known now, and
aren't a standing rule (Decision #5). (b) would be a new thing that no other mode has. All matches are saved as
**one** revision, so that a script's change is complete or not made at all. More than 100 matches are refused.

`reset logger <pattern>` matches against the fleet's own settings on the hub, so it needs no instance.

### M8: Recipes

A recipe comes with a library or a file on the instance, so two versions of an application can have two versions
of one recipe, and a fleet would need rules for that: what to store, what an instance without the recipe does,
and what `show recipe` shows when they differ.

- **(a)** An issue and spec of their own, in 1.2.0.
- **(b)** Now, storing the recipe's name and letting each instance apply its own version.
- **(c)** Now, with `logctl` copying what the recipe sets into ordinary settings.

**Agreed 2026-12-14: (a).** With `--target`, recipes work already. Filed as [#495](https://github.com/ddeuchert/logaperture/issues/495).

### M9: `--to-native`

On one JVM `--to-native` returns a logger or handler to the application's own configuration, ignoring the vendor
defaults, **until the JVM restarts**. A fleet's settings are meant to outlive restarts.

- **(a)** Don't add it. The refusal says what to do instead: `set logger com.acme INFO sticky`.
- **(b)** Add it as a lasting fleet setting ("no vendor defaults for this logger").

**Agreed 2026-12-14: (a).** It is a tool for writing a vendor defaults file on one JVM. (b) would give the same option
a different meaning on a fleet.

### M10: `set default-handler`

- **(a)** Add it, as a fleet setting without an end, as on one JVM. Names are checked as in M2; an instance uses
  the names it has, and says which are missing.
- **(b)** Leave it to the vendor defaults file, where most people set it.

**Agreed 2026-12-14: (a).** It decides which handlers follow a raised logger, so it belongs with M5, and the guided
`set` offers it in the other modes.

### M11: Storm detection

A storm report holds a sample event and the message's pattern. No message text goes through the hub (C13).

- **(a)** Add all three commands. The instance leaves out the sample and the pattern before it answers. A storm
  is shown by logger, level, exception class, top frames, count and times.
- **(b)** Add `enable storms` and `disable storms` only.
- **(c)** Also add the permission to send message text, off by default.

**Agreed 2026-12-14: (a).** It answers what you ask of a fleet: which instances have a storm, and where in the code.
For the text, open the log or use `--target`. The output says the text was left out, and why. On a fleet,
`enable storms` needs `for` or `sticky`, as every fleet setting does; without either it is `for 4h`, as for `set`.

### M12: `export vendor-defaults`

- **(a)** From one instance, named with `--node`. Without it, a terminal asks which; a script gets exit 2.
- **(b)** From the hub's own settings, without asking an instance.

**Agreed 2026-12-14: (a).** A vendor defaults file is what one application should start with, its existing vendor
defaults included, and only the instance knows those. The fleet's `sticky` settings are in effect on the
instance, so the export has them. Once the file is in the next release, reset those settings on the fleet. The
output says so, because a `drop` rule that is in both places is there twice.

### M13: An older instance or hub

No release has a hub in it yet, so nothing in the field has to understand the new settings. Later versions will
add more, though. Today an instance refuses a whole message if it holds one kind of setting it doesn't know.

- **(a)** Fix that now, before the first release: an instance reports a kind it doesn't know as `unsupported` and
  applies the rest.
- **(b)** Leave it, and handle it when the next kind is added.

**Agreed 2026-12-14: (a).** After the first release it is too late for the instances already running. A hub that meets
an unknown kind in its own file still makes that fleet unavailable (hub.md #8): it must not lose a setting.

### M14: Order of work

Three pull requests, all in 1.1.0:

1. **Handlers:** `set handler`, `reset handler`, `reset handlers`, `--keep-handlers`, with M2 to M5 and M13.
2. **`--force`, patterns and `set default-handler`.**
3. **Storms and `export vendor-defaults`.**

**Agreed 2026-12-14: this order.** Each comes with its guided form, its guide text and its part of this spec.

## Details

- **The setting.** A fleet setting gains three kinds: a handler level (a name, and a level or `AUTO`), the default
  handlers (a list of names) and storm detection (on or off). A logger level gains "keep the handlers" and
  "force". A fleet has at most one setting per handler name; setting it again replaces it.
- **Defaults** are those of one JVM: `set handler` without a lifetime is `for 4h`.
- **`ALL_HANDLERS` and `DEFAULT_HANDLERS`** are names like any other and exist on every instance whose handlers
  have levels. On Logback they haven't; the row says so, with the words one JVM uses.
- **Temporary names.** A handler shown under a generated name, because its own isn't known yet, can't be set
  (#417), as on one JVM.
- **Permissions.** Each instance's policy still applies (`handler.lower`, `handler.raise`, `persist`). A refusal is
  that instance's row.
- **The warning when quieting a handler** (which loggers' records it will now drop, #16) is given once for the
  fleet, before the rows.
- **`reset`** on a terminal offers the fleet's handler settings beside its loggers and rules; `reset loggers` and
  `reset rules` don't touch them. `reset handlers` leaves `sticky` ones unless `--include-sticky` is given.
- **Backup, compare and restore** hold the new settings. `status` and `list handlers` show them with the source
  `hub`.
- **Audit.** The hub and each instance record the changes as for loggers (C17).

## Settled during implementation

Slice 1 (handlers):

- **The name check (M2)** reads `list handlers` from every connected node, in parallel, as the guided lists do.
  Names are compared exactly, as on one JVM: `console` and `CONSOLE` are different handlers. The refusal lists the
  names there are, and for a name only some nodes have, how many: `console, file (2 of 3 nodes)`. Nodes whose
  handlers have no levels (Logback) answer no rows; when none has a row, `set handler` is exit 2 saying so.
- **The first minute (M4)** is counted from the node's first snapshot in this JVM, not from its start. A node that
  has run longer reports `no-such-handler` at once, and retries every 30 s, at the snapshot's regular retry. In
  the first minute the node retries every 2 s.
- **M3 counts a waiting handler as lasting too.** `handler-not-yet` ends either applied or as `no-such-handler`,
  and in neither case because of a later change; so a later change's row is `applied`, with it as a note.
- **A handler setting that ends** (M5) is told to the node's engine on its 2 s tick, which resets the handler and
  lets the fleet's raised loggers' handlers follow again then, rather than at the engine's own sweep: until that
  sweep, the ended override would win over the follow (#135), and the handler would sit at its configured level.
- **Within one snapshot,** handler settings are applied before levels, so a node that sees both at once ends as one
  that saw them one by one.
- **A handler setting replaced by another for the same name** is not removed first: removing it would reset the
  handler the new setting has just set.
- **The quieting warning (#16)** is worked out by `logctl` before it saves: from each node's current level of the
  handler, and the fleet's logger levels, which on a managed node are its only logger overrides. It is one block
  after the change's lines, in the words one JVM uses, with the `--fleet` command to undo it.
- **`reset handler` on a handler the fleet doesn't set** saves nothing, and its note names the loggers the fleet
  sets that the handler may be following, and `--keep-handlers` (M5).
- **Unknown settings (M13)** are kept apart from the snapshot's settings by the protocol, reported as
  `unsupported` with code `unknown-setting`, and never stop the rest from applying. A setting lists in `needs`
  any member it adds that changes what an older node would do with it; none does yet.

Slice 2 (`--force`, patterns, the default handlers):

- **`--force` (M6)** is a member of the level setting, listed in the setting's `needs`, so a node too old to know it
  reports the setting unsupported rather than setting the logger alone (M13). Each node reports how many loggers
  it forced, as a note on the change that made the setting only. A forced level replaced by one without `--force`
  is removed first, so the loggers it forced go back, as on a node that joined then. Likewise a level the same
  snapshot drops under a forced logger is removed before the force, so the force reaches that logger.
- **Patterns in scripts (M7)** are matched by `logctl` with the nodes' own `list loggers <pattern>`, and saved as
  one change naming every match, so they make one revision. A pattern that matches nothing is exit 2 ("matches no
  logger"), where one JVM with `--yes` saves nothing and exits 0: a fleet change has no "nothing happened" to
  report from `logctl`'s side. An invalid pattern is exit 2 before any node is asked. No connected node is exit 3, as for the reads. `com.acme.*` is refused with one
  JVM's words. A rule still names its logger exactly.
- **On a terminal**, a pattern opens the picker, as before; the loggers picked are saved one revision each, as
  any guided command that confirms several lines (P9).
- **`reset logger <pattern>`** is matched against the loggers of the fleet's level settings and rules. No match
  is the hub's "has no fleet settings", exit 0.
- **The default handlers (M10)** are one setting of their own kind, always `sticky`, reset without
  `--include-sticky` as on one JVM. Names are checked as in M2; `ALL_HANDLERS` and `DEFAULT_HANDLERS` aren't
  members, as on one JVM. A node with some of the names uses those, and its row is `applied` with a note naming
  the others (`handlers-missing`); in its first minute it applies the setting again every 2 s, so a handler named
  late joins (M4). A node with none of them fails as for a missing handler, waiting in its first minute. Each
  logging context gets the names it has, where one JVM's command leaves a context missing any of them unchanged;
  a context with none of them keeps its own, and the note says so. After the members change, the node lets its raised loggers be followed again, so the handlers
  that left stop following and the new members follow (M5). In a snapshot the default handlers are applied
  first, then handler settings, then the rest.

Slice 3 (storms, `export vendor-defaults`):

- **Storm detection (M11)** is one fleet setting of its own kind, holding the position, replaced in place by the
  next `enable storms` or `disable storms`. Without a tier it is `for 4h`, as every fleet setting. A node applies
  it as a change for this run only, and puts back the position it started with (its `--storm-detection`
  argument, or off) when the setting ends or is removed: the end is the node's, from the time it was given, so it
  happens on time while the hub is away too. On one JVM a `for` switch goes to the other position at its end
  (T12); on a fleet it goes back to the node's own, as a level goes back to the configured one. There is no
  reset, as on one JVM: `disable storms sticky` stays until the other command replaces it.
- **`storms` and storm detection in `status`** are reads (`activeStorms`, `stormDetection`). The node leaves out
  each storm's message and its sample before it answers, so no message text crosses the hub (C13). `storms`
  then shows the level and the top frames instead, and says once per node that the text is left out and how
  to read it. On a fleet, the hint for disabled detection names `logctl --fleet <name> enable storms`.
- **`export vendor-defaults` (M12)** reads `exportVendorDefaults` from one node and writes the file as on one JVM
  (to standard output, or `--out`). Without `--node`: with one connected node, that one; on a terminal, a
  numbered list to pick from (names, with the id where two share a name); in a script, exit 2 naming the
  nodes. A note on standard error says the fleet's sticky settings are in the file.

## Testing

- Unit tests of the hub's changes, the node's diffing and each refusal above. For M5: a node that saw every change
  and a node that joined at the end have the same handlers, for every order of setting, resetting and expiring.
- End to end, real hub and JVMs: a handler quieted and reset, an instance without the handler (M2, M3), an
  instance restarted while the setting stands (M4, on WildFly), an unknown kind (M13).
- No message text in what a node sends for `storms`: checked on the bytes of the message.
- By hand, on a real terminal: each guided form, and the guide's examples.
