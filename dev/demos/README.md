# Demo recordings

Scripted terminal recordings of LogAperture fixing a problem, for the guide and the README.
Each is a short story run against the [dev WildFly](../wildfly/README.md) and recorded with
asciinema: the server console on top, `logctl` below. Design:
[`doc/specs/demo-recordings.md`](../../doc/specs/demo-recordings.md).

| Story | Script | Recording | Shown on |
|---|---|---|---|
| Why don't I see my TRACE? | [`why-no-trace.sh`](why-no-trace.sh) | `guide/assets/demos/why-no-trace.cast` | guide home, Quick start step 4, README GIF |
| Debug one package for a while | [`debug-for-a-while.sh`](debug-for-a-while.sh) | `guide/assets/demos/debug-for-a-while.cast` | How-to: Raise a log level |
| Something is flooding the log | [`flood.sh`](flood.sh) | `guide/assets/demos/flood.cast` | How-to: Silence noise |
| Stack traces are burying the log | [`trim.sh`](trim.sh) | `guide/assets/demos/trim.cast` | How-to: Silence noise |
| What is bursting? | [`storm.sh`](storm.sh) | `guide/assets/demos/storm.cast` | How-to: Log storms |
| Is my logging config going to hurt me? | [`doctor.sh`](doctor.sh) | `guide/assets/demos/doctor.cast` | How-to: Find where the disk goes |
| Ship what you tuned | [`export.sh`](export.sh) | `guide/assets/demos/export.cast` | Vendors: Vendor defaults |
| Try it, no restart | [`attach.sh`](attach.sh) | `guide/assets/demos/attach.cast` | How-to: Try LogAperture without a restart |
| Every instance at once | [`fleet-every-instance.sh`](fleet-every-instance.sh) | `guide/assets/demos/fleet-every-instance.cast` | Fleets: Change and read a fleet |
| A new instance starts with the fleet's settings | [`fleet-new-instance.sh`](fleet-new-instance.sh) | `guide/assets/demos/fleet-new-instance.cast` | Fleets: Manage a fleet |
| `--target`, no hub needed | [`target.sh`](target.sh) | `guide/assets/demos/target.cast` | How-to: Run a command on several instances |

## Prerequisites

- The dev WildFly up with the sample deployed: `python3 dev/wildfly/wildflyctl.py up`, then `deploy`.
- `tmux`, `asciinema` 3 (`dnf install asciinema`), `perl`, `curl`.
- With podman's `docker` shim (Fedora's `podman-docker`) rather than Docker:
  `sudo touch /etc/containers/nodocker`, or its "Emulate Docker CLI" notice ends up in the
  recording. `record.sh` checks and stops if it is still printed.
- To preview the README GIF: [agg](https://github.com/asciinema/agg/releases) on the `PATH`.
- For the last three (several instances): `kind`, `kubectl` and `jq`, and the demo cluster up. After
  `./mvnw install -DskipTests`, `dev/demos/kind/kindctl.sh up` creates the kind cluster
  `logaperture-demos` (about eight minutes the first time, most of it building and loading the images) with LogAperture Hub and the demo shop twice:
  three instances in fleet `shop` (namespace `fleet-demo`), and an unmanaged copy for `--target`
  (namespace `shop`). Run `up` again after a rebuild; `kindctl.sh down` deletes it. `record.sh all`
  skips these stories, and says so, when `kind` isn't installed. If the cluster doesn't start while
  another kind cluster runs, raise the inotify limit:
  `sudo sysctl fs.inotify.max_user_instances=512` (kind's known issue).

## Record

```sh
dev/demos/record.sh all             # every story, into guide/assets/demos/
dev/demos/record.sh why-no-trace    # one story
```

`all` takes about six minutes. Before each story, `record.sh` resets every
logger, handler and rule (sticky ones too) and starts the sample's demo shop
(`POST /logaperture-sample-war/demo/start`); afterwards it resets again and stops the shop.
**Don't record against a server whose overrides you want to keep.**

A story checks its own effect: `wait_for` waits for a line to reach the console pane, and
`expect_absent` checks one hasn't yet. A failed check prints what the console showed and writes
no `.cast`, so a broken demo can't be committed by accident.

Watch the result before committing it:

```sh
asciinema play -i 1 guide/assets/demos/why-no-trace.cast
```

or build the guide (`mkdocs serve`) and play it there. `DEMO_GIFS=1 mkdocs build` also writes
`site/assets/demos/*.gif`, the README's GIF.

## Rehearse

```sh
dev/demos/record.sh --rehearse why-no-trace
```

plays the story in your terminal (at 120×32, whatever its size) and waits for a key at every
pause. Nothing is written.

## A story on the agent-less server

An attach lasts until the JVM stops, so story 8 ([`attach.sh`](attach.sh)) can't use the dev WildFly,
which starts with `-javaagent`. A line `DEMO_SERVER=plain` in a story makes `record.sh` run
`python3 dev/wildfly/wildflyctl.py plain-up` first: a second WildFly, created fresh, without the agent,
on port 8081 with the sample deployed. The console pane, `logctl`, the shop switch and `jps` then run
against it, the dev WildFly is left alone, and `plain-down` removes it afterwards. `record.sh` needs
`logaperture-cli.jar` built (it builds it when missing). `plain-up` and `plain-down` can be run by hand
too, to try an attach on your own.

## Write a story

A story is a `story()` function made of the steps in [`lib.sh`](lib.sh): `say` (a typed
`# comment`), `run` (type a command, run it, pause), `hold`, and the checks `wait_for`,
`wait_gone`, `expect_absent` and `expect_output`. An optional `before_recording()` runs before
recording starts, with the shop already running (`flood.sh` starts the flood there).
`logctl` in a story runs inside the WildFly container, but the screen shows it as a user types
it. Add the script's name to `stories` in `record.sh`.

Every recording also gets a film on the guide's [Now Showing](../../guide/now-showing.md) page:
a paragraph on when you'd need it, the embed, and a breakdown of each `run logctl …` command.
The guide build fails until it has one, and again whenever a story's commands change without
its breakdown.

Keep the whole bottom pane to 19 lines (a story that needs more can shrink the console with a line
`DEMO_CONSOLE_ROWS=6` in its script, which `record.sh` reads: [`export.sh`](export.sh) does, because
its export is 16 lines, and has 25), so the last frame (the guide's poster and the GIF's
held frame) shows the story from its first line. Open by saying what is running, since the GIF
has no page around it. Keep it to one problem and its fix, under 90 seconds, with generic names
(`com.example…`) and the sample's demo shop as the application. Never record a real system.

## Files

| File | |
|---|---|
| `record.sh` | sets up tmux and the server, runs asciinema, writes the `.cast` |
| `run-story.sh` | runs a story in the bottom pane |
| `console.sh` | the top pane: the WildFly console, one row per line |
| `lib.sh` | the steps a story is written in |
| `tmux.conf` | the recordings' tmux settings, on a socket of their own |
