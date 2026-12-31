# Agent options and properties

The agent takes two kinds of settings: **agent arguments**, written after the jar on the
`-javaagent` line, and **system properties**, given as `-D` options to the same JVM.

## Agent arguments

```sh
-javaagent:/opt/logaperture/lib/logaperture-agent.jar=--vendor-defaults=/etc/myproduct/logging.yaml,--storm-detection=on
```

Arguments are `--name=value`, separated by commas. A comma only separates arguments when the next
one starts with `--`, so a path containing a comma needs no quoting. An unknown or malformed
argument is skipped with a warning in the log; the agent still starts.

`--vendor-defaults=<file>`
:   A vendor defaults file: logging settings that replace the application's own for every logger,
    handler and rule it names. A relative path is resolved against the JVM's working directory. If
    the file has an error, none of it applies, and `doctor` says why. See
    [Vendor defaults](../vendors/vendor-defaults.md) and the [file format](file-formats.md#vendor-defaults-file).

`--storm-detection=on|off`
:   Whether storm detection starts on. Default `off`. A `sticky` `logctl enable storms` or
    `disable storms` from an earlier run wins over this. See [Log storms](../how-to/storms.md).

`--wait-for-log-manager=on|off`
:   For an application on a plain JVM that chooses its own `java.util.logging.manager` after
    start-up. Settings apply from the start, but `logctl` can't connect until the application, or a
    library in it, has first used `java.util.logging`. Ignored, with a warning, on WildFly and
    Quarkus. Default `off`. See
    [An application that chooses its own LogManager](../get-started/install-plain-jvm.md#an-application-that-chooses-its-own-logmanager).

`--hub=https://<host>[:<port>]/?fleet=<name>`
:   Makes this JVM a **managed node** of the LogAperture Hub at that address, in the fleet named.
    It takes its logging settings from the hub only: `logctl` and `logctl attach` refuse it (exit
    6), it keeps no state file, and the settings it has last until they expire or the JVM stops if
    the hub can't be reached. Any `--hub` argument makes the JVM managed, even one with a mistake
    in it; the mistake is stated once in the log. Ignored, with a warning, on WildFly.

`--hub-pin=sha256/<base64>`
:   The hub's public key, as `logctl hub status` shows it. The node trusts only the pinned keys, in
    place of certificate checks. Repeat it to pin a spare key. At least one is required.

`--hub-token-file=<file>`
:   The file that holds the hub's join token, read at each connection. A relative path is resolved
    against the JVM's working directory.

`--hub-token-env=<VARIABLE>`
:   The environment variable that holds the join token, where the platform hands secrets over that
    way. Give this or `--hub-token-file`, not both.

## System properties

`-Dlogaperture.disabled=true`
:   Turn the agent off completely: it starts nothing and changes nothing. Use it to check whether
    LogAperture is involved in a startup problem, without removing the `-javaagent` line.

`-Dlogaperture.home=<dir>`
:   Where LogAperture keeps its state files, and where it looks for the recipes folder. Default
    `~/.logaperture` of the user running the JVM. Set it when that user has no writable home
    directory, as is common in containers. If that default can't be written, LogAperture keeps
    its state under the system temp directory instead and says so in the application's log; the
    system may clear it, so set this option to make it last. A directory you set is always used as
    given.

    On Azure App Service, only `/home` survives a restart, and it is shared by every instance of an
    app. On the built-in Java stack the application runs as `root`, whose home, `/root`, is not under
    `/home`. So set this option to a folder under `/home`, for example
    `-Dlogaperture.home=/home/.logaperture`, or `sticky` changes are lost at every restart. Each
    instance still keeps its own state there: the state file's name includes the instance id
    (`WEBSITE_INSTANCE_ID`), for example `3f9a0c1d7e2b4a65-wwwroot-5c9d1ea0.state.yaml`. An instance
    that is replaced starts with no saved changes, like a new server. Files left by instances that no
    longer exist can be deleted. So can the one state file every instance shared before 1.1.0, once its
    `sticky` changes have been made again: until then, each instance warns about it once.

`-Dlogaperture.instanceId=<name>`
:   Names this JVM's state file. By default the state file is named after the directory the JVM was
    started from; two JVMs started from the same directory need different names, or the second
    can't keep `sticky` changes. On Azure App Service you don't need it for this: each instance's id is
    already part of its state file's name.

    It also names the instance in `logctl status`, `logctl env` and the [audit trail](audit-log.md),
    but only where the platform gives no name of its own. On Azure App Service the host name
    (`COMPUTERNAME`) is used, or the instance id when there is none, and in a Kubernetes pod the pod name (`HOSTNAME`, or
    `COMPUTERNAME` in a Windows container); both win over this option, which is often set the same on
    every instance. A pod spec that sets its own `hostname` shows that instead of the pod name. Spaces,
    control characters and invisible characters in the name are shown as `_`.

    Setting this option on a single server, for example to tell apart two JVMs started from one
    directory, therefore also adds an `Instance:` line to `logctl status` and ` instance=<name>` to
    the end of every audit line.

`-Dlogaperture.recipes=<dir>`
:   The recipes folder. Default `<logaperture.home>/recipes`. See [Use recipes](../how-to/recipes.md).

`-Dlogaperture.audit.file=<path>`
:   Append the [audit trail](audit-log.md) to this file instead of standard error.

`-Dlogaperture.diagnostics.level=ERROR|WARN|INFO|DEBUG`
:   How much LogAperture says about itself in the log. Default `WARN`: the startup line, then only
    warnings and errors. `ERROR` hides the startup line too; `INFO` and `DEBUG` say more.

`-Dlogaperture.drop.summaryInterval=<duration>`
:   How often a log line reports what `drop` rules discarded, such as `30m`. Default `10m`, at
    least `1m`. It can't be turned off: dropped events are never hidden. On WildFly the line is
    logged under the `org.logaperture.drop` category, so it can be raised, lowered or sent to its
    own file like any other category.

`-Dlogaperture.followHandlers=false`
:   Turn off the default handlers following `set logger`. By default a handler that would drop the
    new records (usually the console) is let through for as long as the change lasts. With this
    set, `set logger` changes only the logger, as `--keep-handlers` does on every call, and says
    why the handlers didn't follow. Default `true`.

`-Dlogaperture.handlerInstallDelaySeconds=<n>`
:   On WildFly, hold back the parts of LogAperture that wrap the server's handlers (`drop` and
    `trim` rules, `top`, storm detection) for `n` seconds after startup. Default `0`, at most `600`.
    The log says when they are installed. Level changes always apply at once. Only for a launch
    that needs it.

## Internal settings

These tune LogAperture's own bookkeeping. They are listed so you can recognize them in a bug report
or an `env` output, but they **may change or disappear in any release**, and the defaults are the
supported configuration.

| Property | Default | What it sets |
|---|---|---|
| `logaperture.sweep.seconds` | `30` | How often, in seconds (1–3600), LogAperture expires timed changes and re-applies changes the server undid. A `for` change can revert up to this much late. |
| `logaperture.top.maxTrackedLoggers` | `1000` | How many loggers `top` counts. |
| `logaperture.storm.thresholdEvents` | `1000` | Near-identical events within the window that make a storm. |
| `logaperture.storm.windowSeconds` | `10` | The window for the threshold. |
| `logaperture.storm.quietSeconds` | `60` | Quiet time after which a storm counts as over. |
| `logaperture.storm.maxTrackedFingerprints` | `4000` | How many distinct messages storm detection watches at once. |
| `logaperture.storm.maxHistory` | `100` | How many storms `logctl storms` remembers. |
| `logaperture.storm.firstOccurrenceBytes` | `8192` | How much of a storm's sample event is kept. |
| `logaperture.storm.normalizationCacheSize` | `1024` | A cache for storm detection's message matching; `0` turns it off. |
| `logaperture.wildfly.handlerNames.debug` | `false` | Log how WildFly handler names were resolved. |

`logaperture.version` is set by the agent itself once it is running; `logctl` uses it to find JVMs
with the agent. `logaperture.delivery` says whether the agent or the
[Quarkus extension](quarkus-extension-config.md) is running in this JVM. `logaperture.waiting` is set
while `--wait-for-log-manager=on` is holding `logctl` back. `logaperture.managed.fleet` and
`logaperture.managed.hub` are set on a managed node in place of `logaperture.version`, so that
`logctl` can say where its logging is changed. `logaperture.extension.ignoredHub` is set by the
Quarkus extension when the agent runs the JVM though `quarkus.logaperture.hub.*` is set, so that
`doctor` can report it as `hub.routes`. `logaperture.hub.version` and
`logaperture.hub.name` are set by LogAperture Hub, not the agent, so that `logctl hub` can find it.
Don't set any of them.

On Quarkus with the LogAperture extension there is no `-javaagent` line: the same settings are
`quarkus.logaperture.*` configuration properties. See
[Quarkus extension configuration](quarkus-extension-config.md).
