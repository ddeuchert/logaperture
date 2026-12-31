# Exec fan-out: one `logctl` command across a cluster's instances

Status: **signed off 2026-12-02, decisions E1 to E14 all agreed.** Implementation started 2026-12-04
against stand-ins for `az`, `ssh` and `kubectl`. Open questions O1 to O6 are checked before or during
implementation. O1, O6 and the timings behind E7's defaults need the Azure test kit, which is blocked by
App Service plan-creation throttling (as for #259's facts in [#444](https://github.com/ddeuchert/logaperture/issues/444)),
so they are checked before 1.1.0 ships rather than before the code merges.
Issue: [#429](https://github.com/ddeuchert/logaperture/issues/429). Release `1.1.0` (moved from 1.2.0 on 2026-12-04, with #259).
Parent spec: [`doc/logaperture-spec.md`](../logaperture-spec.md) §8.2 (the agent never listens),
§9.9 (no outbound connections), §11.1 (the `--json` surface is additive-only within a major), §18.6
(the container and Kubernetes story).
Depends on: [#259](https://github.com/ddeuchert/logaperture/issues/259) (per-instance state on a
shared `/home`), which ships first or with this feature (E11). Merged 2026-12-04 (PR #443) for 1.1.0.
Builds on: [`instance-identity.md`](instance-identity.md) (#260, the name each row shows),
[`cli-transport.md`](cli-transport.md) (discovery, output and exit codes).
Needs, on App Service's built-in Java stack: [`attach-on-shared-storage.md`](attach-on-shared-storage.md)
(#468), since the application runs from the `/home` share, where a plain attach fails.
Related: the State Configuration Service spike
([`doc/spikes/state-configuration-service.md`](../spikes/state-configuration-service.md), #428).

## Functional summary

After this feature, the user will be able to:

- Run a `logctl` command on every instance of an App Service app, or every pod of a Kubernetes
  workload, in one go: `logctl --target appservice:my-rg/orders set logger org.acme DEBUG for 30m`.
- See one result per instance, named as `az webapp list-instances` or `kubectl get pods` names it,
  with the instances that failed shown as failures rather than hiding the rest.
- Pick some of the instances with `--instance`.
- Get the whole result as one JSON document with `--json`, and an exit code that says whether every
  instance succeeded.
- Do all this with their own `az` or `kubectl` sign-in and rights: `logctl` stores no credential,
  and nothing new runs on the instances.

Guide pages changed: [`logctl` reference](../../guide/reference/logctl.md) (generated),
[JSON output](../../guide/reference/json-output.md), a new how-to page,
`guide/how-to/several-instances.md` (setup on App Service and Kubernetes, and examples).

## Why

A clustered application runs many copies of one JVM: 13 instances of one app in the first target
App Service Environment, a Deployment's pods on AKS. Today `logctl` acts on one JVM on the machine
it runs on. To raise a level on all 13, an operator opens 13 SSH sessions and types the command 13
times, and nothing checks that every instance got it.

The State Configuration Service (#428) will fix this properly for nodes that join one, including
instances that start later. It needs a server, a disk and a decision to manage the nodes. Exec
fan-out needs none of that: it reuses the remote shell the platform already gives operators. It was
agreed on 2026-11-28 to ship it first and keep it small (#429 Q6).

## Scope

**In scope:**

- Azure App Service on Linux, including an App Service Environment: the built-in Java stack, and
  custom containers that follow Microsoft's SSH setup.
- Kubernetes, through `kubectl exec` into the application container.
- Commands that take `--json` and need no question (E3).
- One merged result: text and `--json`, with an exit code for partial failure.
- `sticky` changes through `appservice`, once #259 keys persisted state per instance on the shared
  `/home` (E11).

**Out of scope:**

- **Any change to the agent.** The instance runs the ordinary `logctl`, which attaches as it does
  today.
- **Instances that start later.** A new instance doesn't get the change. Converging them is the
  State Configuration Service's job (#428).
- **Nodes managed by a State Configuration Service.** They refuse direct `logctl` (rule #13 in the
  spike, agreed 2026-11-30), so fan-out to them fails per instance, with that refusal. This
  replaces the "fallback when the SCS is down" role in #429 Q6.
- `kubectl debug` with an ephemeral container (E6), Windows App Service, other platforms (Container
  Apps, ECS, Cloud Run), and a node-side `logctl` older than this release (E12).

## Behaviour

### The target (E1)

`--target <platform>:<address>` is a global option, like `--pid`. With it, the command runs on the
target's instances instead of a local JVM, and `--pid` is refused.

| Platform | Address | Example |
|---|---|---|
| `appservice` | `<resource-group>/<app>`, or `<resource-group>/<app>/<slot>` for a deployment slot | `appservice:orders-rg/orders` |
| `k8s` | `[<namespace>/]<kind>/<name>`, where kind is `deployment`, `statefulset` or `daemonset` (`deploy`, `sts`, `ds`). The namespace defaults to the current context's. | `k8s:shop/deploy/orders` |

The Azure subscription and the Kubernetes context are whatever `az` and `kubectl` currently use.
`--target` doesn't add its own: the operator switches them with `az account set` and
`kubectl config use-context`, as for any other `az` or `kubectl` command.

`--instance <name>[,<name>…]` keeps only the named instances. Names are the
platform's own: the App Service instance id, or its first characters when one instance has them
([`instance-identity.md`](instance-identity.md) I11, #524), or the pod name. An unknown name is an error before anything
runs (exit 2), so a typo can't silently skip an instance.

### Listing the instances

- **App Service:** `az webapp list-instances -g <rg> -n <app> [--slot <slot>]`.
- **Kubernetes:** `kubectl get <kind> <name> [-n <ns>]` for the workload's `matchLabels` selector (a
  go-template, since `logctl` has no JSON reader), then `kubectl get pods -l <selector> [-n <ns>]`.
  Only pods whose phase is `Running` are used; the others are listed as skipped, with their phase, so a
  pod that is still starting isn't silently missed. A pod being deleted is skipped as `Terminating`. A
  workload whose selector uses `matchExpressions` can't be followed yet: listing fails (exit 9) and
  says to use `--instance` with the pod names.

If `az` or `kubectl` is missing, isn't signed in, or can't see the target, `logctl` stops before
running anything, with the tool's own message (exit 9, E9). The same goes when the target has no
running instance (or `--instance` keeps none).

### Running the command on each instance (E4, E5)

**App Service:** for each instance, `logctl` starts
`az webapp create-remote-connection -g <rg> -n <app> --instance <id> --port <free port>`, which opens
a tunnel from a local port to the instance's SSH server (port 2222). It then runs the system `ssh`
through the tunnel as `root`, with App Service's fixed SSH password supplied through
`SSH_ASKPASS` (never on a command line), runs the node-side `logctl` there, and closes the tunnel.
The tunnel goes through the app's SCM (Kudu) site. On an internal (ILB) App Service Environment that
site is reachable only inside the virtual network, so `logctl` has to run from there: a jump box,
or a workstation on a VPN with the ASE's DNS zone.

**Kubernetes:** `kubectl exec -n <ns> <pod> -c <container> -- <node-side logctl> …`. The container is
the pod's default container (the `kubectl.kubernetes.io/default-container` annotation, else the
first, as `kubectl exec` itself picks it), or `--container <name>`. `kubectl`'s own failures (the pod
went away, `exec` not allowed) are told apart from the node-side `logctl`'s by their `Error from
server` or `error:` prefix, and have no exit code in the result; the `command terminated with exit code
N` line `kubectl` adds is dropped.

**The node-side command** is the operator's command line with `--target`, `--instance`,
`--parallel` and the other fan-out options removed. `--json` stays if the operator gave it (E2).
`--yes` is passed on when the operator gave it or confirmed (E8), to the commands that take it
(`set logger`, `add rule`, `apply recipe`); on the operator's side `--yes` is accepted with any command
that changes something. `--reason` is always passed to a command that takes one, with the operator's
identity added (E10), even when the operator gave none. Arguments are quoted for the remote shell, so a
reason with spaces or quotes arrives unchanged. (`kubectl exec` passes them as separate arguments, with
no shell, so they need no quoting there.)

**Where the node-side `logctl` is** (E5): fan-out needs `logctl` at a known path on every
instance, and doesn't care how it got there. On App Service it tries, in order,
`/home/logaperture/bin/logctl` and `/mnt/logaperture/bin/logctl`; in a Kubernetes container,
`logctl` on the `PATH`. `--remote-logctl <path>` overrides them. An instance where none is found
fails with a message naming the paths tried.

The guide states that requirement and the usual ways to meet it, without tying them to one tool:

- **App Service, once per app:** unpack the release into `/home/logaperture`. `/home` is shared by
  every instance of one app (on a custom container, only with `WEBSITES_ENABLE_APP_SERVICE_STORAGE`
  set) and survives redeploys, which replace only `/home/site/wwwroot`.
- **App Service, once for many apps:** an Azure Files share mounted into each app at
  `/mnt/logaperture`.
- **Inside the application's own package or image,** which keeps `logctl` at the agent's version.
- **Kubernetes:** in the image, or an `emptyDir` filled by an init container.

Step-by-step how-to pages for particular tools (Terraform, Ansible, pipelines) are later work
([#442](https://github.com/ddeuchert/logaperture/issues/442)).

The node-side `logctl` finds the JVM as it does today. A container normally has one; if it finds
several, that instance fails with exit 4 and the table, like any other failure.

### Parallelism and time limits (E7)

Up to `--parallel <n>` instances run at once (default 8). Each has `--instance-timeout <duration>`
(default 2m) from starting its tunnel or `exec` to the reply. An instance that runs out of time is
stopped and shown as failed ("no reply within 2m"); its change may or may not have been applied, and
the row says so. Ctrl-C stops every instance still running, closes the tunnels, and prints what
finished.

### What the operator sees (E2)

Text: one section per instance, in the order the platform listed them, headed by its name, then the
node-side output exactly as that instance's `logctl` printed it, then a summary line. Success or
failure comes from the node-side exit code, so the operator's side doesn't need to understand each
command's output.

Illustrative (the node-side lines stand in for whatever that command prints):

```
=== 5c9d1e…a07f ===
Set io.undertow.request to DEBUG for 30m (until 06:11:00 UTC).

=== 8b21f0…3c44 ===
Set io.undertow.request to DEBUG for 30m (until 06:11:01 UTC).

=== d07a9e…91be ===
FAILED (exit 5): couldn't attach to the JVM: run it as the user running the JVM.

2 of 3 instances done, 1 failed.
```

`--json`: one document, shared with the State Configuration Service later (#429 Q7):

```json
{
  "target": "appservice:orders-rg/orders",
  "instances": [
    { "instance": "5c9d1e…a07f", "exitCode": 0, "result": { "overrides": [ … ] }, "error": null },
    { "instance": "d07a9e…91be", "exitCode": 5, "result": null,
      "error": "couldn't attach to the JVM: run it as the user running the JVM." }
  ],
  "skipped": [ { "instance": "orders-7d9f6c5b8-x2lqp", "reason": "Pending" } ],
  "succeeded": 2,
  "failed": 1
}
```

`result` is exactly what the node-side `logctl --json` printed for that command, as described on
the JSON output page, embedded unchanged. If it isn't one JSON value, the instance is shown as
failed ("the reply wasn't JSON"), with the text in `error`. A failure the operator's side detects (the tunnel didn't open, no reply in
time) has `exitCode` `null` and the reason in `error`.

### Changes ask first (E8)

A command that changes something, run on a terminal, first lists the instances (and the skipped
ones) and asks, naming the command as typed:
`Run 'set logger io.undertow.request DEBUG for 30m' on 13 instances of orders? [y/N]`. (Amended
2026-12-04: one wording for every command, rather than a summary per command.) The check that `--yes`
is needed comes before listing, so nothing is listed or run without it. `--yes` skips the question.
Off a terminal or with `--json`, a change needs `--yes`, as a pattern or recipe already does (exit
2 without it). Read-only commands don't ask.

### Exit codes (E9)

| Code | Means |
|---|---|
| `0` | Every instance succeeded. |
| `8` | **New.** Some instances succeeded and some failed, or the instances failed with different codes. |
| *the instances' code* | Every instance failed with the same code (for example `5` on every instance). |
| `9` | **New.** `logctl` couldn't list the target's instances: `az` or `kubectl` is missing, not signed in, or can't see the target. Nothing ran. |
| `2` | The command line is wrong, including an unknown `--instance` name or a change without `--yes` off a terminal. Nothing ran. |

Skipped Kubernetes pods (not `Running`) don't count as failures. An instance that never answered
(no tunnel, no reply, a reply that wasn't JSON) has no exit code, so it counts as a code of its own:
if every instance failed that way, the exit code is `8`, not a shared code.

### Who made the change (E10)

The node-side audit line names the operating-system user the JVM runs as (`principal`), as today,
and the instance (#260). It can't name the operator: the remote shell runs as `root` on App Service
and as the container's user on Kubernetes. The operator's `logctl` therefore adds the operator's
platform identity to the reason: `--reason "incident 4412"` arrives as
`reason=incident 4412 (via logctl --target, by ops@example.com)`. The identity is the signed-in
`az` account or the Kubernetes user from `kubectl auth whoami`, or is left out when neither says.

### Help

`--target` is in the global options of `logctl --help`, pointing at a `logctl help target` topic with
the rest (`--instance`, `--parallel`, `--instance-timeout`, `--container`, `--remote-logctl`), so the
overview still fits on a screen. The topic has no examples: each would be another command's (`status`,
`set logger`) and lead back to that topic; the guide's how-to page has them.

### Slices

1. **The engine and Kubernetes:** the options, the node-side command, parallel runs with time limits
   and Ctrl-C, merged text and JSON, exit codes, the confirmation and the reason. Kubernetes through
   `kubectl exec`. Tested with stand-ins.
2. **App Service:** the tunnel and `ssh` (E4), the usual `logctl` paths (E5), operator from `az`.
   Implementation notes (2026-12-04): the tunnel counts as open once its local port accepts a TCP
   connection; if `az` exits first, the instance fails with `az`'s last line. `ssh` exit 255 is `ssh`'s
   own failure (login, connection), shown without an exit code. The remote shell runs
   `for p in <paths>; do if [ -x "$p" ]; then exec "$p" <args>; fi; done`, every argument in single
   quotes, and prints a marker and exits 127 when none is found. `ssh`'s command line asks only for
   `sh -s`; the command goes on `ssh`'s standard input, so no client-side quoting touches it (#447). The askpass program is a temporary
   script (`.cmd` on Windows, where `az` is started as `az.cmd`); the Windows path is untested. The
   operator is `az account show --query user.name`.
3. **Checks on real platforms:** a local `kind` cluster, then the Azure test kit (O1, O6, E7's
   timings), and the guide's captured examples.
   **Kubernetes, done 2026-12-04** on kind v0.33.0 (Kubernetes from kubectl v1.37.3), a Deployment of 3
   pods (`eclipse-temurin:21-jdk`, a JUL app with the agent, the release unpacked in
   `/opt/logaperture`): `status`, `set logger … for 30m --yes`, `list loggers --instance`, `--json`,
   `reset loggers --yes`, the prompt on a real terminal (n and y), a change without `--yes` (exit 2), an
   unknown `--instance` (exit 2), one pod whose `logctl` was broken (exit 7 then, 8 after the renumbering below; the others done), a `Pending`
   pod (skipped and named), Ctrl-C (every instance stopped, results printed, no `kubectl` left running),
   and the audit line on each pod (`reason=incident 4412 (via logctl --target, by kubernetes-admin)`).
   One command on 3 pods took about 1.7 s. Found: `bin/logctl` linked onto the `PATH` can't find its
   jar ([#445](https://github.com/ddeuchert/logaperture/issues/445)); the image put `bin` on the `PATH`
   instead. **App Service** waits on the Azure test kit.

### Code review, 2026-12-04

A review of PR #446 changed these:

- **Fan-out options without `--target`** (`--instance`, `--parallel`, …) are a usage error, not
  ignored, so a forgotten `--target` never changes the JVM on the operator's own machine.
- **An instance whose run throws** (a temporary file that can't be written) fails alone; the others'
  results are still shown.
- **App Service ports:** each tunnel's local port is handed out once per run, and a port counts as open
  only while that instance's own `az` is still running a moment later, so an `ssh` can never go through
  another instance's tunnel or another program's port.
- **Ctrl-C** starts nothing new, tunnels included; at the question or while listing, `logctl` exits at
  once rather than waiting to print results.
- **`alter rule`** (E10): `--reason` replaces the rule's own reason there (alter-rule.md A2), so the
  operator's identity is added only to a reason the operator gives; otherwise no `--reason` is passed and
  the rule's reason is kept.
- **OpenSSH older than 8.4** is refused before anything runs (exit 9): it reads the password from the
  terminal instead of `SSH_ASKPASS`, so every instance would wait for a password nobody types.
- **Exit codes** renumbered to 8 and 9 (E9).
- **A Windows client** passed an argument with a double quote incorrectly
  ([#447](https://github.com/ddeuchert/logaperture/issues/447)): Java puts an argument with a space in
  `"…"` without escaping a `"` inside it, and the program splits its command line by the C runtime's
  rules. Fixed two ways. App Service sends the remote command on `ssh`'s standard input (`ssh … sh -s`),
  where no quoting applies. Every `kubectl` argument (the `exec` command and the listing templates,
  which hold `"` too) is escaped and quoted by the C runtime's rules on Windows; in its default mode the
  JDK passes an argument already in `"…"` unchanged (checked in OpenJDK 17, 21 and 25's `ProcessImpl`).
  With `-Djdk.lang.Process.allowAmbiguousCommands=false` the JDK escapes inner quotes itself, so the
  arguments are left as they are. `az.cmd` is a batch file, split by `cmd.exe`'s own rules; its arguments
  hold no quotes or spaces. Tested on Linux against models of the JDK's command line and the C runtime's
  split; checked on a real Windows client before merging.

## Decisions

| # | Decision | Options | Recommendation |
|---|---|---|---|
| E1 | How a target is named | (a) `--target <platform>:<address>`, as above. (b) Separate options per platform (`--app-service rg/app`, `--k8s ns/deploy/name`). (c) A target file listing the platform and instances. | **(a).** One option, the form the issue already showed, and room for other platforms later. Subscription and context stay with `az` and `kubectl`, so `logctl` doesn't grow options that duplicate theirs. **Agreed 2026-12-02: (a).** |
| E2 | How output is built | (a) Pass the node's output through: text under a heading per instance, or its JSON embedded in the merged document. Success comes from the exit code. (b) Always run the node with `--json`, and format each reply on the operator's side. | **(a).** It keeps fan-out small (#429 Q6): `logctl` only writes JSON today and has no reader, so (b) means a JSON reader and a JSON-to-text path for every command. (b) could come later, for a compact table across instances (one row per instance for `status`, say). **Agreed 2026-12-02: (a).** |
| E3 | Which commands fan out | (a) Every command that takes `--json`, given in full so it needs no question: `list loggers`, `list handlers`, `list rules`, `status`, `env`, `doctor`, `top`, `storms` (including switching detection on and off), `set logger`, `set handler`, `default-handler`, `reset`, `add rule`, `alter rule` and `recipes`. (b) Only `set logger`, `reset` and `status`. | **(a).** Each is one node-side command, so allowing them all costs little more than allowing three. Not allowed: guided forms (they ask questions), `attach`, `export vendor-defaults` (it writes a file on the instance), and anything that runs until stopped. **Agreed 2026-12-02: (a).** **Amended 2026-12-13:** guided forms ask here, then run the complete commands ([`guided-commands-every-mode.md`](guided-commands-every-mode.md)). |
| E4 | How `logctl` reaches an App Service instance | (a) `az webapp create-remote-connection --instance` plus the system `ssh`, with the password through `SSH_ASKPASS`. (b) The same tunnel, with an SSH library inside `logctl`. (c) The Kudu command API. | **(a).** No new dependency (§9.10), and the operator's `az` sign-in is the authorization. `SSH_ASKPASS_REQUIRE=force` needs OpenSSH 8.4 or later; Windows 10's built-in OpenSSH is older, so the guide names the version to install. (c) runs in the Kudu container, not the app's, so it can't attach. **Agreed 2026-12-02: (a).** |
| E5 | Where the node-side `logctl` is | (a) A short list of usual paths per platform, overridable with `--remote-logctl`; how it gets there is the operator's choice. (b) `logctl` copies itself to the instance first. | **(a).** It works with any deployment tool, since fan-out only needs a path. Copying is slow over a tunnel and needs a writable place on every instance. On App Service, `/home` is shared by an app's instances, so one unpack serves them all. **Agreed 2026-12-02: (a).** |
| E6 | Kubernetes route | (a) `kubectl exec` only. (b) Also `kubectl debug --target` with an ephemeral container from a LogAperture image, for images that hold only a JRE. | **(a) now, (b) later.** An ephemeral container can't be removed until the pod restarts, needs its own rights and Pod Security level, and attaching across mount namespaces hasn't been tried. Your production rights are not yet known (#429 Q2). **Agreed 2026-12-02: (a) now, (b) later.** |
| E7 | Parallelism and time limits | (a) `--parallel` default 8, `--instance-timeout` default 2m. (b) One at a time. | **(a).** An App Service tunnel is opened for each instance on every command, and takes several seconds (estimated, to be measured), so 13 instances one at a time would take minutes. 8 keeps the load on the SCM site modest. Keeping tunnels open between commands is left for later, if measured times call for it. **Agreed 2026-12-02: (a).** |
| E8 | Confirmation for changes | (a) Ask on a terminal, need `--yes` otherwise. (b) Never ask. (c) Always ask, even with `--yes`. | **(a).** A change to 13 production instances deserves one look at the list; scripts keep working with `--yes`, as they already do for patterns and recipes. **Agreed 2026-12-02: (a).** **Amended 2026-12-13:** a guided change shows the instances first and has one question, `Apply to 13 instances? [Y/n]` ([`guided-commands-every-mode.md`](guided-commands-every-mode.md) P6). |
| E9 | Exit codes | (a) `0`, the shared code, `7` for mixed results, `8` for "couldn't list". (b) `1` for any failure. | **(a).** A script can tell "none worked, attach failed everywhere" from "a few failed". New codes are additive under §11.1. **Agreed 2026-12-02: (a).** **Renumbered 2026-12-04 (code review): `8` for mixed results, `9` for "couldn't list"**, because [`cli-transport.md`](cli-transport.md) already reserves `7` for "not supported by the connected agent's version" (§11.1). |
| E10 | Recording the operator | (a) Append the operator's platform identity to the reason. (b) Leave the audit line as the node writes it. (c) A new audit field, which needs an agent change. | **(a).** Without it, every fan-out change on App Service is recorded as `root`. (c) is cleaner but out of scope (no agent change); it can follow with the SCS, which needs it anyway. **Agreed 2026-12-02: (a).** |
| E11 | `sticky` changes on a shared `/home` | (a) Refuse `sticky` through `appservice` until #259 keys state per instance. (b) Allow it, with a warning. (c) Do #259 first and ship them together. | **(c), else (a).** Every App Service instance writes the same state file on the shared `/home` today, so 13 instances saving one `sticky` change race each other. Fan-out makes that the normal case rather than a rare one. **Agreed 2026-12-02: (c): #259 is done first, and they ship together.** |
| E12 | A node-side `logctl` of another version | (a) No check: an option the node's `logctl` doesn't know fails on that instance (exit 2, with its message), and its output is passed through. (b) Run `logctl --version` on each instance first and refuse a different major. | **(a).** With output passed through (E2), the operator's side doesn't read the reply, so another version can't be misread. (b) costs an extra round trip per instance through a slow tunnel. **Agreed 2026-12-02: (a).** |
| E13 | Shared selector with the SCS (#429 Q7) | (a) Share the result shape now; leave the selector to the SCS spec. (b) Fix one selector grammar for both now. | **(a).** Rule #13 means the two never act on the same nodes, so a shared grammar matters less than when Q7 was agreed. The SCS will name fleets, not platform workloads. **Agreed 2026-12-02: (a).** |
| E14 | Name of the option and feature | (a) `--target`, and "run on several instances" in the guide. (b) `--fleet`. (c) `--cluster`. | **(a).** "Fleet" is the SCS's word for nodes that share state; using it here would suggest the same guarantees. **Agreed 2026-12-02: (a).** |

## Testing

- **Unit (CLI):** target parsing; `--instance` filtering and unknown names; building the node-side
  command line (options removed, `--json` added, quoting of spaces, quotes and `$`); merging replies;
  exit codes for every mix; the confirmation; the reason suffix.
- **With stand-ins:** fake `az`, `ssh` and `kubectl` on the `PATH` that list instances and reply
  as a node would, including a tunnel that never opens, a reply that never comes, malformed JSON,
  and a node-side exit 4.
- **Kubernetes, locally:** a `kind` cluster with a Deployment of 3 pods running a plain JVM with the
  agent and `logctl` in the image. `set`, `status` and a failure on one pod.
- **App Service:** the Azure test kit from the #428 spike, with 2 instances on B1 and on the ASE:
  every row named, `/home/logaperture` shared, the tunnel through an ILB ASE from inside the network,
  and `create-remote-connection` with the SCM site's basic authentication turned off. Time each
  step for one instance (opening the tunnel, the `ssh` login, the node-side `logctl`), so E7's
  defaults and the guide rest on measured times.
- **By hand, before the guide examples are captured:** the target ASE and one AKS workload, if the
  rights allow.

## Open questions

- **O1.** Does `az webapp create-remote-connection` work when the app's SCM basic authentication is
  turned off (the test kit turns it off)? If it needs basic authentication, the guide must say so,
  and E4 needs another look.
- **O2.** Is App Service's SSH password still the fixed `Docker!` for the built-in Java stack, and do
  your custom containers use the same? (Microsoft documents it for both.)
- **O3.** Which user runs the JVM on your built-in stack and custom containers? The SSH session is
  `root`, which can attach to a JVM run by another user.
- **O4.** On your AKS clusters, can operators use `pods/exec`, and is `logctl` in the application
  images? If not, Kubernetes waits for E6 (b) or the SCS.
- **O5.** Where operators run `logctl`: a jump box, or a workstation on a VPN. Either works for the
  ILB ASE if it resolves the ASE's DNS zone.
- **O6.** Does an App Service Environment allow mounting an Azure Files share into an app? The
  Azure test kit can check.
