# Changelog

All notable changes to LogAperture are recorded here. The format is based on
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project aims
follows [Semantic Versioning](https://semver.org/spec/v2.0.0.html) from 1.0.0. Pre-1.0 alpha builds are numbered `0.1.0-alpha.N`; the betas and release
candidates before 1.0.0 are `1.0.0-beta.N` and `1.0.0-rc.N`.

## [Unreleased]

## [1.1.0-alpha.2] — 2026-12-31

The second build of 1.1.0 to try. It adds LogAperture Hub, which manages the logging of a whole fleet of
instances from one place, on Quarkus, WildFly and a plain JVM; `--target`, which runs one `logctl` command on every
instance of an Azure App Service app or a Kubernetes workload, with no hub; and a Deploy section in the
guide. Pre-release: not for production.

### Added

- **Deploy with your tools.** A new Deploy section in the guide shows, step by step, how to put the
  agent and `logctl` on every instance of a clustered application, with files to copy from
  `examples/deploy/`. On Kubernetes, LogAperture in the application's image, or added by an init
  container without changing the image. On Azure App Service, the agent in the application's package
  and `logctl` in the shared `/home`, from a script, GitHub Actions or Azure DevOps, or on an Azure Files
  share for many apps, with Terraform. And LogAperture Hub with Terraform, on an Azure VM or on AKS, its keys and join token
  kept in Key Vault and out of Terraform's state. Each is checked with
  `logctl status --target` (issue #442;
  `doc/specs/deployment-how-tos.md`).
- **Enter repeats the last level.** The `Level?` question of a guided `set logger` offers the level
  you set last on a logger, `Level? (i=INFO, …, o=OFF) [TRACE]`, and Enter takes it; a guided `set
  handler` offers the last handler level, `AUTO` included. Every `set logger` and `set handler` that
  works records it, in `last-levels` beside the recent loggers (issue #407;
  `doc/specs/remember-last-level.md`).
- **Three demo recordings of a fleet.** The demo shop runs as three instances on Kubernetes, with all
  their logs in one pane: one `--fleet` command changes every instance and ends on every instance; a
  new instance starts with the fleet's settings, and a managed instance refuses a change of its own;
  and `--target` changes the running pods through `kubectl`, with no hub. Films 9 to 11 on Now
  Showing, embedded in Fleets: Change and read a fleet, Fleets: Manage a fleet, and How-to: Run a
  command on several instances (issue #505).
- **LogAperture Hub: change the logging of a whole fleet at once.** A service's instances (App Service
  instances, Kubernetes pods, VMs behind a load balancer) can now be managed as one **fleet**. Start
  each with the agent's `--hub=https://<hub>/?fleet=<name>`, the hub's key pins and a join token (or
  the Quarkus extension's `quarkus.logaperture.hub.*` settings), and run `logctl --fleet <name> …` on the
  hub's host: `set logger` and `drop` and `trim` rules, `for` a while or `sticky`, reach every instance,
  with one row per instance saying whether it applied the change. `status`, `list`, `doctor`, `top` and
  `env` read from one instance or all of them. Instances that start or restart later take the fleet's
  settings as soon as they connect. Instances connect out over HTTPS and never listen; a managed instance
  keeps no state file, and `logctl` on its own host refuses to change it. The hub is `bin/logaperture-hub`
  in the release zip (also on Maven Central); one hub serves many fleets, keeps their settings on disk, and
  is set up, backed up, restored and repaired with `logctl hub …`. See the guide's new **Manage a fleet**
  section, with setup on a Linux host and on AKS (issue #448; `doc/specs/hub.md`).
- **Handler levels on a fleet.** `logctl --fleet <name> set handler <name> <level>|AUTO`, `reset handler`
  and `reset handlers` quiet or open a handler on every instance, as on one JVM, and `set logger
  --keep-handlers` raises a logger without the handlers following. A handler name no connected instance has
  is refused before anything is saved; an instance without it says so in its row, once. An instance that has
  just started waits up to a minute for a handler its application sets up late (issue #474;
  `doc/specs/hub-more-commands.md`).
- **`--force`, logger patterns and the default handlers on a fleet.** `logctl --fleet <name> set logger
  … --force` sets the loggers under it that have a level of their own on each instance; a pattern such as
  `'*.OrderService'` works in scripts with `--yes`, matched on every connected instance and saved as one
  change; `reset logger` takes a pattern too; and `set default-handler` / `reset default-handler` choose which
  handlers follow a raised logger on every instance (issue #474).
- **Storms and `export vendor-defaults` on a fleet.** `logctl --fleet <name> enable storms` / `disable storms`
  switch storm detection on every instance; `storms` shows each instance's storms by logger, level, exception
  and top frames, leaving the message text on the instance; and `export vendor-defaults --node <name>` writes
  one instance's vendor defaults file (issue #474).
- **`logctl` asks for missing parts with `--fleet` and `--target` too.** On a terminal, `set`, `reset`,
  `add rule`, `alter rule` and `list` ask the same questions as on one JVM. The loggers and handlers to pick
  from are those of every instance, saying where they differ; the complete command is shown and confirmed once.
  A logger pattern opens the list to pick from, with `--fleet` as well. `reset` and `alter rule` list a fleet's
  settings from the hub; with `--target` they list each rule once, whatever its id on each instance. Scripts are
  unchanged (issue #485; `doc/specs/guided-commands-every-mode.md`).
- **One command on every instance of a clustered application.** `logctl <command> --target
  appservice:orders-rg/orders` runs the command on each instance of an Azure App Service app (over SSH,
  through your own `az` sign-in), and `--target k8s:shop/deploy/orders` on each `Running` pod of a
  Kubernetes workload (through your own `kubectl exec`). It shows one result per instance; `--instance`
  picks some of them. A change lists the instances and asks first (or needs `--yes`), and adds your `az`
  or Kubernetes identity to the reason. `--json` gives one document with each instance's reply inside it,
  and the exit code says whether every instance succeeded: `8` for mixed results, `9` when the instances
  couldn't be listed. Each instance needs `logctl`: on App Service at `/home/logaperture/bin/logctl`, on
  Kubernetes in the container (issue #429; `doc/specs/exec-fan-out.md`).
- **A standalone WildFly server can join a LogAperture Hub fleet.** Put `--hub=…`, the pins and the join
  token on the agent's line in `standalone.conf`, and the server takes its fleet's levels and `drop` and
  `trim` rules, in its own logging and in each deployment's own logging framework. A management change
  or a `:reload` doesn't undo them, and the audit line of each re-applied setting names the fleet setting.
  Servers on one host are told apart by `jboss.node.name`. Until now the agent ignored `--hub` on WildFly
  (issue #473; `doc/specs/hub-wildfly.md`).
- **Try LogAperture Hub on Azure.** `examples/azure` in the repository sets up a hub and a sample shop on three
  load-balanced instances in your own Azure subscription, on App Service or AKS, with the instances' combined logs in
  Log Analytics. One command each sets it up, shows its status and cost, pauses it, resumes it and deletes it. Start
  with `examples/azure/GETTING-STARTED.md` (issue #484; `doc/specs/azure-test-environments.md`).

### Changed

- **An App Service instance is named by its host name**, as in Log Analytics' `Host`: in `logctl status` and
  `env`, the audit trail, and a fleet's nodes. 1.1.0-alpha.1 named it by its 64-character instance id, which
  `status` and `env` still show beside the name (issue #524; `doc/specs/instance-identity.md`).
- **The recent-loggers list shows each logger's current level.** Typing `?` at `Which logger?` in a
  guided `set logger` lists each recent logger with its level and where it comes from, `(INFO,
  native)` or `(TRACE, override)`, as the lists of matching loggers do. A recent logger the JVM doesn't
  have now is left out (it stays in the history), and a package name says how many loggers are under
  it (issue #406; `doc/specs/recent-list-levels.md`).
- **A managed instance says in plain words why it isn't connected to its hub**, and that it keeps its
  settings and keeps trying: `the hub isn't accepting connections`, `nothing answered at that address`,
  `the hub closed the connection` or `the hub didn't answer in time`, instead of a Java exception's name
  such as `ClosedChannelException` (issue #486).
- **Each Azure App Service instance keeps its own state.** Every instance of an App Service app shares
  one `/home` and starts from the same directory, so they all used one state file: depending on the
  storage, either only one instance could keep `sticky` changes, or they overwrote each other's. On App
  Service the state file's name now includes the instance id. The first time an instance starts with
  this release, it starts with no saved changes and, if the old shared file holds any, logs one warning
  naming it. The file is left as it was: re-apply any `sticky` changes, then delete it. Nothing changes off App Service (issue #259;
  `doc/specs/instance-keyed-state.md`).

### Fixed

- **After a restart, a Quarkus node's console follows the fleet's levels again.** With the agent, a node
  that joined its fleet before Quarkus had set up its logging had the logger at the fleet's level, but the
  console stayed at its own and dropped the records (issue #525; `doc/specs/hub.md`).
- **`--target` from Windows passes a `"` intact.** A `--reason` (or any argument) containing a double
  quote arrived split or without its quotes when `logctl` ran on Windows, for App Service and Kubernetes
  alike; listing a Kubernetes workload's pods was affected too. App Service now sends the command on
  `ssh`'s standard input, and `kubectl`'s arguments are quoted the way Windows programs split them
  (issue #447).
- **`add rule` no longer reports success for a rule nothing can apply.** On Logback, which has no
  rules yet, `add rule` stored and listed a rule that never took effect; a `trim` rule did the same on
  Log4j 2.25.0 to 2.25.3. It now refuses such a rule with exit code 2 and says what to do instead, and a
  recipe with one is refused whole. Where only some applications can apply a rule, `add rule` adds it and
  names the others (`notAppliedIn` in `--json`), and a new `doctor` check, `rules.not-applied`, lists every
  rule that does nothing somewhere, including vendor defaults rules and saved rules left out at startup
  (issue #440; `doc/specs/rules-need-support.md`).
- **Storm detection counts each record once on `java.util.logging` and WildFly.** A record that reached
  several handlers was counted once for each, and twice for a file handler, so a console and a file handler
  made one record three events: storms were found sooner and reported larger than they were (issue #500).
- **Two `logctl` commands at the same time no longer disturb each other.** Looking for the application's JVM, one
  could make the other print a thread dump in front of its result, which then couldn't be read as JSON. `logctl`
  now leaves other `logctl` processes alone (issue #492).
- **On Quarkus, the console follows `set logger`.** With the console at a stricter level than the one set
  (`quarkus.log.console.level=INFO`), `logctl` warned that it would drop the records and left it as it was.
  In a fleet the change said `applied`, and the records didn't show. Now the console lets them through until
  the change ends, as on WildFly and a plain JVM (issue #488; `doc/specs/default-handlers-follow.md`).
- **`logctl` reaches the application on Azure App Service's built-in Java stack.** That stack runs the
  application from `/home/site/wwwroot`, on a network share where the JVM ignores the attach request that
  `logctl` and `jcmd` use. So `logctl` in the SSH console, `--target appservice:` and `logctl attach` all
  reported "could not be inspected". On such a share, `logctl` now starts the JVM's attach listener itself,
  once per JVM, with no change to the application. When it can't, it says to start the application with
  `-XX:+StartAttachListener` (issue #468; `doc/specs/attach-on-shared-storage.md`).
- **`logctl` works through a symbolic link.** Linked onto the `PATH` (`ln -s
  /opt/logaperture/bin/logctl /usr/local/bin/logctl`), it looked for its jar beside the link and failed
  with "logaperture-cli.jar not found". It now follows the link, so it finds the jar and its
  `logctl.conf` in the release's own folders. Linux and macOS (issue #445; `doc/specs/launcher-conf.md`).

## [1.1.0-alpha.1] — 2026-11-30

The first build of 1.1.0 to try. It adds Log4j 2 (2.20 and later: a plain JVM, a Spring Boot fat jar,
a Tomcat webapp and a WildFly deployment with its own `log4j-core`), Quarkus (the extension and JVM mode
with `-javaagent`), plain-JVM `java.util.logging`, and `logctl attach` for a JVM started without the
agent. Pre-release: not for production.

### Added

- **Which instance `logctl` is talking to.** In a clustered application, `logctl status` opens with the
  instance it applies to, `logctl env` shows it, and every audit line ends with `instance=`: the Azure App
  Service instance id, the Kubernetes pod name, or `-Dlogaperture.instanceId` where the platform gives
  none. On a single server nothing changes unless `-Dlogaperture.instanceId` is set: if it is, it now
  names the instance too, so `status` opens with an `Instance:` line and audit lines end with
  `instance=` (issue #260; `doc/specs/instance-identity.md`).
- **An application can keep its own `LogManager`.** On a plain JVM, an application that set
  `java.util.logging.manager` in its code could get Java's default manager once the agent was added. Start it
  with `-javaagent:logaperture-agent.jar=--wait-for-log-manager=on` and the agent opens the connection
  `logctl` uses only after the application has used `java.util.logging`; settings apply from the start.
  Until then `logctl` leaves the JVM alone and says why. Nothing changes without the argument (issue #279;
  `doc/specs/wait-for-log-manager.md`).
- **Log4j 2.** An application that logs through Log4j 2.20.0 or later can now be controlled with `logctl`
  as on WildFly: `set logger` and `reset`, `set handler` and `reset handlers`, vendor defaults, recipes,
  `drop` and `trim` rules, `doctor` and storm detection. LogAperture finds Log4j on the JVM's class path or
  bundled inside the application, so it works in a plain `java -jar`, a Spring Boot fat jar on
  `spring-boot-starter-log4j2`, a Tomcat web application that brings its own `log4j-core` (each web
  application's Log4j is bound on its own, even when their versions differ, and a redeploy gets its overrides
  back), and a WildFly deployment that excludes the server's Log4j API. The application's own configuration
  always applies: LogAperture touches Log4j only once its context has started.
  - A handler is an appender, named as in `log4j2.xml`. `set handler Console WARN` sets the level of the
    appender's reference in every logger; an appender behind an `<Async>` appender is not listed, the
    `<Async>` one is.
  - A reset gives back the level the application declared, including `FATAL` and a custom level, which
    `logctl` otherwise reads as the nearest level it can name (`ERROR`).
  - An override survives Log4j re-reading its configuration. A level changed behind LogAperture's back
    (Spring Boot Actuator, `Configurator.setLevel`) is put back, audited, and reported once a minute per
    logger in the application's log; `reset` then goes to the level that change set, not the one in the file.
  - `doctor` adds `log4j2.version` (a Log4j older than 2.20.0 is found but not controlled),
    `log4j2.not-bound` (found, and could not be bound, with the reason) and `log4j2.trim` (an `INFO`: trim
    cannot work on this Log4j, reported whether or not there is a trim rule).
    `handler.unbounded-growth`, `disk.headroom` and `handler.autoflush` check a plain `File`,
    `RandomAccessFile` or `MemoryMappedFile` appender; a `RollingFile` appender is not inspected.
  - Limits: `top` does not count Log4j 2 output yet (issue #306); `trim` cuts text layouts only and does not
    work on Log4j 2.25.0 to 2.25.3, whose renderers give LogAperture no hook; from 2.24.3 the Log4j registry
    holds loggers weakly, so `list loggers` shows a logger only while the application holds it; a `drop` rule
    that matches on message text formats the message once more. The Spring Boot, Tomcat and WildFly setups
    are checked by hand and are not covered by automated tests yet. Tested on 2.20.0, 2.23.0, 2.24.0 to 2.24.3,
    2.25.0 to 2.25.5 and 2.26.1, in synchronous, async-logger and `<Async>`-appender modes (issues #301, #302;
    `doc/specs/log4j2-adapter.md`, `doc/specs/class-loader-detector.md`).
- **A Log4j that cannot be bound is reported.** When LogAperture finds a Log4j 2 it cannot control (older than
  2.20.0, or its adapter failed), the agent now brings its control surface up anyway, so `logctl` with no
  `--pid` finds the JVM and `logctl doctor` says why, instead of "No LogAperture-enabled JVM found". A Log4j that
  is on the class path but never starts a context publishes nothing (issues #322, #301;
  `doc/specs/surface-on-bind-failure.md`).
- **Quarkus handler names.** A handler named in `application.properties`
  (`quarkus.log.handler.file."AUDIT"`) now shows in `logctl list handlers` under that name, and
  `logctl set handler AUDIT DEBUG` works, as on WildFly. Quarkus's own handlers keep `console`,
  `file`, `syslog` and `socket`. A name is matched where Quarkus attached it, and checked against the
  path, endpoint or console format the configuration gives, so a handler added after start-up does not
  move the names. `doctor` reports `quarkus.handler-names` when the names cannot be read, when a
  `handlers` list cannot be matched (`WARNING`), and when one was matched by position alone next to
  other handlers (`INFO`). Whether Quarkus built a named handler is read from the running Quarkus's
  own `enable`/`enabled` and their defaults (issues #222, #294, #295;
  `doc/specs/quarkus-handler-names.md`).
- **`logctl` through JBang.** `jbang logctl@ddeuchert/logaperture attach` runs `logctl` from Maven
  Central with nothing installed, and loads LogAperture into a running JVM in the same step. A
  `jbang-catalog.json` in the repository names the release (issue #274; `doc/specs/logctl-jbang.md`).
- **`logctl env` names Logback.** An application on Logback now gets a `Logging backend` line
  (`Logback 1.5.13`), as JUL and JBoss LogManager already did (issue #283).
- **`logctl attach`.** `logctl attach [<pid>]` loads the agent into a JVM that was started without
  `-javaagent`, on Logback, `java.util.logging`, Log4j 2 or a standalone WildFly, and takes `--vendor-defaults`,
  `--storm-detection` and `--agent-jar`. The `logctl` jar now carries the agent jar. `doctor` explains
  an attached JVM with `agent.attached`. When the default home can't be written, the state store now
  falls back to `/tmp/logaperture-<user>` for every start (issue #273; `doc/specs/logctl-attach.md`).
  On Windows it does not report a running process as missing, and with no PID it also lists JVMs that
  run as another account, such as a service under `LocalSystem`, from an Administrator prompt (issue #290).
- **Plain JVM on `java.util.logging`.** A `java -jar` application that logs through
  `java.util.logging` alone is now picked up, with every feature WildFly has: logger and handler
  levels, vendor defaults, recipes, `drop` and `trim` rules, `top`, `doctor` and storm detection.
  LogAperture starts at the application's first `java.util.logging` call, so the application's own
  manager and `logging.properties` still apply. The JDK's handlers are named `console` and `file`,
  and changes come back straight away after `LogManager.readConfiguration()`. `doctor` does not
  check a JDK `FileHandler`'s size limits or disk, which the JDK keeps private. An application with
  Logback on its class path still gets Logback only (issue #221; `doc/specs/plain-jvm-jul.md`).
- **A Quarkus extension.** Add `org.logaperture:logaperture-quarkus` to a Quarkus application and
  rebuild: LogAperture then runs inside it with no `-javaagent`, and `logctl` works as with the
  agent. Settings are `quarkus.logaperture.*` properties (environment variables and ConfigMaps
  work), `logctl set logger X TRACE` works without rebuilding with a lower `quarkus.log.min-level`,
  and `quarkus dev` is supported across live reloads. `logctl env` says `LogAperture extension`, and
  `env --json` adds `delivery`. If the agent is present as well, the agent runs and the extension
  starts nothing (issue #267; `doc/specs/quarkus-extension.md`).

- **Vendor defaults bundled in a Quarkus application.** Put the file at
  `src/main/resources/META-INF/logaperture/vendor-defaults.yaml` and rebuild: it applies wherever
  the application runs, and is named `bundled:META-INF/logaperture/vendor-defaults.yaml`. A file
  with errors fails the build, the same path in a library is ignored with a warning, an external
  `quarkus.logaperture.vendor-defaults` file replaces it, and
  `quarkus.logaperture.bundled-vendor-defaults=false` turns it off (issue #269;
  `doc/specs/bundled-vendor-defaults.md`).
- **An eighth demo recording: try it, no restart.** `logctl attach` loads the agent into a WildFly
  server that was started without it, then a `set logger` shows its effect on the console at once.
  Embedded in How-to: Try LogAperture without a restart and on Now Showing (issue #349).
- **Quicker logger entry in guided `set logger` and `add rule`.** Type `?` at `Which logger?` to pick from
  the loggers you set or added rules to recently; with no history yet, it shows the top-level packages to
  type from. `logctl` keeps the last 50 in `~/.logaperture/recent-loggers` (under `-Dlogaperture.home` if
  you set it), never patterns, and Enter still cancels. At the level question, `i`, `d`, `t`, `w`, `e` and `o`
  stand for INFO, DEBUG, TRACE, WARN, ERROR and OFF (issue #402; `doc/specs/easier-logger-entry.md`).

### Changed

- **`drop` and `trim` rules now apply in every logging context.** Before, `logctl add rule` attached a rule to
  the first context only, so on Tomcat with several web applications, or on WildFly with a deployment that
  brings its own Log4j, the rule worked in one place and the others kept logging what it should remove. A rule
  now goes to every context, including a web application deployed or redeployed afterwards, under one id.
  `list rules` and `status` show it once, with its hit count added up; `reset rule` and `alter rule` reach every
  copy. A rule saved by 1.0.x, which was tied to whichever context happened to be first, now applies in every
  context after the upgrade, as `add rule` always read. In `--json` a rule's `context` is `system`
  (issue #79; `doc/specs/rule-multi-context.md`).
- **`logctl list loggers` with no loggers** now says `No loggers known yet. LogAperture is running; if it controls
  no logging context in this JVM, `logctl doctor` says why.`
- **A long list of matching loggers is paged.** In guided `set logger` and `add rule`, more than 30 matches used to
  be refused with "too many to list; try a narrower pattern". `logctl` now lists them 50 to a page: `n` shows the
  next page (`p` the previous one, Enter cancels), a number or `all` picks from the whole list, and a shorter name typed there searches again under it.
  A mistyped selection such as `0` or `3-1` is explained and asked again, never searched as a name. A complete
  `set logger '<pattern>' <level>` on a terminal pages the same way, instead of the all-or-nothing "Apply?"
  preview it showed above 30 matches; with no terminal or `--yes` it behaves as before (issue #402;
  `doc/specs/easier-logger-entry.md`).

### Fixed

- **`--json` no longer asks a question.** On a terminal, `logctl set logger '<pattern>' <level>
  --json` listed the matching loggers and asked which to change, printing the questions ahead of the
  JSON. It now fails with exit code 2 and asks for `--yes`, as it already did off a terminal and as
  the guide describes. A script that adds `--yes` is unaffected (issue #422).
- **WildFly: `logctl handler` and `logctl set default-handler` no longer accept a handler's
  identity token.** A handler WildFly's configuration doesn't name, such as one an application
  attached itself, is known only by a `ConsoleHandler@1a2b3c`-style token, which changes on every
  restart. Typing such a token now fails as an unknown handler, as the documentation always said,
  instead of succeeding and leaving a setting that stopped applying after the next restart.
  `reset` still accepts a token, so an override set that way before can be cleared (issue #417).
- **On Windows, a second JVM that shares an instance identity now reports which process holds it.** The
  "already locked" message named `pid=-1`, because Windows would not let it read the pid under the lock. The
  lock now covers one byte past the pid, so the pid is readable on every OS (issue #363).
- **After `logctl attach` on WildFly, the agent's own messages are no longer logged as `ERROR [stderr]`.**
  Its startup line and every audit line went through the server's handlers, and so into `server.log`, as
  `ERROR` records. An attach now writes them to the process's own standard error, as a `-javaagent` start
  does (issue #351).
- **`doctor` no longer suggests `logctl reset logger` for a chatty logger the configuration sets to `DEBUG`.**
  `reset` goes back to the configured level, so the command changed nothing. For a level the application's
  configuration or a vendor defaults file sets, `doctor` now says where the level comes from and suggests
  `logctl set logger <name> INFO sticky`; for one `logctl` set, it still suggests `reset` (issue #345).

## [1.0.0] — 2026-11-15

The first stable release. The compatibility promise starts: within 1.x, the `logctl` commands and
`--json` output and the agent's management interface only grow. It runs on standalone WildFly
(26.1 and later) and on plain `java -jar` with Logback, on JDK 17, 21 and 25.

Nothing in the product changed since beta.4. The guide gained three demos on the Now Showing page
(what is bursting, `doctor`, and exporting vendor defaults) and a "Coming in 1.1" page. The
"not for production" warnings are gone. What 1.0 does is in the beta entries below.

## [1.0.0-beta.4] — 2026-10-28

`logctl` now finds a LocalSystem Windows service's JVM from an Administrator prompt. **Not for production yet.**

### Fixed

- **Windows: `logctl --pid` no longer says "No process with PID" for a running process.** The JDK
  reports a process it may not open, such as a `LocalSystem` service's JVM, as absent, so `logctl`
  refused a PID that attach accepts. It now checks `tasklist` before giving up (issue #289).

### Changed

- **Windows: `logctl` finds a service's JVM from an Administrator prompt.** With no `--pid`, it
  also looks at the `java.exe` and `javaw.exe` processes `tasklist` lists, and at the system
  profiles' performance-data files, so a LogAperture JVM running as another account is found. Several
  matches are still asked about, or need `--pid`. When attaching is refused, the message now says
  to open the prompt as Administrator. See the guide page "Use logctl with a Windows service"
  (issue #287; `doc/specs/service-account-access.md`).

## [1.0.0-beta.3] — 2026-10-21

`set logger` now shows its result on the console, and WildFly's handler names are available while the server is still starting. **Not for production yet.**

### Changed

- **`set logger` brings the console along.** A default handler (usually the console) that would
  drop the new records goes to `AUTO` for as long as the change lasts, then back to its own level,
  so `logctl set logger com.mycompany DEBUG` shows the DEBUG lines on the console with no second
  command. A handler you set yourself is left as you set it, and `--keep-handlers` changes only the
  logger, as before. `status` and `list handlers` show what a handler follows; `--json` adds
  `following` and `followDenied` to `set logger`, and `follows` and `thenFollows` to handler
  overrides. `-Dlogaperture.followHandlers=false` turns this off for a whole server (issue #210;
  `doc/specs/default-handlers-follow.md`).

- **WildFly: handler names (`CONSOLE`, `FILE`, …) are known a few seconds after start**, not
  once every deployment has finished. `logctl list handlers`, `logctl set handler CONSOLE …` and a
  vendor-defaults handler entry such as `CONSOLE: AUTO` now work while a slow application is still
  deploying, so a logger raised for the boot can reach the console without editing `standalone.xml`.
  The names come from the logging subsystem's own configuration; the management model is still the
  fallback. A vendor handler entry that wasn't found at install is retried every second for up to
  two minutes (issue #246).

- **The README, the guide and the issue chooser point testers at GitHub Discussions** for questions and feedback, and at Issues for bugs (issue #243).

### Added

- **Snapshot builds on Maven Central.** A maintainer can publish a pull request's build as a
  `-SNAPSHOT` to Central's snapshot repository by labeling it `deploy snapshot`, so testers can try
  a fix before the next beta (issue #248).

## [1.0.0-beta.2] — 2026-10-20

Fixes on WildFly and Logback, more in the guide, and a conf file for the `logctl` launchers. The
commands and the `--json` output are unchanged; the one behavior change is that `logctl` now
honors `JAVA_HOME`. **Not for production yet.** WildFly users on beta.1 should upgrade: on some
servers the agent stopped WildFly's own management beans from registering.

### Fixed

- **WildFly's `jboss.as` MBeans (and so datasources) went missing with the agent on.** The agent
  could create the platform MBean server before jboss-modules had set
  `javax.management.builder.initial`, so WildFly's own MBean server builder was never used. The
  agent now waits for that property (up to 30 s) before installing (issue #237, thanks to
  @mikeleonfsc, PR #235).

- **WildFly: overrides now come back as soon as a `/subsystem=logging` change lands**, instead of
  waiting for the next verification sweep (30 s by default). The agent watches the server's
  `logging.properties`, because JBoss LogManager's configuration listener never fires for those
  changes (issue #232).

- **Logback: overrides are re-applied after every reconfiguration, and after the new file is
  read.** Before, only the first reconfiguration re-applied them, and a logger the file gave a
  level to was re-applied and then overwritten (issue #231).

- **Every file in the release zip was dated 1 February 1980**, and so was every entry in the jars
  inside it. The files now carry the date of the release's commit (issue #207).

### Added

- **Now Showing**, a guide page that walks through every demo recording in order: when you would
  reach for each, the recording, and every command in it with each argument explained and linked
  to the `logctl` reference (issue #228).
- **A fourth demo recording: a trim rule cuts a known `ConnectException` to one line**, embedded
  in How-to: Silence noise (issue #226).
- **A conf file for the `logctl` launchers.** An optional `bin/logctl.conf` (`bin/logctl.conf.cmd`
  on Windows) is run before anything else and can set or clear any variable, so a bundled JDK can
  be found by a path relative to the launcher whatever the caller's environment. The launchers
  also pass `JAVA_OPTS` to the JVM, and `LOGCTL_JAR_HOME` names the directory holding
  `logaperture-cli.jar` (issue #238, review by @mikeleonfsc).

### Changed

- **`logctl` now honors `JAVA_HOME`.** The launchers used to run `java` from the `PATH` and ignore
  it. When `JAVA_HOME` is set, `logctl` runs `$JAVA_HOME/bin/java` only, and stops with an error
  if it isn't there (issue #238).

## [1.0.0-beta.1] — 2026-10-15

The 1.0 feature freeze: everything 1.0.0 will do is in this build. New since alpha.3: logging
recipes, `logctl help`, switching storm detection on and off at runtime, a user guide at
https://logaperture.org/ and in the zip, and the first release on Maven Central.
**Not for production yet.** Until 1.0.0 only fixes, documentation and packaging change, plus any
renames from the 1.0 review of commands and `--json` output.

### Added

- **A Download page in the guide** (Get started → Download): the release zip by version, the
  Maven Central coordinates, and Maven, Gradle and command-line snippets that copy the agent jar
  into a build, for example a container image. The home page and the README say up front that
  LogAperture is open source under the Apache License 2.0, and the configuration layers diagram
  is laid out to be readable at page width (issue #201; `doc/specs/user-documentation.md`
  slice 5).

- **Demo recordings.** Short terminal recordings of LogAperture at work, on a WildFly server
  with its console in view: a logger raised to `TRACE` that shows nothing until the console's
  handler follows it (home page, Quick start, README), a `for 30s` override that reverts on its
  own (Raise a log level), and a flood of stack traces found with `top` and silenced with a
  `drop` rule (Silence noise). They play in the guide in the release zip too, with no network
  access (issue #196; `doc/specs/demo-recordings.md`).

- **Maven Central.** Releases are published to Maven Central under `org.logaperture`: the agent as
  `logaperture-agent`, `logctl` as `logaperture-cli` and the release zip as `logaperture`
  (type `zip`), so a build or a container image can fetch them by coordinates (issue #186;
  `doc/specs/maven-central-publishing.md`).

- **Checksum and signature on GitHub Releases.** Each release's zip has a `.sha256` and a `.asc`
  GPG signature next to it on the release page, and the guide's Download page says how to check
  them (issue #202; `doc/specs/maven-central-publishing.md` M13).

- **`logctl help <command>`**, and `--help` after any command (`logctl set logger --help`), explain
  one command: its forms, what it does, its options, and examples. `logctl help set` lists the
  `set` commands to pick from. The guide's command reference (`reference/logctl.md`) is generated
  from the same text (issue #159; `doc/specs/user-documentation.md` slice 2).

- **The user guide**, at https://logaperture.org/ and in the release zip's `docs/` folder (open
  `docs/index.html`; it works with no network access). Written so far: Home with what 1.0
  supports, installing on WildFly and on a plain JVM, a Quick start, Configuration layers, and the
  `logctl` command reference, and reference pages for agent options and `-Dlogaperture.*`
  properties, `doctor` checks, `--json` output, the vendor defaults and recipe file formats, and
  the audit log; concept pages on tiers and expiry, rules, security and agent order; vendor
  defaults and recipes for library authors; how-to pages for raising a level, finding a logger,
  silencing noise, finding disk usage, log storms, undoing changes, several JVMs, scripting and
  recipes; troubleshooting; and the Overhead page, with the measured cost of the agent per log
  call, the budgets each part is held to, and how to run the benchmarks yourself (issues #159 and
  #199; `doc/specs/user-documentation.md`, `doc/specs/overhead-benchmarks.md`).

- **`logctl enable storms` and `logctl disable storms`** turn storm detection on and off in a
  running JVM, in every context. With no tier that lasts until the JVM stops; `for 30m` switches it
  to the other position after 30 minutes, and `sticky` keeps it across restarts, ahead of the agent
  argument. Running one twice is the same as running it once.
  Each change is audited (`switch=storm-detection`) and needs the new `diagnostics` capability.
  `logctl storms`, `status` and `doctor` say when it is disabled; a report taken after disabling is
  kept as it was at that moment, and enabling again starts a new measurement window. The agent
  argument `--storm-detection=on` starts a JVM with it enabled (issue #151;
  `doc/specs/storm-detection-toggle.md`). The state file goes to schema 12.

- **`logctl set logger <name> <level> --force`** also sets the loggers under `<name>` that have a
  level of their own, which the logging framework never lets inherit. After `set logger com.acme
  TRACE`, `com.acme.other` configured at `INFO` stays at `INFO`. With `--force` it goes to `TRACE`
  too, and `reset logger com.acme` puts it back to `INFO`. A logger you set yourself is kept, and so
  is anything changed since the force. Without `--force`, `set logger` now ends with a note naming
  the loggers that didn't follow and the command that sets them too. Guided `set logger` asks.
  `list loggers` shows `forced by com.acme` on a forced override. The state file goes to schema 11
  (issue #142; `doc/specs/set-logger-force.md`).
- **`logctl list recipes`** — the logging recipes on offer in the running application: named,
  documented sets of logger levels for watching one thing, e.g. `io.undertow:sessions`. They come
  from the libraries it has loaded (`META-INF/logaperture/recipes.yaml` on a class path, including a
  war's `WEB-INF/classes` and `WEB-INF/lib` jars), from the vendor defaults file's new `recipes:`
  section, and from a recipes folder (`~/.logaperture/recipes`, or `-Dlogaperture.recipes=<dir>`),
  read afresh each time. A folder or vendor recipe with a library's id takes its place; `--verbose`
  shows full sources and any recipe file that couldn't be read, which `logctl doctor` also reports
  (issue #92; `doc/specs/recipes.md`).
- **`logctl show recipe <id>`** — what a recipe is for, where it came from, and each change it would
  make against the live level (`INFO -> DEBUG`). A library's recipe may only raise levels: an entry
  that would lower one is shown as skipped. `--from <source>` picks among recipes sharing an id
  (issue #92).
- **`logctl apply recipe <id> [session | for <duration> | sticky]`** — switch a recipe on: shows the
  changes, asks, then makes them (`--yes` to skip asking; `for 4h` unless a tier is given). Every
  change is checked first, and if any would be refused nothing changes. Each change remembers the
  recipe: `list loggers`, `list handlers` and `list rules` show a `RECIPE` column, `list recipes`
  an `APPLIED` column (`for, 22m left (2 of 3)`), and the audit log names the recipe and where it
  came from. Applying it again replaces its rules rather than adding them twice (issue #92).
- **`logctl reset recipe <id>`** — switch it off: puts back every change that still carries the
  recipe, leaving anything changed by hand since alone; sticky ones need `--include-sticky`. Works
  for a recipe whose library has since been undeployed. On a terminal, `logctl apply` and `logctl
  reset recipe` alone pick from a list (issue #92).
- **Vendor defaults file: `namespace:` and `recipes:`**, and multi-line text written as YAML's
  `key: |` block text (issue #92). `logctl export vendor-defaults` carries both sections over.

### Changed

- **`logctl list loggers --json` prints an object, `{"loggers": [...]}`**, like every other
  command, instead of a bare array. A script reading it with `jq '.[]'` now needs
  `jq '.loggers[]'` (issue #165).
- **The release zip's `docs/INSTALL-wildfly.md` is replaced by the user guide** in `docs/`
  (`docs/get-started/install-wildfly.html`). `doc/wildfly-test-drive.md` became the guide's
  Quick start (issue #159).

- **`logctl --help` is a one-screen overview**: every command form, the options every command
  takes, and how tiers work. The per-command options and explanations moved to `logctl help
  <command>`. A usage error now shows only the forms of the command you typed, not the whole help
  (issue #159).

- **Storm detection is disabled by default.** Through alpha.3 it was always on, and it added a
  measurable cost to every log call that reached a handler (#150). Start the agent with
  `-javaagent:logaperture-agent.jar=--storm-detection=on`, or run `logctl enable storms`, to turn it
  on (issue #151).
- **Audit lines label a handler `handler=`, not `logger=`** (issue #137). A handler change used to
  print as `logger=FILE`, which read like a logger called FILE. Handler levels and the
  `DEFAULT_HANDLERS` membership now print `handler=<name>`, and the records naming the vendor
  defaults file loaded or the state file resumed from print `file=<path>`. Logger and rule records
  still print `logger=`. If you grep the audit log for `logger=` to find handler changes, grep
  `handler=` instead.
- **Much quieter startup and drop summaries** (issue #123; `doc/specs/quieter-output.md`). A start
  prints one line, `[logaperture] LogAperture <version> active (WildFly): vendor defaults <file>
  (…); N sticky settings restored`, in place of several INFO lines. Loading a vendor defaults file
  is audited once, with the file's SHA-256, and a restart's resume once, with counts -- no longer
  one record per entry. Drop summaries are one line for every rule, every 10 minutes
  (`-Dlogaperture.drop.summaryInterval`), none during the first interval; on WildFly they go
  through the server's own logging at INFO under `org.logaperture.drop` instead of appearing as
  `ERROR [stderr]`. No rule can match or be attached to `org.logaperture.drop`. Every
  LogAperture message now honours `-Dlogaperture.diagnostics.level`, whose default is now `WARN`,
  in one format (`[logaperture] LEVEL message`); a failure repeated on every log event is written
  at most once a minute.
- **Guided `logctl list`** also offers `recipes`. A one-letter answer to a guided question now
  counts only when no other choice starts with that letter, so `r` asks again (rules or recipes).

### Fixed

- **`logctl` on Windows `cmd` no longer prints `?` for "no value".** A console whose code page
  can't show `—`, `→` or `…` now gets `-`, `->` and `...`, with table columns still aligned
  (issue #190).
- **`DEFAULT_HANDLERS` picks WildFly's console handler again.** WildFly's console handlers were
  never recognized as consoles, so when the root logger had both `CONSOLE` and `FILE`, the
  automatic pick could land on `FILE`, depending on attachment order and whether handler names had
  resolved yet. A handler now counts as a console when its class, or a superclass, is named
  `ConsoleHandler`, which covers both the JDK's and JBoss LogManager's (issue #188).
- **WildFly handlers are named when there are several consoles.** A server with more than one
  console handler, such as `CONSOLE` on the root logger and another on an application logger,
  left every console unnamed: missing from `logctl list handlers`, not usable by name, and shown
  as `ConsoleHandler@…` under `DEFAULT_HANDLERS`. Handlers that can't be told apart by type or
  file are now named by the loggers they are attached to (issue #188).
- **The audit trail is no longer called tamper-evident.** The README and the 0.1.0-alpha.1 notes
  described it as hash-chained and tamper-evident, but its lines carry no digest, and anyone who
  can write the file can edit them. The claim is withdrawn; hash-chaining is planned for after 1.0
  (issue #164; tracked in #181).
- **`logctl doctor` and `logctl storms` quote commands in single quotes**, like the rest of
  `logctl`'s output: `see 'logctl enable storms'` and `see 'logctl storms'` instead of literal
  backticks (issue #166).
- **`logctl status` shows rules**, in a table after the logger and handler overrides (`ID`,
  `LOGGER`, `ACTION`, `TIER`, `EXPIRES`, `HITS`), and `status --json` adds a `rules` array with the
  same objects as `list rules --json`. A vendor defaults rule appears only once it has been altered
  or switched off. The filtering spec always said `status` showed rules (issue #170).
- **`logctl list rules` shows a rule's expiry the way `status` shows a level's**: local time and
  time remaining (`07:19:12 (in 3h 59m)`), instead of a raw UTC timestamp. `--json` still gives
  the timestamp (issue #171).
- **`--message-contains` matches the message as logged on WildFly.** For JBoss Logging's
  printf-style messages (`debugf`, `infof`, message loggers), `drop` and `trim` rules matched the
  message template instead: `--message-contains "/health"` never matched `Matched default handler
  path /health`, and `--message-contains "path %s"` matched every path. Plain `java.util.logging`
  messages were unaffected (issue #173).
- **`logctl storms` shows each storm's sample with its message as logged, and says which event it
  is.** The event shown under a storm had its message as a template (`Matched default handler path
  %s` rather than `… path /x997`) for JBoss Logging's printf-style messages on WildFly, and was
  labelled the first occurrence although it is the event that crossed the storm threshold, timed
  after the storm's start. It is now labelled `sample (event #1,000, when the storm was detected)`,
  and `--json` adds `sampleEventNumber` beside `firstOccurrence` (issue #169).
- **A long-running server no longer ends up throwing `StackOverflowError` from every log call.**
  On java.util.logging and JBoss LogManager (WildFly), the agent's two filters on each handler, for
  storm detection and for rules, wrapped each other again on every 30-second check. So every log
  record went through a longer chain the longer the server ran. Logging got slower and storm counts
  were inflated. After a few days, any thread that logged ran out of stack, and a timer thread that
  died that way never came back. The filters now keep a single fixed layering however often the
  check runs. Affects 0.1.0-alpha.3 (issue #145).
- **The guided logger prompt accepts a trailing `.*` to pick from a subtree.** Typing
  `*.hibernate.*` or `org.hibernate.*` at `logctl set logger` or `logctl add rule` used to be refused
  ("A trailing '.*' isn't needed"), though the prompt's own example was `*.deployment.*`. It now
  lists the package and every logger under it to pick from, and sets only the names picked. A
  complete command such as `logctl set logger 'org.hibernate.*' DEBUG` is still refused, since there
  it would be a standing wildcard (issue #139).
- **A package name with loggers under it is no longer reported as missing.** Just after a server
  start, the guided prompt could say `No logger named org.wildfly exists yet; set it anyway? [y/N]`
  even though `list loggers org.wildfly --show-all` showed dozens of loggers under it: the framework
  hadn't created the `org.wildfly` logger itself yet. The prompt now uses the name and says what it
  reaches (`org.wildfly isn't a logger itself yet; 37 loggers under it inherit from it ...`). A name
  with nothing at or under it is still asked about (issue #140).
- **A handler set on its own under a group setting no longer flips every 30 seconds.** After
  `logctl handler ALL_HANDLERS TRACE` then `logctl handler FILE DEBUG`, the verification sweep used
  to put `FILE` back to `TRACE` and then to `DEBUG` on every tick, auditing both changes each time.
  Now the most specific setting wins and stays: a handler's own setting, then `DEFAULT_HANDLERS`,
  then `ALL_HANDLERS`. `logctl handler FILE reset` hands `FILE` back to the group's level rather
  than its original one, and `logctl status` notes which wins when a group is listed with a more
  specific setting. The sweep also no longer writes an audit row for a group member that was
  already at the right level (`previous=TRACE new=TRACE`) (issue #135).
- **`logaperture-agent.jar` listed twice on `-javaagent`** no longer starts LogAperture twice. The
  second copy used to fail to lock the state file and to register its control surface, logging
  both at startup; now LogAperture starts once, from the first entry, and every later entry writes
  one line, `LogAperture is already started in this JVM; ignoring the duplicate -javaagent entry.`
  Attaching the agent to a JVM that already runs it is ignored the same way. `logctl doctor` still
  flags the duplicate entry (issue #120).
- **Storm detection is much cheaper per log line.** Every message that reaches a handler is
  normalized for storm fingerprinting (`order 4821` and `order 9134` count as one message). That
  was four regular-expression passes; it's now one pass over the text with the same result, and
  a message seen recently, such as a log statement's template, is looked up rather than
  normalized again. `logctl storms` shows the same normalized messages as before, except that a
  non-ASCII letter touching a hex run now always counts as part of the word (`édeadbeef` stays
  as it is; on Java 19 and later it used to become `é<hex>`). The lookup
  keeps up to 1,024 recent messages per context; `-Dlogaperture.storm.normalizationCacheSize`
  changes that, and `0` turns it off (issue #129).
- **Storm detection is cheaper again, most of all for messages built by string concatenation.**
  The fingerprint is now a hash of the normalized message, computed in one pass without building
  the normalized text; the text is built only the first time a message is seen. A message that
  never repeats no longer takes a slot in the recent-message lookup, so it can't push a template
  out. On the benchmark machine, storm detection adds about 35 ns to a templated log call (was
  about 110 ns) and about 290 ns to a concatenated one (was about 760 ns). `logctl storms` shows
  the same fingerprints and messages as before (issue #147).
- **The rule check costs nothing when no rule applies.** Every log line that reaches a handler
  went through the `drop`/`trim` rule check, which took a lock shared by every logging thread and
  recorded the line in a table, even with no rules attached. Now a line from a logger no rule can
  reach is passed straight through, and lines that a rule does apply to share the remaining
  bookkeeping across 16 locks instead of one (issue #130).

## [0.1.0-alpha.3] — 2026-09-28

The first suppression features: `drop` and `trim` rules, report-only storm detection, a vendor
defaults file, and guided (ask-for-what's-missing) `logctl` commands.
**Evaluation only — not for production.** The override store's and vendor defaults file's on-disk
formats may still change between builds without a migration path.

### Added

- **`logctl storms`** — lists the log storms the agent has detected: a burst of near-identical
  events from one logger (1,000 within 10 s by default, `-Dlogaperture.storm.*` to tune). For each:
  the logger, exception type and normalized message, when it started, how many events, the current
  rate, and whether it is still going. The first occurrence is kept in full, stack trace included.
  `--limit N` shows the worst N; `--json` for scripts. Report-only: nothing is suppressed or
  delayed. `logctl doctor` adds a one-line pointer while a storm is ongoing (issue #26;
  `doc/specs/storm-detection.md`).
- **`logctl add rule drop <logger> …`** — stop a known-noisy message from being logged without
  touching its logger's level, e.g. `add rule drop com.acme.batch.Worker --message-contains "This
  happens a lot"`. Match on the log message (`--message-contains`, `--message-contains-ignore-case`),
  the exception (`--throwable`, `--throwable-message-contains`, `--any-cause`), or both; at least one
  is required. Only events below `--below` (default `ERROR`) are dropped, and FATAL never is. One
  full event is let through every 5 minutes (`--sample-full <duration>`, or `--no-sample-full`),
  and a periodic summary line on the JVM's stderr counts what was dropped (issue #72;
  `doc/specs/drop-rule.md`).
- **`logctl add rule trim <logger> …`** — keep logging a noisy exception but shorten its stack
  trace: a matching event below `--below` is written with a one-line trace and a marker, or the top
  `--frames N` frames; `--collapse-causes` also folds the `Caused by:` chain. Same matchers as
  `drop`, none required. Text formatters only; JSON/XML handlers are left untouched (issue #34;
  `doc/specs/trim-rule.md`).
- **Rules are managed like overrides** — each gets a short id (`r1`, `r2`, …) and the same
  `session` / `for <duration>` / `sticky` tiers as `set logger` (default `for 4h`). A rule reaches
  the logger's descendants, including ones created later. `logctl list rules` shows each rule with
  its tier, expiry and hit count; `logctl reset rule <id>` and `logctl reset rules` remove them, and
  `logctl reset logger X` also removes the rules attached directly to `X`. Rules and storm
  detection need the JUL / JBoss LogManager adapter (WildFly); Logback is not yet supported (issue
  #71; `doc/specs/rule-pipeline-foundation.md`).
- **Vendor defaults file** — start the agent with
  `-javaagent:logaperture-agent.jar=--vendor-defaults=/path/vendor-defaults.yaml` to ship baseline
  logger levels, handler levels, a default-handler list and `drop`/`trim` rules with a product.
  The file's settings apply from startup and become the baseline: `logctl reset` returns to them,
  not to the application's own logging configuration. `logctl list` shows them in a `VENDOR`
  column; `logctl status`, `env` and `doctor` report whether the file loaded. A file with errors
  is rejected as a whole, with every problem listed, and never stops the application from
  starting; `doctor` warns if the JVM's account can write the file. Vendor rules have `vendor:`
  ids and reset the way loggers do (see `logctl alter rule` below) (issues #60, #61;
  `doc/specs/vendor-defaults.md`).
- **`logctl reset … --to-native`** — on `reset logger`, `loggers`, `handler`, `handlers`,
  `default-handler`, `rule` and `rules`: return to the application's own logging configuration, ignoring the vendor
  defaults until restart; a plain `reset` puts the vendor default back (issue #94;
  `doc/specs/reset-to-native.md`). The layers and terms (native configuration, vendor defaults,
  baseline, override, effective level) are now defined in one place, spec §6.6.
- **`logctl alter rule <id>`** — change a rule in place, giving only what changes: `alter rule r3
  --below WARN`, `alter rule r3 --message-contains green`. It keeps its id; the `--no-` options
  (`--no-throwable`, `--no-message-contains`, …) remove an optional part, and a tier (`alter rule
  r3 sticky`) changes how long it lasts. The hit count starts over when what the rule matches
  changes. A vendor rule can be altered too: `reset rule vendor:<id>` puts the vendor's definition
  back, and `reset rule vendor:<id> --to-native` switches it off until restart (issue #96;
  `doc/specs/alter-rule.md`).
- **`logctl export vendor-defaults [--out <file>] [--force]`** — write the next vendor defaults
  file from a running application: the file it started with plus every `sticky` change made on top
  of it (`set … sticky`, `alter rule … sticky`, `add rule … sticky`). Anything reset with
  `--to-native` is left out, and `session`/`for` changes never reach the file. The agent checks the
  file loads before handing it over; `--out` never overwrites an existing file without `--force`
  (issue #62; `doc/specs/vendor-defaults-export.md`). Restarting the same application with the
  exported file hands those sticky settings over to it: each is active once, from the file (no
  `r7` running next to its exported copy), later edits to the file take effect, and the startup
  log lists what was handed over. Exported entries carry a `stateId:` line for this (issue #107;
  `doc/specs/export-round-trip.md`).
- **`logctl list rules --verbose`** — adds an `EXPRESSION` column: each rule's defining options,
  written as `add rule drop|trim` takes them (e.g. `--message-contains "Can't connect"
  --throwable java.net.ConnectException --below WARN --sample-full 5m`), with every default spelled
  out and shell-safe quoting. `list rules --json` always includes it as `expression` (issue #98;
  `doc/specs/list-rules-verbose.md`).
- **Guided `logctl add rule`** — on a terminal, leave out anything `add rule` needs and it asks.
  `logctl add rule '*.Deployer'` lists the matching loggers to pick from (`1,3-5`, `all`), then
  asks drop or trim, what to match, below which level, and how long the rule lasts, with the
  default shown for each. A bare name typed at the prompt, like `Deployer`, finds `*.Deployer`,
  the way a log line prints it. Before applying, it prints the equivalent one-line command to copy
  into a script. Complete commands, scripts without a terminal, and `--yes` never prompt (issue
  #104; `doc/specs/guided-add-rule.md`).
- **Pick the JVM from a list** — with several LogAperture JVMs running, any `logctl` command on a
  terminal lists them numbered and asks which one, then prints the `--pid` to skip the question
  next time. The list, and the "several candidates" table scripts still get (exit 4, unchanged),
  now show when each JVM started and its working directory, so two WildFly servers can be told
  apart (issue #106; `doc/specs/pick-jvm.md`).
- **Pattern targets for `add rule drop|trim`** — `add rule trim '*.Deployer' …` picks from the
  matching loggers on a terminal, or adds one rule to each with `--yes`; `--json` then prints an
  array (issue #104).
- **Guided `logctl list` and `logctl set`** — on a terminal, `logctl list` alone asks whether to
  list loggers, handlers or rules; for loggers, typing a name such as `Deployer` finds every
  matching logger, not only overridden ones. `logctl set` alone, `set logger Deployer`, `set
  handler` and `set default-handler` ask for whatever is missing. Loggers and handlers are picked
  from a numbered list that shows each one's current level, and the equivalent one-line command is
  printed before anything changes. Scripts, `--yes` and `--json` never prompt (issue #116;
  `doc/specs/guided-commands.md`).
- **Guided `logctl reset`** — on a terminal, `logctl reset` alone lists everything currently changed
  (overridden loggers and handlers, rules, an assigned default-handler membership) to pick from;
  `reset logger`, `reset handler` or `reset rule` with no name lists only that kind. Picking a
  sticky item asks once whether to reset it too, and with a vendor defaults file it asks whether
  to go back to the vendor defaults or the application's own configuration, so neither
  `--include-sticky` nor `--to-native` has to be remembered. One `logctl reset …` line per item is
  printed before anything changes (issue #116).
- **Guided `logctl alter rule`** — on a terminal, `logctl alter rule` alone lists the rules to pick
  one, and `logctl alter rule r3` with no changes lists the rule's parts with their current values
  (message, exception, level, sampling or stack frames, lifetime, reason); pick the ones to change,
  answer only those, and the `alter rule` command naming just those changes is printed before it's
  applied. `-` removes an optional part; answers that change nothing apply nothing (issue #116).

### Changed

- **`logctl set logger '<pattern>' <level>` on a terminal lists the matches to pick from** (`1,3-5`,
  `all`, Enter to cancel) rather than asking once to apply to all of them, the same as `add rule`. A
  pattern matching a single logger is applied without asking. More than 30 matches still get the
  all-or-nothing `[y/N]`. Without a terminal, and with `--yes`, nothing changes (issue #116).

### Fixed

- **Piped or scripted `logctl` could be treated as interactive on JDK 22–24**, whose
  `System.console()` returns a console even when input is redirected: `set logger`'s pattern
  confirmation could read its answer from the pipe, and an incomplete `add rule` asked questions
  instead of failing. `logctl` now also checks `Console.isTerminal()` where the JDK has it
  (issue #106).

- **WildFly could abort at startup** (`ModuleNotFoundException: org.jboss.as.standalone`) on
  launches where the JBoss LogManager is on the system class path
  (`jboss.modules.system.pkgs` naming `org.jboss.logmanager`) and the agent installs during
  `premain`. Cause: resolving WildFly's handler names asked JBoss Modules for its boot module
  loader before `org.jboss.modules.Main` had set `module.path`, which fixed that loader with no
  module roots. The resolver now waits for `module.path` (issues #86, #87). `drop`/`trim` rules
  keep applying from the moment the agent installs, including to other agents' startup logging
  that reaches the server's handlers. A new `-Dlogaperture.handlerInstallDelaySeconds=<n>`
  (default `0`) can hold back the handler-level installs (trim rendering, `top`'s byte counting,
  storm detection, the rule pipeline) if a launch ever needs it. See
  `doc/spikes/early-handler-install.md` and `doc/specs/wildfly-deferred-handler-install.md`.

### Known limitations

- `add rule drop|trim` attaches in the first logging context; multi-context attachment is
  [#79](https://github.com/ddeuchert/logaperture/issues/79).
- `trim` doesn't apply to structured (JSON/XML) formatters
  ([#83](https://github.com/ddeuchert/logaperture/issues/83)).
- Storm detection can merge two concurrent throw sites that share a fingerprint
  ([#77](https://github.com/ddeuchert/logaperture/issues/77)).

## [0.1.0-alpha.2] — 2026-09-20

Developer handler workflow, a reworked command surface, and WildFly fixes.
**Evaluation only — not for production.** The override store's on-disk format may
still change between builds without a migration path.

### Changed

- **`logctl` command surface refactor.** `set`, `reset` and `list` are now
  namespaced by target: `logctl set logger <logger> <level>`,
  `logctl set handler <name> <level>`, `logctl reset logger|loggers|handler|handlers`,
  `logctl list loggers|handlers`. The level-named verbs (`debug`, `trace`, ...) are
  retired. `list loggers` shows overrides only by default (`--show-all` for
  everything); `reset loggers --include-sticky` also clears sticky overrides.
  **Breaking:** commands and scripts written for alpha.1 (e.g. `logctl debug <logger>`)
  will stop working and must be updated to the new forms.
- **Pattern targeting is pure selection.** Glob patterns select the loggers a
  command applies to; standing rules are retired.

### Added

- **`AUTO` handler level** — `logctl set handler CONSOLE AUTO` makes a handler
  track the lowest active logger override.
- **`DEFAULT_HANDLERS`** — a deterministic default handler group for handler
  targeting.
- **Squelch warning** — warns when raising a handler's level would silence an
  active logger override.
- **`logctl env`** — read-only environment report for bug reports, including the
  fully-qualified state file path.
- **WildFly test-drive walkthrough** (`doc/wildfly-test-drive.md`).

### Fixed

- WildFly handler-name resolution on newer WildFly (#39) and the readiness gate
  that never passed (#64); boot-time resolver noise (#66); an intermittent
  JBoss LogManager install race.
- Handler override resume resilience across restarts: pending overrides and
  baseline-key migration (#29).
- `StateStore` batches removals in reset and expiry sweeps (#17).
- The adapter's handler-ref maps are pruned when a handler is detached, so repeated
  `/subsystem=logging` reconfiguration no longer grows them without bound
  ([#31](https://github.com/ddeuchert/logaperture/issues/31)).
- `WildFlyContainerIT` runs against any WildFly image (#65).

### Known limitations

- Still no log suppression; see the alpha.1 "Not yet in this build" list.

## [0.1.0-alpha.1] — 2026-09-07

First tagged build. **Evaluation only — not for production.** The override
store's on-disk format may still change between builds without a migration path.

### Added

- **Runtime log-level control.** `logctl set <logger> <level>` and the named
  forms (`debug` / `trace` / `info` / `warn` / `error`), across
  `java.util.logging` (incl. JBoss LogManager) and Logback, on plain
  `java -jar` and standalone WildFly. `--include-children` fans a change out
  over a subtree.
- **Enforced expiry and persistence tiers.** A change reverts on its own timer
  (`for 30m`), lasts the JVM's lifetime (`session`), or survives a restart and
  a WildFly redeploy (`sticky`). The agent re-applies persisted overrides on
  startup and re-asserts them after a `/subsystem=logging` change.
- **`logctl handler <name> <level>`** — set a handler's own level, up or down,
  with the same lifetime tokens; the fix when a raised logger still shows
  nothing because a handler is pinned stricter. A blocking handler on a level
  raise is named in a warning with the exact command to clear it.
- **`ALL_HANDLERS`** — a stable, restart-safe target that fans a handler-level
  change out over every real handler in a context.
- **Real WildFly handler names.** `CONSOLE`, `FILE`, and any dedicated handler
  resolve to their configured names, read in-VM from the running server's own
  `/subsystem=logging` model — no socket, no credentials. Degrades to
  `ALL_HANDLERS`-only where the model can't be read.
- **`logctl handlers`** — the addressable handler catalogue: name, level, sink,
  target file, and any active override.
- **`logctl doctor`** — read-only diagnosis of common logging-config problems:
  unbounded file-handler growth, verbosity left on, duplicate output to two
  persistent handlers, autoflush, and disk headroom vs. current write rate.
- **`logctl top`** — bytes written per logger over the agent's lifetime,
  worst-first, with a projected daily total and the stack-trace-byte fraction.
- **`logctl status`** and **`logctl reset` / `reset --all`** — inspect and undo
  what LogAperture has changed.
- **Governance.** Every mutation is capability-checked and written to a
  hash-chained, tamper-evident audit trail. The agent opens no network
  connections; `logctl` reaches it over the local attach API, UID-gated by the
  operating system.
- **`--json`** on every read command, for scripting and monitoring checks.
- **Evaluation bundle.** `logaperture-<version>.zip` — the agent jar, `logctl`,
  and a WildFly install guide, all marked pre-production.

### Not yet in this build

- Automatic storm collapse or any log suppression, per-rule squelching, budgets,
  the disk guard, capture profiles.
- The Log4j 2 adapter; Spring Boot, Tomcat, and Quarkus JVM mode at depth.
- Branch protection, Maven Central publishing, a signed release.

### Known limitations

- A persisted per-handler `sticky` override, and a `sticky ALL_HANDLERS`
  override, can be lost or mis-reverted across a WildFly restart if handler-name
  resolution loses the race with override resume
  ([#29](https://github.com/ddeuchert/logaperture/issues/29)).
- The adapter's handler-ref maps are not pruned across repeated
  `/subsystem=logging` reconfiguration
  ([#31](https://github.com/ddeuchert/logaperture/issues/31)).

[Unreleased]: https://github.com/ddeuchert/logaperture/compare/v1.1.0-alpha.2...HEAD
[1.1.0-alpha.2]: https://github.com/ddeuchert/logaperture/releases/tag/v1.1.0-alpha.2
[1.1.0-alpha.1]: https://github.com/ddeuchert/logaperture/releases/tag/v1.1.0-alpha.1
[1.0.0]: https://github.com/ddeuchert/logaperture/releases/tag/v1.0.0
[1.0.0-beta.4]: https://github.com/ddeuchert/logaperture/releases/tag/v1.0.0-beta.4
[1.0.0-beta.3]: https://github.com/ddeuchert/logaperture/releases/tag/v1.0.0-beta.3
[1.0.0-beta.2]: https://github.com/ddeuchert/logaperture/releases/tag/v1.0.0-beta.2
[1.0.0-beta.1]: https://github.com/ddeuchert/logaperture/releases/tag/v1.0.0-beta.1
[0.1.0-alpha.3]: https://github.com/ddeuchert/logaperture/releases/tag/v0.1.0-alpha.3
[0.1.0-alpha.2]: https://github.com/ddeuchert/logaperture/releases/tag/v0.1.0-alpha.2
[0.1.0-alpha.1]: https://github.com/ddeuchert/logaperture/releases/tag/v0.1.0-alpha.1
