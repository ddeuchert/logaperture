# Demo recordings

Status: **signed off 2026-10-10**, decisions D1–D12 agreed as recommended. Story 5 (storms,
issue #198): **signed off 2026-11-07**, decisions S1–S7 agreed as recommended. Story 6 (`doctor`,
issue #342): **signed off 2026-11-07**, decisions DR1–DR7 agreed as recommended. Story 7 (vendor-defaults
`export`, issue #343): **signed off 2026-11-07**, decisions V1–V8 agreed as recommended, V9 added the same day. Implemented
2026-10-10: story 1 as the prototype (D12), reviewed, then stories 2 and 3. Story 4 (a `trim`
rule) added 2026-10-18, decisions T1–T6 agreed as recommended. The Now Showing page: C1–C5
and N1–N6 agreed 2026-10-18, as recommended. Stories 5, 6 and 7 implemented 2026-11-07. Story 8 (dynamic `attach`, issue #349): **signed off 2026-11-08**, decisions AT1–AT9 agreed as recommended.
Stories 9–11 (fleets: `--fleet` and `--target`, issue #505): **signed off 2026-12-16**, decisions F1–F12 agreed as recommended.
Issues: [#196](https://github.com/ddeuchert/logaperture/issues/196) (stories 1–3),
[#226](https://github.com/ddeuchert/logaperture/issues/226) (story 4),
[#228](https://github.com/ddeuchert/logaperture/issues/228) (the Now Showing page),
[#198](https://github.com/ddeuchert/logaperture/issues/198) (story 5),
[#342](https://github.com/ddeuchert/logaperture/issues/342) (story 6),
[#343](https://github.com/ddeuchert/logaperture/issues/343) (story 7),
[#349](https://github.com/ddeuchert/logaperture/issues/349) (story 8),
[#505](https://github.com/ddeuchert/logaperture/issues/505) (stories 9–11). Stories 1–4 and the Now Showing page: milestone
`1.0.0`; documentation and a test fixture only, so they could land after the beta 1 feature freeze (Oct 15). Story 5:
milestone `1.1.0`; stories 6 and 7: `1.x`; all branch from and target `develop`.
Parent spec: [`doc/specs/user-documentation.md`](user-documentation.md) (the guide this adds to), and
through it [`doc/logaperture-spec.md`](../logaperture-spec.md) §17.1 "User documentation".
Related: [`wildfly-dev-environment.md`](wildfly-dev-environment.md) (the server the demos run
against).

## Functional summary

After this feature, the user will be able to:

- Watch a short terminal recording of LogAperture fixing a real problem, on logaperture.org and
  on the README, with the server's console above and `logctl` below.
- Pause a recording on the guide and copy a command straight out of it, including in the guide
  that ships in the release zip.
- See eight stories: **why don't I see my TRACE?** (a handler stricter than the logger),
  **debug one package for a while, then it cleans itself up** (`set logger … for`),
  **something is flooding the log** (`top`, then a `drop` rule), **stack traces are burying
  the log** (a `trim` rule), **what is bursting?** (`enable storms`, `storms`, then a `drop`
  rule on the message), **is my logging config going to hurt me?** (`doctor`, then the one fix
  `logctl` can make), **ship what you tuned** (sticky changes, then `export vendor-defaults`), and **try it, no restart**
  (`logctl attach` into a server that doesn't run LogAperture, then a `set logger` that shows at once).
- See three stories about several instances of one application, with every instance's log in one pane:
  **every instance at once** (`logctl --fleet … set logger`), **a new instance starts with the fleet's
  settings** (a hub keeps them), and **`--target`, no hub needed** (one command on every running pod, and
  what a restart does to it).
- Watch every recording in one place, the guide's **Now Showing** page: for each, when you'd
  run into that problem, the recording, and every command in it explained, linked to its
  reference.
- Trust that what a recording shows matches the release they run: the recordings are made by a
  script against a real server and redone for each release.

Guide pages changed: `index.md` ("See it work") and `get-started/quick-start.md` (step 4) for
story 1, `how-to/raise-a-level.md` for story 2, `how-to/silence-noise.md` for stories 3 and 4,
`how-to/storms.md` for story 5, `how-to/find-disk-usage.md` for story 6,
`vendors/vendor-defaults.md` for story 7, `how-to/try-without-restart.md` for story 8,
`fleets/daily-use.md` for story 9, `fleets/index.md` for story 10, `how-to/several-instances.md` for story 11.
`now-showing.md` (new, its own nav entry) for all of them, and a link to it from `index.md`'s
"See it work". README: one GIF near the top.

For the maintainer: `dev/demos/record.sh` re-records every demo against the dev WildFly; the
release steps in `DEVELOPMENT.md` gain "re-record the demos".

## Why

A user deciding whether to try LogAperture reads the README for a few seconds. The README says
what it does in words; a recording shows a level raised and reverting, and a flood stopped, in
the time it takes to read a paragraph. On the guide, the recordings sit next to the how-to that
explains the same steps.

## Out of scope

- A narrated screen capture (OBS, audio). The issue leaves that for later.
- Running the recordings in CI. They need Docker, a WildFly and a minute of wall-clock time each;
  the release step is manual (D10).

## The stories

Each is under 90 seconds: one problem and its fix. `# comment` lines narrate, since there's no
audio, and each opens by saying what is running.

### 1. Why don't I see my TRACE? (implemented)

The demo shop is logging at `INFO` on the console pane. The recording runs about 40 seconds.

```sh
# A web shop app deployed on a WildFly server. Its console is above.
# A customer reports failed payments. Turn on TRACE for the payment code:
logctl set logger com.example.shop.payment TRACE for 15m
#   logctl warns that CONSOLE is at INFO and will drop the TRACE records
# No TRACE above: the CONSOLE handler is at INFO. Let it follow the logger:
logctl set handler CONSOLE AUTO
#   TRACE lines from com.example.shop.payment now appear on the console
logctl status
# Both revert on their own. Nothing in standalone.xml changed.
```

The first line names the app and the server, since the closing line's `standalone.xml` means
nothing without it, and the README's GIF has no page text around it to say so. `CONSOLE` rather
than `DEFAULT_HANDLERS`: it is the name `logctl`'s own warning gives a moment
earlier, and the one the quick start's step 4 uses. This is the confusion real users have.

### 2. Debug one package for a while, then it cleans itself up (implemented)

About 60 seconds, most of it the console scrolling while the override runs out.

```sh
# A web shop app deployed on a WildFly server. Its console is above.
# Debug the checkout code for a while: 30 seconds here, an hour in real life.
logctl set logger com.example.shop.checkout DEBUG for 30s
logctl set handler CONSOLE AUTO
#   DEBUG cart lines appear on the console
logctl list loggers com.example
# Now wait. Nobody has to remember to put it back...
#   the agent's audit line "action=REVERSION … source=expiry-sweep" reaches the console,
#   and the DEBUG lines stop
logctl status
# The override is gone, and CONSOLE went back to INFO with it.
```

The issue says `for 10m`; a recording can't wait ten minutes, so the demo uses a short duration
and says so in a comment (D7).

### 3. Something is flooding the log (implemented)

The demo shop's stock sync is failing: a `ConnectException` with a stack trace, 20 times a
second. About 40 seconds.

```sh
# A web shop app deployed on a WildFly server. Something is flooding its console.
# Which logger is writing all this?
logctl top --limit 5
# StockSync, mostly stack traces. Drop that exception, keep one a minute:
logctl add rule drop com.example.shop.inventory.StockSync --throwable java.net.ConnectException --sample-full 1m
#   the stack traces stop; orders keep logging
logctl list rules
# The flood is gone; the shop still logs. HITS counts every event dropped.
```

`top` ranks loggers by bytes since the agent started, not by recent rate, so on a dev WildFly
that has been up a while the flood needs time to lead. The story's hidden setup starts the
flood 20 seconds before recording, and the story checks that StockSync is `top`'s first line.

### 4. Stack traces are burying the log (issue #226)

The demo shop's primary payment endpoint refuses connections: every order fails once, then goes
through on the fallback, and each failure logs a WARN with a stack trace 28 lines long. The
console is a wall of frames that says the same thing every time. About 40 seconds.

```sh
# A web shop app deployed on a WildFly server. Its console is above.
# Its primary payment endpoint is down. Every order falls back, and logs a full stack trace:
#   the console is all stack frames
# Same ConnectException every time, nothing to learn from the trace. Keep the warning, one line:
logctl add rule trim com.example.shop.payment.PaymentGateway --throwable java.net.ConnectException --any-cause
#   each warning is now 2 lines: the WARN, and
#   "Caused by: java.net.ConnectException: Connection refused [stack trace trimmed: 24 frames omitted]"
logctl list rules
# Every warning is still logged, with its cause on one line. The orders are readable again.
```

The point is noise reduction for a failure whose cause is known: the real case behind this story
was a `ConnectException` from an environment problem, the same root cause every time, where the
full trace added nothing. Story 3 drops a flood; this one keeps every event, so the narration
says why not `drop`.

The rule names the exception (T3). `--throwable` matches the top-level exception's exact class,
and here the `ConnectException` is the cause of the shop's `PaymentException`, as client
libraries usually wrap it, so the rule adds `--any-cause`. It has no `--frames`: the default, 0,
prints each exception as one line. The command fits the 120-column pane on one line.

Measured on the dev WildFly: 28 lines per warning before the rule, 2 after. WildFly's pattern
puts the `PaymentException`'s summary on the WARN line itself, and the pane cuts that long line
before its marker; the `Caused by:` line, with the exception class and its marker, fits. Every
order also logs two INFO lines, so after the rule a warning and its order take 4 lines, and the
11-row console pane shows two or three orders at once.

The story fails the recording unless, before narrating, a stack frame is on the console pane;
then, after the rule, a `Caused by: java.net.ConnectException: … [stack trace trimmed: ` line
reaches it within 15 s, and every stack frame and `... N more` line leaves it within 25 s
(`wait_gone`) (T6). Its hidden setup starts the outage before recording, so the first frame
already shows the problem.

## Story 5: what is bursting? (issue #198, signed off 2026-11-07)

The three candidates for #198 (`doctor`, storms, vendor-defaults `export`) are too much for one clip
under 90 seconds. Story 5 is **storms**; the other two become their own issues (S1).

**The problem.** The server's console is scrolling too fast to read and nobody knows which message is
doing it. Story 3 finds a flood by logger with `top`; this one finds a *message*: storm detection groups
near-identical events whose numbers differ, and keeps one in full.

```sh
# A web shop app deployed on a WildFly server. Its console is scrolling too fast to read.
# Storm detection is off by default. Turn it on, give it a few seconds, then ask what is bursting:
logctl enable storms
logctl storms
#   [ONGOING] com.example.shop.payment.RetryQueue  (no exception)  "Retrying payment for order <n> (attempt <n>)"
#   events and rate, and the sample: the event that made it a storm, in full
# One message, 1000s of times, the numbers changing. Keep it out of the log while the cause is fixed:
logctl add rule drop com.example.shop.payment.RetryQueue --message-contains Retrying
# The console is readable again; the shop still logs.
```

| # | Decision | Recommendation |
|---|---|---|
| S1 | Which story; the rest | Storms is story 5. `doctor` and `export` become two issues in milestone 1.x, so #198 closes with the one story. (David, 2026-11-07.) |
| S2 | The demo shop | `POST /demo/retry-storm/start` makes a `RetryQueue` log a WARN `Retrying payment for order 10421 (attempt 7)` about every 10 ms (about 200 a second, no exception) until `/demo/stop`: one order stuck in a retry loop, so only the attempt number changes (revised after review: a counting-up order number raced past the shop's real orders). The attempt comes from a counter that restarts at each start, so the sample's attempt number depends on when detection is switched on. 1,000 events in 10 s, storm detection's default threshold, is crossed in about 5 s. `com.example.shop.payment`, so it reads as the shop's own code. |
| S3 | The flood starts first | The storm is already running when the recording starts (hidden setup, like story 3's flood), so the console is scrolling in the first frame. Detection is off until the story turns it on, so the story needs no second hidden trigger. |
| S4 | The ending | A `drop` rule by `--message-contains`, then the console quiets, as in story 3 but by message instead of by exception: the guide's own "Then" section for storms. |
| S5 | Leaving the server clean | `record.sh`'s reset also runs `logctl disable storms`, so a story never starts or ends with detection on. (`enable` already clears what was tracked.) |
| S6 | Checks | A silent poll (`wait_for_storm`) until detection lists the storm, up to 30 s after enabling, so the visible `logctl storms` is one call; then an `[ONGOING]` row naming `RetryQueue`; after the rule, no `Retrying payment` line on the console pane within 30 s (`wait_gone`). `enable` has no `for 10m`: with a tier its line is 145 characters and wraps, and the story's 19-row pane (it ends at 18) has no row to spare (found while recording). The match is the one word `Retrying`, because `run` echoes its arguments without their quotes. `reset_server` ends detection anyway. |
| S7 | Guide placement | `how-to/storms.md`, under "See the storms", with the static output kept; the Now Showing page gains film 5 (C2, N5); the README keeps one GIF. |

The files: `dev/demos/storm.sh` (story 5), `RetryQueue` and the switch in the sample WAR's `DemoShop` and
`DemoServlet`, `record.sh` (`stories`, the reset), `guide/assets/demos/storm.cast`.

## Story 6: is my logging config going to hurt me? (issue #342, signed off 2026-11-07)

Story 6 is the `doctor` candidate from #198 (S1). `doctor` reads the configuration and says what will hurt;
it never changes anything. On the dev WildFly it reports three things about the server's own handlers
(`FILE` has no size cap, `FILE` and `CONSOLE` flush on every record) that `logctl` does not change, so a
film that only lists them has nothing to fix. It also flags a known-chatty framework logger left at
`DEBUG` and prints the exact command that fixes it, which `logctl` can run. The film shows both: what is
`logctl`'s to fix, and what it only reports.

```sh
# A web shop app deployed on a WildFly server. Is its logging configuration going to hurt it?
logctl doctor
#   [WARN] FILE has no size cap, and FILE and CONSOLE autoflush: WildFly's own handler settings (3 lines)
#   [WARN] org.hibernate is explicitly set to DEBUG, a known-chatty framework logger
#          suggested: logctl reset logger org.hibernate
# doctor only reports. One of these is ours to fix, and it says how:
logctl reset logger org.hibernate
#   org.hibernate -> INFO (baseline)
# The other three are the server's handler settings: doctor names them, and leaves them to you.
```

| # | Decision | Recommendation |
|---|----------|----------------|
| DR1 | Content | `doctor`, then the one fix `logctl` can make (`reset logger org.hibernate`, the command `doctor` itself suggests). The unbounded `FILE` and the autoflush warnings are narrated as the server's own settings, reported and left alone. |
| DR2 | The setup | Hidden, before recording: `logctl set logger org.hibernate DEBUG`, an override that `record.sh`'s reset already clears. `doctor` reads it as "explicitly set to DEBUG" whether it came from the configuration or from an override, so the finding is real, not staged output. The story narrates it as DEBUG left on. |
| DR3 | One `doctor` only | The pane holds 19 rows and `doctor` prints 12, so a second `doctor` after the fix does not fit. The proof is `reset`'s own line, `org.hibernate → INFO (baseline)`. The story ends at about 18 rows. |
| DR4 | Real output | Nothing is edited. The last line is the disk check's, and its form depends on the run: `server.log is stable — no writes observed during the sample window` (as recorded), or `has 910.8 GB free at ~4 MB/h — about 9354d to full` when the shop wrote during the sample window. Either names no host. |
| DR5 | Checks | `expect_output` for `org.hibernate is explicitly set to DEBUG` and the line `suggested: logctl reset logger org.hibernate`; after the reset, `org.hibernate → INFO (baseline)`. |
| DR6 | Guide | `how-to/find-disk-usage.md` where it introduces `logctl doctor`, and film 6 on Now Showing with its commands explained. |
| DR7 | Name and numbering | Story 6, `dev/demos/doctor.sh`, `guide/assets/demos/doctor.cast`. |

## Story 7: ship what you tuned (issue #343, signed off 2026-11-07)

Story 7 is the vendor-defaults `export` candidate from #198 (S1). A product vendor tunes logging live with
`sticky` changes, then exports them as the file the product ships, so customers start from the tuned
settings (guide: Vendor defaults, "Making the file: tune, then export").

```sh
# A web shop app on a WildFly server. Customers get the logging it ships with, and you want that to be better.
# Vendor defaults do that. Tune it live with sticky changes (they survive a restart), then export them:
logctl set logger com.example.shop.payment WARN sticky
logctl add rule drop com.example.shop.inventory.StockSync --message-contains synced --below WARN sticky
logctl export vendor-defaults
#   # Exported by logctl export vendor-defaults, ... agent 1.1.0-SNAPSHOT
#   loggers: - name: com.example.shop.payment, level: WARN, stateId: ...
#   rules:   - id: drop-stocksync, action: drop, ..., messageContains: synced, below: WARN, ...
# Ship the file with the product and start the agent with --vendor-defaults=<file>: customers start from it.
```

A logger and a rule export as 16 lines of YAML, so with the commands and narration the film runs to
about 24 rows, past the 19 the `logctl` pane has (V2).

| # | Decision | Recommendation |
|---|----------|----------------|
| V1 | Content | One sticky logger level and one sticky `drop` rule, then `export vendor-defaults` to the screen, ending on the YAML. Levels and rules, as the issue asks; a handler is left to the guide's example. (Agreed with David, 2026-11-07.) |
| V2 | Pane size | This one story gives the console 6 rows and `logctl` 25 (`DEMO_CONSOLE_ROWS=6` in the story file, read like `DEMO_TITLE`; every other story keeps 12 and 19). The console has nothing to show here, and the rule that the whole `logctl` pane fits, so the last frame (the guide's poster) shows the story from its first line, still holds: the film ends at about 24 of 25 rows. The one exception to the 19-row pane, noted where that rule is stated. |
| V3 | Real output | Nothing is edited. The export's header carries the time and the agent's version (`1.1.0-SNAPSHOT` until the release), and each entry a random `stateId` that ties it to the sticky change it came from, so no two recordings are byte-identical. No host or path appears. |
| V4 | The rule's matcher | `--message-contains synced`, one word, because `run` echoes arguments without their quotes; the file shows it as `messageContains: synced` (the exporter quotes only a value with a space in it; found while recording). |
| V5 | Shipping the file | Narrated in the closing comment line, not shown: a restart cannot be filmed inside 90 seconds, and `--vendor-defaults=<file>` is the real agent argument. |
| V6 | Checks | `expect_output` for the export header, `name: com.example.shop.payment`, `level: WARN`, `action: drop` and `messageContains: synced`. `reset_server` already clears sticky loggers, handlers and rules, so no story starts or ends with them set. |
| V7 | Guide | `vendors/vendor-defaults.md`, "Making the file: tune, then export" (the static example stays, it uses other settings); film 7 on Now Showing with each command explained. |
| V8 | Name and numbering | Story 7, `dev/demos/export.sh`, `guide/assets/demos/export.cast`. |
| V9 | The opening (David, 2026-11-07) | Two comment lines say why: customers get the logging a product ships with, vendor defaults let the vendor change that, and sticky changes tuned live are what gets exported. The old mid-film line ("Both are sticky...") folds into the second, so the film stays at 24 of 25 rows (V2 and V3 hold). It amends V5: the narration is now the two opening lines and the closing line. |

## Story 8: try it, no restart (issue #349, signed off 2026-11-08)

Story 8 shows `logctl attach` (#273, the guide's "Try LogAperture without a restart"): a server that does
not run LogAperture, a customer reporting failed payments, and no restart to be had. The whole point is
that nothing was installed beforehand, so this story needs a server that really started without the
agent, which the dev WildFly (stories 1 to 7) does not.

```sh
# A web shop app on a WildFly server that does not run LogAperture. Customers report failed payments, and it can't be restarted.
jps -l
#   <pid> /opt/jboss/wildfly/jboss-modules.jar
# Load LogAperture into the running server:
logctl attach <pid>
#   LogAperture 1.1.0 is active in PID <pid> (...).  Agent jar: ... (the agent jar carried inside this logctl)
#   This lasts until PID <pid> stops. To keep it, add -javaagent:<agent jar> to its launch line.
# It now works as if the server had started with it. Debug the payment code for a while:
logctl set logger com.example.shop.payment DEBUG for 5m
#   DEBUG lines from com.example.shop.payment appear on the console
# Nothing in the launch line or standalone.xml changed; the next restart is back to how it was.
```

18 of the 19 `logctl` rows; the console pane is the standard 12. The recording runs about 36 seconds. `attach` reports the logging backend it found (`JBoss LogManager 2.1.18.Final`) and an agent jar under `/opt/jboss/.logaperture/agent/` inside the container (the tmpfs of AT3, a writable home as on a real server). `wildflyctl.py plain-up` and `plain-down` start and remove the server (AT3, AT4).

| # | Decision | Recommendation |
|---|----------|----------------|
| AT1 | The target | A second WildFly, started without `-javaagent`, running the same sample WAR (agreed with David, 2026-11-08). The alternatives were a plain-JVM main class (a new fixture, and a console unlike stories 1 to 7) and restarting the dev WildFly without the agent (a 30 s restart in the film, and the agent to put back for every other story). |
| AT2 | The story (agreed with David, 2026-11-08) | "Try it, no restart": `attach`, then one `set logger … DEBUG for 5m` whose lines reach the console. Not `top` and a rule (story 3 again), and not attach-twice (a weaker hook for a first viewer; the guide page covers it). |
| AT3 | How the second server runs | A compose service `wildfly-plain` under a profile (`attach-demo`), so `wildflyctl up` never starts it: container `logaperture-wildfly-plain`, host port 8081 → 8080, no `jdwp`, no agent mount and no `JAVA_OPTS` line. Only `logaperture-cli.jar` is mounted (as `/opt/logctl.jar`): the agent comes from inside it, which is the real install story for `attach`. Its `/opt/jboss/.logaperture` is a tmpfs: an attach has no launch flag for `-Dlogaperture.home` and the image's home is not writable, so without it the agent prints a state-directory warning on the console (found in review; a real server's home is writable). It has its own `deployments-plain/` directory holding a copy of the sample WAR, because the deployment scanner writes marker files and two servers must not share one directory. |
| AT4 | A fresh server for every recording | An attach lasts until the JVM stops, so a server that was attached to once cannot be put back with a reset. `record.sh` removes and re-creates `wildfly-plain` before the story (about 30 s to boot, waited for on its health check) and removes it afterwards, on any exit, failure and Ctrl-C included (a trap). The sample-app preflight runs per story, against the server the story uses, so this story does not need the dev WildFly. `wildflyctl down` removes the plain server too. A story chooses its server with a line `DEMO_SERVER=plain` in its file, read like `DEMO_TITLE` and `DEMO_CONSOLE_ROWS`; for it, `record.sh` points the console pane, `logctl`, and the shop switch at that container and port. The dev WildFly's reset is skipped (the film never touches it), so `record.sh all` grows by about a minute. `--rehearse` re-creates it too, so a rehearsal starts as the recording will. |
| AT5 | Getting the PID onto the screen | `jps -l` shows it, then `logctl attach "$pid"` with the PID read from `jps` by the script (a helper in `lib.sh`). The screen types the real number. Alternative: the interactive picker (`logctl attach` alone), which is the usual first-time flow but needs a terminal and a typed answer inside the container, which `run` cannot feed. The Now Showing drift check (N5) compares `run logctl …` lines literally, so a PID in the script reads `"$pid"` and the page shows `<pid>`; the hook treats `"$pid"` (that one name, not any quoted variable) in a story line as `<pid>` on the page. |
| AT6 | JDK and the JEP 451 warning | The WildFly image is JDK 17, which attaches silently. JDK 21 and later print a four-line warning on the target's own stderr, which would land in the console pane; the film is recorded on 17 and the guide page (which already explains the warning) is the place for it. |
| AT7 | What it shows | `attach`'s own report, as printed, with its version (`1.1.0-SNAPSHOT` until the release) and the jar path inside the container (`/opt/jboss/…` or `/tmp/logaperture-…`; neither is a host path, V3 holds). Nothing is edited. |
| AT8 | Checks | Before the attach, `expect_absent` on a payment `DEBUG` line. `expect_output` that `attach`'s report says it is active in the PID. After `set logger`, `wait_for` a `DEBUG … com.example.shop.payment` line within 15 s (an order every 1.5 s). Settled in the first run: `set logger` alone makes the console show `DEBUG` on an attached server (the default handlers follow, #210; `set logger` prints `handler CONSOLE → AUTO` itself), so the story has no `set handler` line. |
| AT9 | Guide and numbering | Story 8, `dev/demos/attach.sh`, `guide/assets/demos/attach.cast`. Film 8 on Now Showing, anchor `#attach`, with `attach` and `set logger` explained (and linked to `reference/logctl.md#attach`, `how-to/try-without-restart.md`); the embed goes on `how-to/try-without-restart.md`, under its opening paragraphs. The README keeps its one GIF. |

## Stories 9–11: several instances (issue #505, signed off 2026-12-16)

Stories 1 to 8 show one server. These three show what changes when an application runs as several
instances behind a load balancer: one command for all of them, through a hub (`--fleet`, [`hub.md`](hub.md))
or through `kubectl` (`--target`, [`exec-fan-out.md`](exec-fan-out.md)). Each is one concept, so the guide's
"Hub or `--target`?" has a film on each side of it.

**Making three instances fit the screen.** The screen stays 120×32, console above and `logctl` below (D5).
The console pane shows every instance's log merged, one record a row, each starting with the instance's name
(F3), so lines from three instances read as three instances:

```
10:41:07 shop-0 INFO  [checkout.CheckoutService] Order 10423 placed: 3 items, 84.20 EUR
10:41:07 shop-2 INFO  [payment.PaymentGateway] Authorised order 10424: 31.90 EUR
10:41:08 shop-1 DEBUG [checkout.CheckoutService] Cart for order 10425: 2 x SKU-1182, 1 x SKU-0417
```

The `logctl` pane shows one result row per instance, which is the other half of the point: every instance
answered.

### 9. Every instance at once

The demo shop runs as three pods, managed by a hub as fleet `shop`. About 50 seconds, most of it the console
while the change runs out.

```sh
# A web shop running as three instances behind a load balancer, managed by a LogAperture Hub. Their log is above.
# Debug the checkout code on every instance for a while: 30 seconds here, an hour in real life.
logctl --fleet shop set logger com.example.shop.checkout DEBUG for 30s
#   Fleet shop, revision 1 (saved) … one row per instance: shop-0 applied, shop-1 applied, shop-2 applied
#   DEBUG cart lines appear from shop-0, shop-1 and shop-2
# Now wait. Nobody has to put it back on each instance...
#   the DEBUG lines stop on all three
# One command changed every instance, and it ended on every instance.
```

Story 2 at fleet scale: the same logger, the same `for`, so a viewer who saw story 2 sees only what is new.
The story checks a `DEBUG` line from each of the three instances (`wait_for`, one pattern per instance)
before narrating the wait, and that every one is gone afterwards (`wait_gone`).

### 10. A new instance starts with the fleet's settings

About 60 seconds. This is the hub's own idea: the settings belong to the fleet, not to the instances that
happened to be running when someone typed the command.

```sh
# A web shop running as three instances, managed by a LogAperture Hub. Their log is above.
# Payments are failing now and then. Debug the payment code on the fleet for an hour:
logctl --fleet shop set logger com.example.shop.payment DEBUG for 1h
#   one row per instance, all applied; DEBUG payment lines from shop-0 to shop-2
# Traffic grows, and a fourth instance starts:
kubectl scale statefulset shop --replicas=4
#   shop-3's first lines; it joins the fleet, and its DEBUG payment lines follow within seconds
# Nobody ran a command for shop-3. The fleet's settings are the hub's, and every instance takes them.
# A change on one instance alone would drift from the rest, so a managed instance refuses it:
kubectl exec shop-1 -- logctl set logger com.example.shop.payment INFO
#   … is managed by LogAperture Hub (fleet shop …)
```

The last two lines are story idea 4 ("the hub has the last word"), folded in (F7). The story checks a payment
`DEBUG` line from `shop-3` within 30 s of the scale (the pod starts, joins, and takes the setting), and that
the refusal names the fleet (`expect_output`).

### 11. `--target`, no hub needed

About 60 seconds. The same shop, but its pods are not managed by a hub (F6): `--target` uses the `kubectl`
access the viewer already has and needs nothing new on the instances.

```sh
# The same web shop, three instances on Kubernetes, without a hub. Their log is above.
# Run one logctl command on every pod, through your own kubectl:
logctl --target k8s:shop/statefulset/shop set logger com.example.shop.checkout DEBUG for 10m --yes
#   one short block per pod, then "3 of 3 instances done."; DEBUG cart lines from shop-0 to shop-2
# It changed the instances that were running. One restarts, as instances do:
kubectl delete pod shop-1
#   shop-1 comes back logging at INFO: the change was in the old process
# For instances that come and go, and should all carry the same settings, use a hub.
```

The point is honest, not a weakness to hide: the guide's "Hub or `--target`?" says the same, and the film
ends on that choice. The story checks `DEBUG` lines from all three pods after the command, then, after the
restart, an `INFO` line from the new `shop-1` and no `DEBUG` line from it for 10 s.

### The setup for stories 9–11

| # | Decision | Recommendation |
|---|----------|----------------|
| F1 | Where they run | A local **kind** cluster, so recording costs nothing and needs no Azure: the hub from `examples/hub/kind` (the AKS example as LogAperture already checks it on kind), and the shop as a StatefulSet. `--target k8s:` needs Kubernetes, which rules out a Docker Compose setup for story 11; one setup for all three keeps `record.sh` simple. Alternative: the Azure test environments (#484), which are real but cost money per recording and depend on a subscription. |
| F2 | The app | The **same demo shop as stories 1–8** (`DemoShop` from `logaperture-sample-war`: orders every 1.5 s, the `com.example.shop.*` loggers), run in a plain JVM through a small `main` and `slf4j-jdk14`, with the agent. A viewer recognizes the lines, and a plain JVM starts in about a second, which story 10's new pod and story 11's restart need. Alternative: the Azure sample shop (`examples/azure/shop`, Quarkus), which logs only on request and under `org.logaperture.*` names. |
| F3 | The console pane | One merged pane: a small `console.sh` mode that follows `kubectl logs -f` for every shop pod and **starts following a new pod when it appears** (story 10's `shop-3`, story 11's new `shop-1`); `kubectl logs -l app=shop -f` alone doesn't pick up new pods. Each line already carries the instance name (the app's log format), so no `--prefix` is needed. Short logger names (`checkout.CheckoutService`, the last two segments) keep lines within 120 columns. No new tool: `stern` would do it, but every maintainer would need it. |
| F4 | Instance names | A **StatefulSet**, so the pods are `shop-0`, `shop-1`, `shop-2` (and `shop-3`): short, stable, and a restarted `shop-1` is still `shop-1`, which story 11 needs to read clearly. The agent's instance name is the pod's (#260). |
| F5 | Story 10's trigger | **Scale up** to a fourth instance: "a new instance" is the concept, and a restart is story 11's. Alternative: delete a pod, which shows the same but overlaps story 11. |
| F6 | Two workloads | Story 11 needs pods a hub doesn't manage (a managed instance refuses `--target` changes too). So two StatefulSets in two namespaces: `fleet-demo/shop` with `--hub` (stories 9 and 10) and `shop/shop` without (story 11). Only the one a story uses runs during it; `record.sh` scales the other to 0. |
| F7 | The refusal | Folded into story 10 as its last two lines, not a story of its own: it is short, and it is the reason the hub's settings can be trusted. |
| F8 | Where `logctl` runs | `--fleet`: in the hub's pod, through `kubectl exec`, as on AKS (`set-up-a-hub-on-aks.md`); the story's `logctl` function does this, so the screen shows `logctl --fleet shop …` as typed (D2). `--target`: on the host, with the built CLI jar and the host's `kubectl`, as a user would run it. The `kubectl` lines in stories 10 and 11 run on the host as shown. |
| F9 | Fitting story 11 | `--target` prints a block per pod. `set logger` keeps each block to two or three lines, so three pods and the summary fit the 19-row pane with the story's other lines; `status --target` (about 7 lines a pod) is left out. Checked on the first recording: the whole story must fit in 19 rows (D6's rule). |
| F10 | The cluster's life | A **persistent demo cluster**, not one per recording: `dev/demos/kindctl.sh up` creates it (about two minutes; eight with the images, as built), loads the images and installs the hub; `down` deletes it. `record.sh` resets the fleet (`--fleet shop reset loggers`, `reset handlers`, `reset rules`, each with `--include-sticky`, as `reset_server` does for the dev WildFly) and scales the shop back to three before each story. None of stories 9–11 touches storm detection, so the fleet reset leaves it alone (a fleet `disable storms` would be a setting the hub keeps, not a reset). A story chooses the cluster with `DEMO_SERVER=kind` (as story 8's `DEMO_SERVER=plain`, AT4). |
| F11 | Guide and numbering | Stories 9–11: `fleet-every-instance.sh`, `fleet-new-instance.sh`, `target.sh`, and their `.cast` files. Films 9–11 on Now Showing, anchors `#fleet-every-instance`, `#fleet-new-instance`, `#target`. Embeds: story 9 on `fleets/daily-use.md`, story 10 on `fleets/index.md` (beside "Hub or `--target`?"), story 11 on `how-to/several-instances.md`. The README keeps its one GIF. |
| F12 | Milestone and re-recording | **1.1.0**, so the release that ships the hub has its films (documentation and a test fixture only, so it can land late in the cycle). `record.sh all` includes them when `kind` and `kubectl` are installed and says it skipped them otherwise; the release step "re-record the demos" names the kind cluster. |

## Design

### The demo app (D1)

The recordings must show generic, realistic logs, never a real customer system. The sample WAR
has a demo shop (`DemoShop`, switched by `DemoServlet`). `POST /demo/start` starts a background
thread that places an order every 1.5 s and syncs stock every 6 s, logging through SLF4J, which
WildFly routes into JBoss LogManager:

| Logger | Logs |
|---|---|
| `com.example.shop.checkout.CheckoutService` | INFO `Order 10423 placed: 3 items, 84.20 EUR`; DEBUG the cart |
| `com.example.shop.payment.PaymentGateway` | INFO `Authorised order 10423: 84.20 EUR`; DEBUG the request; TRACE request and response detail; now and then a WARN `Order 10428 declined: do not honour` |
| `com.example.shop.inventory.StockSync` | INFO `Stock synced: 214 SKUs updated` |

`POST /demo/flood/start` makes `StockSync` log a WARN with a `java.net.ConnectException` and its
stack trace every 50 ms until `POST /demo/flood/stop`. `POST /demo/stop` stops everything, and
`GET /demo/status` says what is running.

`POST /demo/payment-outage/start` (story 4, T2) makes the primary payment endpoint refuse
connections until `POST /demo/payment-outage/stop`: every order's first attempt fails, and
`PaymentGateway` logs a WARN `Primary payment endpoint unreachable for order 10425, using
fallback` with a `com.example.shop.payment.PaymentException` caused by a
`java.net.ConnectException: Connection refused`; the order then goes through as usual. The trace
comes from real nested calls inside the demo shop — checkout calls the gateway, which calls a
provider client and its interceptor chain, which calls a transport, which refuses — not from a
real network failure, so every recording shows the same trace (T4). It is 28 lines printed: the
`PaymentException` with its 10 frames, then the `Caused by:` with the 15 frames it doesn't share
and `... 9 more`. `/demo/stop` ends the outage too.

These classes live in `com.example.shop.checkout` and `com.example.shop.payment`
(`CheckoutService`, `PaymentGateway`, `PaymentException`, `ProviderClient`, `HttpTransport`),
not under the project's `org.logaperture` package root: the recording shows their frames and the
exceptions' class names, and they should read as the shop's own code. The exception is allowed
because the sample WAR is a test fixture that never ships.

Order numbers, amounts and cards come from a fixed seed,
so two recordings show the same orders. Messages are kept short, so that a line with its logger
and thread names fits the 120-column pane.

The sample WAR is a test fixture, never shipped, so this changes nothing a user installs.

### The demo scripts (D2, D3, D4)

```
dev/demos/
  README.md               how to record, rehearse and write a story
  record.sh               record one story, or all of them
  run-story.sh            runs a story in the bottom pane
  console.sh              the top pane
  lib.sh                  the steps a story is written in
  tmux.conf               the recordings' tmux settings
  why-no-trace.sh         story 1
  debug-for-a-while.sh    story 2
  flood.sh                story 3
  trim.sh                 story 4
  storm.sh                story 5
  doctor.sh               story 6
  export.sh               story 7
  attach.sh               story 8
guide/assets/demos/
  why-no-trace.cast       the recordings, committed (asciicast v2 text: ~40 KB each,
  debug-for-a-while.cast  ~580 KB for the flood, whose stack traces are most of it)
  flood.cast
  trim.cast
  storm.cast              ~770 KB: the console scrolls ~200 lines a second until the rule
  doctor.cast             ~26 KB
  export.cast             ~29 KB
  attach.cast             ~40 KB
```

A story script is a `story()` function made of steps:

```sh
say "A customer reports failed payments. Turn on TRACE for the payment code:"
run logctl set logger com.example.shop.payment TRACE for 15m
expect_absent "$TRACE_LINE"     # fail if the console pane already shows one
run logctl set handler CONSOLE AUTO
wait_for "$TRACE_LINE" 10       # until the console pane shows one, at most 10 s
```

The other checks are `wait_gone` (until no console line matches, e.g. the flood has scrolled
away) and `expect_output` (the last command's output matched, e.g. StockSync leads `top`). A
story may define `before_recording`, run before recording starts; story 3 starts the flood there.

- `say` types a dimmed `# comment` at the prompt. `run` types the command at a readable speed,
  runs it, and pauses so the viewer can read the output. Our own `lib.sh`, not the vendored
  demo-magic script: it needs no `pv`, and it can run unattended (D3).
- **Unattended by default.** Pauses are timed, not keypresses, so `record.sh all` re-records every
  demo with no one at the keyboard. `record.sh --rehearse STORY` plays it in your terminal and
  waits for a key at each pause instead, writing nothing (D4).
- `wait_for` and `expect_absent` read the console pane (`tmux capture-pane`). A failed check prints
  what the pane showed and writes no `.cast`, so a demo never shows a step whose effect didn't
  happen, and a broken one can't be committed by accident.
- `logctl` in the scripts is a shell function that runs `logctl` inside the dev WildFly container,
  as `wildflyctl.py logctl --` does, so the screen shows `logctl …` exactly as a user types it.
- **Hidden setup and teardown.** Before recording, `record.sh` stops the shop, resets every
  logger, handler and rule (`--include-sticky`), starts the shop again and lets it log for a few
  seconds; afterwards it stops the shop and resets again. A story always starts from the server's
  own configuration.

### The screen (D5, D6)

`record.sh` starts tmux on a socket of its own (none of the user's tmux settings apply), fixed
at **120×32**, split top and bottom, each pane titled in its top border:

- **Top, 11 rows: `server console`** — `docker logs --follow` of the dev WildFly from the moment
  recording starts. It shows what the `CONSOLE` handler writes, which is what story 1 is about:
  `server.log` gets the `TRACE` lines either way, because WildFly's `FILE` handler is at `ALL`.
  A line wider than the pane is cut with `…` rather than wrapped, so each record stays one row.
  The colours are WildFly's own and pass through unmodified: the stock `standalone.xml` gives
  `CONSOLE` the `COLOR-PATTERN` formatter, whose `%K{level}` colours DEBUG green, WARN yellow and
  ERROR red. They are kept because they make each story easier to follow, and they are what a
  default WildFly prints on Linux and macOS. On Windows, JBoss LogManager prints no colour
  (unless `ANSICON` is set), and `-Dorg.jboss.logmanager.nocolor=true` turns it off anywhere.
  `server.log` never has colours.
- **Bottom, 19 rows: `logctl`**, with the prompt `$ `. A story's whole bottom pane fits in 19
  lines (story 7 asks for a 6-row console and has 25: V2), so its last frame, which is the guide's poster and the GIF's held frame, shows the whole
  story from its first line.

Top and bottom rather than side by side, because log lines and `logctl` tables both need the
width. asciinema records the tmux client headless (`asciinema rec --headless --window-size
120x32 --idle-time-limit 1 --output-format asciicast-v2`). The recording runs with a clean
environment (`env -i`, a scratch `HOME`), so no host name, user name or local path ends up in a
`.cast` file. `record.sh` drops the events in the last 50 ms before the cast's exit event, which
are tmux restoring the terminal, so a recording ends on the story's final screen.

### On the guide (D8)

asciinema-player 3.17.0 (Apache 2.0) is vendored into `guide/assets/asciinema-player/` (its JS,
CSS and licence), not loaded from a CDN: the guide in the release zip opens with no network
access. `mkdocs.yml` adds it through `extra_javascript` / `extra_css`, and a page embeds a
recording by name:

```html
<div class="la-cast" data-cast="why-no-trace"></div>
```

`guide/assets/javascripts/casts.js` turns each such div into a player, fit to the page width,
with the poster at the last frame so the page shows the finished story before anyone presses
play. It loads the recording as `assets/demos/<name>.cast.js` through a `<script>` tag, not with
`fetch()`, because browsers refuse `fetch()` on `file://`, where the zip's guide is opened. A
MkDocs hook, `guide-hooks/demo_casts.py`, writes those `.cast.js` files at build time, and fails
the build when a page names a recording that `guide/assets/demos/` doesn't have.

| Recording | Pages |
|---|---|
| Why don't I see my TRACE? | `index.md` ("See it work"), `get-started/quick-start.md` step 4 |
| Debug one package for a while | `how-to/raise-a-level.md` |
| Something is flooding the log | `how-to/silence-noise.md` |
| Stack traces are burying the log | `how-to/silence-noise.md`, "Shorten a stack trace", above the static example, which stays (T5) |

### On the README (D9)

GitHub won't run the player, so the README shows a GIF made from the `.cast` with
[agg](https://github.com/asciinema/agg). Only one: story 1, linked to the guide's "See it work".
The GIF isn't committed: the docs workflow installs agg 1.9.0 (checked against its SHA-256) and
builds with `DEMO_GIFS=1`, which makes the hook render the recordings named in `mkdocs.yml`'s
`extra.readme_gifs` to `assets/demos/<name>.gif` in the site;
the README embeds `https://logaperture.org/latest/assets/demos/why-no-trace.gif`. That keeps a
~1 MB binary that changes every release out of the git history. The cost: the image is missing
until a release tag publishes `latest` with it. `main` only moves at a release, so the README
people see on GitHub gets the image link and the published GIF together.

### Now Showing (issue #228)

The recordings sit next to the how-to each one illustrates, so a reader only finds the ones on
pages they open. **Now Showing** presents them all on one page, as a guided walk-through: what
the problem is and when you'd meet it, the film, then each command in it taken apart.

**The page (C1, C3).** `guide/now-showing.md`, titled "Now Showing", a top-level nav entry
between "Get started" and "How-to". It opens with a subtitle line, "Short films of LogAperture
fixing real problems, recorded with [asciinema](https://asciinema.org)." (no count: N1), and a
short paragraph: each film runs against a real WildFly with a demo web shop, the server console
above and `logctl` below, under 90 seconds; pause one to copy a command. Then the
**programme** (N6): a list of the films, each linking to its anchor. The home page's "See it
work" gains one line after its recording: "More films in [Now Showing](now-showing.md)."

**Each film (C2, C4).** In story order, 1 → 4; story 5 (#198) joins when it ships.

```markdown
## Why don't I see my TRACE? {#why-no-trace}

<one paragraph: the situation, and when a reader would reach for this>

<div class="la-cast" data-cast="why-no-trace"></div>

### Commands in this film {#why-no-trace-commands}

**`logctl set logger com.example.shop.payment TRACE for 15m`**: raise one package's level.

- `com.example.shop.payment`: the logger; a package name covers every logger under it.
- `TRACE`: the new level.
- `for 15m`: the change reverts by itself after 15 minutes.

Reference: [`set logger`](reference/logctl.md#set-logger) · How-to:
[Raise a log level](how-to/raise-a-level.md#a-logger-and-everything-under-it)
```

- A film's anchor is its recording's name, which is stable: it is the `.cast` file's name and
  `record.sh`'s story name. The commands heading gets an explicit `{#<name>-commands}`, since
  seven identical headings would otherwise get `_1`, `_2`… suffixes that move when a film is
  added.
- Every command the film runs is listed, as typed, with every argument and option explained.
  A command a later film repeats (`set handler CONSOLE AUTO` in films 1 and 2, `list rules` in
  3 and 4) is explained again, briefly, so a film read on its own from a link is complete (N2).
- Each command links to its `reference/logctl.md` anchor (every command there has one) and to
  the how-to section that covers that use of it.
- The player is the guide's existing embed, unchanged: poster at the last frame, plays from the
  release zip with no network (C4). All eight films load with the page (N3).

The paragraph for each film, and the commands it explains:

| Film | When you'd reach for it | Commands | Reference | How-to |
|---|---|---|---|---|
| Why don't I see my TRACE? | You raised a logger and nothing new shows up: a handler between the logger and the output filters it. | `set logger com.example.shop.payment TRACE for 15m`, `set handler CONSOLE AUTO`, `status` | `#set-logger`, `#set-handler`, `#status` | `raise-a-level.md#when-raising-a-logger-shows-nothing`, `undo-changes.md#see-what-is-changed` |
| Debug one package for a while | You need DEBUG for one investigation and don't want to remember to put it back. | `set logger com.example.shop.checkout DEBUG for 30s`, `set handler CONSOLE AUTO`, `list loggers com.example`, `status` | `#set-logger`, `#set-handler`, `#list-loggers`, `#status` | `raise-a-level.md#a-logger-and-everything-under-it`, `concepts/tiers-and-expiry.md#how-a-timed-change-ends`, `find-a-logger.md#from-the-start-of-the-name` |
| Something is flooding the log | One component repeats the same failure many times a second, and you need to find it and quiet it without a restart. | `top --limit 5`, `add rule drop com.example.shop.inventory.StockSync --throwable java.net.ConnectException --sample-full 1m`, `list rules` | `#top`, `#add-rule`, `#list-rules` | `find-disk-usage.md#which-loggers-write-the-most`, `silence-noise.md#drop-a-message`, `silence-noise.md#see-and-change-rules` |
| Stack traces are burying the log | A known failure, the same root cause every time, prints a full stack trace each time, and the trace teaches nothing new. | `add rule trim com.example.shop.payment.PaymentGateway --throwable java.net.ConnectException --any-cause`, `list rules` | `#add-rule`, `#list-rules` | `silence-noise.md#shorten-a-stack-trace`, `silence-noise.md#matching-on-the-exception` |
| What is bursting? | The log scrolls too fast to read and you don't know which message is doing it. | `enable storms`, `storms`, `add rule drop com.example.shop.payment.RetryQueue --message-contains Retrying` | `#storms`, `#add-rule` | `storms.md#turn-it-on`, `storms.md#see-the-storms`, `silence-noise.md#drop-a-message` |
| Is my logging config going to hurt me? | You want to know what in the logging configuration will cost you disk or noise, before it does. | `doctor`, `reset logger org.hibernate` | `#doctor`, `#reset` | `find-disk-usage.md#what-in-the-configuration-will-hurt`, `undo-changes.md#reset` |
| Ship what you tuned | You tuned logging live and want customers to start from it: sticky changes become the file the product ships. | `set logger com.example.shop.payment WARN sticky`, `add rule drop com.example.shop.inventory.StockSync --message-contains synced --below WARN sticky`, `export vendor-defaults` | `#set-logger`, `#add-rule`, `#export-vendor-defaults` | `vendors/vendor-defaults.md#making-the-file-tune-then-export`, `raise-a-level.md`, `silence-noise.md#drop-a-message` |

The "for 30s" in film 2 is explained as the recording's stand-in for a real duration such as
`for 1h` (D7).

**Keeping it true (C5, N4, N5).**

- `mkdocs.yml` turns on `validation: anchors: warn` (MkDocs 1.6), so `mkdocs build --strict`
  fails on a link to an anchor that doesn't exist: a renamed reference section or how-to
  heading breaks the build instead of silently breaking a link. It applies to the whole guide;
  any broken anchor it finds elsewhere is fixed in the same PR (N4).
- The `demo_casts.py` hook, which already fails on a page naming a missing recording, also
  fails when a recording in `guide/assets/demos/` isn't on `now-showing.md`, and when a
  `run logctl …` line in a film's `dev/demos/<name>.sh` doesn't appear on the page as typed
  (N5). Changing a story's command then means updating its breakdown. The docs workflow's path
  filter gains `dev/demos/*.sh`, so such a change runs the check.

### Re-recording at each release (D10)

`DEVELOPMENT.md`'s release steps gain one, before the Central dry run: with the release version's
agent in the dev WildFly, run `dev/demos/record.sh all`, watch each recording, and commit the new
`.cast` files. A recording whose output changed is a hint that user-visible output changed — the
guide's example output may need the same update.

## Decisions

| # | Decision | Agreed |
|---|---|---|
| D1 | Where the demo traffic comes from | A demo mode in the sample WAR logging `com.example.shop.*`, with a flood switch. Not a new app: the dev WildFly already deploys the sample. |
| D2 | Where the scripts live | `dev/demos/`, next to `dev/wildfly/` which they drive. The issue's `doc/demos/` is for design docs. |
| D3 | demo-magic or our own helper | Our own `lib.sh`: no `pv` dependency, no vendored third-party script, and unattended runs. |
| D4 | Keypress between steps, or timed | Timed by default (reproducible, unattended re-recording); `--rehearse` for rehearsal. |
| D5 | Terminal size and split | 120×32, console on top, `logctl` below. The issue's 110×30 is too narrow for `list handlers`. |
| D6 | What the log pane shows | The server console (`docker logs`), not `server.log`: story 1 is about the console handler. |
| D7 | Story 2's duration | `for 30s`, with a comment saying it would be `10m` in real life. Showing the real revert beats editing time. |
| D8 | asciinema-player: CDN or vendored | Vendored into `guide/assets/`, pinned, so the offline guide in the zip plays them. |
| D9 | README GIF: committed or built | Built by the docs workflow and served from logaperture.org; one GIF (story 1) only. |
| D10 | Keeping recordings current | A manual release step (`record.sh all`); no CI check, since recording needs Docker and WildFly. |
| D11 | Scope for 1.0 | Stories 1–3. Story 4 (`doctor`, storms, vendor export) gets its own issue. |
| D12 | Order of work | Story 1 end to end first (app, scripts, player, one page, README GIF) as the prototype, for review; then stories 2 and 3. |

Story 4 (issue #226), agreed 2026-10-18:

| # | Decision | Agreed |
|---|---|---|
| T1 | Numbering | The `trim` story is story 4; the `doctor` / storms / export story from D11 becomes story 5 (#198). |
| T2 | Scenario | A payment-outage switch in the demo shop: every order's first attempt fails, and `PaymentGateway` WARNs with a `PaymentException` caused by a `ConnectException`, 28 lines printed. Revised after the first recording: a timeout on every third order with `--frames 3` didn't look buried in an 11-row pane. |
| T3 | The rule | `trim <logger> --throwable java.net.ConnectException --any-cause`, default `--frames 0`: a known root cause cut to one line. Revised from a bare `--frames 3` to put the emphasis on noise reduction, after the real case that motivated `trim`. |
| T4 | Where the trace comes from | Real nested calls in the demo shop (checkout → gateway → client → transport), not a real network failure: the same trace in every recording. In `com.example.shop.*`, not `org.logaperture`, so the frames read as the shop's (agreed during implementation). |
| T5 | Guide placement | `how-to/silence-noise.md`, "Shorten a stack trace", next to story 3; the static example stays. |
| T6 | Checks | A stack frame on the console before the story starts; after the rule, a trimmed `Caused by: java.net.ConnectException` line within 15 s, then `wait_gone` on every frame and `... N more` line. |

The Now Showing page (issue #228), agreed 2026-10-18:

| # | Decision | Agreed |
|---|---|---|
| C1 | Name | "Now Showing", with the asciinema nod in the subtitle. |
| C2 | Each film | Heading with a stable anchor, a when-you'd-use-it paragraph, the player, then every command with each argument explained, linked to its reference anchor and how-to. |
| C3 | Placement | Top-level nav entry between "Get started" and "How-to"; a link from the home page's "See it work". |
| C4 | Player | The guide's existing embed and behaviour; stories in order, story 5 added when it ships. |
| C5 | Process | Issue #228, this section, its own PR after story 4 (#227) lands; strict builds fail on broken anchors. |
| N1 | Subtitle | No count of films ("Short films of…"), so story 5 doesn't make it stale. |
| N2 | A command repeated in a later film | Explained again, briefly: a film reached from a link reads on its own. |
| N3 | Loading | All films load with the page, as elsewhere in the guide (about 0.7 MB for four, most of it the flood; story 5 adds about 0.77 MB and stories 6 and 7 about 26 and 29 KB, so about 1.5 MB for seven, most of it the flood and the storm). No lazy loading. |
| N4 | Anchor validation | Site-wide `validation: anchors: warn`; existing broken anchors it finds are fixed in the same PR. |
| N5 | Commands drift check | The hook fails when a recording is missing from the page, or a story's `run logctl …` line isn't on it as typed (the `"$pid"` a story reads at run time is written `<pid>`, story 8, AT5). |
| N6 | Top of the page | A short "programme" list linking to each film, as on a cinema bill. |

### Changes during implementation

Details the agreed decisions left open, settled while building story 1:

- Stories 1 and 2 use `set handler CONSOLE AUTO`, not `DEFAULT_HANDLERS` (see story 1).
- The console pane is 11 rows plus its title border; `--interactive` became `--rehearse`.
- Recordings are asciicast v2, which every player and agg version reads, rather than asciinema
  3's default v3.
- The player loads recordings from generated `.cast.js` files, so they play from `file://` (D8
  as agreed would otherwise have failed in the zip).
- The flood is a WARN with a top-level `ConnectException` and no cause, so the story 3 rule
  matches it with plain `--throwable` and the default `--below ERROR`.

Found while recording stories 9–11 (issue #505):

- `logctl --fleet shop status` is left out of stories 9 and 10: it prints about seven lines an
  instance, which do not fit. The change's own table, one `applied` row an instance, and the
  console's `DEBUG` lines from each instance show the same thing.
- Story 11's command carries `--yes`: through `--target`, a change lists the instances and asks
  first on a terminal, and the recording runs on one.
- Stories 10 and 11 need 21 `logctl` rows (the refusal wraps to three lines; three instances'
  answers take 12), so both set `DEMO_CONSOLE_ROWS=9`, as story 7 does (V2). The console's title is
  `every instance's log` for the kind stories.
- Story 9 waits up to 90 s for the `DEBUG` lines to stop, then 4 s more and checks again: each
  instance reverts on its own expiry sweep, a few seconds apart. Story 10 allows `shop-3` 60 s to
  start, join and log at `DEBUG`.
- The hub remembers a departed instance for an hour (`hub.md`), so after story 10 every change's
  table would show `shop-3` as disconnected. When the fleet had more than three instances,
  `record.sh` restarts the hub's pod after scaling back (the instances reconnect within seconds).
- `kindctl.sh` lives in `dev/demos/kind/` with the images' files, and creates the cluster with
  kubeadm's timeouts at 10 minutes (`kind/cluster.yaml`): on a workstation already running another
  kind cluster, the control plane took longer than kubeadm's default four minutes and kind gave up
  on a cluster that would have started.
- asciinema reads a title that starts with `--` (story 11's) as an option, so `record.sh` passes
  `--title=…`.

Found while recording story 4 (issue #226), on a machine with podman's `docker` shim rather
than Docker:

- Rootless podman finds its containers under the user's XDG data and config dirs, which the
  clean environment's scratch `HOME` hid, so `record.sh` passes `XDG_DATA_HOME` and
  `XDG_CONFIG_HOME` through. They are only read, never printed, so no path reaches a `.cast`.
- The shim prints an "Emulate Docker CLI" notice on every call, which would be recorded in both
  panes. `record.sh` stops unless it is quieted (`/etc/containers/nodocker`); `dev/demos/README.md`
  says so.

## Testing

- `mkdocs build --strict` (CI already runs it) fails on a page naming a missing recording, or a
  missing player asset.
- The sample WAR has no unit tests (the `/timer` endpoints have none either); `record.sh` drives
  the demo endpoints on every recording, and fails without a working shop.
- `record.sh` fails, rather than writing a `.cast`, when a `wait_for` or `expect_absent` check
  fails, so a broken demo can't be committed by accident.
- Looked at by a person before each commit of new recordings. There's no automated check that a
  recording is good.
