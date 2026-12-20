# Levels in the recent-loggers list (issue #406)

Status: **signed off 2026-12-19** (decisions L1–L6 below: L2 as (b), the rest as recommended); implemented. Tracked as
[#406](https://github.com/ddeuchert/logaperture/issues/406), milestone 1.1.0.
Parent: [`doc/logaperture-spec.md`](../logaperture-spec.md) §18.15 (guided commands). Builds on:
[`easier-logger-entry.md`](easier-logger-entry.md) (E1, the `?` recent list),
[`guided-commands-every-mode.md`](guided-commands-every-mode.md) (P2 where instances differ, P10 reading once,
P11 one history), [`guided-add-rule.md`](guided-add-rule.md) (the pick lists).

## Functional summary

After this feature, the user will be able to:

- Type `?` at `Which logger?` in a guided `set logger` and see each recent logger's current level and where it
  comes from, `(INFO, native)` or `(TRACE, override)`, as the lists of matching loggers already show.
- See only the recent loggers the JVM has now, so a pick is never a logger that isn't there.
- Keep using complete commands, scripts, `--yes` and `--json` exactly as before.

Guide page this changes: [Raise a log level](../../guide/how-to/raise-a-level.md) ("Pick from recent loggers":
the example list gains the levels).

## Why

The history (E1) is a list of names. A list of matching loggers already says each one's level, so the operator
knows what they are changing before they choose it; the recent list doesn't, and it can offer a logger that
isn't there any more (after a redeploy, or on another JVM: the history is the operator's, not the JVM's, P11).

## Today

`?` reads the history (at most 50 names, most recent first) and prints it numbered, names only:

```
Recent:
  1  org.hibernate.SQL
  2  com.shop.web.Router
```

A picked name is returned as it is: it isn't checked against the JVM, unlike a typed one, which gets "isn't a
logger itself yet; N loggers under it inherit from it" (#140) or "No logger named X exists yet; set it anyway?".

## Proposal

```
Recent:
  1  org.hibernate.SQL     (TRACE, override)
  2  com.shop.web.Router   (INFO, native)
  3  com.shop              (not a logger itself; 12 under it)
```

`com.shop.legacy.Batch`, in the history but not on this JVM now, isn't listed (L2).

## Decisions

### L1: Which commands show levels

The match lists show a level in guided `set logger` and nothing in guided `add rule` (its pick list is names
only).

- **(a)** Follow the command's own match list: levels in `set logger`; in `add rule` names only, plus L3's
  mark and L2's leaving out.
- **(b)** Levels in both commands' recent lists, so `add rule`'s recent list shows more than its match list.

**Recommended: (a). Agreed.** One list looks the same whichever way it was reached. Levels in `add rule`'s lists, both of
them, can be a later issue if wanted.

### L2: A recent logger the JVM doesn't have now

Nothing at or under that name.

- **(a)** Keep it in the list, marked `(no such logger now)`.
- **(b)** Leave it out of the list.

Recommended was (a): it may be set before the logger exists, and the numbering stays the history's.

**Agreed 2026-12-19: (b).** The list offers what can be picked here; a logger that isn't there can still be typed.
It stays in the history, so it is listed again on a JVM that has it. When none of the recent loggers is here, `?`
says `None of your recent loggers is here now.` and shows the top-level packages, as `No history yet.` does. With
`--target` or `--fleet`, a logger is listed when any instance that answered has it. When the levels can't be read
(L4's too-many case), nothing is left out: the names are listed as today.

### L3: A name that is a package node, not a logger (the issue's open question)

For example `com.shop`, set earlier as a package to reach everything under it, which no code logs to directly.

- **(a)** `(not a logger itself; 12 under it)`, the same words a typed name gets (#140).
- **(b)** The level it would show if it were one: the level the loggers under it inherit.

**Recommended: (a). Agreed.** The agent reports levels for loggers only, so (b) would be a guess, and the loggers under
it can each differ. (a) says what picking it will do: reach the loggers under it.

### L4: How the levels are read

- **(a)** Read all the loggers once when `?` is typed, and look each name up locally: one call on one JVM, the list
  `--target` already reads once (P10), one round through the hub with `--fleet`. If that is too many to send
  (`--fleet`'s limit per node), show the names as today plus one line: `Too many loggers to show their levels.`
  An instance whose own list was too large is named by the existing note, and a logger only it has isn't listed.
- **(b)** One read per recent name: up to 50 calls, each one a round through the hub to every node with `--fleet`.

**Recommended: (a). Agreed.**

### L5: Picking a marked logger

- **(a)** A picked name goes through the same checks as a typed one: the "isn't a logger itself yet" line for L3's.
  (With L2 as (b), a name the JVM doesn't have isn't offered, so `No logger named X exists yet` doesn't arise; in
  L4's fallback a pick is used as it is, as today.)
- **(b)** As today: a picked name is used as it is.

**Recommended: (a). Agreed.** The same words whichever way the name was reached.

### L6: Where instances differ (`--target`, `--fleet`)

- **(a)** As the match lists say it (P2): `INFO, native on 2; DEBUG, override on 1`. A name some instances have and
  others don't shows the levels of those that have it.
- **(b)** Also add `on 2 of 3` when not every instance has it.

**Recommended: (a). Agreed**, the same as a match list; (b) would be new in the recent list only.

## Not changing

- A complete command, a script, `--yes`, `--json`, and the history file: only what `?` prints changes.
- The order (most recent first), the 50-name limit, and `No history yet.` with the top-level packages.

## Changes during implementation

- L4: a failure other than "too many" while reading the levels is handled like it: one line, `Could not read the
  loggers' levels: <why>`, and the names as today, nothing left out.
- L4, from review: when no instance answers (`--fleet` with no node connected), the reason is said and the names
  are listed as today, so the history can still be picked; the hub keeps the change for the nodes that connect
  later (guided-commands-every-mode.md P3).
- L5: the line for a picked package name is the typed one's without its example logger:
  `com.shop isn't a logger itself yet; 12 loggers under it inherit from it.`

## Testing

- Unit tests in `GuidedCommandsTest` and `GuidedAddRuleTest` on the fake agent: levels and sources; L2's leaving out (and `None of your recent loggers is here now.`); L3's mark; L4's single read and the
  too-many fallback; L5's questions on a picked marked name; L1 `add rule` shows no levels.
- `GuidedEveryModeTest`: L6's spread with `--target` and `--fleet`.
- The guide's example captured from a real run.
