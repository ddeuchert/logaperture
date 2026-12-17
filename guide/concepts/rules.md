# Rules

A level decides how much a logger says. A **rule** acts on what it says: it looks at each event
from a logger and either discards it (`drop`) or keeps it with a shorter stack trace (`trim`). The
logger's level doesn't change, and every other event from it is logged as before.

```sh
logctl add rule drop com.acme.batch.Worker --message-contains "This happens a lot" --below ERROR
logctl add rule trim '*.AutoUpdateHelper' --throwable java.net.ConnectException --frames 3
```

!!! info "Not on Logback yet"
    Rules need `java.util.logging`, JBoss LogManager or Log4j 2: WildFly, Quarkus, or (from 1.1) a plain
    JVM that logs through `java.util.logging` or Log4j 2. On a plain JVM with Logback they aren't available
    yet, and `logctl add rule` refuses them there and says so. On Log4j 2, `trim` cuts the exception in text layouts only, and not on Log4j 2.25.0 to 2.25.3; a
    rule that matches on the message text formats the message once more to read it, so a parameter's
    `toString()` runs an extra time. A `trim` rule is refused on those Log4j versions too. On a server where
    only some applications can apply a rule, `add rule` adds it and names the applications it doesn't reach,
    and `logctl doctor` lists them under [`rules.not-applied`](../reference/doctor-checks.md#rulesnot-applied). See [On Log4j 2](../get-started/install-plain-jvm.md#limits-to-know)
    and [Overhead on Log4j 2](../overhead.md#on-log4j-2) for what it costs.

## What a rule matches

A rule is attached to one logger and applies to that logger's events and its descendants'
events, including descendants created later, the same way a level is inherited. Within those, it
matches an event when **all** of its matchers match:

| Matcher | Matches when |
|---|---|
| `--message-contains <text>` | the message contains the text |
| `--message-contains-ignore-case <text>` | the same, ignoring case |
| `--throwable <class>` | the event carries an exception of exactly this class |
| `--throwable-message-contains <text>` | the exception's message contains the text |
| `--any-cause` | (with the two above) any exception in the cause chain may match, not just the top one |
| `--below <level>` | the event's level is below this one. Default `ERROR`; `FATAL` means every level |

The `--below` default means a rule leaves `ERROR` events alone unless you say otherwise. A `drop`
rule needs at least one matcher besides `--below`, so it can't silence a logger by accident. A
`trim` rule doesn't: trimming every `WARN` trace from a logger is a normal thing to want.

A rule applies to the whole JVM. When a server runs several applications that each bring their own
logging, such as web applications with their own Log4j on [Tomcat](../get-started/install-tomcat.md), the
rule acts in all of them, and in one deployed later. `logctl list rules` shows it once, with one hit
count that adds up what it did everywhere, and `reset rule` removes it everywhere.

## `drop`

A matching event is discarded before any handler writes it. So the log never goes completely
dark, a `drop` rule lets the first matching event through, and then one every 5 minutes. Change the
interval with `--sample-full 30m`, or turn it off with `--no-sample-full`.

Every dropped event is counted. `logctl list rules` shows each rule's hit count, and every
10 minutes the log gets a summary line naming the busiest rules. On WildFly:

```
2026-10-10 00:52:16,630 INFO  [org.logaperture.drop] (logaperture-wildfly-sweep) drop summary: 59 events suppressed by 1 rule in the last 10m (r1 59); 1 sampled through
```

The summary can't be turned off; its interval can be changed with
[`-Dlogaperture.drop.summaryInterval`](../reference/agent-options.md).

## `trim`

A matching event is logged, but its stack trace is cut down:

- By default (`--frames 0`) the exception prints as one line, with each `Caused by:` as its own
  line.
- `--frames 3` keeps the top three frames.
- `--collapse-causes` folds the whole cause chain into the summary line.

Every trimmed trace ends with a marker saying how much was cut, such as
`[stack trace trimmed: 26 frames omitted]`, so a reader always knows something is missing. The
application's exception object is never changed: only what is written.

If several `trim` rules match one event, the one that keeps fewest frames wins. A dropped event is
never trimmed.

In 1.0, `trim` works with text log formats. JSON and XML formatters write the full trace.

## Ids and lifetimes

Rules you add get ids `r1`, `r2`, …; rules from a vendor defaults file have `vendor:<id>`. A rule
has a tier like any other change and lasts `for 4h` unless you give one. See
[Tiers and expiry](tiers-and-expiry.md).

- `logctl list rules` lists them; `--verbose` adds each rule's options. `logctl status` shows
  them too, alongside the other changes, leaving out vendor rules you haven't changed.
- `logctl alter rule r3 --below WARN` changes one in place.
- `logctl reset rule r3` removes one; `reset rules` removes all of them; `reset logger <name>`
  also removes the rules attached directly to that logger.

## Rules and other agents

A rule only sees events that go through the logging framework after LogAperture has started. An
agent listed before LogAperture on the `-javaagent` line can log before that, and on WildFly
the server's own earliest messages are written before it too. See [Agent order](agent-order.md).
