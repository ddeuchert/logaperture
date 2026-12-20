# Remember the last level used (issue #407)

Status: **signed off 2026-12-19** (decisions M1–M5 below, all as recommended); implemented. Tracked as
[#407](https://github.com/ddeuchert/logaperture/issues/407), milestone 1.1.0.
Parent: [`doc/logaperture-spec.md`](../logaperture-spec.md) §18.15 (guided commands). Builds on:
[`easier-logger-entry.md`](easier-logger-entry.md) (E1 the history, E5 one-letter levels),
[`guided-commands.md`](guided-commands.md) (#7 the `Level?` question), [`recent-list-levels.md`](recent-list-levels.md).

## Functional summary

After this feature, the user will be able to:

- Press Enter at the `Level?` question of a guided `set logger` or `set handler` to set the level they used last,
  shown in the question, e.g. `Level? (i=INFO, d=DEBUG, t=TRACE, w=WARN, e=ERROR, o=OFF) [DEBUG]`.
- Still type any level, or its one letter, instead.
- Keep using complete commands, scripts, `--yes` and `--json` as before.

Guide page this changes: [Raise a log level](../../guide/how-to/raise-a-level.md) ("Let `logctl` ask", and where
the recent loggers are kept).

## Why

Chasing a problem, an operator sets one level again and again on one logger after another, usually `DEBUG` or
`TRACE`. The history (E1) already makes the logger one pick; the level is still typed each time.

## Today

`Level?` takes a level or its letter (E5); Enter is not an answer: it is explained and asked again. Guided `set
handler` also takes `AUTO`.

## Decisions

### M1: One last level, or several

- **(a)** One for loggers and one for handlers: guided `set logger` offers the last level set on a logger, guided
  `set handler` the last set on a handler, `AUTO` included.
- **(b)** One for everything. `AUTO` isn't valid for a logger, so it would be left out (a handler set to `AUTO`
  leaves the last level as it was).
- **(c)** One per logger and handler: the level that one was last set to.

**Recommended: (a). Agreed.** Handlers and loggers are set to different levels for different reasons (a handler to let
`DEBUG` through, a logger to make it), so one shared level would often be the wrong one. (c) offers each logger its
own last level, which for a logger picked again is mostly the level it already has; and several picked at once
can have several.

### M2: Where it is kept

- **(a)** A file of its own beside the history: `last-levels` in the same directory (`~/.logaperture`, or under
  `-Dlogaperture.home`), with a line per kind, `logger=DEBUG` and `handler=AUTO`.
- **(b)** In the `recent-loggers` file itself.

**Recommended: (a). Agreed.** An older `logctl` reads every line of `recent-loggers` as a logger name, so a level kept there
would show as a recent logger. As for the history, a file that can't be read or written is ignored: it never fails a
command.

### M3: What records it

- **(a)** Every `set logger` or `set handler` that succeeds, guided or complete, in every mode: the same changes the
  history records (E1).
- **(b)** Only an answer typed at `Level?`.

**Recommended: (a). Agreed**, as the history does: a level set from a script or a complete command is the one the operator
used last. With `--fleet` or `--target`, it is recorded when the change is sent (P11, as the history). `reset`
records nothing.

### M4: How the question offers it

- **(a)** The level in brackets at the end, as `How long?` shows its default (`sticky [for 4h]`):
  `Level? (i=INFO, d=DEBUG, t=TRACE, w=WARN, e=ERROR, o=OFF) [DEBUG]`.
- **(b)** As the issue wrote it: `Level? (…) [last: DEBUG]`.

**Recommended: (a). Agreed.** The brackets already mean "Enter takes this" in these questions.

### M5: With no last level

**Agreed:** the question is exactly as today, and Enter is explained and asked again, as now. (Not a choice so much
as the issue's criterion 2; listed so it is agreed.)

## Not changing

- A complete command, a script, `--yes` and `--json`: what they do and print. (They record the level, M3, as they
  record the logger.)
- The printed command a guided `set` shows before `Apply?` names the level, whichever way it was chosen.

## Testing

- `GuidedCommandsTest`: Enter takes the last level; a typed level or letter wins; no last level, Enter asked again;
  `set handler` offers its own, `AUTO` included; a complete command records it; an unwritable file fails nothing.
- `GuidedEveryModeTest`: recorded by a `--fleet` change.
- The guide's example captured from a real run.
