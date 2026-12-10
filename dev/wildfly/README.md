# WildFly dev environment

A committed, one-command WildFly for hands-on testing of the LogAperture agent:
deploy an app, drive `logctl`, attach a debugger. This is the interactive
counterpart to the automated `logaperture-it/WildFlyContainerIT`.

**The agent never touches `standalone.xml`.** Its level overrides live only in
the agent's own store, expire on a timer, and are reverted by `logctl reset` —
nothing here is written back into any server- or app-owned config file. That is
the whole point versus changing a level through the WildFly CLI.

Full design: [`doc/specs/wildfly-dev-environment.md`](../../doc/specs/wildfly-dev-environment.md).

## Prerequisites

- **Docker** — you already need it for `mvn verify` (the WildFly IT).
- **Python 3** — standard library only; no venv, no `pip install`.

## Quickstart

From the repo root:

```sh
python3 dev/wildfly/wildflyctl.py up             # build agent+CLI if needed, start WildFly
python3 dev/wildfly/wildflyctl.py deploy         # build + deploy logaperture-sample-war
curl http://localhost:8080/logaperture-sample-war/log

python3 dev/wildfly/wildflyctl.py logctl -- levels org.logaperture.sample
python3 dev/wildfly/wildflyctl.py logctl -- debug org.logaperture.sample.work.Worker for 2m
curl "http://localhost:8080/logaperture-sample-war/log?logger=org.logaperture.sample.work.Worker&level=debug"
                                                  # now the org.logaperture.sample.work.Worker DEBUG
                                                  # line appears; its ancestor categories stay quiet
python3 dev/wildfly/wildflyctl.py logctl -- status

python3 dev/wildfly/wildflyctl.py tail           # follow server.log
python3 dev/wildfly/wildflyctl.py down
```

In VSCode the same actions are **Tasks** (`Terminal → Run Task…`): *WildFly: up*,
*WildFly: deploy sample*, *WildFly: logctl…* (prompts for arguments),
*WildFly: tail server.log*, *WildFly: down*.

## The sample app

`logaperture-sample-war` (a reactor module) deploys at
`/logaperture-sample-war`:

| Request | Effect |
|---|---|
| `GET /log` | logs one line — see query parameters below |
| `POST /timer/start?periodMs=3000` | starts a background thread logging a TRACE→ERROR burst via `java.util.logging`, SLF4J and Log4j every `periodMs` (500–60000) |
| `POST /timer/stop` | stops it |
| `GET /timer/status` | running?, period, tick count |

To mimic a slow-starting application, set `SAMPLE_STARTUP_DELAY_SECONDS` before `up`: the sample
holds its deployment for that long (default 0), keeping `server-state` at `starting`. Add
`HANDLER_NAMES_DEBUG=true` to trace how WildFly handler names are resolved
(`doc/spikes/wildfly-early-handler-names.md`).

```sh
SAMPLE_STARTUP_DELAY_SECONDS=60 HANDLER_NAMES_DEBUG=true python3 dev/wildfly/wildflyctl.py up
```

`GET /log` takes four optional query parameters, all defaulted so a bare
`GET /log` works out of the box:

| Parameter | Default | Also accepts |
|---|---|---|
| `logger` | `org.logaperture.log` | any logger name |
| `message` | `Message` | any text |
| `level` | `info` | `trace`, `debug`, `warn`, `error` |
| `implementation` | `slf4j` | `jul`, `log4j` |

`logger` doesn't just log through its own name — it logs through every
dot-separated category above it too, so the default request logs through
`org`, `org.logaperture` and `org.logaperture.log`, one line each. That gives
a pattern override anywhere in that ancestry (`logctl debug 'org.logaperture.*'`,
say) a real logger registered to land on, not just an exact match on the leaf.
Requests share ancestor categories (`org`, `org.logaperture`, ...), so running
several `sample.http` requests back-to-back also builds up overlapping
loggers useful for testing standing-rule precedence.

That ancestry also makes a good place to feel the difference between a bare
logger name and a trailing-wildcard pattern: `logctl debug
org.logaperture.demo.Checkout` overrides only that one logger, while `logctl
debug 'org.logaperture.demo.*'` reaches every logger under that category —
now, and any discovered later (up to the sweep interval before a brand-new
one is picked up; dev default is `--sweep-seconds 5`, prod default 30s) —
each with its own audited override. See
[`doc/specs/pattern-level-targeting.md`](../../doc/specs/pattern-level-targeting.md)'s
"Bare name vs. trailing wildcard" for the full explanation.

An unrecognized `level` or `implementation` is a 400, not a silent fall back
to the default. The timer's burst always targets
`org.logaperture.sample.work.Worker` across all three frameworks — one
`logctl` override target hits all three. It lets you watch a `for`
override expire (and the verification sweep re-apply drift) without hitting an
endpoint by hand.

Fire the endpoints from `curl` (above), a browser (the `GET`s), or — with the
**REST Client** extension — [`sample.http`](sample.http), which has a
"Send Request" link above each one.

## Debugging the agent

The container publishes JDWP on **8787**. Two VSCode launch configs:

- **Attach to WildFly (8787)** — for breakpoints in code the agent runs *after*
  boot (the verification sweep, the JUL adapter, the override applier). Runs
  *WildFly: up* first (a no-op if already running), then attaches.
- **Attach to WildFly — premain (8787)** — for stepping through agent
  initialization. Run **WildFly: up (debug-suspend)** first (or `wildflyctl up
  --debug-suspend`); the JVM boots suspended and waits. Then launch this config
  (it has no pre-launch step), set a breakpoint in `AgentBootstrap.start`,
  `WildFlyContainerIntegration.detect` / `.activate`, or
  `WildFlyLogManagerReadiness`, and resume.

## `wildflyctl` commands

| Command | |
|---|---|
| `up [--debug-suspend] [--sweep-seconds N] [--build] [--hub [FLEET]] [--vendor-defaults FILE [--vendor-defaults-writable]]` | start; builds the agent/CLI jars if missing. `--hub`: see below |
| `down` | stop and remove the containers (the hub's too) |
| `restart-agent [--vendor-defaults FILE [--vendor-defaults-writable]]` | rebuild `logaperture-agent`, recreate WildFly (normal mode) to pick it up |
| `deploy [PATH]` | deploy a WAR/EAR (default: the sample); waits for `.deployed` |
| `undeploy [NAME]` | undeploy (default: the sample) |
| `logctl -- ARG…` | run `logctl` inside the container |
| `hub -- ARG…` | run `logctl` in the hub's container, after `up --hub`: `hub -- --fleet wildfly-dev status` |
| `tail [--lines N]` | follow `server.log` |
| `status` | container state + `logctl status` + image-version drift check |
| `plain-up` / `plain-down` | (re)create / remove a second WildFly **without the agent** on :8081, the sample deployed; the target of the dynamic-attach demo (`dev/demos/attach.sh`) and of trying `logctl attach` by hand. `docker exec logaperture-wildfly-plain …` |

Deploy your own app with `wildflyctl deploy path/to/app.war`, or just drop an
archive into `dev/wildfly/deployments/` (git-ignored).

## Vendor defaults

To start the agent with a vendor defaults file
([`doc/specs/vendor-defaults.md`](../../doc/specs/vendor-defaults.md)):

```sh
python3 dev/wildfly/wildflyctl.py up --vendor-defaults dev/wildfly/vendor/example-vendor-defaults.yaml
```

`wildflyctl` copies the file into `dev/wildfly/vendor/.active/`, mounts that
read-only at `/opt/logaperture-vendor/`, and adds
`=--vendor-defaults=/opt/logaperture-vendor/<file>` to the `-javaagent` line. It
recreates the container every time, so an edited file takes effect on the next
`up`. An `up` (or `restart-agent`) without the option starts with no vendor file.
Add `--vendor-defaults-writable` to mount the copy writable by the server, which is
what `logctl doctor`'s writable-file warning looks for.

Other files you put in `dev/wildfly/vendor/` are git-ignored; only the example is
tracked.

## A LogAperture Hub

To run WildFly as a managed node of a fleet
([`doc/specs/hub-wildfly.md`](../../doc/specs/hub-wildfly.md)):

```sh
python3 dev/wildfly/wildflyctl.py up --hub            # fleet wildfly-dev; or --hub orders
python3 dev/wildfly/wildflyctl.py deploy
python3 dev/wildfly/wildflyctl.py hub -- --fleet wildfly-dev set logger org.logaperture.sample DEBUG for 10m
```

`--hub` starts a hub in a second container (`logaperture-hub`, the `hub` compose profile) on this
project's network, from `logaperture-hub/target/logaperture-hub.jar` (built if missing, or with
`--build`), and adds `--hub=https://hub:8443/?fleet=…`, its pin and the join token to WildFly's
`-javaagent` line. The first time, it makes the hub's key, join token, `hub.conf` and storage in
`dev/wildfly/hub/.active/` (git-ignored), and runs `logctl hub setup` and `serve`; they are kept across
`down`, as a real hub's are. Delete that folder to start a hub afresh. The server is then managed:
`wildflyctl logctl -- …` is refused, and changes go through `wildflyctl hub -- --fleet … …`.

`restart-agent` doesn't keep `--hub`; run `up --hub` again instead.

## WildFly version

Pinned by `WILDFLY_IMAGE` in [`.env`](.env). The **source of truth** is the
`<wildfly.image>` property in the repo-root `pom.xml` (also used by
`logaperture-it`, so debugging happens in the same image CI tests). `wildflyctl
up` / `status` print a non-fatal warning if the two drift; fix `.env` to match.

## Not wired into CI

This is a local developer aid. Automated WildFly coverage is
`WildFlyContainerIT` under `mvn verify`; nothing here runs in any workflow.
