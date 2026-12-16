# Now Showing

*Short films of LogAperture fixing real problems, recorded with [asciinema](https://asciinema.org).*

Each film runs against a real WildFly server with a small demo web shop deployed, and takes less
than 90 seconds. The server's console is on top, and `logctl` runs below. Films 9 to 11 run the same
shop as three instances on a Kubernetes cluster instead, with all three instances' logs merged in the
top pane, each line starting with the instance's name. Pause a film to copy a
command straight out of it. After each film, every command in it is taken apart, with links to
its reference and to the how-to that covers it.

**The programme**

1. [Why don't I see my TRACE?](#why-no-trace): a logger is raised, and nothing appears.
2. [Debug one package for a while](#debug-for-a-while): a change that cleans itself up.
3. [Something is flooding the log](#flood): find the source, and silence one exception.
4. [Stack traces are burying the log](#trim): keep every warning, but not its trace.
5. [What is bursting?](#storm): find the one message behind a scrolling console.
6. [Is my logging config going to hurt me?](#doctor): what `doctor` reports, and the one fix `logctl` can make.
7. [Ship what you tuned](#export): turn sticky changes into the file your product ships.
8. [Try it, no restart](#attach): load LogAperture into a server that is already running.
9. [Every instance at once](#fleet-every-instance): one command for every instance a hub manages.
10. [A new instance starts with the fleet's settings](#fleet-new-instance): what a hub keeps for you.
11. [`--target`, no hub needed](#target): one command on every pod, through your own `kubectl`.

## Why don't I see my TRACE? {#why-no-trace}

A customer reports failed payments, so you turn on `TRACE` for the payment code, and the console
shows nothing new. The logger is now at `TRACE`, but the console's own handler is still at
`INFO`, and a handler drops anything below its own level. Reach for this whenever you raise a
logger and the output you expected doesn't appear: `logctl` tells you which handler is in the way,
and one more command lets it through.

<div class="la-cast" data-cast="why-no-trace"></div>

### Commands in this film {#why-no-trace-commands}

**`logctl set logger com.example.shop.payment TRACE for 15m`**: raise the payment code's level.

- `com.example.shop.payment`: the logger. A package name covers every logger under it, present
  and future.
- `TRACE`: the new level.
- `for 15m`: the change reverts by itself after 15 minutes. Without a duration it lasts `for 4h`.

`logctl` warns that the `CONSOLE` handler is at `INFO` and will drop the `TRACE` records.

Reference: [`set logger`](reference/logctl.md#set-logger) · How-to:
[The console follows](how-to/raise-a-level.md#the-console-follows)

**`logctl set handler CONSOLE AUTO`**: let the console handler follow the logger.

- `CONSOLE`: the handler, by the name WildFly gives it. `logctl list handlers` lists the names.
- `AUTO`: instead of a fixed level, the handler follows the lowest `DEBUG` or `TRACE` logger
  override, and goes back to its own level once none are left.

Reference: [`set handler`](reference/logctl.md#set-handler) · How-to:
[The console follows](how-to/raise-a-level.md#the-console-follows)

**`logctl status`**: show everything LogAperture has changed, and when each change reverts.
It changes nothing.

Reference: [`status`](reference/logctl.md#status) · How-to:
[See what is changed](how-to/undo-changes.md#see-what-is-changed)

## Debug one package for a while {#debug-for-a-while}

You need `DEBUG` from the checkout code for one investigation. Turning it on is easy; the risk is
forgetting to turn it off, and filling the disk with debug output for days. Reach for this
whenever a change should only last as long as the investigation: give it a duration, and it puts
itself back. The film uses 30 seconds so you can watch it happen; in real life it would be
`for 1h` or so.

<div class="la-cast" data-cast="debug-for-a-while"></div>

### Commands in this film {#debug-for-a-while-commands}

**`logctl set logger com.example.shop.checkout DEBUG for 30s`**: raise the checkout code's level
for a while.

- `com.example.shop.checkout`: the logger, and every logger under it.
- `DEBUG`: the new level.
- `for 30s`: the change reverts by itself after 30 seconds. Durations take `s`, `m`, `h` and `d`.

Reference: [`set logger`](reference/logctl.md#set-logger) · How-to:
[A logger and everything under it](how-to/raise-a-level.md#a-logger-and-everything-under-it)

**`logctl set handler CONSOLE AUTO`**: let the console handler follow the logger, as in the
[first film](#why-no-trace-commands). It goes back to its own level when the `DEBUG` override
ends, so nothing is left to clean up.

- `CONSOLE`: the handler.
- `AUTO`: follow the lowest `DEBUG` or `TRACE` logger override.

Reference: [`set handler`](reference/logctl.md#set-handler) · How-to:
[The console follows](how-to/raise-a-level.md#the-console-follows)

**`logctl list loggers com.example`**: show the loggers under `com.example` that have an override,
with their levels and when each reverts.

- `com.example`: a filter, the start of the logger names to show. Add `--show-all` to see every
  logger, not just the changed ones.

Reference: [`list loggers`](reference/logctl.md#list-loggers) · How-to:
[From the start of the name](how-to/find-a-logger.md#from-the-start-of-the-name)

**`logctl status`**: after the 30 seconds, it shows nothing changed: the logger and the handler are
both back where they started.

Reference: [`status`](reference/logctl.md#status) · How-to:
[How a timed change ends](concepts/tiers-and-expiry.md#how-a-timed-change-ends)

## Something is flooding the log {#flood}

Something is writing the same failure many times a second, and the console scrolls too fast to
read. First you need to know which logger it is; then you want that one exception gone, without a
restart, and without losing everything else the component logs. Reach for this when one noisy
message drowns out the rest, or fills the disk.

<div class="la-cast" data-cast="flood"></div>

### Commands in this film {#flood-commands}

**`logctl top --limit 5`**: rank loggers by how much they have written, worst first, with each
one's rate and how much of it is stack traces. It changes nothing.

- `--limit 5`: show the five worst. The default is 10.

Reference: [`top`](reference/logctl.md#top) · How-to:
[Which loggers write the most](how-to/find-disk-usage.md#which-loggers-write-the-most)

**`logctl add rule drop com.example.shop.inventory.StockSync --throwable java.net.ConnectException --sample-full 1m`**:
discard that exception's events, and only those.

- `drop`: discard matching events. Every one is counted.
- `com.example.shop.inventory.StockSync`: the logger the rule is attached to.
- `--throwable java.net.ConnectException`: match only events carrying exactly this exception.
  Everything else `StockSync` logs is untouched.
- `--sample-full 1m`: let one full event through every minute, so the log never goes completely
  quiet about it.

The rule lasts `for 4h`, since no duration was given.

Reference: [`add rule`](reference/logctl.md#add-rule) · How-to:
[Drop a message](how-to/silence-noise.md#drop-a-message)

**`logctl list rules`**: show the rules, with their ids and when they expire. `HITS` counts the
events each rule has dropped.

Reference: [`list rules`](reference/logctl.md#list-rules) · How-to:
[See and change rules](how-to/silence-noise.md#see-and-change-rules)

## Stack traces are burying the log {#trim}

The shop's primary payment endpoint is down because of an environment problem, and every order
logs a warning with the same `ConnectException` and a 28-line stack trace. The warning matters:
you want to know each time it happens. The trace doesn't: it is the same root cause every time,
and it buries everything else on the console. Reach for this when a known failure keeps printing
a trace that tells you nothing new.

<div class="la-cast" data-cast="trim"></div>

### Commands in this film {#trim-commands}

**`logctl add rule trim com.example.shop.payment.PaymentGateway --throwable java.net.ConnectException --any-cause`**:
keep every matching warning, but print its exception without a stack trace.

- `trim`: keep the event, and shorten its stack trace. Each trimmed exception ends with a marker
  saying how many frames were cut.
- `com.example.shop.payment.PaymentGateway`: the logger the rule is attached to.
- `--throwable java.net.ConnectException`: match only events carrying this exception.
- `--any-cause`: match it anywhere in the cause chain. Here the `ConnectException` is the cause of
  the shop's own `PaymentException`, which is how client libraries usually wrap it.

Without `--frames`, each exception is printed as one line: 2 lines per warning instead of 28. The
rule lasts `for 4h`, since no duration was given.

Reference: [`add rule`](reference/logctl.md#add-rule) · How-to:
[Shorten a stack trace](how-to/silence-noise.md#shorten-a-stack-trace),
[Matching on the exception](how-to/silence-noise.md#matching-on-the-exception)

**`logctl list rules`**: show the rules, with their ids and when they expire. `HITS` counts the
events each rule has trimmed.

Reference: [`list rules`](reference/logctl.md#list-rules) · How-to:
[See and change rules](how-to/silence-noise.md#see-and-change-rules)

## What is bursting? {#storm}

The shop's console is scrolling too fast to read, and nothing in it says why. A retry loop is
logging the same message hundreds of times a second, with only an attempt number changing, so no
single line stands out. Storm detection groups events like that into one
storm and keeps one in full. Reach for it when the log is too fast to read and you don't know
which message is doing it.

<div class="la-cast" data-cast="storm"></div>

### Commands in this film {#storm-commands}

**`logctl enable storms`**: switch storm detection on. It starts off, because it costs a little on
every log call; without a duration it stays on until the JVM stops.

Reference: [`storms`](reference/logctl.md#storms) · How-to: [Turn it on](how-to/storms.md#turn-it-on)

**`logctl storms`**: list the storms detected so far. Each shows its logger, its exception if it
has one, and the message with the changing parts replaced by `<n>`, so thousands of events with
different attempt numbers count as one storm. An ongoing storm also shows its rate and a sample: the
event that made it a storm, in full.

Reference: [`storms`](reference/logctl.md#storms) · How-to: [See the storms](how-to/storms.md#see-the-storms)

**`logctl add rule drop com.example.shop.payment.RetryQueue --message-contains Retrying`**: keep
the storm out of the log while the cause is fixed.

- `drop`: discard the matching events, letting the first through and then one every 5 minutes, so
  the message is never far away.
- `com.example.shop.payment.RetryQueue`: the logger the storm named.
- `--message-contains Retrying`: match events whose message contains the text.

The rule lasts `for 4h`, since no duration was given.

Reference: [`add rule`](reference/logctl.md#add-rule) · How-to:
[Drop a message](how-to/silence-noise.md#drop-a-message)

## Is my logging config going to hurt me? {#doctor}

Nothing has failed yet, but a logging configuration can quietly cost you a disk or a noisy log: a
file with no size cap, a chatty framework logger left at `DEBUG`, a handler that flushes on every
record. `doctor` reads the configuration and says which of those apply. It only reports, and where
`logctl` can fix a finding it prints the exact command. Reach for it before an incident, or when
you take over a server you didn't set up.

<div class="la-cast" data-cast="doctor"></div>

### Commands in this film {#doctor-commands}

**`logctl doctor`**: run the checks and print one line per finding, with a detail line and a
suggested fix where there is one. It never changes anything.

- The `org.hibernate` finding is the one `logctl` can fix, and it prints the command. Here the
  `DEBUG` was set at runtime, which `reset` undoes. For a level the application's own configuration
  sets, `doctor` suggests `logctl set logger <name> INFO sticky` instead.
- The `FILE` and `CONSOLE` findings are the server's own handler settings (no size cap, autoflush).
  `doctor` names them and leaves them to you: LogAperture doesn't change handler settings other than
  the level.

Reference: [`doctor`](reference/logctl.md#doctor), [Doctor checks](reference/doctor-checks.md) ·
How-to: [What in the configuration will hurt](how-to/find-disk-usage.md#what-in-the-configuration-will-hurt)

**`logctl reset logger org.hibernate`**: put the logger back to the level the application
configured. It prints the level it went back to, with `(baseline)`.

Reference: [`reset`](reference/logctl.md#reset) · How-to: [Reset](how-to/undo-changes.md#reset)

## Ship what you tuned {#export}

You ship a product on a JVM, and you have tuned its logging live in a test environment until it is
right. Your customers shouldn't have to repeat that. `export vendor-defaults` writes every `sticky`
change, on top of the file the JVM started with, as a vendor defaults file you ship with the
product. Reach for it when the settings are right and you want customers to start from them.

<div class="la-cast" data-cast="export"></div>

### Commands in this film {#export-commands}

**`logctl set logger com.example.shop.payment WARN sticky`**: change a logger's level and keep it
across restarts. Only `sticky` changes are exported; `session` and `for` changes are left out.

Reference: [`set logger`](reference/logctl.md#set-logger) · How-to:
[Raise a log level](how-to/raise-a-level.md)

**`logctl add rule drop com.example.shop.inventory.StockSync --message-contains synced --below WARN sticky`**:
drop a repeating message below `WARN`, kept across restarts.

- `drop`: discard the matching events, letting the first through and then one every 5 minutes.
- `--message-contains synced`: match events whose message contains the text.
- `--below WARN`: only events below `WARN`, so a warning or an error from the logger is never dropped.
- `sticky`: keep it across restarts, which is what puts it in the export.

Reference: [`add rule`](reference/logctl.md#add-rule) · How-to:
[Drop a message](how-to/silence-noise.md#drop-a-message)

**`logctl export vendor-defaults`**: print the vendor defaults file: the file the JVM started with,
plus every `sticky` change. Each entry's `stateId` ties it to the change it came from, so when the
agent starts with the new file, the file takes those changes over and each setting is active once.
Add `--out <file>` to write it to a file. Ship the file with the product and start the agent with
`--vendor-defaults=<file>`.

Reference: [`export vendor-defaults`](reference/logctl.md#export-vendor-defaults) · How-to:
[Making the file: tune, then export](vendors/vendor-defaults.md#making-the-file-tune-then-export)

## Try it, no restart {#attach}

An application is misbehaving on a server that was started without LogAperture, and it can't be
restarted to add the `-javaagent` option. `logctl attach` loads the agent into the running JVM, and
from then on every `logctl` command works on it. Reach for it to try LogAperture, or to debug a
production problem, without changing the launch line. It lasts until that JVM stops. This film runs
on Java 17, where the attach is silent; Java 21 and later print a warning on the server's own
console.

<div class="la-cast" data-cast="attach"></div>

### Commands in this film {#attach-commands}

**`jps -l`**: the JDK's own list of running Java processes, with each one's process id. Not a
`logctl` command: it finds the id to attach to. The server is the line ending in `jboss-modules.jar`.

**`logctl attach <pid>`**: load the agent into the running JVM with that process id.

- `<pid>`: the process id from `jps -l`. On a terminal, `logctl attach` alone lists the JVMs it can
  attach to and asks which.

`logctl` waits until LogAperture is active, then says which logging backend it found and which agent
jar it loaded. The jar is carried inside `logctl`, so there is nothing else to install. Attaching to a
JVM that already runs LogAperture loads nothing and says so.

Reference: [`attach`](reference/logctl.md#attach) · How-to:
[Try LogAperture without a restart](how-to/try-without-restart.md)

**`logctl set logger com.example.shop.payment DEBUG for 5m`**: raise the payment code's level, as in
[the first film](#why-no-trace-commands), now on the server `logctl` just attached to. The console
handler follows the change, so the `DEBUG` lines reach the console straight away; `for 5m` reverts it
by itself.

Reference: [`set logger`](reference/logctl.md#set-logger) · How-to:
[Raise a log level](how-to/raise-a-level.md)

## Every instance at once {#fleet-every-instance}

A web shop runs as three instances behind a load balancer, and a problem could be on any of them.
Raising a level on each one by hand is slow and easy to get wrong. With the instances managed by
[LogAperture Hub](fleets/index.md) as one fleet, one command changes them all, and each instance
answers for itself. This is [the second film](#debug-for-a-while) at fleet scale.

<div class="la-cast" data-cast="fleet-every-instance"></div>

### Commands in this film {#fleet-every-instance-commands}

**`logctl --fleet shop set logger com.example.shop.checkout DEBUG for 30s`**: raise the checkout
code's level on every instance of fleet `shop`, for 30 seconds.

- `--fleet shop`: the fleet, by its name on the hub. `logctl` runs on the hub's host (here, in the
  hub's pod) and the hub sends the change to every connected instance.
- The rest is `set logger` as on one JVM: the logger, the level, and how long.

The hub saves the change as the fleet's next revision, then prints one row per instance with whether it
applied it. When the 30 seconds are up, every instance goes back to its own level, with nobody
connected to it.

Reference: [`set logger`](reference/logctl.md#set-logger) · Guide:
[Change and read a fleet](fleets/daily-use.md)

## A new instance starts with the fleet's settings {#fleet-new-instance}

Instances come and go: a deployment adds one under load, or replaces one that failed. A change made
only to the instances that were running would be missing on the new ones. A hub keeps the fleet's
settings itself, and every instance takes them when it connects, however long after the change it
starts. And because the hub holds the settings, a managed instance refuses a change made on it alone,
which would drift from the rest.

<div class="la-cast" data-cast="fleet-new-instance"></div>

### Commands in this film {#fleet-new-instance-commands}

**`logctl --fleet shop set logger com.example.shop.payment DEBUG for 1h`**: raise the payment code's
level on fleet `shop` for an hour, as in [the film before](#fleet-every-instance-commands).

Reference: [`set logger`](reference/logctl.md#set-logger) · Guide:
[Change and read a fleet](fleets/daily-use.md)

**`kubectl scale statefulset shop --replicas=4`**: not a `logctl` command. Kubernetes starts a
fourth instance, `shop-3`, as it would when traffic grows. It joins the fleet and logs the payment
code at `DEBUG` within seconds of starting.

**`kubectl exec shop-1 -- logctl set logger com.example.shop.payment INFO`**: `logctl` run on one
instance of the fleet, as anyone with access to the pod could. The instance is managed by the hub, so
it refuses, names the fleet, and changes nothing: change the fleet instead.

Guide: [Start managed instances](fleets/managed-instances.md)

## `--target`, no hub needed {#target}

The same shop on Kubernetes, but without a hub. `--target` runs one `logctl` command in every pod of
a workload, through your own `kubectl`, and needs nothing new on the instances. It changes the
instances that are running: a pod that restarts comes back at its own level. For instances that come
and go and should all carry the same settings, [use a hub](fleets/index.md#hub-or-target).

<div class="la-cast" data-cast="target"></div>

### Commands in this film {#target-commands}

**`logctl --target k8s:shop/statefulset/shop set logger com.example.shop.checkout DEBUG for 10m --yes`**:
raise the checkout code's level in every running pod of the `shop` StatefulSet, for 10 minutes.

- `--target k8s:shop/statefulset/shop`: the workload, as `k8s:<namespace>/<kind>/<name>`. `logctl`
  asks `kubectl` for its pods and runs the command in each one.
- `--yes`: don't ask first. On a terminal, a change through `--target` lists the instances and asks.

Each pod's output comes under its name, then one line says how many instances did it.

Reference: [`set logger`](reference/logctl.md#set-logger) · How-to:
[Run a command on several instances](how-to/several-instances.md)

**`kubectl delete pod shop-1`**: not a `logctl` command. Kubernetes replaces the pod, as it does after
a crash or a node change. The new `shop-1` is a new JVM, at the levels it was started with.

