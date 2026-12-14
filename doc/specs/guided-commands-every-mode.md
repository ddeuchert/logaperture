# Guided commands in every mode

Status: **signed off 2026-12-13, decisions P1 to P12 all agreed as recommended.** Built in three pull
requests (P12).
Issue: [#485](https://github.com/ddeuchert/logaperture/issues/485). Release `1.1.0`.
Parent spec: [`doc/logaperture-spec.md`](../logaperture-spec.md) §18.15 (guided commands), §18.6 (the
container and Kubernetes story).
Builds on: [`guided-commands.md`](guided-commands.md) and [`guided-add-rule.md`](guided-add-rule.md) (what
each command asks), [`easier-logger-entry.md`](easier-logger-entry.md) (`?`, paging, level letters),
[`hub.md`](hub.md) (`--fleet`), [`exec-fan-out.md`](exec-fan-out.md) (`--target`).
Related: [#474](https://github.com/ddeuchert/logaperture/issues/474), the commands a fleet doesn't have yet.

## Functional summary

After this feature, the user will be able to:

- Leave parts out of `set logger`, `add rule`, `alter rule`, `reset` and `list` with `--fleet` or
  `--target`, and be asked for them, as on one JVM: `logctl --fleet shop set logger`.
- Pick loggers and rules from one list that covers every instance, and see where the instances differ.
- See the complete command, with its `--fleet` or `--target`, and confirm it once before anything changes.
- Type a logger pattern with `--fleet` on a terminal and pick from what it matches.
- Keep using complete commands in scripts as today: with `--yes` or `--json`, or without a terminal,
  nothing is asked.

Guide pages changed: [Change and read a fleet](../../guide/fleets/daily-use.md),
[Run a command on several instances](../../guide/how-to/several-instances.md) and the
[`logctl` reference](../../guide/reference/logctl.md) (generated).

## Why

`logctl` should be the same command however the JVM is reached. Today it isn't:

```
$ logctl --fleet shop set logger
'set logger' needs <logger> <level> [for <duration> | sticky].
```

The same words on one JVM start a conversation. Found in manual testing of the 1.1 alpha. The gap matters
more here than on one JVM: with several instances, finding a logger's full name first means a
`list loggers` that prints one section per instance.

**The rule this spec follows:** a guided command asks the same questions, in the same order, with the same
answers, in every mode. Where a mode differs there is a reason, and `logctl` says what it is.

## Scope

**In scope:** every guided form in [`guided-commands.md`](guided-commands.md) and `add rule`, as far as the
mode has the command:

| | `--target` | `--fleet` |
|---|---|---|
| `list` (which kind, then a filter) | yes | yes |
| `set logger` | yes | yes |
| `set` (which kind), `set handler`, `set default-handler` | yes | with #474 |
| `add rule` | yes | yes |
| `reset`, `reset logger`, `reset rule` | yes | yes |
| `reset handler` | yes | with #474 |
| `alter rule` | yes | yes |

**Out of scope:**

- New fleet commands (#474). Each one #474 adds comes with its guided form, built on this.
- Guided administration of the hub (`logctl hub …`).
- Any change to the agent, or to what a managed node answers: the reads it allows today are enough.

## What it looks like

Illustrative; the guide's examples are captured from a real run.

### A fleet

```
$ logctl --fleet shop set logger
Fleet shop: 3 nodes connected.
Which logger? A name or pattern, e.g. Deployer or *.deployment.* (Enter to cancel, ? for recent)
> OrderService
2 loggers match '*.OrderService':
  1  com.acme.shop.OrderService    INFO, native
  2  com.acme.batch.OrderService   INFO, native on 2; DEBUG, override on 1
Which? (e.g. 1,3 or 1-2 or all; Enter to cancel)
> 1
Level? (i=INFO, d=DEBUG, t=TRACE, w=WARN, e=ERROR, o=OFF)
> d
How long? for <duration> (e.g. for 30m), or sticky [for 4h]
> 30m
Reason (optional)
> incident 4412

This is the command:
  logctl --fleet shop set logger com.acme.shop.OrderService DEBUG for 30m --reason "incident 4412"
console will follow it (AUTO) until the change ends.
Apply to fleet shop? [Y/n]
>
Fleet shop, revision 12 (saved).
  com.acme.shop.OrderService → DEBUG (for 30m)
NODE      STATE    DETAIL
shop-1    applied
…
```

### A target

```
$ logctl --target k8s:shop/deploy/orders reset
Instances of k8s:shop/deploy/orders:
  orders-7568fbc66b-2dzr6
  orders-7568fbc66b-gpntz
Reading from 2 instances…
Currently changed:
  Loggers
    1  com.acme.orders          DEBUG  for 30m, 12m left
  Rules
    2  drop com.acme.noisy --message-contains "retrying"   sticky
         r1 on orders-7568fbc66b-2dzr6, r3 on orders-7568fbc66b-gpntz
    3  trim com.acme.http       session   on 1 of 2: r2 on orders-7568fbc66b-2dzr6
Which? (e.g. 1,3 or 1-2 or all; Enter to cancel)
> 1-2
This is sticky -- it is kept across restarts. Reset it anyway? [y/N]
> y

These are the commands:
  logctl --target k8s:shop/deploy/orders --instance orders-7568fbc66b-2dzr6 reset rule r1 --include-sticky
  logctl --target k8s:shop/deploy/orders --instance orders-7568fbc66b-gpntz reset rule r3 --include-sticky
  logctl --target k8s:shop/deploy/orders reset logger com.acme.orders
Apply to 2 instances? [Y/n]
```

## Decisions

### P1: Where the choices come from

- **(a)** The `logctl` you typed into asks the questions. It reads every connected node (`--fleet`) or every
  instance (`--target`) and combines the answers into one list.
- **(b)** The same, but it reads only one instance.
- **(c)** The questions are asked by the `logctl` on one instance, through an interactive shell.

**Agreed 2026-12-13: (a).** (b) is quicker, but Java creates loggers as they are first used, so one instance
often lacks the logger you want, and its rules are only its own. (c) can't work through a hub, and it would
ask the questions of whichever version that instance has.

With (a) and `--target`, an instance is asked with the complete commands `--target` already allows
(`list loggers --show-all --json`, for example). JSON output only gains fields within a major version, so
an instance with another 1.x version can still be read.

### P2: What the list shows when instances differ

- **(a)** One row per logger, handler or rule. Extra words appear only where instances differ:
  `INFO, native on 2; DEBUG, override on 1`.
- **(b)** A column per instance.
- **(c)** Only what every instance has.

**Agreed 2026-12-13: (a).** Most rows are the same everywhere and read as they do on one JVM. (b) doesn't fit
13 instances. (c) hides the logger that only one instance has used so far.

A logger missing on some instances isn't marked: the level applies there too, once the logger is created. A
handler or a rule missing on some is marked (`on 1 of 2`), because it can't be changed where it isn't.

### P3: When an instance doesn't answer

- **(a)** Say which, and go on with the ones that did.
- **(b)** Stop.

**Agreed 2026-12-13: (a).** One slow instance shouldn't prevent raising a level during an incident:
`1 of 3 nodes didn't answer (shop-3: disconnected). The list is from the other 2.` The change still goes to
every instance, and its result says how each one did.

When none answers:

- **`--target`** stops with each instance's reason and the exit code a read would give: the change would
  fail the same way.
- **`--fleet`** goes on for `set logger` and `add rule`, where the hub saves the change for nodes that
  connect later. It says there is nothing to pick from and takes an exact logger name.

### P4: What `reset` and `alter rule` list for a fleet

- **(a)** The fleet's own settings, from the hub. This needs one new read in the hub, for `logctl` only.
- **(b)** What the connected nodes report as changed, combined. Nothing new in the hub.

**Agreed 2026-12-13: (a).** The hub holds the fleet's settings, and nodes only follow. With (b) a setting no
connected node has applied couldn't be reset, nothing could be reset with no node connected, and a node that
is behind would offer settings that are already gone. The new read returns what `logctl hub backup` can
already show the same operator, for one fleet.

### P5: Rule ids with `--target`

Each instance numbers its own rules, so `r1` can be one rule here and another there.

- **(a)** List each rule once by what it does, with its id on each instance. If the id is the same on every
  instance, one command is printed. If not, there is one command per id, naming its instances with
  `--instance`.
- **(b)** List rules per instance and change them one instance at a time.
- **(c)** Don't guide `reset rule` and `alter rule` with `--target`.

**Agreed 2026-12-13: (a).** You see a rule as one thing, and the printed commands are exact, so they can't
reset a different rule that happens to have the same number. Two rules are the same when their logger,
action, matchers, options and lifetime kind are the same; the time left may differ. The same goes for
anything else that only some instances have (a handler, say): the command names those instances.

A fleet has no such problem: the hub gives a rule one id for all nodes.

### P6: One confirmation, and what Enter means

Today a complete change with `--target` lists the instances and asks `Run '…' on 13 instances of orders?
[y/N]`. A guided command ends with `Apply? [Y/n]`. Asking both would be two questions about one thing.

- **(a)** Show the instances before the first question, and end with one `Apply to 13 instances? [Y/n]`,
  where Enter applies, as in every guided command.
- **(b)** The same, but Enter doesn't apply (`[y/N]`), as `--target` has it today.

**Agreed 2026-12-13: (a).** You have seen the instances, answered each question and read the command by then.
A complete command typed in one go keeps `[y/N]` with `--target`, where the list of instances is news.
A complete command with `--fleet` still doesn't ask.

### P7: A complete `set logger` with a pattern, on a terminal

On one JVM, `set logger '*.Deployer' DEBUG` on a terminal opens the pick list. With `--fleet` a pattern is
refused today. With `--target`, each instance sets every match it has, after the one confirmation.

- **(a)** The pick list in both modes, on a terminal.
- **(b)** The pick list for `--fleet`; `--target` stays as it is.
- **(c)** Leave both.

**Agreed 2026-12-13: (a).** It is what one JVM does, and it gives fleets patterns on a terminal now: what you
pick is sent as exact names. `--target … --yes` is unchanged, and so is the refusal of patterns in a fleet
script (#474).

### P8: What a mode doesn't have

- **(a)** Don't offer it, and explain if it is typed anyway.
- **(b)** Offer it and refuse it afterwards.

**Agreed 2026-12-13: (a).** For a fleet that means:

| On one JVM | With `--fleet` |
|---|---|
| `How long? session, for <duration>, or sticky [for 4h]` | `session` isn't named. Typed, it is explained and asked again: a fleet's settings outlive any one JVM. |
| `Set them to DEBUG too?`, when loggers below keep their own level | The loggers are listed as a note, without the question, until #474 brings `--force`. |
| `set` asks logger, handler or default handlers | Goes straight to the logger, and says that handlers can't be set on a fleet yet, until #474. |
| `Go back to the vendor defaults, or to the application's own configuration?` | Not asked, until #474 brings `--to-native`. |

`--target` has everything one JVM has, so nothing is left out.

### P9: Picking several things for a fleet

- **(a)** One revision for each, sent one after another. `logctl` then waits once, for the last revision,
  and shows one table of nodes.
- **(b)** A new kind of change that saves several settings as one revision.

**Agreed 2026-12-13: (a).** It matches what is printed, one command per item, and needs nothing new in the hub.
As on one JVM, a refused one doesn't stop the others. (b) would be all-or-nothing, which no other mode is.

### P10: Waiting for a target

Each `--target` command reaches every instance anew. On Kubernetes that took about 1.7 s for 3 pods. On App
Service it opens a tunnel per instance and is expected to take several seconds; it hasn't been measured.

- **(a)** Read each kind of thing once per command, when first needed, and say so (`Reading from 13
  instances…`). Searching, paging and narrowing then happen locally, without going back.
- **(b)** Also keep what was read for the next command, for a few minutes.

**Agreed 2026-12-13: (a).** A guided `set logger` then costs two or three rounds in total: loggers, handlers
(for the line saying what will follow) and the change. Loggers and handlers are read at the same time. With
(b), a stale list would show the wrong current levels just when someone is changing them. Several picked
items are applied one after another, one round each. Slice 1 measures App Service; if it is too slow, the
answer is keeping the tunnel open within a command, which E7 in [`exec-fan-out.md`](exec-fan-out.md)
left for later.

### P11: Recent loggers

`?` at `Which logger?` lists loggers you set recently.

- **(a)** One history for all modes.
- **(b)** A history per mode, fleet or target.

**Agreed 2026-12-13: (a).** It is the operator's history already, the same whichever JVM they attach to
([`easier-logger-entry.md`](easier-logger-entry.md) E1). The history is kept per account: on the hub's host,
where `logctl` runs as the hub's account, its operators share one.

### P12: Order of work

Three pull requests, all in 1.1.0:

1. **`set logger` and `list`**, in both modes, and `set handler` and `set default-handler` with `--target`,
   with everything shared: the combined list, instances that don't answer, the one confirmation, patterns.
   (The handlers were planned for the second; they needed nothing more than the first.)
2. **`add rule`**, in both modes.
3. **`reset` and `alter rule`**, in both modes, with the hub's new read and the rule ids of P5.

**Agreed 2026-12-13: this order.** The first is the one found missing in testing and the most used. #474 comes
after the first, so that its commands arrive with their questions.

## Details

- **When `logctl` asks** is unchanged ([`cli-transport.md`](cli-transport.md#when-logctl-asks)): a terminal,
  no `--yes`, no `--json`, and a part missing. Otherwise it is today's usage error (exit 2), now followed by
  `Run this in a terminal to be prompted for the missing parts.`
- **Parts given are not asked for**, and the options you gave (`--wait`, `--hub`, `--instance`,
  `--container`, `--parallel` and so on) are repeated in the printed command.
- **Without `--fleet`**, the question "Which fleet?" comes first, as today, and the printed command names
  the fleet.
- **Nothing is asked that can't be answered.** The hub must be serving, the fleet must exist and the
  target's instances must be listed before the first question, with today's exit codes (9, 2, 3).
- **Cancelling** (Enter at a pick list, Ctrl-D, or `n`): `Not applied.`, exit 0.
- **A printed command is what runs.** Each goes through the same checks as if it had been typed, and its
  result prints as that command's does. With several, the exit code is the first failure's.
- **`--target` adds your identity to the reason** (E10) when the command runs, so it isn't in the printed
  command.
- **A rule or setting that ends between the list and the confirmation** gives the error a typed command
  would; the others still run.
- **`reset` for a fleet** lists loggers and rules. The sticky question is the same as on one JVM.
- **`list`** asks its questions first and then runs as the complete command, so it reads nothing beforehand.

## Implementation notes

- The guided classes take a `LevelControlMXBean` today. The pickers keep doing so: each mode supplies one
  that reads every instance and returns merged rows, plus the note for a row that differs. Fleet nodes are
  read through `HubNodeControl`; target instances through `FanOut`, with the JSON replies read back into the
  same row types.
- Confirming hands the printed command lines to the mode, which parses and runs them with `FleetCommand` or
  `FanOut`. One JVM keeps calling the agent directly.
- `HubControlMXBean` gains `settings(String fleet)`, one JSON object with the revision and each `Setting`
  in its wire form. It changes nothing, and works in an unavailable fleet only as far as its settings can be
  read; otherwise it is refused as a change is. `logctl` and the hub come in one release zip; an older hub
  without it is reported plainly.
- `FanOutRequest.parse` stops validating an incomplete command as an error when it may ask.
- With sign-off, [`exec-fan-out.md`](exec-fan-out.md) E3 (guided forms don't fan out) and E8 (the
  confirmation), and [`hub.md`](hub.md) (a fleet's commands are given in full, and the hub's reads) get a
  line pointing here.

## As built

### Slice 1 (2026-12-13)

What the sections above left open:

- **`P2`'s wording** is one JVM's, in brackets after the name: `com.acme.Orders (INFO, native on 2; DEBUG,
  override on 1)`, the most common first. The counts are of the instances that answered.
- **A pattern (P7)** asks nothing more once the loggers are picked: the level is given, and the lifetime and
  reason are as typed. The printed commands are confirmed, also when the pattern matches one logger.
- **An instance that doesn't answer** is named once and isn't asked again for that command. Its own message is
  cut to one line. When a detail can't be read (which handlers will follow), the line is left out.
- **A fleet that is unavailable** is refused with exit 9 before the first question.
- **A search too wide for a node to answer** (a read is limited to 1 MiB) isn't a node that doesn't answer:
  `logctl` says so and asks for a narrower name, and the node is asked again.
- **When the hub goes away between two picks**, the ones saved are shown, the one that failed is said to be
  unsure, and the rest are named as not sent (exit 1).
- **The recent loggers (P11)** are also recorded by complete commands in both modes, when the change was
  applied everywhere or in part.
- **`list` in a fleet** offers loggers, handlers and rules, not recipes, and keeps `--node`.
- **Guided recipes** (`apply recipe`, `reset recipe` without an id) stay a usage error with `--target`.
- **Several target commands** each print their command line above their results.
- `NameFilter` in the core is public, so that `logctl` searches a target's loggers by the agent's own rules.

### Slice 2 (2026-12-13)

- **`add rule`** needed nothing new: the same picker, its own questions, and the mode's confirmation. In a fleet
  `session` isn't offered, and one given on the command line is refused before any question.
- **A complete `add rule` with a pattern** opens the pick list in both modes (P7), as it does on one JVM.

### Slice 3 (2026-12-13)

- **A target's `reset` row** shows a rule's ids in the first column (`r3, r5`) and what it matches, which one
  JVM's row doesn't: there the id alone tells which rule it is. A second line says which instances use which id,
  when they differ or only some have the rule. `alter rule` also shows the lifetime, which may be the only
  difference between two rows; more than three instances with one id are counted, not named.
- **An instance that didn't answer isn't sent a rule's command.** Its rule with that id may be another one. So
  the command names the instances that answered. For loggers and handlers, which have the same name everywhere,
  the command goes to every instance, unless only some of those that answered have the change.
- **Levels or lifetimes that differ** are shown as elsewhere (`DEBUG on 1; TRACE on 1`). The time left isn't
  compared. An item that is sticky on any instance counts as sticky.
- **`alter rule <id>` with a target**, when the id is a different rule on some instance, is refused (exit 2)
  with what it is on each.
- **`Go back to the vendor defaults …?`** is asked on a target when a picked item has a vendor baseline, without
  reading each instance's environment for it.
- **A hub without `settings`** (1.1.0-alpha.1 had no hub; a development build could) gives exit 9 and says to
  give the command in full.
- **The lists are read at the same time** (P10), so three `logctl` run in an instance at once. That showed that
  two `logctl` can disturb each other (#492, fixed there). As an instance may have an older `logctl`, a reply
  that isn't JSON is asked for once more.

### Checked

By hand on a real terminal: a hub with three JVMs, and three pods on `kind` v1.37.0. A guided
`set logger` on the pods took about 5 s in all, answers included. App Service hasn't been measured yet.

## Testing

- **Fake hub and fake platforms**, through `Main` with scripted answers: each command's whole
  conversation in both modes; each part given in advance; cancelling at each question; `--yes`, `--json` and
  no terminal give the usage error with the hint and read nothing.
- **Differences:** levels that differ, a logger on one instance only, a handler on one only, the same rule
  under different ids, different rules under the same id.
- **Not answering:** one of three, all of them, a fleet with no connected node, a node too old for reads.
- **Every printed command** parses back to the change that was confirmed.
- **Fleet:** `session` typed at `How long?`; several picks save several revisions and wait once; a setting
  no node has applied is listed by `reset`.
- **JSON reading:** the `--json` output of 1.0 and of this version, and one with an unknown field.
- **By hand on a real terminal**, since the integration tests have none: a hub with three nodes, and a `kind`
  cluster with three pods. App Service by hand, when a test environment is next running.
