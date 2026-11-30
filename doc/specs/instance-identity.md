# Instance identity: which instance `logctl` is talking to

Status: **signed off 2026-11-28, decisions I1 to I7 all agreed.** Implemented. Release `1.1.0` (moved from 1.2.0 on 2026-11-28).
Issue: [#260](https://github.com/ddeuchert/logaperture/issues/260).
Parent spec: [`doc/logaperture-spec.md`](../logaperture-spec.md) §9.7 (audit), §11.1 (component
versioning: the MXBean and `--json` surface is additive-only within a major), §18.6 (the container
and Kubernetes story).
Amends: [`environment-report.md`](environment-report.md) (a new fact),
[`persistence.md`](persistence.md) "Location and identity" (`logaperture.instanceId` gains a second
use, I1).
Groundwork for: exec fan-out ([#429](https://github.com/ddeuchert/logaperture/issues/429)) and the
State Configuration Service spike ([#428](https://github.com/ddeuchert/logaperture/issues/428)), which
both print one row per instance and agreed to share one result shape (#429 Q7).

## Functional summary

After this feature, the user will be able to:

- See which instance of a clustered application they are connected to, in `logctl status` and
  `logctl env`: the App Service instance or the Kubernetes pod.
- Find, in every audit line, the instance the change was made on, so audit trails collected from
  several instances (or written to one shared file) can be told apart.
- Name an instance themselves with the existing `-Dlogaperture.instanceId` (or
  `quarkus.logaperture.instance-id`) where the platform provides no name.
- Notice no difference on a single server: nothing new is printed when there is no instance name.
  A single server that already sets `-Dlogaperture.instanceId` (two JVMs started from one directory,
  say) now has a name, and shows it like any other.

Guide pages changed: [`logctl` reference](../../guide/reference/logctl.md) (generated),
[audit log](../../guide/reference/audit-log.md), [JSON output](../../guide/reference/json-output.md),
[agent options](../../guide/reference/agent-options.md),
[Quarkus extension configuration](../../guide/reference/quarkus-extension-config.md).

## Why

A clustered application runs many copies of one JVM: 13 instances of one app in the first target
App Service Environment, a Deployment's pods on AKS. Every `logctl` command acts on exactly one of
them, and today nothing says which. A `sticky` override or a rule set on one instance is easy to
mistake for one set on all of them.

The audit trail has the same gap. On stderr, the platform's log collection usually tags each line
with its pod or instance. Written to a file with `-Dlogaperture.audit.file` on App Service's shared
`/home`, lines from every instance end up in one file with nothing to tell them apart.

Exec fan-out (#429) and the SCS (#428) both need an instance name for each row they print. Building
it once, here, is the agreed first step (#429 Q7).

## Scope

**In scope:**

- Working out an instance name once, when the agent or the Quarkus extension starts.
- Showing it in `logctl env`, `logctl status` and the audit line, in text and `--json`.
- Azure App Service and Kubernetes as the platforms detected in this release (I2).

**Out of scope:**

- Changing the state file's name or location. Keying persisted state per instance on a shared
  `/home` is [#259](https://github.com/ddeuchert/logaperture/issues/259), which will reuse the name
  worked out here.
- Choosing a JVM by instance name (`logctl --instance …`). Locally there is one JVM per container;
  choosing among instances belongs to #429.
- Platforms other than App Service and Kubernetes (I2).
- The startup line (I5).

## Behaviour

### Where the name comes from (I1, I2)

Worked out once at start, in this order. The first that gives a name wins:

1. **Azure App Service:** the `WEBSITE_INSTANCE_ID` environment variable. This is the value
   `az webapp list-instances` reports and `az webapp ssh --instance` takes, so the name `logctl`
   shows is the one an operator types to reach that instance (to confirm on the ASE before
   implementation).
2. **Kubernetes:** when `KUBERNETES_SERVICE_HOST` is set, the `HOSTNAME` environment variable, or
   `COMPUTERNAME` when `HOSTNAME` is not set (a Windows container sets only `COMPUTERNAME`). In a pod
   that is the pod name, unless the pod spec sets its own `hostname`.
3. **Configured:** the `logaperture.instanceId` system property (or `quarkus.logaperture.instance-id`),
   when it is set.
4. Otherwise there is no instance name.

Each name carries where it came from: `azure-app-service`, `kubernetes` or `configured`. The text
output names the source in brackets after the name: `Azure App Service`, `Kubernetes pod` or
`logaperture.instanceId`.

### Values that can't be shown as they are (I6)

A name is printed as one token in the audit line, so it must contain no spaces. Every character
that is whitespace (including no-break spaces), a control character or an invisible format character
(a zero-width space, a bidi override) becomes `_`, and the name is cut to 253 characters, counted as
Unicode code points (the longest DNS name, which is what a pod name is). The state file still hashes the configured value
exactly as given: this changes only how the name is shown.

### `logctl env`

One more row, after `Framework/container`, only when there is a name:

```
Instance             5c9d1e…a07f  (Azure App Service)
```

The full name is shown, not shortened, so it can be copied into `az webapp ssh --instance`. (The
example is shortened only here.)

`--json` gains two fields, `null` when there is no name:

```json
"instance": "5c9d1e…a07f",
"instanceSource": "azure-app-service"
```

### `logctl status`

The first line, before the vendor defaults and storm detection lines, only when there is a name:

```
Instance: 5c9d1e…a07f (Azure App Service)
```

Followed by a blank line, as the vendor defaults and storm detection lines are. It goes first because it says what everything below it applies to. `--json` gains the same
`instance` and `instanceSource` fields as `env`.

### The audit line (I4)

` instance=<name>` is added at the end of the line, after `origin=`, only when there is a name:

```
[logaperture-audit] 2026-12-02T10:14:03.511Z action=MUTATION principal=app source=jmx logger=org.acme previous=INFO new=DEBUG reason= instance=orders-7d9f6c5b8-x2lqp
```

It goes at the end so that a line from an instance without a name is unchanged, and a search for an
existing field still matches. A parser that read everything after `reason=` as the reason sees
` instance=` there once the instance has a name, which includes a single server that sets
`logaperture.instanceId`; the audit-log guide page says so.

### On the control surface (I3)

The name and its source are two more fields on `EnvironmentReportData`, added with a new
`@ConstructorProperties` constructor as `delivery` was. `status` already reads
`environmentReport()`, so no operation is added. Against an agent older than this release the fields
are absent, and `logctl` prints neither line.

## Decisions

| # | Decision | Options | Recommendation |
|---|---|---|---|
| I1 | How the name relates to the existing `logaperture.instanceId` | (a) No new property. `logaperture.instanceId` keeps naming the state file and also names the instance **when no platform name is found**; a platform name wins over it. (b) A new property, `logaperture.instance`, for the name only, which wins over everything. (c) `logaperture.instanceId` wins over a platform name. | **(a).** One property instead of two with near-identical names. A platform name wins because `instanceId` is set for the state file and is often the same on every instance (one App Service setting serves them all), so it would hide the name that tells them apart. (b) can be added later if someone needs to override a platform name. **Agreed 2026-11-28: (a).** |
| I2 | Which platforms are detected | (a) App Service (`WEBSITE_INSTANCE_ID`) and Kubernetes (`HOSTNAME` when `KUBERNETES_SERVICE_HOST` is set). (b) (a) plus the host name everywhere else. (c) (a) plus other platforms now (Cloud Run, ECS, Container Apps…). | **(a).** These are the two first targets. (b) would print a line on every single server, which the issue rules out, and a host name on a plain server says little. (c) adds platforms nobody has asked for yet; each one later is a few lines. **Agreed 2026-11-28: (a).** A pod spec that sets its own `hostname` shows that instead of the pod name; this is documented in the guide, not special-cased. Amended 2026-11-29 (code review): a Windows container sets `COMPUTERNAME` instead of `HOSTNAME`, so Kubernetes detection falls back to it. |
| I3 | Where the fields live on the MXBean | (a) Two fields on `EnvironmentReportData`. (b) A new attribute on `LevelControlMXBean`. | **(a).** It is a fact about the environment, `status` already reads that report, and it follows the `delivery` precedent. Additive under §11.1 either way. **Agreed 2026-11-28: (a).** |
| I4 | Where `instance=` goes in the audit line | (a) At the end, only when there is a name. (b) Right after the timestamp. (c) Always, `instance=` empty when there is none. | **(a).** Existing lines and searches stay the same, and a line from an instance without a name is unchanged. **Agreed 2026-11-28: (a).** `reason=` is free text and may contain spaces, so the audit-log guide page says a parser must not treat a later `instance=` as unambiguous. |
| I5 | Whether the startup line names the instance | (a) No. (b) Yes. | **(a).** The startup line was kept short on purpose ([`quieter-output.md`](quieter-output.md)), and the platform's own log collection already tags it with the pod or instance. `logctl env` shows the name when asked. **Agreed 2026-11-28: (a).** |
| I6 | Names that contain spaces or control characters | (a) Replace each with `_`, cut to 253 characters, for display only. (b) Refuse such a configured value, with a warning. | **(a).** Platform names never contain them. A configured value keeps working for the state file as before, and the display can't break the audit line. **Agreed 2026-11-28: (a).** |
| I7 | When the name is worked out | (a) Once at start. (b) On every read. | **(a).** Environment variables and system properties don't change while the JVM runs. Under the Quarkus extension "start" is the extension's start, so in `quarkus dev` a changed `quarkus.logaperture.instance-id` is picked up on the next live reload, like the other `quarkus.logaperture.*` settings. **Agreed 2026-11-28: (a).** |

## Testing

- **Unit (core):** detection order with an injected environment and properties: App Service,
  Kubernetes, configured, none; a Kubernetes variable without `HOSTNAME`; `COMPUTERNAME` in a Windows
  pod; I6 replacement (including no-break spaces and format characters) and length.
- **Unit (CLI):** the `env` and `status` lines and `--json` fields, present and absent; an
  `EnvironmentReportData` from an older agent without the fields.
- **Unit (audit):** `instance=` at the end of the line when there is a name, the line unchanged when
  there is none.
- **Integration:** a plain JVM started with `KUBERNETES_SERVICE_HOST` and `HOSTNAME` set shows the pod
  name in `logctl env`, `status` and an audit line. One with `WEBSITE_INSTANCE_ID` set shows that.
- **By hand, before the guide examples are captured:** one App Service instance on the target ASE,
  checking that the name matches `az webapp list-instances`; one AKS pod.

## Open questions

- Is `WEBSITE_INSTANCE_ID` exactly the value `az webapp list-instances` reports and `--instance`
  takes on the ASE? Assumed above; to confirm during the environment research for #429 (Q1′).
- A Kubernetes namespace next to the pod name (read from the service account's mounted namespace
  file) would make the name unique across namespaces. Left out of this release; #429 and #428 know
  the namespace from their own selector.
