# Developing LogAperture

How to build, test, run, and debug this project. For *what* the project is and
*why*, see the [README](README.md) and the [design spec](doc/logaperture-spec.md).
For contribution policy — the spec-driven workflow, gitflow branching, issue and branch
rules, copyright headers — see [CONTRIBUTING.md](CONTRIBUTING.md).

## Branches and releases

- **`develop` is the working trunk for the next minor release.** Feature branches for
  it merge here. **Target your pull requests at `develop`**, not `main` (the repo's
  default branch is `main`, so the PR base needs changing) — unless the change is for
  a release line, below.
- **`release/<major>.<minor>` carries a shipped or shipping line** (`release/1.0` for
  1.0.0 and the 1.0.x patches), fixes only. A change whose issue is in a `1.0.x`
  milestone branches from `release/1.0` and uses `--base release/1.0`. After it merges,
  open a pull request `release/1.0` → `develop` and merge it with a merge commit
  (`gh pr merge --merge`), so the fix reaches the next minor; do it whenever the release
  line has commits `develop` lacks, and always before a release from either line. Ordinary
  fixes merge without conflict; the release commit and the bump after it change the
  `pom.xml` versions, so resolve those by keeping `develop`'s version.
  Spec: [doc/specs/release-lines.md](doc/specs/release-lines.md).
- **`main` matches the most recent release.** It advances *only* when a release
  is cut, by merging a pull request from `develop` or a `release/*` branch once that
  branch sits on the release commit. Between releases it does not move, so a clone, the landing
  page, and tooling always show the last shipped state (not in-progress work on
  `develop`). It is the default branch.
- **`main` is protected** by a repository ruleset: no direct pushes, force
  pushes or deletion; changes arrive only through a pull request, merged with a
  merge commit (squash and rebase would rewrite `develop`'s commits); and the
  `from-develop` check (`.github/workflows/release-pr-source.yml`) fails any
  pull request into `main` whose head isn't this repository's `develop` or a
  `release/*` branch. Its
  first-parent history is therefore one merge commit per release, each with the
  same tree as the tagged release commit.
- **Cutting a release:** first re-record the demo recordings with the release
  version's agent in the dev WildFly (`dev/demos/record.sh all`; the fleet films 9–11 also need the
  demo kind cluster, rebuilt from the release's zip with `dev/demos/kind/kindctl.sh up`), watch each one,
  and commit the new `.cast` files; a recording whose output changed may mean the
  guide's example output needs the same update ([dev/demos/README.md](dev/demos/README.md)).
  Then run the **Maven Central dry run** (Actions →
  *Maven Central dry run* → Run workflow, on the branch being released; or add the label
  `central dry run` to a pull request): it builds and signs the
  release version, uploads it to the Central Portal, waits for Central to
  validate it, then drops it, so nothing is published. To add the label, open
  the pull request on GitHub, click the gear next to **Labels** in the
  right-hand sidebar and tick **central dry run** (or run
  `gh pr edit <number> --add-label "central dry run"`). The run shows on the
  pull request's Checks tab and under Actions. To run it again, remove the
  label and add it back. Then open a pull request from the branch being released into
  `main` (`gh pr create --base main --head develop`, or `--head release/1.0`), wait for its checks, merge it
  with a merge commit (`gh pr merge --merge`), and push a tag on the release
  commit on that branch (`v1.0.0-beta.1`, …). `.github/workflows/release.yml` builds, tests and signs
  the release, publishes it to Maven Central (`org.logaperture`: the parent POM,
  `logaperture-agent`, `logaperture-cli` and the `logaperture` zip), then
  publishes a GitHub Release with the zip attached. Publishing to Central is
  permanent; everything before it can be fixed and the tag pushed again.
  A pre-release of a *later* minor (`1.1.0-alpha.1` while 1.0 is still shipping) is cut the same
  way on `develop` but **skips the pull request into `main`**: `main` moves only for the current
  line. Merge `release/1.0` into `develop` first. After such a pre-release is published, update the
  "Try it early" box in `guide/coming-in-1-1.md` on `release/1.0` (docs only: the download and its guide), then run
  the *Docs* workflow from `release/1.0` for version `1.0`
  ([doc/specs/coming-in-1-1.md](doc/specs/coming-in-1-1.md)).
  Afterwards, bump the released branch to its next `-SNAPSHOT` and merge `release/*` forward into `develop`. How it works:
  [doc/specs/maven-central-publishing.md](doc/specs/maven-central-publishing.md).
- **The JBang catalog** (`jbang-catalog.json`, [doc/specs/logctl-jbang.md](doc/specs/logctl-jbang.md))
  is read by JBang from `main` and names one released `logaperture-cli` version. A release cut from
  `develop` (1.1.0, 1.2.0, ...) sets that version to the release before the pull request into `main`;
  there is a short window between that merge and the artifacts reaching Central in which the alias
  cannot resolve, so push the tag straight away. Once the release is on Central, check
  `jbang logctl@ddeuchert/logaperture --version` on a machine that has not built the project. A patch
  cut from `release/1.0` after that must not lose the file: merge `release/1.0` into `develop`
  first, as above, and look for the catalog in the pull request into `main`.
- **Publishing a snapshot:** to let testers try a pull request before the next
  beta, add the label `deploy snapshot` to it (`gh pr edit <number> --add-label
  "deploy snapshot"`). `.github/workflows/snapshot.yml` then builds that commit
  and publishes it as the POM's `-SNAPSHOT` version (the parent POM, agent,
  `logctl` and the zip, unsigned) to Maven Central's snapshot repository,
  `https://central.sonatype.com/repository/maven-snapshots/`. It needs the PR's
  `build` check to be green and refuses a version that isn't a `-SNAPSHOT`.
  Pushing to the pull request or to `develop` never publishes; to publish again,
  remove the label and add it back. A later labeled PR replaces the same version,
  and Central removes snapshots after 90 days. How it works:
  [doc/specs/central-snapshots.md](doc/specs/central-snapshots.md).

### Versioning ([SemVer](https://semver.org)) and what forces a major bump

The agent and `logctl` share one version and release together. The compatibility
contract — post-1.0, any same-major `logctl` works with any same-major agent — is
[spec §11.1](doc/logaperture-spec.md#111-component-versioning-logctl--agent);
read it before changing anything on the control surface. In short, a change needs
a **major** bump if it is anything other than *additive* to the agent's MXBean
interfaces or the `--json` output:

- **Minor/patch (allowed):** new MXBean operation or attribute; a new *optional*
  parameter (new overload or a defaulted field); a new enum member (level,
  capability, audit source); a new field in a `--json` object.
- **Major (breaking):** removing or renaming an operation, attribute, or `--json`
  field; changing a method signature or a parameter's meaning; narrowing or
  retyping a return value or `--json` field; removing an enum member.

Pre-1.0 (alpha/beta) there is no skew guarantee: only an agent and `logctl` from
the same build are a supported pair.

## Prerequisites

| Tool | For |
|---|---|
| **JDK 17** | the whole build (`maven.compiler.release` is pinned to 17); `logctl` needs a JDK, not a JRE (`com.sun.tools.attach`) |
| **Maven 3.9+** | `mvn` on your `PATH` (no wrapper is committed) |
| **Docker** | the real-WildFly integration test, and the `dev/wildfly` environment |
| **Python 3** | `dev/wildfly/wildflyctl.py` and `dev/quarkus/quarkusctl.py` (standard library only — no venv); previewing the user guide (a venv, below) |

## Build and test

```sh
mvn verify        # full reactor: compile, unit tests, integration tests
```

- The reactor is a plain multi-module build; Maven computes build order from the
  dependency graph.
- **`logaperture-it`** holds `WildFlyContainerIT`, which boots a real WildFly via
  Testcontainers. It self-skips when Docker is unavailable
  (`@Testcontainers(disabledWithoutDocker = true)`), so `mvn verify` stays green
  without Docker; CI runs it on an ubuntu runner.
- Work on one module: `mvn -pl <module> -am test` (`-am` also builds its
  dependencies).

### Log4j 2: one cell of the version matrix

The Log4j 2 adapter is tested on a set of Log4j versions, each in three modes (`sync`, `async-loggers`,
`async-appender`): a short set on every pull request (the `log4j2` job in `ci.yml`), the full set and the newest 2.x
release every night (`log4j2-nightly.yml`); see [`doc/specs/log4j2-adapter.md`](doc/specs/log4j2-adapter.md), Slice 8. To
reproduce a failing cell:

```sh
./mvnw -B -pl logaperture-adapter-log4j2,logaperture-agent -am verify \
    -Dlog4j2.version=2.25.5 -Dlog4j2.mode=async-loggers \
    -Dtest='org/logaperture/adapter/log4j2/*Test' -Dit.test='BundledLog4j2*IT' \
    -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false
```

Leave out `-Dlog4j2.version` and `-Dlog4j2.mode` for the defaults (the floor, 2.20.0, `sync`). Trim is expected to be off on
2.25.0 to 2.25.3 and the test asserts that, so a Log4j that fixes or newly has the bug fails its cell.

## User guide

The user guide published at [logaperture.org](https://logaperture.org/) is Markdown in `guide/`,
built with MkDocs Material from `mkdocs.yml` ([spec](doc/specs/user-documentation.md)). The
design docs in `doc/` are not part of it. The Maven build doesn't need Python; previewing the
guide does:

```sh
python3 -m venv .venv-docs
.venv-docs/bin/pip install -r requirements-docs.txt
.venv-docs/bin/mkdocs serve          # http://127.0.0.1:8000/latest/, reloads on save
.venv-docs/bin/mkdocs build --strict # what CI runs: fails on broken links
```

A venv belongs to the Python that made it. After an OS upgrade moves `python3` to a new version,
`.venv-docs/bin/mkdocs` fails with `ModuleNotFoundError: No module named 'mkdocs'`: delete the
venv (`rm -rf .venv-docs`) and run the first two commands again. The pinned versions keep the site
the same as CI's, which builds on Python 3.12.

Run `OFFLINE=true .venv-docs/bin/mkdocs build` before `mvn package` to get the copy the release
zip ships: the next `logaperture-dist` build puts `site/` into the zip's `docs/` folder. Without
`site/`, the zip still builds, with a `docs/README.md` pointing at the website.

The command reference, `guide/reference/logctl.md`, is generated from `logctl`'s help text in
`HelpTopics.java` and committed. After changing the help, regenerate it, or `HelpReferenceTest`
fails the build:

```sh
mvn -pl logaperture-cli test -Dtest=HelpReferenceTest -Dlogaperture.help.regenerate=true
```

The terminal recordings on the guide and the README GIF come from `dev/demos/`
([README](dev/demos/README.md)). `DEMO_GIFS=1 mkdocs build` renders the GIFs, which needs
[agg](https://github.com/asciinema/agg).

`.github/workflows/docs.yml` publishes the guide: `dev` on every push to `develop` that touches it,
and `<major>.<minor>` (aliased `latest`) on a release tag.

## Repository layout

The module list and its rationale are in
[doc/logaperture-spec.md](doc/logaperture-spec.md) §4.6. In short:

- `logaperture-api`, `logaperture-core` — the model and the level-control engine.
- `logaperture-adapter-logback`, `logaperture-adapter-jul` — per-backend
  `LoggingAdapter`s (JUL covers JBoss LogManager and plain `java.util.logging`).
- `logaperture-adapter-log4j2` — the Log4j 2 `LoggingAdapter` and its entry class. Unlike the others
  it is not on the agent jar's class path: its class files are stored in the agent jar under
  `META-INF/logaperture/log4j2/` and defined only by the class-loader detector's bridge loader, so
  it can link against a Log4j that the system class loader cannot see
  ([doc/specs/class-loader-detector.md](doc/specs/class-loader-detector.md), C2). Build the agent
  with `-am` so the adapter is built first.
- `logaperture-container-none`, `logaperture-container-wildfly`, `logaperture-container-quarkus` —
  per-environment `ContainerIntegration`s (detect, discover contexts, wire lifecycle).
- `logaperture-container-jbosslogmanager` — what the JBoss LogManager containers (WildFly, Quarkus)
  share: the readiness gate and the host (`JBossLogManagerContainer`) that takes the container name.
- `logaperture-control-jmx` — the `LevelControlMXBean` surface.
- `logaperture-agent` — the `premain` / `agentmain` entry points.
- `logaperture-cli` — `logctl`.
- `logaperture-it` — real-server integration tests.
- `logaperture-sample-war` — **not part of the product**; a deploy target for
  hands-on WildFly testing (see below).

## Controlling a running JVM with `logctl`

`logctl` attaches to a JVM that has the agent loaded and changes levels live —
no restart, nothing written to any config file.

```sh
mvn -q -pl logaperture-cli -am package -DskipTests     # build the CLI jar
logaperture-cli/bin/logctl --help                      # every command, one screen
logaperture-cli/bin/logctl help set logger             # one command in full
```

Using `logctl` is covered in the [user guide](https://logaperture.org/): installing on a
[plain JVM](guide/get-started/install-plain-jvm.md), the
[quick start](guide/get-started/quick-start.md), and the generated
[command reference](guide/reference/logctl.md).

`logctl` finds the target JVM on its own when exactly one is running with the
agent attached — it filters on the `logaperture.version` system property the
agent sets once installed. It works only for a JVM you could already attach a
debugger to; authorization is the OS's.

## When a `logctl` command may ask

**`--json` and `--yes` mean the command runs as if there were no terminal: it asks nothing and reads
nothing from standard input.** `--json` is an output format and is never consent; only `--yes` is.
The rule and its reasons are in
[doc/specs/cli-transport.md](doc/specs/cli-transport.md#when-logctl-asks).

For a new or changed command:

- Ask only when the `interactive` argument is true. `Main.run` has already made it false for
  `--json` and `--yes`.
- Check it before creating a question, not after printing the list the question is about: without it,
  fail with exit 2 and say what to add.
- Add the command to the `withJson_onATerminal_nothingIsAsked_norReadFromInput` cases in
  `MainRunTest`.

## Local iteration without a container

For agent-bootstrap logic that isn't WildFly-specific (`AgentBootstrap`, the
`none` integration, `JmxRegistrar`), the fastest loop is the **Launch
FixtureApp** config in [.vscode/launch.json](.vscode/launch.json).

`FixtureApp`
(`logaperture-agent/src/test/java/org/logaperture/agent/it/FixtureApp.java`) is a
plain `java -jar`-style SLF4J/Logback app with a known baseline
(`logback-test.xml`: `ROOT` at `INFO`). It logs one line, prints `FIXTURE-READY`,
then blocks on stdin until you press Enter.

1. In the config's `vmArgs`, add:
   `-javaagent:${workspaceFolder}/logaperture-agent/target/logaperture-agent.jar -Dlogaperture.home=${workspaceFolder}/logaperture-agent/target/logaperture-home`
2. Run it (Debug if you also want to breakpoint the agent — `request: launch`
   runs under the debugger from the first instruction, so a `premain` breakpoint
   binds before `premain` runs; no suspend dance needed).
3. Drive it from a terminal: `logctl list loggers org.logaperture.agent.it.fixture --show-all`,
   `logctl set logger org.logaperture.agent.it.fixture.Worker DEBUG`, etc. `FixtureApp` only
   logs once, so confirm changes with `logctl list loggers` / `status`, not console
   output.

---

# Quarkus dev environment

`dev/quarkus/` is the Quarkus counterpart: it runs the sample Quarkus app as a host
process with the agent attached (no container), drives `logctl` against it, and
supports build variants (`quarkus.log.min-level`, a second Quarkus version) and the
VSCode debugger. It needs a JDK, Maven and Python 3, not Docker. Full design:
[doc/specs/quarkus-dev-environment.md](doc/specs/quarkus-dev-environment.md);
quickstart: [dev/quarkus/README.md](dev/quarkus/README.md). Like the WildFly one, it is
not wired into CI; the automated coverage is `QuarkusIT`.

# WildFly integration

`dev/wildfly/` is a committed, VSCode-integrated environment for deploying an
app into a real standalone WildFly with the agent attached, driving `logctl`
against it, and attaching a debugger to the agent. It is the interactive
counterpart to the automated `WildFlyContainerIT`. Full design:
[doc/specs/wildfly-dev-environment.md](doc/specs/wildfly-dev-environment.md);
quickstart: [dev/wildfly/README.md](dev/wildfly/README.md).

**It is not wired into CI.** Automated WildFly coverage is `WildFlyContainerIT`
under `mvn verify`; nothing under `dev/wildfly/` runs in any workflow.

## What it is

A `docker compose` service running the **same pinned image the integration test
uses** — `quay.io/wildfly/wildfly:26.1.3.Final-jdk17`, from the `wildfly.image`
property in the root `pom.xml`. The freshly-built agent and `logctl` jars and a
host `deployments/` directory are bind-mounted in. Ports: `8080` (app), `9990`
(management), `8787` (JDWP).

`dev/wildfly/.env` carries `WILDFLY_IMAGE`; keep it equal to the pom property
(`wildflyctl up` / `status` warn, non-fatally, on drift).

### Docker access

`wildflyctl` shells out to `docker`. On Linux your user must be in the `docker`
group **and your login session must post-date being added to it** — otherwise
every call fails with `permission denied ... /var/run/docker.sock` even though
`getent group docker` lists you. Fix: log out and back in (then relaunch
VSCode). Stopgap for a single terminal: `newgrp docker`, or
`sg docker -c '<command>'`.

## `wildflyctl`

Run from the repo root; the VSCode **WildFly: …** tasks wrap each subcommand.

| Command | |
|---|---|
| `up [--debug-suspend] [--sweep-seconds N] [--build]` | start; builds the agent/CLI jars if missing |
| `down` | stop and remove the container |
| `restart-agent` | rebuild `logaperture-agent`, recreate WildFly (normal mode) to pick it up |
| `deploy [PATH]` | deploy a WAR/EAR (default: the sample); waits for `.deployed` |
| `undeploy [NAME]` | undeploy (default: the sample) |
| `logctl -- ARG…` | run `logctl` inside the container |
| `tail [--lines N]` | follow the container's stdout/stderr (`docker compose logs -f`) — includes the agent's `[logaperture] …` diagnostics |
| `status` | container state + `logctl status` + image-drift check |

## The sample app

`logaperture-sample-war` deploys at context path `/logaperture-sample-war`:

| Method · path | Effect |
|---|---|
| `GET /log` | one burst: TRACE→ERROR via `java.util.logging`, SLF4J, and Log4j |
| `POST /timer/start?periodMs=3000` | a background thread does the same every `periodMs` (500–60000); `&restart=true` replaces a running timer |
| `POST /timer/stop` | stop it |
| `GET /timer/status` | running?, period, tick count |

Every logger is named `org.logaperture.sample.work.Worker`, so one `logctl`
override hits all three frameworks. Fire the endpoints with `curl`, a browser
(the `GET`s), or — with the `humao.rest-client` extension —
[dev/wildfly/sample.http](dev/wildfly/sample.http) ("Send Request" codelens).

End-to-end check that an override changes what reaches the log:

```sh
python3 dev/wildfly/wildflyctl.py up
python3 dev/wildfly/wildflyctl.py deploy
python3 dev/wildfly/wildflyctl.py tail &        # stream the log
curl -X POST 'http://localhost:8080/logaperture-sample-war/timer/start?periodMs=2000'
python3 dev/wildfly/wildflyctl.py logctl -- debug org.logaperture.sample.work.Worker for 2m
#   DEBUG/TRACE lines now appear in the tail; after 2m the verification sweep reverts it
python3 dev/wildfly/wildflyctl.py logctl -- status
curl -X POST http://localhost:8080/logaperture-sample-war/timer/stop
```

## Handler-floor regression check (`ALL_HANDLERS`)

The stock image's `standalone.xml` ships a real handler floor, no config
changes needed: `CONSOLE` is fixed at `INFO` (`FILE` has no explicit level, so
it isn't a blocker). That floor is what `ALL_HANDLERS`
([doc/specs/handler-floor-control.md](doc/specs/handler-floor-control.md))
stands in for on WildFly, and it's exactly what `WildFlyContainerIT`'s
handler-floor tests exercise automatically — this is the same check by hand:

```sh
python3 dev/wildfly/wildflyctl.py up
python3 dev/wildfly/wildflyctl.py deploy
python3 dev/wildfly/wildflyctl.py tail &        # stream the log + [logaperture-audit] lines

# raise the logger past CONSOLE's INFO floor -- the warning names the
# reserved ALL_HANDLERS ref, not an individual handler
python3 dev/wildfly/wildflyctl.py logctl -- set logger org.logaperture.sample.work.Worker TRACE
#   WARN: handler ALL_HANDLERS is at INFO ... logctl set handler ALL_HANDLERS TRACE

curl http://localhost:8080/logaperture-sample-war/log      # TRACE/DEBUG lines still suppressed

python3 dev/wildfly/wildflyctl.py logctl -- handler ALL_HANDLERS TRACE
#   the tail shows one [logaperture-audit] line naming the REAL handler
#   touched (handler=CONSOLE), never one literally named ALL_HANDLERS
curl http://localhost:8080/logaperture-sample-war/log      # TRACE/DEBUG lines now appear in the tail

python3 dev/wildfly/wildflyctl.py logctl -- status         # one ALL_HANDLERS row
python3 dev/wildfly/wildflyctl.py logctl -- status --json | grep -A6 handlerOverrides

python3 dev/wildfly/wildflyctl.py logctl -- handler ALL_HANDLERS reset
python3 dev/wildfly/wildflyctl.py logctl -- reset org.logaperture.sample.work.Worker
python3 dev/wildfly/wildflyctl.py down
```

## Debugging the agent inside WildFly

The container publishes JDWP on **8787**. Two attach configs in
[.vscode/launch.json](.vscode/launch.json):

- **Attach to WildFly (8787)** — for breakpoints in code the agent runs *after*
  boot (the verification sweep, adapter operations). Carries
  `preLaunchTask: "WildFly: up"` (a no-op if already running).
- **Attach to WildFly — premain (8787)** — for stepping through agent
  initialization. **No** pre-launch task. Use it after the
  **WildFly: up (debug-suspend)** task.

### How agent init is structured — two phases, two threads

| Phase | Thread | Path |
|---|---|---|
| **A — premain** | `main` | `LogApertureAgent.premain` → `AgentBootstrap.start` → `WildFlyContainerIntegration.detect()` → `.activate()`, which constructs `JBossLogManagerContainer`, starts the `logaperture-wildfly-detect` daemon, and **returns immediately** |
| **B — install** | `logaperture-wildfly-detect` | `JBossLogManagerReadiness.awaitJBossLogManagerThen` polls the `java.util.logging.manager` property and `Instrumentation.getAllLoadedClasses()` (side channels, never JUL itself) until the property reads `org.jboss.logmanager.LogManager` and jboss-modules has loaded that class; it then makes the first JUL call itself, with the context classloader set to the class's loader → `JulAdapterFactory.forCurrentContext()` → `installContext` → `wireConfigurationListener` → `JmxRegistrar.register` → sets `-Dlogaperture.version` |

Between the two, WildFly's own boot runs (~1s) until jboss-modules loads
JBoss LogManager. The premain gotcha (spec §15.6) is that phase B must not touch
`java.util.logging` before then, and its own first JUL call must run with the
right context classloader (spec: wildfly-support.md, "Detection and the premain gotcha").

### The `-agentlib:jdwp` ordering gotcha

To breakpoint phase A you must catch `premain` before it runs, which needs
`suspend=y`. But **`-agentlib:jdwp` has to come before `-javaagent` on the
command line.** VM_INIT callbacks fire in agent load order, and `libinstrument`
invokes the agent's `premain` from *its* VM_INIT callback. With `-javaagent`
first (the intuitive order), `premain` runs to completion before jdwp's
`suspend=y` takes hold — the debugger attaches too late and the breakpoint never
binds. `dev/wildfly/docker-compose.yml` puts jdwp first for exactly this reason.

Symptom of getting it wrong: the container log shows a `premain` stack trace
*followed by* `Listening for transport dt_socket at address: 8787`. Correct: the
log shows *only* `Listening for transport …` and the container sits at
`health: starting`.

### Procedure

1. **WildFly: down**
2. Set your breakpoint (e.g. `AgentBootstrap.start`) — **before** attaching; the
   debugger pushes breakpoints during the attach handshake, then resumes.
3. **WildFly: up (debug-suspend)** — waits until it prints "the JVM is paused
   before premain", then returns. `docker logs logaperture-wildfly` shows only
   `Listening for transport …`.
4. **Attach to WildFly — premain (8787)** → press Continue. `premain` runs, the
   breakpoint hits.

Phase B has a **60-second readiness budget** (only counted while the VM is
running, not while paused at a breakpoint). Fine for stepping phase A; if you
step slowly through phase B, resume fully before the budget elapses or level
control won't install for that session.

For post-boot code, skip all of the above: **Attach to WildFly (8787)** on a
normally-booted server, breakpoint e.g. `JBossLogManagerContainer.sweepTick` (runs every
`logaperture.sweep.seconds`, default 5 in this environment).

## How the container boot line is assembled

The image ignores `JAVA_OPTS_APPEND`, and a wholesale `JAVA_OPTS` wipes its
`--add-opens`/`--add-exports`. So the compose command appends one line to
`standalone.conf` before the normal boot (same technique as `WildFlyContainerIT`):

```
-agentlib:jdwp=…,suspend=${DEBUG_SUSPEND:-n},address=*:8787   # jdwp first (see above)
-javaagent:/opt/logaperture-agent.jar
-Dlogaperture.sweep.seconds=${LOGAPERTURE_SWEEP_SECONDS:-5}
-Dlogaperture.home=/opt/jboss/wildfly/standalone/tmp/logaperture
```

`-Dlogaperture.home` is required because the image's `$HOME` (`/opt/jboss`) is
not writable by the `jboss` user; without it the agent's state store fails with
`AccessDeniedException` and degrades to session-only persistence.

## Troubleshooting

| Symptom | Fix |
|---|---|
| `permission denied … /var/run/docker.sock` | not in the `docker` group in this session — log out/in, or `sg docker -c` (see *Docker access*) |
| premain breakpoint never hits | attached before setting it, or used **Attach to WildFly (8787)** instead of the **— premain** config, or a stale image — `down`, set breakpoint, `up --debug-suspend`, attach with **— premain** |
| breakpoint hollow / "unverified" | stale agent jar — `mvn -pl logaperture-agent,logaperture-cli -am package`, then **WildFly: rebuild agent + restart** |
| `logctl` says "no LogAperture-enabled JVM" / "ambiguous" | pass `--pid <n>`; inside the container use `wildflyctl logctl -- …` |
| WildFly image differs from CI | `.env` `WILDFLY_IMAGE` drifted from the pom `wildfly.image` — match them |
