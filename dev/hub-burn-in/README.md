# Hub burn-in

Light load and slow operator changes against a hub with 3 managed instances for 48 hours or more, to see
that nothing grows, leaks or drifts over time (issues #518, #520). It runs on the App Service test environment in
[`examples/azure/app-service`](../../examples/azure/app-service/HOW-TO.md), which must be set up first.

## What runs

- **A control app**, `<shop app>-noagent`, on the same App Service plan: the same shop with the same demo
  traffic and no agent (`control/startup.sh`). It adds no instances, so it costs nothing more, and the
  difference between it and the shop is what the agent itself uses. `BURNIN_CONTROL=0` leaves it out.
- **Every shop JVM**, in both apps, logs the classes it loads and unloads to `/tmp/classload-<pid>.log`
  (through the `JDK_JAVA_OPTIONS` app setting), which `gc-check` copies out.

- **Each instance** (`instance/`): App Service starts `startup.sh`, which starts `sampler.sh` beside the
  shop. The sampler starts the shop's demo traffic, a steady trickle of mixed-level lines, whenever a new
  JVM appears. Every 5 minutes it writes one line about the shop's JVM (threads, open files, RSS, CPU,
  GC counts, heap and metaspace use, classes loaded and unloaded) to `/home/burnin/instance-<id>.csv`.
- **The hub's VM** (`hub/`), on two systemd timers:
  - `burnin-sample`, every 5 minutes: the hub's JVM, its storage size and node count go to
    `/var/lib/burnin/hub.csv`, and `logctl hub status --json` goes to `hub-status.jsonl`.
  - `burnin-drive`, every 15 minutes, acts as an operator against fleet `shop`:
    - once: a sticky change that should hold for the whole run
    - hourly: a `for 20m` change, which should expire by itself
    - every 6 hours: a drop rule and a trim rule `for 1h`
    - every run: `status`, `list loggers`, `list rules` and `top`

    Every command and its exit code goes to `commands.log`, and each read's JSON to `reads.jsonl`.

## Running it

```sh
BURNIN_HOURS=72 ./burnin.sh deploy  # install everything and start the clock (the instances restart)
./burnin.sh status            # time so far, the latest samples, any failed commands
./burnin.sh gc-check start    # after an hour's warm-up: a snapshot of every JVM (needs sshpass)
./burnin.sh gc-check end      # the same at the end
./burnin.sh collect           # copy everything recorded so far into results/<start time>/
./burnin.sh stop              # timers off, the shop's own startup command back, the control app stopped
```

`gc-check` records, for each JVM, heap before and after a full GC, `VM.metaspace`, the class loaders
and a class histogram, and copies its class-load log. Old-gen growth with no full GC during the run is
usually garbage, and the check shows whether it drops back. Comparing `start` with `end`, and the shop
with the control app, shows which classes metaspace grew by and whose they are. It reaches each instance through
`az webapp create-remote-connection` and App Service's own SSH, and works round #468 to attach `jcmd`.
`stop` restarts every shop JVM, which loses its class-load log in `/tmp` and anything an `end` check
would have recorded, so `gc-check` exits non-zero if any instance failed: run it again before `collect`
and `stop`. (Run 2 of #520 lost its end snapshot that way, to a tunnel refused with 403 after this
computer's address changed; `gc-check` now refreshes the access rules first.)

A `deploy` after `stop` is a new run: it moves the hub's last records aside and clears the instances'.
`state/` (the start time) and `results/` are not committed; `collect` puts the shop's files under
`agent/` and the control app's under `control/`. The findings of the first run are in
[`doc/specs/hub.md`](../../doc/specs/hub.md), "Burn-in, 48 hours".

## Watching it in Log Analytics

The instances' console output goes to the app's Log Analytics workspace. Open **Logs** on the
web app and paste one of these queries. The hub's VM doesn't send logs there: use `./burnin.sh status`
for it.

### Activity over time

Log volume by kind, every 5 minutes. The hourly change shows up as about 20 minutes of `App DEBUG`
lines that stop once it expires.

```kusto
AppServiceConsoleLogs
| where TimeGenerated > ago(6h)
| parse ResultDescription with * " " * " " Node " " LogLevel " [" Logger "] (" *
| extend Kind = case(
    ResultDescription startswith "[logaperture-audit]", "LogAperture: change applied",
    ResultDescription startswith "[logaperture]", "LogAperture: agent",
    isnotempty(Logger), strcat("App ", trim(" ", LogLevel)),
    "Other")
| summarize Lines = count() by bin(TimeGenerated, 5m), Kind
| render timechart
```

### Changes across the fleet

One row per change: what the hub set, what expired, and which instances applied it. Every row
should list all 3 instances. A row with fewer means drift.

```kusto
AppServiceConsoleLogs
| where TimeGenerated > ago(24h)
| where ResultDescription startswith "[logaperture-audit]"
| extend Action = extract(@"action=(\S+)", 1, ResultDescription),
         Source = extract(@"source=(\S+)", 1, ResultDescription),
         Target = coalesce(extract(@"logger=(\S+)", 1, ResultDescription), strcat("handler ", extract(@"handler=(\S+)", 1, ResultDescription))),
         Change = strcat(extract(@"previous=(\S+)", 1, ResultDescription), " -> ", extract(@"new=(\S+)", 1, ResultDescription)),
         Reason = extract(@"reason=(.*?)( fleet=| instance=|$)", 1, ResultDescription),
         Instance = extract(@"instance=(\S+)", 1, ResultDescription)
| summarize Instances = make_set(Instance) by bin(TimeGenerated, 1m), Action, Source, Target, Change, Reason
| order by TimeGenerated desc
```

### Agent events

Connects, disconnects and startups. In a healthy run this stays almost empty after the start. A
"not connected" line or a new "active" line marks a disconnect or an instance restart.

```kusto
AppServiceConsoleLogs
| where TimeGenerated > ago(24h)
| where ResultDescription startswith "[logaperture]"
| project TimeGenerated, Host, Message = ResultDescription
| order by TimeGenerated desc
```

### Is every instance alive?

Each instance's last line and its volume over the past 15 minutes. There should be 3 rows with
recent times.

```kusto
AppServiceConsoleLogs
| where TimeGenerated > ago(15m)
| extend Node = extract(@"^\d{4}-\d\d-\d\d [0-9:,]+ (\S+) +[A-Z]+ +\[", 1, ResultDescription)
| where isnotempty(Node)
| summarize LastLine = max(TimeGenerated), Lines = count() by Node, Host
```
