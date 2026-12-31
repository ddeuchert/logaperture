# LogAperture — High-Level Specification

**Runtime logging control for the JVM.** A Java agent that lets you see, tune, and bound what your application logs — without restarting it, editing its configuration, or knowing in advance what will go wrong.

*Draft v0.3. Project name **LogAperture**; command `logctl`; artifacts `logaperture-*`. Three personas (§2), security-governed (§9), container-neutral (§15).*

---

## 1. Problem statement

Logging configuration in the JVM is effectively static. Changing a level usually means editing a config file and restarting, or relying on whatever partial control the framework happens to expose (Log4j2 JMX, Logback `JMXConfigurator`, Spring Boot Actuator `/loggers`). None of these are portable across frameworks, none survive a restart, and none of them address the more common operational pain: **a small number of loggers producing enormous volumes of low-value output**, typically repeated stack traces from third-party libraries retrying a failing connection.

This project provides a Java agent that attaches to any JVM (statically or dynamically), discovers whichever logging framework is present, and exposes a uniform control plane for:

1. **Level control** — inspect and mutate logger levels at runtime, with expiry.
2. **Persistence** — changes survive JVM restart and framework reconfiguration.
3. **Squelch rules** — declarative, keyword-and-category-based suppression, trimming, rate-limiting and deduplication of log events, with the ability to trim stack traces without dropping the event entirely.

Requirement 3 is the differentiator; 1 and 2 are table stakes that make it deployable.

---

## 2. Goals and non-goals

### Personas

Three, with different wants and — more importantly — different failure modes. The right structure is **one engine with thin persona-specific layers**, not three tools.

| | Wants | Failure mode |
|---|---|---|
| **Developer** | To find the one line that matters in a scrolling console, and to raise a level without editing config | Writes `System.out.println`; occasionally ships it |
| **Support engineer** | To collect the right diagnostics from a machine they don't own, without breaking it | Enables DEBUG on a customer site and never turns it off |
| **Customer / sysadmin** | Logs that stay bounded, transmittable, and openable | Disk exhaustion takes the application down |

The shared core — adapters, matchers, level control with *enforced* expiry, gate-stage actions, persistence — serves all three. Highlighting and baselining are a developer layer. Budgets, guards, and capture bundles are an operations layer. Neither layer should be able to hold the core hostage.

### Goals

- **Be faster and easier than `System.out.println`.** The developer is in a redeploy loop; if raising a log level takes longer than typing a println, the tool has failed regardless of how good its rule engine is.
- **Make the interesting line findable in a scrolling console.** Suppression is only half of this; promotion is the other half (§14.2).
- **Keep log volume bounded on machines you do not control.** A multi-GB file that fills a customer's disk is an outage, not an inconvenience (§16).
- **Make every diagnostic change self-reverting.** Expiry is not a convenience feature; it is the mechanism that makes it safe to hand this tool to someone on a customer site.
- Zero application code change; zero build change. Agent only.
- Never mutate any configuration file the container or application owns (§15.10).
- **`premain` (`-javaagent:`) is the primary entry point**, and the one every guarantee in
  this document is validated against. `agentmain` (dynamic attach to an already-running
  JVM) is a secondary, best-effort entry point — worth supporting where it costs nothing
  extra, not a design driver, and not assumed to have equal fidelity. §4.1 explains why:
  much of what the agent needs to do reliably depends on hooking a class *as it first
  loads*, which `agentmain` typically cannot offer, since by the time you attach to a
  running JVM the target framework classes are usually already loaded. Nothing in the
  architecture should foreclose improving `agentmain` support later — it just isn't where
  v1's effort goes. (JDK 21+ also warns on dynamic agent loading by default, JEP 451 —
  see §8.1 — an independent reason not to lean on it as primary.)
- Support Logback, Log4j 2.x, `java.util.logging`, and Log4j 1.x, behind one uniform model.
- Fail open. A malfunctioning agent must degrade to "normal logging", never to "no logging" or "crashed JVM".
- Negligible overhead on the logging hot path (see §10 for a budget).
- No transitive dependencies leaked into the application classloader.

### Non-goals (at least for v1)

- Log shipping, aggregation, parsing, or storage. This is a control plane, not a pipeline.
- Replacing the frameworks' own configuration files as the source of truth for *initial* config.
- Structured-logging transformation, log correlation, or trace injection (APM agents already do this well).
- Windows/Unix service management, container orchestration integration beyond a documented pattern.

---

## 3. Prior art and honest differentiation

Worth auditing carefully before writing code, and worth stating plainly in the README — much of this exists in pieces:

| Capability | Existing solution | Gap |
|---|---|---|
| Runtime level change | Log4j2 JMX, Logback `JMXConfigurator`, Actuator `/loggers` | Framework-specific; not persistent; Actuator needs Spring |
| Rate limiting | Log4j2 `BurstFilter` | Log4j2 only; config-file driven; not runtime-mutable |
| Duplicate suppression | Logback `DuplicateMessageFilter` | Logback only; crude matching; not runtime-mutable |
| Conditional deny | Logback `TurboFilter`, Log4j2 `Filter` | Requires code or config changes; boolean only — cannot trim |
| Event rewriting | Log4j2 `RewriteAppender` + `RewritePolicy` | Log4j2 only; requires config change |
| Runtime level change (WildFly), management path | `jboss-cli.sh` logging subsystem ops | Goes through the management model and **writes the change back into `standalone.xml`** — sticky whether you wanted it or not, and can end up committed or baked into an image |
| Runtime level change (WildFly), MBean path | Pushing attributes to the LogManager MBean | Changes the running JVM only and is **lost on restart** — if you want it to stick you must separately edit `standalone.xml`, so you end up making the same change twice in two places |

These two rows are the whole problem in miniature. WildFly offers a mechanism that persists when you don't want it to and a mechanism that doesn't persist when you do, with no indication of which is which, and the user is expected to know that changing a log level involves choosing between them. **What is missing is the third option**: sticky, but recorded outside the server's own configuration, revocable in one command, and optionally self-expiring (§6.1).
| Cross-framework level change from a CLI | **Arthas** `logger --name X --level debug` | Requires naming the classloader by hashcode in war/fat-jar deployments; heavyweight interactive console; no persistence, no rules |
| Runtime level change (Quarkus), with expiry | **Quarkus Logging Manager** (Quarkiverse extension): REST endpoints under `/q/logging-manager`; `POST ?temporary=true` reverts after a set duration | Quarkus only; a build dependency; adds an HTTP endpoint the app must secure; not persistent across restart; no rules |
| Runtime method tracing (the real println replacement) | **Arthas** `trace`/`watch`, **Byteman**, **BTrace** | Mature and out of this project's scope — integrate or defer to them rather than rebuild |

### 3.1 Surveyed landscape (as of mid-2026)

A search across the obvious categories turns up plenty of adjacent work and nothing that occupies this position. Grouped by which of your features it touches:

**Runtime level control — crowded.** Arthas (`logger --name X --level debug`, cross-framework, attach-based), Spring Boot Actuator `/loggers`, Quarkus Logging Manager (`/q/logging-manager`), Log4j 2's JMX support, Logback's `JMXConfigurator`, the WildFly management CLI and MBean paths. All of them are ephemeral and none persist outside the app's own config; only Quarkus Logging Manager offers expiry (`temporary=true`), and only for a change that is lost on restart anyway. This is the least differentiated part of the project and should not lead the pitch.

**Dynamic tracing — mature, and someone else's problem.** Byteman (JBoss), BTrace, Arthas `trace`/`watch`, and smaller efforts like `d-akara/java-tracing-agent`, which injects logging into a running application from a JSON config. This is the real `println` replacement (§14.1) and there is no case for building a fourth one.

**Duplicate and burst suppression — exists, but crude and config-bound.** Logback ships `DuplicateMessageFilter`; Log4j 2 ships `BurstFilter`. The Logback one keys on the raw message pattern, so parameterised messages collapse together regardless of their arguments — `Getting customer {}` counts eight different customers as repetitions of one message. The common workaround is a hand-rolled `TurboFilter` backed by a Caffeine cache, which people re-invent locally, article by article. All of it requires editing the application's logging configuration and knowing in advance that you want it.

**Rate limiting in the pipeline — solves a different problem.** rsyslog's repeated-message reduction, journald rate limits, Fluent Bit's throttle filter, Vector, Logstash. Every one of these acts *after* the bytes have been formatted and written on the originating host. They do not save the customer's disk, do not reclaim the CPU spent rendering stack traces, and mostly do not exist at all in a single-box on-premises install.

**Error fingerprinting — right idea, wrong deployment model.** Sentry, Rollbar and similar do exception fingerprinting, grouping and rate limiting well. They require a server and network egress, and they never touch the log file that is filling the disk.

**General-purpose agents.** The OpenTelemetry Java agent, Glowroot, and the APM vendors instrument and export; none of them control logging configuration or reduce log volume at source.

The closest thing found to the storm-collapse design in §7.1 is `log-rate-limit` — a Python logging filter that groups messages into streams, suppresses repeats, and emits a "skipped N logs" summary. Same instinct, different language, and in-application rather than agent-side.

### 3.2 Where the genuine gaps are

Four, in descending order of confidence:

1. **Persistence with expiry.** Nothing found offers "set this level, have it survive a restart, and revert itself in thirty minutes". Every tool is either ephemeral or permanent, which is the §3 problem restated.
2. **Zero-configuration storm collapse.** The building blocks exist inside the frameworks but require editing configuration in advance for a problem that is unknown by definition. Nothing applies it agent-side, cross-framework, without prior knowledge.
3. **The on-premises, no-egress deployment model.** The entire observability industry assumes a pipeline and a backend. A constrained single box owned by a customer, with a support engineer on the phone and no network path out, is not a scenario anyone is building for.
4. **Governance.** No comparable tool ships a capability model, a suppression floor, a verbosity ceiling, or an audit trail (§9).

**Caveat: absence of evidence.** A search cannot prove nothing exists, and this space is full of badly-named single-maintainer repositories and capabilities buried inside commercial APM products. Before committing, do the specific due diligence: browse GitHub by topic (`javaagent`, `logging`, `log4j`), check the Awesome Java lists, and ask directly on the Logback and Log4j 2 mailing lists — the maintainers will know immediately whether this has been tried.

That last conversation is worth having for a second reason. If storm collapse belongs in Log4j 2 core rather than in an agent, contributing it upstream reaches vastly more users than a new project ever will, and the parts that genuinely cannot live upstream — cross-framework control, persistence, governance, the on-box support workflow — become a sharper and more defensible project as a result.

**The differentiation is the combination**: cross-framework, runtime-mutable, persistent, attachable to a running JVM, and — critically — supporting *partial* suppression (trim the trace, keep the line) rather than binary allow/deny. No existing tool covers that intersection.

---

## 4. Architecture

### 4.1 The key design decision: extension points first, instrumentation second

The instinct with a javaagent is to instrument everything. Resist it. Both major frameworks expose supported extension points that cover most of what's needed, and code built on those will survive version bumps that bytecode instrumentation would not.

**Instrumentation should be reserved for:**

- Detecting *when* the logging framework has been loaded, across arbitrary classloaders, so adapters can install at the right moment.
- Frameworks or versions with no adequate extension point — this also covers re-establishing hooks after a reconfiguration event, for the frameworks that expose no reconfiguration listener at all (JUL, Log4j 1 — §4.3, §15.5). Logback and Log4j 2 both ship a public listener for exactly this case, and that's public-API territory, not instrumentation — see below.
- Optional interception of `Throwable.printStackTrace()` and similar direct-to-stderr paths.

Everything else — filters, appender wrapping, encoder/layout delegation — uses public API. Budget the maintenance cost accordingly: an instrumentation-heavy design means a per-version test matrix that will dominate the project's effort.

**Two different things both get called "instrumentation," and they have very different reliability profiles.** Hooking a class *as it first loads* — a `ClassFileTransformer` registered before the target class is ever defined — is reliable and well-trodden; it's how "detect when a framework has loaded" above actually works. **Retransforming a class that's already loaded is a different, much less reliable operation in practice**, independent of what the JVMTI spec formally permits: it's restricted to method-body-only changes (no new fields or methods, no signature or hierarchy changes), and even within that narrow lane, lambdas, anonymous/synthetic classes, and JIT-deoptimization interactions are long-documented sources of failure across JVM vendors and versions — the reason dedicated hot-reload tools (JRebel, HotswapAgent) build their own reload machinery rather than trust raw class redefinition for anything beyond the trivial case. **Treat class-load-time hooks as reliable and load-bearing; treat retransformation of an already-loaded class as a last resort, not a design pillar.**

This is the concrete reason `agentmain` is a secondary entry point in §2's goals rather than an equal partner to `premain`: `premain` runs before the target frameworks load, so its hooks are the reliable, class-load-time kind. `agentmain` attaches to a JVM where those classes are typically already loaded, which pushes anything instrumentation-dependent into the fragile retransform case. That's a reason to make `premain` the one every guarantee is validated against — not a reason `agentmain` can never be supported.

### 4.2 Two-stage pipeline

Squelch actions divide cleanly into two stages, and the distinction drives the whole implementation:

**Gate stage** — evaluated before or during event construction, boolean outcome. Portable across every framework via native filter APIs. Covers `drop`, `rateLimit`, `dedupe`, `sample`.

**Render stage** — evaluated at serialization time, transforms output. Requires wrapping the encoder/layout or the appender. Covers `trimStackTrace`, `redact`, `summarize`, `collapseCauses`.

A third category, **event mutation** (`downgrade` level, `reroute`), is the hardest — it requires rebuilding the event and, in some frameworks, re-entering the dispatch path. Defer to a later milestone.

Some actions are *decided* at gate stage but *applied* at render stage. Carry the decision on the event itself (a reserved MDC/ThreadContext key, or a wrapper event object) rather than a `ThreadLocal` — async appenders and Log4j2's disruptor-backed async loggers will hand the event to a different thread.

### 4.3 Per-framework mechanism map

| | Logback | Log4j 2.x | JUL | Log4j 1.x |
|---|---|---|---|---|
| Level read/write | `LoggerContext.getLogger().setLevel()` | `Configurator.setLevel()` | `Logger.setLevel()` | `Logger.setLevel()` |
| Gate stage | `TurboFilter` (context-wide) | context-wide `Filter` | `Logger.setFilter()` / handler filter | appender `Filter` |
| Render stage | wrap `Encoder` on each appender; wrap `ILoggingEvent` to return trimmed `IThrowableProxy` | wrap `Layout`, or `RewriteAppender`/`RewritePolicy`; rebuild via `Log4jLogEvent.Builder` | wrap `Formatter` on each handler | wrap `Layout` |
| Reconfiguration hook | `ConfigurationEventListener`, after the configuration ends (1.3.14+, 1.4.14+, 1.5.x); a reset-resistant `LoggerContextListener` on older versions (issue [#231](https://github.com/ddeuchert/logaperture/issues/231)) | `ConfigurationListener` / `PropertyChangeListener` | none — poll (see §4.1: `LogManager` is typically already loaded before any agent attaches, so a reliable class-load-time hook usually isn't even available) | none — poll |
| Multiple contexts | one `LoggerContext` per classloader via `ContextSelector` | same | single global `LogManager` | one hierarchy per classloader |

Note that `ILoggingEvent` and `LogEvent` are both interfaces, which makes render-stage wrapping tractable without bytecode work.

### 4.4 Classloader model

This is where agents of this kind usually go wrong. Proposed structure:

- **Bootstrap classloader**: a tiny bridge package — interfaces plus a static registry — visible to everything. No third-party types.
- **Agent classloader** (isolated, child of bootstrap): agent core, rule engine, config parsing, state store, control plane. Shaded/relocated dependencies.
- **Per-context adapter instances**: an adapter is instantiated *per detected framework context*, holding reflective or direct references into the classloader that owns the framework classes. Keyed by `(frameworkId, classloader identity)` and held by weak reference so redeployed webapps don't leak. Compared with `==`, never through a `WeakHashMap` or any structure that calls `equals`/`hashCode` on a loader: JBoss Modules' `ModuleClassLoader` overrides both, so the old and new loader of a redeployed deployment compare equal.
- **Bridge loader** (1.1.0, [`class-loader-detector.md`](specs/class-loader-detector.md)): a framework bundled in a deployment (a Spring Boot fat jar, a Tomcat webapp, a WildFly module) is invisible to the system class loader that holds the agent, and the agent cannot define its adapter in the framework's own loader. So each bound owner gets a narrow loader beside both, whose parent is the bootstrap loader: the JDK from the platform loader, the framework's packages from the owner, LogAperture's `api`, `core` and `bridge` packages from the system loader, and the adapter's own class files from a folder inside the agent jar that the system loader never reads. A class in none of those sets is an error, not a fall-through, because a stopped webapp loader refuses even JDK classes. The framework's own shutdown listener tells the adapter to let go; no Tomcat or WildFly API is involved.

The agent must never load framework classes into its own classloader, and must never assume there is exactly one logging context. Application servers, OSGi containers, and Spring Boot's `LaunchedURLClassLoader` all break that assumption.

### 4.5 Self-diagnostics

The agent cannot use the application's logging framework — that's a re-entrancy loop waiting to happen. It needs its own minimal, dependency-free diagnostic writer to stderr or a dedicated file, with its own level, controlled by `-Dlogaperture.diagnostics.level=`.

Every one of the agent's own messages goes through that writer, and routine output is consolidated (one startup line, one audit record per vendor defaults load or resume, one drop summary per interval): [`doc/specs/quieter-output.md`](specs/quieter-output.md) (#123). The drop summary alone is logged through the application's logging on JUL/WildFly, from the sweep thread, never from inside a handler; routing all diagnostics that way is [#124](https://github.com/ddeuchert/logaperture/issues/124).

### 4.6 Module layout

One constraint the layout must enforce: **`core` never depends on `agent`.** The agent is one delivery mechanism for the engine, not the engine itself. Keeping that direction clean is what makes in-process integrations — a Quarkus extension, a Spring Boot starter, anything embedded — cheap to add later (§18.2), and it is the kind of dependency that gets introduced accidentally by a single convenience import. Assert it in the build.

```
logaperture-bridge          bootstrap-visible interfaces, no deps
logaperture-api             public rule/level model (also usable standalone)
logaperture-core            rule engine, matcher compilation, state store, config parsing
logaperture-agent           premain/agentmain, classloader plumbing, framework detection
logaperture-adapter-logback
logaperture-adapter-log4j2
logaperture-adapter-jul                 java.util.logging — also covers JBoss LogManager: WildFly, Quarkus-JVM (§15.6)
logaperture-adapter-log4j1
logaperture-container-none      plain java -jar; the baseline, built first
logaperture-container-wildfly
logaperture-container-springboot
logaperture-container-tomcat
logaperture-container-quarkus
logaperture-control-jmx     MBean surface
logaperture-control-http    optional embedded endpoint (com.sun.net.httpserver, zero deps)
logaperture-cli             attach-API client
logaperture-dev             OPTIONAL ADD-ON — highlight/banner, baselining, runtime rule authoring.
                       Never packaged into a customer-facing distribution (§9.11)
logaperture-it              integration test matrix
logaperture-dist            hand-off evaluation zip (agent jar + logctl + WildFly install doc);
                       not a product artifact — see doc/specs/distribution-bundle.md
```

---

## 5. Feature 1 — Level control

> Implementation spec for the first buildable slice: [`doc/specs/level-control.md`](specs/level-control.md).
> Handler-level control (`logctl handler <name> <level>`, so a raised level actually reaches a stricter sink): [`doc/specs/handler-floor-control.md`](specs/handler-floor-control.md).

### Operations

- `listLoggers(filter)` → name, configured level, effective level, whether an override is active, override source and expiry.
- `setLevel(name, level, options)` where options include `includeChildren`, `expiresIn`, `reason`.
- `resetLevel(name)` — revert to the framework's configured value.
- `resetAll()` — remove every override, restore baseline.
- `snapshot()` / `restore(snapshot)`.

### Semantics to pin down early

- **Baseline capture.** On adapter install, capture the framework's configured levels. Without this, `reset` is undefined and persistence can't distinguish "user set INFO" from "app was already INFO".
- **Expiry is a first-class feature, not a nicety.** `setLevel("com.acme", DEBUG, expiresIn=15m)` is the operationally correct primitive; a forgotten DEBUG override on a busy logger is the exact failure mode this tool would otherwise create. Expiry should be enforced by a scheduled sweep *and* persisted, so it survives restart.
- **`reason` field** on every mutation, propagated to the audit log. Cheap to implement, disproportionately valuable at 3am.
- Hierarchy semantics follow the underlying framework's (a level on `org.apache` affects `org.apache.http` unless that logger has its own explicit level). Document the difference where frameworks disagree.

---

## 6. Feature 2 — Persistence and resume

> Implementation spec: [`doc/specs/persistence.md`](specs/persistence.md).

### 6.1 Three tiers, chosen explicitly

The gap identified in §3 is that WildFly forces a choice between "dies at restart" and "edited into my configuration file forever". Offer three tiers instead, named at the point of use so the choice is conscious:

| Tier | Behaviour | Typical use |
|---|---|---|
| `--session` | Lives until the JVM stops | Quick check during a redeploy loop |
| `--for 30m` | Auto-reverts on a timer; survives restart within the window | **The default.** Support work, triage, most debugging |
| `--sticky` | Survives restart until explicitly revoked | A known-noisy category you have decided about |

All three are recorded in the agent's own state file. **None of them touch `standalone.xml`**, in any tier, ever. `logctl status` lists what is active in each tier and when it reverts; `logctl reset <logger>` removes one; `logctl reset --all` restores the baseline. (One override per logger, so the target is the logger name, not a separate id — see [`doc/specs/cli-transport.md`](specs/cli-transport.md) "Naming reconciliation".)

Making `--for` the default is the important choice. It means the careless path — a support engineer who forgets, a developer who moves on — resolves itself, and the durable options require someone to have thought about it.

### 6.2 The phone test

The other half of the WildFly problem is that `/subsystem=logging/logger=com.acme:add(level=DEBUG)` is close to impossible to dictate to a non-developer. Slashes, colons, parentheses, equals signs, and an ordering nobody can guess.

Adopt a concrete design criterion: **can a support engineer read the command down a phone line to a customer without them mistyping it?** `logctl debug com.acme for 30m` passes. Anything with punctuation-heavy syntax does not. Apply the test to every command in the CLI, and prefer named recipes (§16.5) over logger names wherever the customer would otherwise be transcribing a package path.

### 6.3 State store

- Default: single file, human-readable and hand-editable (YAML), under `${logaperture.home}/`,
  defaulting `logaperture.home` to `${user.home}/.logaperture/` (`%USERPROFILE%` on Windows) — a
  fixed, discoverable per-user location, not the JVM's own working directory. The specific file
  within it is named from the JVM's canonical working directory rather than being one shared file,
  so multiple JVMs on one box get one discoverable home without colliding by default; see
  [`doc/specs/persistence.md`](specs/persistence.md) for the derivation.
- Written atomically (temp file + rename), with a schema version field.
- Pluggable `StateStore` SPI from day one — containers are ephemeral and the interesting deployments will want a shared or external store. Ship file-based only in v1; the SPI is what matters.

### 6.4 Identity problem

"Resume on restart" requires knowing *which JVM's* state to resume. Default: derive it from the
JVM's own canonical working directory, so the common case needs no operator configuration at all.
Provide an explicit `logaperture.instanceId` as the escape hatch for the case that default can't
disambiguate on its own — two instances launched from the identical working directory — rather
than trying to be clever about auto-detecting identity from hostname/main-class/args.

### 6.5 Reconfiguration re-application

Both Logback and Log4j2 will happily reload their config from disk and throw away levels and filters we installed. The agent must:

1. Register for reconfiguration events where the framework supports it (§4.3), poll or instrument where it doesn't.
2. On reconfiguration: re-capture baseline, re-install filters and wrapped encoders, re-apply live overrides.
3. Be idempotent — double-wrapping an encoder on every reload is a real and easy bug. Tag wrappers with a marker interface and check before wrapping.

### 6.6 Precedence: configuration layers

This section is the canonical definition of the layers and their names; other specs and the
user guide use these terms and link here rather than restating them.

Precedence, highest to lowest:

1. Runtime mutations made via the control plane in the current session
2. Persisted state from previous sessions (unless expired, or unless `logaperture.resume=false`)
3. The vendor defaults file supplied at agent start (`-javaagent:logaperture-agent.jar=--vendor-defaults=/etc/logaperture/vendor-defaults.yaml`) — the authority on the baseline for every setting it names, and what `reset` returns to. Spec: [`doc/specs/vendor-config-epic.md`](specs/vendor-config-epic.md) (issues #60/#61).
4. The application's own logging configuration (native configuration)

Items 1 and 2 are the same layer, the **override**: a logger or handler has at most one at a time,
and its tier decides how long it lasts. At startup the only overrides are the sticky ones restored
from the state file; while the application runs, any `set` replaces the target's override.

```mermaid
flowchart LR
    N["Native configuration<br/>log4j2.xml, logging.properties,<br/>standalone.xml"]
    V["Vendor defaults<br/>--vendor-defaults=file"]
    B(["Baseline<br/>what reset returns to"])
    O["Override<br/>session · for &lt;duration&gt; · sticky"]
    E(["Effective level<br/>what the application runs at"])
    S[("State file")]
    N -- "altered by" --> V --> B
    B -- "altered by" --> O --> E
    S -. "sticky overrides restored at startup" .-> O
```

#### Terms

| Term | Meaning |
|---|---|
| **Native configuration** | The application's own logging configuration: `log4j2.xml`, `logging.properties`, WildFly's `standalone.xml`. LogAperture reads it and never writes it. |
| **Vendor defaults** | The file named by `--vendor-defaults=` at agent start. For every setting it names, it replaces the native value. |
| **Baseline** | Native configuration altered by the vendor defaults. What `reset` returns a target to. |
| **Override** | An operator's change to one logger or handler (`set`), with a tier: `session` (until restart), `for <duration>`, or `sticky` (saved in the state file and restored at startup). |
| **State file** | Where sticky (and unexpired `for`) overrides are saved between restarts (§6.3). |
| **Effective level** | The baseline altered by the override, if any: what the application actually runs at. The `EFFECTIVE` column of `logctl list loggers`. |
| **Native default** | The native configuration's value alone, ignoring the vendor defaults. What `reset --to-native` lands on. |

#### Personas

- **Operator**: tunes a running system (production, test, a developer's machine). For them the
  baseline is the reference point: they override what they need and `reset` puts it back.
- **Vendor**: whoever ships the vendor defaults file with the product (the product team, an
  integrator). They produce the next version of the file in a pre-production sandbox by tuning
  live and running `logctl export vendor-defaults` (#62); they never edit the file by hand.

#### Reset and `--to-native`

- `logctl reset logger <target>` (and `handler`, `default-handler`, and their plural forms) removes
  the override and returns the target to its **baseline**.
- `logctl reset … --to-native` returns it to its **native default** instead, ignoring the vendor
  defaults for that target until restart. It follows native configuration while it lasts: if
  native configuration changes (a WildFly management change, a Logback reload), the target moves
  with it. A later plain `reset` returns the target to its baseline. It removes a sticky override
  only with `--include-sticky`, like any reset. On a target the vendor defaults don't name, it is
  the same as a plain reset.
- For the operator, `--to-native` enables nothing new: `set logger <target> <native level>
  session` has the same effect, apart from following native changes.
- For the vendor, it is how an entry is taken out of the next vendor defaults file. Taking a
  logger the vendor defaults set to `DEBUG`, whose native configuration says `INFO`:

  | Vendor runs, before exporting | Next vendor defaults file says |
  |---|---|
  | nothing | `DEBUG` (unchanged) |
  | `set logger org.perfmon4j WARN sticky` | `WARN` |
  | `set logger org.perfmon4j INFO sticky` | `INFO`, locked even if native configuration later changes |
  | `reset logger org.perfmon4j --to-native` | no entry: native configuration decides from now on |

  A `session` or `for` override never reaches the exported file.

Spec: [`doc/specs/reset-to-native.md`](specs/reset-to-native.md) (issue #94). Rules follow the
same shape ([`doc/specs/alter-rule.md`](specs/alter-rule.md), issue #96): `logctl alter rule`
changes a rule in place; for a vendor rule it is an override, `reset rule` returns to the vendor's
definition, and `reset rule … --to-native` switches the rule off until restart.

---

## 7. Feature 3 — The squelch engine

### 7.1 Automatic storm collapse — the case declarative rules cannot cover

**The primary source of runaway log volume is a bug you have not seen yet.** Unexpected errors from unexpected usage patterns; a defect that drops into a tight loop throwing exceptions. By definition nobody wrote a squelch rule for it in advance, and nobody will be watching when it starts.

This is a significant qualification on everything else in this section. The declarative rule engine is the right tool for *known* noise — the Apache connection-retry chatter you have lived with for two years. It is structurally the wrong tool for the failure mode that actually fills customers' disks, because authoring a rule requires already knowing the shape of the problem.

So the engine needs a content-agnostic, zero-configuration layer that runs underneath the rules:

**Behaviour.** Any event whose fingerprint repeats beyond a threshold within a window automatically collapses. The first occurrence is emitted in full, always — it is the diagnostically valuable one. Subsequent identical occurrences are counted rather than written, with a periodic summary line, and a closing line when the storm subsides.

```
03:14:02 ERROR [com.acme.batch.Worker] Unable to reserve slot
    org.acme.SlotException: no capacity
        at com.acme.batch.Worker.reserve(Worker.java:88)
        ... full trace ...
03:14:07 WARN  [logaperture] storm collapse engaged: com.acme.batch.Worker / SlotException
                        (Worker.java:88) — 4,118 in 5s, suppressing duplicates
03:19:07 WARN  [logaperture] storm continuing: 2,431,900 suppressed since 03:14:07
03:41:22 INFO  [logaperture] storm ended: com.acme.batch.Worker / SlotException —
                        3,104,772 suppressed over 27m15s
```

**Fingerprinting, in two tiers.** Discriminating storms requires knowing the throw site, but `Throwable.getStackTrace()` clones the entire array and is far too expensive to call on every event in a storm. Use a cheap key always — `(logger name, level, throwable class, normalized message)` — and escalate to a frame-based key (top three to five frames) only by *sampling*, once the cheap key already indicates a storm. That keeps the hot path allocation-free while still separating two different bugs that happen to throw the same exception type.

**Suppress before formatting, not before writing.** In a storm the disk write is not the only cost — rendering a sixty-frame trace with its cause chain is significant CPU, repeated tens of thousands of times per second. Gate-stage denial runs before the layout or formatter executes (Logback's `TurboFilter`, a Log4j2 context-wide filter, JBoss LogManager's `Logger.setFilter`), so collapsing a storm reclaims CPU as well as bytes, and may keep the application responsive enough to be diagnosed.

Be honest about the limit: `fillInStackTrace` has already run at construction time, inside the application's own loop. The agent cannot recover that cost, only the logging-side rendering.

**Self-relaxing and self-announcing.** Collapse engages and disengages automatically on rate, and says so in the log at both ends. This is the §9.6 detectability requirement doing real work — a customer must never find a silent hole where three million events used to be.

**Detection is valuable even without suppression.** A storm *detector* that only reports — "logger X emitted 40,000 near-identical exceptions in five minutes starting 03:14, first occurrence below" — is precisely the diagnostic that identifies a tight-loop bug, and it changes no behaviour at all. That puts it in the read-only Layer 1 release, and it is probably the most compelling single thing in that release.

**In 1.0, detection is opt-in** (issue #151, [`doc/specs/storm-detection-toggle.md`](specs/storm-detection-toggle.md)). It costs every log call that reaches a handler, and it is report-only until the collapse above ships in Release 2 (#27), so it starts disabled. `--storm-detection=on` on the agent starts it enabled, and `logctl enable storms` / `disable storms` set it at runtime.

**Defaults.** On, with conservative thresholds. Content-agnostic, so it needs no knowledge of the application. Subject to the suppression floor (§9.5) like everything else.

### 7.2 Rule model

A rule is `{ id, description, enabled, when, then, terminal, dryRun }`.

**Matchers (`when`)** — all specified matchers must hold (AND); each matcher may express its own disjunction.

| Matcher | Forms |
|---|---|
| `logger` | `equals`, `startsWith` (with `includeChildren`), `glob`, `regex` |
| `level` | `equals`, `atLeast`, `atMost`, `in [...]` |
| `message` | `contains`, `containsIgnoreCase`, `startsWith`, `regex` |
| `throwable` | `type` (with `includeSubclasses`), `message` matchers, `anyCause` to walk the cause chain, `present: true/false` |
| `thread` | name matchers |
| `context` | MDC / ThreadContext key-value matchers |
| `marker` | name matchers (where supported) |
| `frame` | a stack frame matching a class/package pattern is present — expensive, opt-in only |

**Prior art to weigh when the matcher/expression syntax is actually designed:** JBoss/WildFly's own LogManager has shipped a message-regex gate for years via its `filter-spec` grammar — e.g. `not(match("UT005108"))` on a `<logger category="io.undertow">` element, silencing one known-benign message code by regex without touching the category's level. The composable forms (`not(...)`, and the `all(...)`/`any(...)` conjunction/disjunction JBoss LogManager also supports) are a mature, battle-tested precedent for exactly this table's `message.regex`-style matching, and worth a direct look given WildFly is already a first-class target elsewhere in this project. §18.13 / #63 proposes carrying the same idea one step further — content matching driving logger *configuration*, not just a gate action.

**Actions (`then`)** — ordered list, applied in sequence.

| Action | Stage | Notes |
|---|---|---|
| `drop` | gate | Terminal by definition |
| `rateLimit` | gate | `max`, `per`, `onExceed: DROP\|TRIM`, `emitSummary` |
| `dedupe` | gate | Key derived from logger + normalized message + throwable type; `window`, `emitSummary` |
| `sample` | gate | `oneIn: N` or `every: duration` |
| `trimStackTrace` | render | `frames: N` (0 = message line only), `collapseCauses`, `appendSummary` (e.g. `... 47 frames omitted by rule apache-connect-noise`). A per-category, level-conditional form of this — set like a level override, no rule authored — is planned as §18.8. |
| `redact` | render | `pattern` → `replacement`; applies to message and throwable messages |
| `summarize` | render | Replace multi-line output with a single line |
| `tag` | gate | Add an MDC key — useful for downstream routing |
| `downgrade` | mutation | Deferred to a later milestone |

### 7.3 Evaluation semantics

- Rules evaluate in declaration order.
- `terminal: true` stops evaluation after a match.
- A `drop` always terminates.
- Render-stage actions accumulate; conflicting parameters resolve last-write-wins, logged as a diagnostic warning at config load.
- Rules are compiled once into an immutable plan and published via a `volatile` reference — evaluation is lock-free, updates swap the whole plan.

### 7.4 The keep-one-in-N escape hatch

The obvious failure mode of squelching is going blind. Every suppressing rule should support `sampleFull: { every: <duration> }` — one completely untouched event per interval per rule, so the full diagnostic is still in the log when someone needs it. This should be **on by default** with a sensible interval, and require an explicit opt-out. It is the single feature that makes this tool safe to recommend.

### 7.5 Worked example — the original use case

```yaml
version: 1

levels:
  - logger: com.acme.noisy
    level: WARN
    expiresIn: 30m
    reason: "INC-4412 investigation"

rules:
  - id: apache-connect-noise
    description: "Connection failures from Apache libs: keep the line, drop the trace"
    when:
      logger:
        startsWith: org.apache
        includeChildren: true
      level: { atLeast: WARN }
      throwable:
        present: true
        anyCause: true
        message: { containsIgnoreCase: "unable to connect" }
    then:
      - trimStackTrace:
          frames: 0
          appendSummary: true
      - sampleFull: { every: 10m }
    terminal: true

  - id: batch-storm-guard
    when:
      logger: { startsWith: com.acme.batch }
    then:
      - rateLimit:
          max: 100
          per: 1m
          onExceed: DROP
          emitSummary: true
```

### 7.6 Observability of the engine

Per-rule counters, exposed via JMX and the HTTP endpoint: `evaluations`, `matches`, `dropped`, `trimmed`, `bytesSaved`, `lastMatchAt`, `errors`. Two reasons this matters more than it looks: it's how an operator verifies a rule does what they meant, and "this rule saved 4.2 GB today" is the number that gets the tool adopted.

### 7.7 Dry-run mode

`dryRun: true` on a rule (or globally) increments counters and records sample matches without altering output. Non-negotiable for adoption — nobody enables log suppression in production without first seeing what it would have suppressed.

---

## 8. Control plane and user interfaces

### 8.1 One command model, several surfaces

> Implementation spec for the `logctl` CLI transport: [`doc/specs/cli-transport.md`](specs/cli-transport.md).

Every surface is a client of the same command model, subject to the same capability checks (§9.3), the same expiry defaults (§6.1), and the same audit trail (§9.7). **No surface is a privileged path.** A UI that can do something the CLI cannot is a security hole with a friendly icon.

**JMX (v1, required).** Zero dependencies, works everywhere, usable from JConsole, VisualVM, and `jcmd`. The reference implementation; everything else is a convenience over it.

**CLI over the Attach API (v1).** `logctl levels`, `logctl debug com.acme for 30m --reason INC-123`, `logctl top`, `logctl doctor`, `logctl status`, `logctl undo`. UID-gated by the JVM, so authentication comes free from the OS (§9.8). Note that JDK 21+ warns on dynamic agent loading (JEP 451) and may need `-XX:+EnableDynamicAgentLoading` — document this prominently.

### 8.2 The agent never listens

A user interface is worth building. A **listening socket inside the customer's JVM** is not, and the two are separable — that is the whole design here.

Recall §9.11.1: the Quarkus Dev UI vulnerability worked because browser JavaScript can reach localhost without a preflight, so "it only binds to loopback" is not a boundary when a browser runs on the same machine. Keeping the agent free of any listener preserves the claim that matters most in a security review — *this agent opens no network connections, inbound or outbound, ever* — and it is a claim a customer can verify by inspection rather than by trusting configuration.

So the rule is: **UIs are clients of the attach transport, exactly like the CLI. Nothing is added to the agent.**

### 8.3 Terminal UI — the recommended first interface

A full-screen interactive TUI, `logctl console`, over the same attach transport (JLine or Lanterna). No network, no browser, no new attack surface, no packaging problem, and it costs nothing security-wise because it is the CLI with a different renderer.

It also fits the deployment reality better than a browser would: a support engineer on a customer site is usually inside an SSH session, where a TUI works and a browser does not.

Pulled forward to alpha-2 (§17). Capture and open questions: [`doc/specs/console.md`](specs/console.md).

### 8.4 Browser UI — hosted by the CLI, not the agent

If a browser interface is wanted later, `logctl ui` starts a short-lived local web server **inside the CLI process**, which talks to the JVM over the attach API. The agent stays inert. The surface exists only while the user is looking at it, is never present on a customer machine, and cannot be misdeployed because it is not part of the agent distribution at all.

It still needs the §9.11.1 protections — unguessable path, required token, strict `Origin` checking, rejection of simple cross-origin requests — because localhost remains browser-reachable. The difference is that the blast radius is a process the user explicitly started and will close, rather than a permanent surface inside a production application server.

Ship it in `logaperture-dev` (§9.11) regardless.

### 8.5 What the interface is actually for

The motivating task — find a logger, see its level, change it — is harder than it sounds, and getting it right is most of the value.

**"Discovered" is the correct framing, and it needs to be visible.** Loggers exist only once something instantiates them, so any catalogue is partial. The UI must say so rather than presenting an incomplete list as complete. Show four states distinctly:

- **Live** — instantiated in this run
- **Known** — observed in a previous run, not yet this run. Still a valid target: both Logback and Log4j 2 accept a level on a logger that does not exist yet, so pre-setting works
- **Inferred** — derived from loaded class packages (§8.6), never yet observed logging
- **Referenced but never seen** — an override or rule names it, but it has never appeared. Usually a typo, occasionally dead code. **Surface this as a warning**; it is a free diagnostic and catches the most common configuration mistake there is

**Persist the catalogue and merge across runs.** The list should get richer every time the application runs, and should survive restarts along with everything else in §6.

**Present a tree, not a list.** A large application has tens of thousands of logger names; a flat searchable list is unusable. Package tree, collapsed by default, with fuzzy search, and both *configured* and *effective* level shown side by side — the difference between those two is the single most common source of confusion in logging, and showing both silently answers most support questions.

**Sort by volume.** You already compute bytes per logger for `top` (§16.1). Putting that number in the tree turns "browse the loggers" into "show me what is noisy", which is the question the user actually has. No comparable tool does this.

**Casual users need the safety rails most.** Default to a duration with a visible countdown, make `undo` prominent, preview rules against recent events before applying, and show the active-overrides panel permanently rather than behind a menu. The person least likely to remember they enabled DEBUG is exactly the person this interface is for.

### 8.6 Enriching discovery from loaded classes

Runtime observation can be augmented cheaply: most loggers are named after their declaring class, so walking `Instrumentation.getAllLoadedClasses()` and deriving the package tree gives useful autocomplete long before those classes ever log. Treat the results as **inferred** rather than real, and never let an inferred name silently become an override target without the user seeing which state it came from.

---

## 9. Safety, failure modes, and security

### Fail-open discipline — and its one deliberate exception

**Two mechanisms with opposite defaults.** This is a real tension and it should be explicit in the design rather than discovered later:

- **Rule evaluation** fails *open*. A broken matcher, a throwing action, an adapter that won't install — all of these result in unmodified log output. A bug in this project must never silence an application's logs.
- **The disk and volume guards** (§16.3, §16.4) fail *closed*. When the log volume is about to exhaust the disk, dropping log lines is strictly better than taking the application down. This is the one place where the tool deliberately chooses less logging under uncertainty.

Both are safe only because every guard action announces itself (§16.4). "There is no log line here" and "the log line was suppressed at 03:14 by the disk guard" must be distinguishable during an investigation.

### Ordinary failure handling

- Any exception inside a matcher or action is caught, counted, and the event passes through unmodified.
- A rule exceeding an error threshold auto-disables and raises a diagnostic.
- Global kill switch: `-Dlogaperture.disabled=true`, honoured without requiring the control plane to be reachable.
- If adapter installation fails, the agent logs a diagnostic and does nothing further. The application must start normally.

### 9.1 Security is the load-bearing design constraint, not a hardening pass

Two capabilities make this a security-relevant component regardless of intent. **Suppressing log output is the ability to hide activity.** **Raising log verbosity is the ability to create a data exposure that did not previously exist** — DEBUG logging routinely dumps request bodies, bearer tokens, SQL with bound parameters, and personal data into a file with weaker protections than the database it came from. The second risk is the less obvious one and the more likely to bite on a customer's machine.

Both must be governable by whoever owns the machine, and neither can be retrofitted onto a design that assumed a trusted operator.

### 9.2 The governing principle: restrictions compose, permissions do not

There are two legitimate authorities here and they will conflict. The vendor ships rule packs and needs support workflows to function. The customer's system administrator owns the machine and may have regulatory obligations the vendor knows nothing about.

Resolve it by never asking who wins:

> A capability is available only if **every** layer in the chain permits it. Each layer may restrict further. No layer can restore what a layer above it denied.

The chain, outermost first:

1. **Agent build** — what the code can do at all. Absent code paths are the strongest control.
2. **Vendor policy** — what you ship enabled, in a signed rule pack.
3. **Customer administrator policy** — a root-owned file on their machine. Can deny anything.
4. **Runtime grant** — what a given operator is actually exercising, within all of the above.

This is a pure intersection, which makes it analysable, testable, and explicable to a security reviewer in one sentence. It also means the customer can always say no, which is the property that gets the tool approved.

### 9.3 Capabilities

Authorization is per-capability, not a single on/off. The split that matters most is between operations that look similar but carry opposite risks:

| Capability | Risk it carries |
|---|---|
| `view` | Logger names and metrics can be mildly informative to an attacker; otherwise low |
| `level.raise` | **Data exposure.** Verbose logging writes secrets and PII to disk. Also disk exhaustion |
| `level.lower` | **Evidence loss.** Silencing a category that mattered |
| `rules.apply` | Applying a pre-authored, signed rule pack |
| `rules.author` | Writing arbitrary new rules at runtime — a much larger grant than applying one |
| `suppress` | Drop/trim actions specifically, separable from rate limiting |
| `capture` | **Data egress.** Producing a bundle of log content that leaves the machine |
| `persist` | Making a change outlive the process, rather than expiring |
| `guard.override` | Disabling or loosening the disk and volume guards |
| `diagnostics` | Turning a diagnostic instrument on or off — `logctl enable\|disable storms` (#151). Costs CPU when on; loses diagnostic history when off, but no log data |

A typical support workflow needs only `view`, `level.raise`, `rules.apply`, and `capture` — a considerably smaller grant than "administer logging", and one a security reviewer can approve. Design the CLI so that the common path exercises the minimum set.

### 9.4 Sealed at boot

Some settings must be fixed when the JVM starts and have **no runtime mutation path in the code at all**. Not an authorization check that could be bypassed — an absent method.

- The policy file location
- The capability grants themselves
- The protected-category lists (§9.5)
- Whether a network control plane binds at all
- Whether `rules.author` is permitted
- The audit sink destination
- Maximum permitted override duration

These come from agent arguments and a policy file whose path is given at agent start. The agent verifies at load that the policy file is not writable by the account the JVM runs as, and refuses to enable anything beyond `view` if it is. **On a locally hosted deployment the filesystem is the real trust boundary** — an attacker who can rewrite a root-owned policy file already owns the machine, and no amount of cryptography inside the JVM changes that.

Signing matters for a different reason: rule packs and recipes *travel*, emailed to a customer during a support call. Sign those, verify against a key pinned at agent start, and reject unsigned packs when policy requires it.

### 9.5 Two symmetric protected lists

- **Suppression floor** — categories no rule may drop, trim, or downgrade. Security, authentication, audit, transaction, and licensing loggers.
- **Verbosity ceiling** — categories no operator may raise above a stated level, because they are known to emit sensitive data at DEBUG. Persistence layers, HTTP wire logging, security token handling.

Both sealed at boot, both settable by the vendor and further tightenable by the customer, both refusing-and-auditing on violation rather than silently ignoring. The verbosity ceiling is the one most projects omit and the one most likely to prevent an actual incident.

### 9.6 Suppression must never be silent

More important than any of the above, because it protects the categories nobody thought to protect:

**Every suppressed event is counted, and the counts are visible in the log itself.** A periodic line — `logctl: 1,247 events suppressed in the last hour (rule apache-connect-noise: 1,203; disk-guard: 44)` — means the log never contains an undetectable hole. An investigator can always distinguish "nothing happened" from "something was suppressed, here is what and by which rule".

Detectability is a stronger and cheaper guarantee than prevention, and it degrades gracefully: even a misconfigured or malicious rule leaves a trace of its own operation.

### 9.7 The audit trail

- Separate sink, which squelch rules cannot match and the runtime cannot redirect.
- Records the **revert** as well as the change — an override that expired unnoticed is exactly what an audit needs to show.
- Fields: principal, source (CLI / JMX / HTTP / file), what changed, previous value, expiry, `reason`.
- **What changed is labelled by kind** (issue [#137](https://github.com/ddeuchert/logaperture/issues/137)): `logger=<name>` for a logger level or a rule (named by the logger it applies to), `handler=<name>` for a handler level or the `DEFAULT_HANDLERS` membership, `file=<path>` for a record about a whole file — the vendor defaults file loaded, the state file a resume restored from. A reader can grep `handler=` for every handler change without matching a logger that happens to share the name.
- **Hash-chained entries** — each record includes a digest of its predecessor. Cheap to implement, makes deletion or alteration detectable, and is the sort of thing that turns a security review from an argument into a checkbox. **Not built in 1.0** (issue [#164](https://github.com/ddeuchert/logaperture/issues/164)): the trail is plain lines, and nothing calls it tamper-evident until this lands. An unkeyed chain only catches an editor who doesn't recompute it, so it needs a key or an off-machine anchor to mean anything; tracked in issue [#181](https://github.com/ddeuchert/logaperture/issues/181).
- Optionally mirrored to syslog or the Windows Event Log so the record leaves the process entirely.

### 9.8 Authentication comes from the operating system

The local attach path is UID-gated by the JVM: on Linux and macOS only the account running the JVM, or root, can attach; on Windows an elevated Administrator can also attach to a service running as another account (tested against `LocalSystem`, [`doc/specs/service-account-access.md`](specs/service-account-access.md)). That set is exactly the set that should be able to control logging, it requires no credential management, and it is already audited by the OS. **Make the local CLI the primary and best-supported surface.**

Every other surface is strictly worse and should be treated accordingly. JMX inherits the JVM's JMX authentication and is only as good as that configuration. The HTTP plane is the one that converts a local tool into a remote attack surface: off by default, refuses to start without authentication configured, never binds a wildcard address by default, TLS or loopback only.

### 9.9 Capture bundles are a data egress channel

`logctl capture` collects log content and packages it to leave the customer's premises, with vendor-supplied rules deciding what goes in. Treat it as the egress path it is:

- **The agent never listens, and connects out only to a hub the operator configures** ([`specs/hub.md`](specs/hub.md) C18, S1, S3). Without `--hub` it opens no network connection, for any feature. With it, the agent connects to that one address only, verifies it by a pinned public key, and sends logger names, levels, counts and diagnostics, never message text unless a capability for it is granted. Capture bundles never go that way: the bundle is written to local disk and a human moves it. Document this as an absolute property — it is a claim a customer's security team can verify by inspection.
- **A manifest** listing exactly what was included, so an administrator can review before sending.
- **Customer redaction is additive.** The customer can add patterns; they cannot remove vendor ones, and neither can remove those covering credentials.
- `capture` is separately deniable, so a customer can permit diagnostics while forbidding extraction.

### 9.10 The agent's own supply chain

You are asking a customer to install a new binary that runs with full JVM privileges inside their application server. That deserves the same rigour you are asking of them:

- Signed artifacts, reproducible builds, published SBOM, minimal dependencies. The zero-dependency goal in §2 is now a security requirement, not an aesthetic one.
- **No expression interpolation, lookups, JNDI, or scripting anywhere in rule evaluation.** The lesson of CVE-2021-44228 is that a logging component sits on an attacker-reachable data path; rules must be pure pattern matching over strings, and attacker-controlled log content must never be interpreted.
- **Regex is an attack surface.** A catastrophically backtracking pattern in a rule pack, evaluated on every log event, hangs the application. Validate patterns at load, enforce a step budget at evaluation, and prefer literal matchers where the semantics are equivalent (§10 already wants this for performance — it is also a DoS control).
- All state size-bounded (§16.7), so a crafted log stream cannot exhaust the heap via the dedupe map.

### 9.11 Modes, on the Quarkus dev-mode pattern

Secure defaults conflict with the "faster than println" goal. Rather than splitting the difference, bundle the capability grants into named modes — and take the deeper lesson from Quarkus, which is not that dev tooling is *flagged off* in production but that it **is not present in the production artifact at all**.

**Absence beats configuration.** A capability that isn't in the deployed jar cannot be misconfigured, cannot be escalated, and cannot have a vulnerability that matters. A flag can be wrong; a missing file cannot. This argues for splitting the distribution:

| Artifact | Contents |
|---|---|
| `logaperture-agent.jar` | Adapters, rule engine, level control, expiry, `top`, `doctor`, budgets, disk guard, capture, audit, capability model. Safe to ship to a customer. |
| `logaperture-agent-dev.jar` | Optional add-on: highlight and banner actions, baseline recording, runtime `rules.author`, any interactive UI, tracing integrations. **Never included in a customer-facing distribution.** |

Mode selection then becomes partly a question of *which files are on disk*, verifiable by a directory listing rather than by auditing configuration. That is a far easier claim to make to a customer's security team, and a far easier one for them to check.

**The four modes:**

| Mode | Grants | Defaults |
|---|---|---|
| `dev` | Everything, including `rules.author`. Requires the dev add-on present | Ephemeral only, guards generous, verbose self-diagnostics |
| `preprod` | Mutating capabilities granted, `rules.author` optional | Guards on, audit on, verbosity ceiling enforced |
| `prod` | **Default.** Deny beyond `view` unless the policy file grants more | Everything on, deny by default, no network plane |
| `off` | Agent loaded but inert | Enabling requires a JVM restart |

`off` is worth having as distinct from "not installed": a customer can keep the agent in place, inert, with the property that turning it on requires a restart with changed arguments. Restart-to-enable is itself a meaningful safety guarantee, and for the strictest deployments you may want `prod` to permit `view` and `capture` live while requiring a restart for anything mutating.

**Mode is sealed at boot and composes downward.** It comes from agent arguments and the policy file, never from an environment variable the application could set, and there is no runtime path to change it. It behaves as another layer in the §9.2 chain: if the policy file says `prod`, the presence of the dev add-on grants nothing. The more restrictive setting always wins, so a stray dev jar on a customer machine is inert rather than dangerous.

**Default to `prod`.** Quarkus can default to dev because you explicitly type `quarkus:dev`. An agent attached through `JAVA_OPTS` has no such signal, and the failure mode is a dev-configured agent reaching a customer. Requiring a developer to add one flag to `standalone.conf` once is acceptable friction.

**Announce the mode, unsuppressibly.** Anything other than `prod` emits a prominent, protected line at startup — `LogAperture 1.0 — DEV MODE: permissive authorization, not for production use`. It cannot be squelched, including by the agent's own rules. A misdeployed dev agent then shows up in the first twenty lines of any customer log, which is how you would actually catch it. `doctor` should report the mode as a finding, and the capture bundle manifest should record it, so a bundle that arrives from a customer tells you immediately if their agent is misconfigured.

### 9.11.1 The cautionary half of the Quarkus analogy

Quarkus dev tooling is also the source of the best argument against building an interactive UI for this at all. <cite index="34-1">CVE-2022-4116 was a vulnerability in the Quarkus Dev UI allowing remote code execution on the machine running it, triggered simply by visiting a crafted webpage while the Dev UI was running.</cite> <cite index="31-1">It was rated 9.8 on CVSS v3</cite>, and <cite index="30-1">while it affected only dev mode and not production services, the impact was severe because it gave an attacker local access to a developer's machine.</cite> <cite index="29-1">The proof of concept opened a calculator, but the same technique could plant a keylogger to capture production credentials, or use the developer's tokens to modify source code.</cite>

The mechanism matters: <cite index="28-1">JavaScript on a malicious page can issue requests to localhost without a preflight, so localhost-bound services are reachable from the outside.</cite> "It only binds to localhost" is not a security boundary when a browser is running on the same machine.

Three consequences for this design:

1. **Dev mode being lower-risk is an illusion when the surface is browser-reachable.** A developer's workstation holds production credentials and source-signing keys; it is not a low-value target.
2. **Prefer the attach-API CLI over any HTTP surface**, including in dev. The attach path is UID-gated and has no browser-reachable endpoint, which eliminates this entire class. This considerably strengthens the case for cutting the HTTP control plane from 1.0.
3. If an HTTP surface is ever built, it needs an unguessable path, a required token, strict `Origin` checking, and rejection of simple cross-origin requests — not merely a localhost bind. <cite index="34-1">Quarkus's own interim workaround was to move the endpoint to a random path</cite>, which tells you how thin the default protection was.

### 9.12 Deliverable: a written threat model and control mapping

Customers in regulated environments will put this through security review, and "it can turn off logging" is a finding waiting to happen. Get ahead of it with two short documents in the repository:

1. A threat model naming the principals, the abuse cases (evidence destruction, data exposure through verbosity, egress through capture, DoS through regex), and the control for each.
2. A mapping of those controls to the requirements customers are actually audited against — log integrity and retention obligations under PCI-DSS, HIPAA, SOX and similar.

This is unglamorous and it is the difference between a tool that gets approved and one that gets banned. It is also a genuine differentiator: no comparable tool ships one.

---

## 10. Performance

Every gate-stage evaluation happens on the caller's thread inside the logging call. The budget is explicit and measured by JMH benchmarks ([`doc/specs/overhead-benchmarks.md`](specs/overhead-benchmarks.md)); the measured numbers are published on the user guide's [Overhead page](../guide/overhead.md), with each run's raw results in [`doc/overhead/`](overhead/). The published numbers come from a quiet, pinned machine; CI runs a smoke pass of every benchmark to keep them working, with no threshold, because shared runners are too noisy to gate on:

- **Target: the added cost per evaluated event grows with the logarithm of the rule count, not linearly.** The count *n* is the rules **effective on the record's logger** (its own and those inherited from its parents), not every rule in the context: a rule bound to another category costs a record nothing beyond the near-zero below. The budget is `50 ns + 35 ns × log₂(n + 1)`, checked against the difference plus its error:

  | Effective rules *n* | 1 | 5 | 20 | 100 | 1000 |
  |---|--:|--:|--:|--:|--:|
  | Budget | 85 ns | 140 ns | 204 ns | 283 ns | 399 ns |

  At ~20 rules this is the < 200 ns this section has always promised; the curve says what more rules may cost, and fewer. A rule-by-rule scan grows linearly and crosses any such curve, so meeting it takes matching that is indexed rather than iterated (see *One pass over the message* below).
- **Near-zero for loggers no rule can match.** For 1.0, "near-zero" means ≤ 50 ns added for an idle agent and for a logger no rule can match, checked against the difference plus its error.
- **What a match saves.** The budgets above are what every record on a ruled logger pays. A record a `drop` denies then skips the handler's layout, encoding, the write and everything downstream of it (disk, shipping, indexing, retention); a `trim` skips rendering and writing most of a stack trace, often kilobytes. Those savings are published next to the costs, measured against no agent with a real handler, so a reader can weigh the gate's price against what it saves on the records it matches; on a matched record the net is expected to come out below no agent at all.
- **Per-logger resolution cache.** Most matchers are decidable from the logger name alone. Precompute, per logger name, the subset of rules that could possibly match, cached in a bounded map. Loggers matching nothing get a fast-path no-op.
- **Cheapest matcher first.** Compile rules so name/level checks run before message checks, and message checks before throwable-chain walks. Reject regex where a literal `contains` is equivalent — do that rewriting at compile time. A rule bound to a throwable type is skipped on a record with no throwable before anything else is looked at; a `trim` never applies to such a record at all.
- **One pass over the message.** When a logger's effective rules are resolved (that is, when a rule changes, not per record), compile all their message matchers into one multi-needle matcher (Aho–Corasick, case-insensitive needles folded into the same automaton). It scans the formatted message once, at a cost that follows the message's length, not the rule count, and reports exactly which rules' message matchers hold; only those rules then have their remaining checks run, in rule order, so first-match-wins and hit counts are unchanged. Not a combined `java.util.regex` alternation: it backtracks through every alternative at every position, no better than one search per rule (#148).
- **Never call `Throwable.getStackTrace()` during matching.** It clones the whole array. Match on throwable type and message; if frame matching is requested, use `StackWalker` on JDK 9+ with a frame limit, and mark the matcher as expensive in documentation.
- **Zero allocation on the non-matching path.** No iterators, no boxing, no string concatenation.
- **Async-safe.** Log4j2's `MutableLogEvent` is reused across events — never retain a reference to an event or its fields beyond the call.

---

## 11. Compatibility matrix

**What 1.0 supports** (agreed 2026-09-27, §17.1). This is the matrix the 1.0 release states; the table after it is the long-term target, not a 1.0 promise.

| Axis | 1.0 |
|---|---|
| JDK | 17, 21, 25. The codebase uses records and switch expressions throughout, so a lower floor is a port, not a flag change. EAP 7.4 on JDK 8/11 is a known gap. |
| WildFly | Standalone mode, 26.1 through current. Every feature: level and handler control, vendor defaults, recipes, `drop` / `trim`, `top`, `doctor`, storm detection. No domain mode; no EAP claim until one is tested. |
| Plain `java -jar` | Logback: level control, plus the level settings in vendor defaults and recipes. `java.util.logging` alone: from 1.1.0, every WildFly feature, except that `doctor`'s file checks skip a JDK `FileHandler` ([`plain-jvm-jul.md`](specs/plain-jvm-jul.md), #221). A framework bundled inside the application (a fat jar) is found by the class-loader detector from 1.1.0 ([`class-loader-detector.md`](specs/class-loader-detector.md)); the first one is Log4j 2. |
| Quarkus JVM mode | Not in 1.0.0. Planned for 1.1.0 ([`quarkus-support.md`](specs/quarkus-support.md), signed off 2026-10-18). |
| Log4j 2 | Not in 1.0.0. Planned for 1.1.0, 2.20.0 and later: plain JVM, a Spring Boot fat jar, a Tomcat webapp, and a WildFly deployment with its own `log4j-core` ([#302](https://github.com/ddeuchert/logaperture/issues/302); findings in [`doc/spikes/log4j2-adapter.md`](spikes/log4j2-adapter.md); spec [`log4j2-adapter.md`](specs/log4j2-adapter.md), signed off 2026-11-01). |
| Not supported | Spring Boot and Tomcat with Logback, Jetty, Quarkus native image. |

**Long-term target:**

| Axis | Long-term target |
|---|---|
| JDK | 8 through current LTS+ (compile to 8 bytecode for the agent core, multi-release jar for `StackWalker` and JPMS handling) |
| Logback | 1.2.x, 1.3.x, 1.4.x, 1.5.x (note the jakarta split at 1.3) |
| Log4j 2 | 2.20+ (raised from 2.17 on 2026-11-01: below 2.20 the fluent API skips filters, so `drop` can't see its events, and there is no explicit-level API; [`doc/spikes/log4j2-adapter.md`](spikes/log4j2-adapter.md)) |
| Log4j 1 | 1.2.17, plus reload4j |
| JBoss LogManager | Current WildFly line, the EAP versions in your estate, and Quarkus JVM mode |
| JUL | all |
| SLF4J | 1.7.x and 2.x, as a facade over the above |
| Containers | plain `java -jar`, WildFly, Spring Boot fat jar, Tomcat, Quarkus JVM mode, Jetty (see §15.3) |
| Not supported | Quarkus/GraalVM native image — no JVM, no `-javaagent`. OSGi and Karaf are out of scope for 1.0 |

JPMS on 9+ requires the correct manifest attributes (`Premain-Class`, `Agent-Class`, `Can-Retransform-Classes`, `Can-Redefine-Classes`) and possibly `Add-Opens`. Test on a modular application early — it is a common late surprise.

### 11.1 Component versioning (`logctl` ↔ agent)

The project follows [Semantic Versioning](https://semver.org). This section fixes what a *major* version means for the two shipped components — the **agent** and the **`logctl`** CLI — and what compatibility a user can rely on when their versions do not match.

**One version number, released together.** The agent and `logctl` share a single project version and are released as a pair (they build from one Maven reactor and ship together in `logaperture-<version>.zip`, §19). Matched versions are the **recommended pairing**. The skew tolerance below exists so a staged rollout — upgrade the agent across a fleet, then the CLIs, or the reverse — is safe, not so that a `1.0` CLI is expected to drive a `1.9` agent indefinitely.

**The contract surface is the agent's control surface, not the CLI.** Per §8.1, `logctl` "adds no operation, changes no operation signature"; it is one client of the operations the agent exposes over JMX. So the compatibility promise is a promise about **the agent's MXBean interfaces, their operation semantics, and the `--json` output shapes** — with `logctl` as a consumer of them, alongside JConsole, a future TUI (§8.3), and any other client.

**Within a major version, that surface is additive only.** Permitted in a minor or patch release:

- new MXBean operations and attributes;
- new *optional* parameters on an existing operation (a new overload, or a parameter object with defaulted fields);
- new members on an enum (levels, capabilities, audit sources);
- new fields in a `--json` object.

Not permitted until the next major:

- removing or renaming an operation, attribute, or `--json` field;
- changing a method signature, or the meaning of an existing parameter;
- narrowing or retyping a return value or `--json` field;
- removing an enum member.

Every client must tolerate an **unknown enum member** (a newer agent returning a capability or audit source the client has not heard of) by degrading, not failing — this applies to `--json` consumers too.

**Three guarantees follow:**

1. **Newer `logctl` → older agent (backward).** A `logctl` connects to any older same-major agent. Operations present on both behave identically. An operation or option the older agent does not implement fails with a specific, actionable message that names the required agent version, a dedicated exit code (see [`doc/specs/cli-transport.md`](specs/cli-transport.md) — distinct from a usage error), no stack trace, and no partial mutation.
2. **Older `logctl` → newer agent (forward).** A `logctl` connects to any newer same-major agent and drives the subset of operations it knows; operations added later are simply invisible to it. This is safe precisely because of the additive-only rule.
3. **Neither side assumes the other's version** beyond the probe below.

**Detecting the mismatch.** The agent already publishes `-Dlogaperture.version` on successful install (cli-transport.md — "the version probe for any future client"). Degradation has two levels:

- **Floor (required):** `logctl` maps a JMX "no such operation / attribute" outcome (`ReflectionException`, `AttributeNotFoundException`, and equivalents) to the friendly "this agent version does not support X" error and the dedicated exit code, rather than surfacing the raw JMX failure.
- **Better (deferred — open question):** a single `describeOperations()` / `capabilities()` probe on a stable MBean returning a contract version and the supported-operation set, so `logctl` can refuse *before* invoking and state the minimum agent version. New surface; to be designed if and when the floor proves insufficient.

**No guarantee before 1.0.** Alpha and beta releases make **no skew promise**. The only supported pairing pre-1.0 is an agent and a `logctl` from the *same build*. The contract in this section takes effect at 1.0.0.

**Release lines.** 1.0.x patches are cut from a `release/1.0` branch while `develop` carries 1.1.0 and later: [`doc/specs/release-lines.md`](specs/release-lines.md) (#257).

---

## 12. Testing strategy

This will be the majority of the work, and the project's credibility rests on it.

- **Decompose the matrix, or it becomes unaffordable.** Container × framework × version is combinatorial and you cannot run it. Use the asymmetry of §15.1: *behaviour* is a property of the adapter, *discovery and lifecycle* are properties of the container.
  - **Adapter behaviour tests** — exhaustive, in-process, against a plain JVM with the framework on the classpath. Every framework, every supported version, every rule and action. Fast enough to run on every commit.
  - **Container integration tests** — few and deliberately shallow. Does the agent install? Does it discover every context? Does state survive a redeploy or reload? Does it leak on context discard? Nothing about rule semantics belongs here.
  This keeps the expensive axis small and the exhaustive axis cheap. Automate the split before writing the second adapter, not after the fourth.
- **Golden-output tests**: given an app that logs a known sequence, assert exact rendered output with and without rules.
- **Classloader isolation tests**: instantiate frameworks in child classloaders, verify per-context state, verify no leaks after classloader discard (weak-reference assertions).
- **Reconfiguration tests**: trigger a framework config reload mid-test, assert overrides and filters survive and are not double-installed.
- **Container smoke tests** for each `ContainerIntegration`, on real servers via Testcontainers, plus a modular JPMS app.
- **Interactive/manual acceptance** — the automated smoke test has a committed hands-on counterpart: [`doc/specs/wildfly-dev-environment.md`](specs/wildfly-dev-environment.md) is a one-command, VSCode-integrated Docker Compose environment (same pinned image as the WildFly IT) for deploying a WAR, driving `logctl`, and attaching a debugger to the agent in a real server.
- **Leak tests on Tomcat specifically** — its classloader-leak detection turns the weak-reference discipline of §4.4 into a pass/fail signal rather than a code-review opinion (§15.8).
- **JMH benchmarks** in CI with a regression threshold.
- **Chaos test**: a rule that throws on every evaluation must produce unmodified log output and a disabled rule.
- **Distribution assertion**: a build-failing test that the customer-facing distribution contains no `logaperture-dev` artifact and no class from it. This is the check that makes the §9.11 guarantee real rather than aspirational, and it belongs in the build rather than on a release checklist.
- **Mode escalation tests**: assert that no sequence of runtime operations can raise the effective mode, that a `prod` policy file renders a present dev add-on inert, and that the mode banner cannot be suppressed by any rule including the agent's own.

---

## 13. Open questions and risks

1. **Is render-stage wrapping durable?** The whole architecture assumes encoder/layout wrapping is stable across framework versions. M0 exists to test that assumption. Fallback is instrumentation of `ThrowableProxyConverter` / `ThrowablePatternConverter`, with a much higher maintenance cost.
2. **Async appenders.** Logback's `AsyncAppender` and Log4j2's async loggers change when and on which thread rendering happens. Verify gate→render decision propagation in both, early.
3. **Loggers created before install.** Dynamic attach means loggers already exist (spike: [`doc/spikes/dynamic-attach.md`](spikes/dynamic-attach.md)). Context-wide filters handle this in both major frameworks, but appender wrapping needs a sweep of existing appenders plus a hook for appenders added later.
4. **Scope creep toward "log router".** Once events can be matched and rewritten, rerouting and sinks look tempting. Hold the line at the control plane boundary for 1.0.
5. **Naming — settled, with the reasoning recorded.** The project is **LogAperture**; the command is `logctl`; artifacts are `logaperture-*`. An aperture controls how much light passes in *both* directions, which is the only metaphor that covers a tool doing suppression and promotion at once. The bare word "Aperture" was rejected: FluxNinja Aperture is an Apache-2.0 flow-control platform publishing `com.fluxninja.aperture:aperture-java` to Maven Central, whose vocabulary (rate limiting, prioritization) overlaps this project's directly. That project appears to be winding down following its 2024 acquisition, but Maven coordinates are permanent. The compound disambiguates without losing the metaphor. Still to verify before the repository is public: GitHub org and repo availability, Maven Central groupId, no existing Apache or Eclipse project, basic trademark search, and whether `logctl` collides with an existing binary on common distributions — if it does, ship `logaperture` as the canonical name with `logctl` as an installed alias.
6. **License and governance.** Apache 2.0 is the ecosystem norm and compatible with Logback's EPL/LGPL dual license for the dependency direction involved — worth confirming with the actual license texts. DCO sign-off is lighter weight than a CLA for a project this size.
7. **Adapter count vs. depth.** Four adapters × N versions is a large matrix for a new project. Consider shipping v1 with Logback and Log4j2 only, with a documented, stable adapter SPI, and let JUL/Log4j1 follow. Depth on the two frameworks that cover the large majority of real deployments beats breadth.

---

## 14. Developer workflow — the primary use case

Two distinct problems, with different solutions. Conflating them is the main risk to the design.

**Problem A — signal loss.** A known set of warnings and errors scrolls past on every boot. The interesting event (did the deployment succeed? did *my* change take effect?) is buried in it.

**Problem B — friction.** Adjusting a level in WildFly means finding the logging subsystem nested in `standalone.xml`, or knowing CLI syntax most developers have never seen. So they write `System.out.println("!!!*** in doSomething ***!!!")`, because it takes four seconds and is guaranteed visible. Occasionally one ships.

### 14.1 The uncomfortable fact about Problem B

**Level control alone does not replace `println`.** The developer reaches for `println` precisely at the point where *there is no logging statement in the code*. Turning `com.acme.MyClass` up to DEBUG does nothing if `MyClass` never calls `log.debug()`. Any pitch built on "just use log levels instead" will be quietly ignored by the people it's aimed at, because they've already noticed this.

So Problem B decomposes into four separate interventions, and the project should be explicit about which it takes on:

1. **Make level changes trivially cheap** — one command, no PID, no config file, auto-expiring. Solves the case where a log statement exists but is below threshold. This is the project's job.
2. **Make the raised output visible** — a DEBUG line in a noisy console is still invisible. Highlighting is what actually replaces the `!!!***` markers. This is the project's job, and it's the piece that makes intervention 1 credible.
3. **Provide output where no statement exists** — dynamic method entry/exit tracing. Arthas, Byteman, and BTrace already do this well. *Recommend integration, not reimplementation.* A `logctl trace com.acme.Foo#bar` that shells out to or embeds an existing engine is defensible; building a fourth one is not.
4. **Prevent shipping** — see §14.4. Runtime detection helps you clean up; only static analysis actually stops it.

### 14.2 Promotion: the missing action family

The rule engine in §7 is really "match and transform". Suppression is one direction; promotion is the other, and it uses the same matchers.

| Action | Stage | Notes |
|---|---|---|
| `highlight` | render | Inject ANSI styling. WildFly's `COLOR-PATTERN` formatter already emits ANSI, so this composes naturally. Must degrade to a no-op when output is not a TTY. |
| `banner` | render | Surround the event with separator lines so it is impossible to scroll past. This is the sanctioned replacement for `!!!****`. |
| `pin` | side effect | Maintain a small set of "latest matching event per rule", queryable via CLI — e.g. "what was the last deployment result?" |
| `notify` | side effect | Terminal bell or desktop notification. Opt-in, rate-limited, off by default. |

A shipped WildFly rule pack should banner deployment success and failure messages out of the box, so the very first thing a new user sees is their `did it start?` question answered without configuration.

### 14.3 Known-noise baselining

This is the strongest available answer to Problem A, and it does not require anyone to hand-write squelch rules.

**Mechanism.** Fingerprint each event as `(logger name, level, normalized message template, throwable type)`. Normalization replaces the variable parts — digits, UUIDs, hex, timestamps, file paths, thread names, durations — with placeholders, yielding a stable message *shape*. Record the set of fingerprints observed during a known-good run.

**Modes.**
- `hide` — suppress everything in the baseline. Aggressive; good for a boot you've seen a thousand times.
- `dim` — render baseline events in a muted style, everything else normally.
- `highlight-new` — render normally, but banner anything whose fingerprint is not in the baseline.

**Why this is the high-value feature.** It inverts the problem. Instead of "which noise should I suppress?" — which requires knowing the noise in advance and writing a rule for each — it asks "what is new?", which is the actual question the developer has. `logctl baseline record` on a clean boot, commit `.logaperture/baseline.yaml` to the repo, and the whole team gets it.

**Details to get right.**
- Staleness: warn when the baseline is old, or when the match rate drops below a threshold — that indicates drift, and a stale baseline silently hides real regressions.
- Never baseline-hide anything on the protected-logger list (§9).
- Fingerprint stability across framework versions and message-catalog changes (WildFly's `WFLYxxxxxx` codes are actually a gift here — the code alone is a good fingerprint component).
- A CI application worth noting: fail an integration-test build when a new ERROR-level fingerprint appears that isn't in the baseline. That turns the baseline file into a reviewed artifact with a real gate behind it, which is what keeps it maintained.

### 14.4 The stray-`println` problem

**Runtime detection.** `System.setOut()` with a wrapping `PrintStream` — no bytecode instrumentation required — that attributes each write to its calling class via `StackWalker` and either (a) routes it through the logging framework tagged with its origin, or (b) accumulates a `class → write count` report retrievable from the CLI. Note that WildFly already redirects `System.out` to a logger, so the value here is *attribution*, not capture; the wrapper must compose with WildFly's redirection rather than fight it. A package allowlist is needed, since third-party libraries write to stdout legitimately.

**Prevention.** Be honest in the docs: a runtime agent cannot stop a `println` from shipping. Error Prone, SpotBugs, Checkstyle, and Sonar all have rules for this, and a pre-commit hook or a build-failing check is what actually closes the gap. The right framing for the project is:

> The agent removes the *motive*. A lint rule removes the *possibility*. Use both.

Shipping a small Checkstyle/Error Prone rule module alongside the agent is cheap, makes the story complete, and is the kind of thing that gets a project adopted at the org level rather than by individuals.

### 14.5 CLI ergonomics are the product

For this audience the CLI is not a convenience wrapper over JMX — it is the entire user experience, and it competes directly against four seconds of typing a println. Requirements:

- **No PID argument** when exactly one candidate JVM is running. Discover it.
- `logctl debug com.acme.Foo` — sets DEBUG, default 4-hour expiry (a working session, not a phone call — see [`doc/specs/cli-transport.md`](specs/cli-transport.md)), prints the expiry time in the confirmation.
- `logctl status` — what is overridden right now, by whom, why, and when it reverts.
- `logctl undo` — revert the last change. People experiment; make experimenting safe.
- `logctl quiet` / `logctl loud` — apply or drop the noise-suppression pack.
- `logctl new` — enable `highlight-new` baseline mode.
- **Shell completion over live logger names**, pulled from the running JVM. Developers frequently do not know the exact logger name, and this single feature removes a large part of the friction that sends them back to `println`.
- Default agent behaviour with no arguments: do nothing except expose the control plane. Zero-config must mean zero behaviour change.

An IntelliJ or VS Code plugin is the obvious later multiplier, but it should follow a CLI that already works.

---

## 15. Container and application-server environments

### 15.1 Two orthogonal axes

Earlier drafts of this document let WildFly colonise the architecture. It is worth stating plainly that there are two independent axes, and that conflating them is the main way this design goes wrong.

**Axis 1 — the logging backend.** Logback, Log4j 2, JBoss LogManager, JULI/JUL, Log4j 1. Determines *how* levels are read and written, how filters install, how formatters wrap. All the mechanism in §4.3.

**Axis 2 — the container.** Plain `java -jar`, Spring Boot, Tomcat, WildFly, Quarkus, Jetty. Determines *where* the logging contexts are, *when* they appear and disappear, *how* the agent is installed, and *what identity survives a redeploy*.

They multiply, but not evenly. Adapters carry almost all of the behaviour; containers carry almost all of the discovery and lifecycle. That asymmetry is what keeps the matrix affordable (§12), and it means two SPIs rather than one.

The axes also overlap in your favour: **JBoss LogManager covers WildFly *and* Quarkus JVM mode. Logback covers Spring Boot *and* most modern Tomcat WARs.** Two adapters reach four of the five target containers.

### 15.2 The `ContainerIntegration` SPI

```java
public interface ContainerIntegration {
  String id();
  boolean detect();                                 // is this container present?
  AggregateLevelControl activate(Instrumentation inst, CapabilityPolicy policy, AuditLog audit,
                                 Consumer<AggregateLevelControl> onFirstContextReady);
  default InstallGuidance guidance();               // where the -javaagent flag goes
}
```

> Implemented shape, as of `doc/specs/wildfly-support.md` Slice 1. The original sketch had
> `discoverContexts` plus `onContextAdded` / `onContextRemoved` callbacks and a
> `stableKey(ContextHandle)` method. Implementation moved the per-container composition
> root *into* each integration (it legitimately needs `logaperture-bridge` and class-load
> instrumentation, neither of which belongs in `core`), so the SPI collapsed to one
> `activate` call that returns the finished `AggregateLevelControl`. `stableKey` moved onto
> `ContextHandle` itself; "a context appeared / went away" became `AggregateLevelControl`'s
> `addContext` / `removeContext`, driven by each integration internally.

`stableKey` (now `ContextHandle.stableKey()`) is the one that earns its place. Overrides keyed on classloader identity evaporate on redeploy; keyed on a logical name — deployment name, context path, application name — they survive, which is what lets the aggregate re-broadcast still-active overrides onto a context after it is re-registered (`doc/specs/wildfly-support.md`, "The redeploy loop"). In the current release overrides are broadcast to every context rather than keyed per context in the store; `stableKey` is a redeploy-recognition identity, not yet a persistence key.

`detect()` must be non-invasive: resource and class-presence probing only, never speculative class loading, for the reasons in §15.6.

**A `none` integration is mandatory and comes first.** Plain `java -jar`: one classloader, one context, no lifecycle events. It binds one backend, chosen up front: Logback if it is on the system class path, otherwise `java.util.logging` once the application initialises it ([`plain-jvm-jul.md`](specs/plain-jvm-jul.md)). Build it before any real container, because it runs in milliseconds and it forces the SPI to be honest about which methods are genuinely optional.

### 15.3 Coverage

| Container | Usual backend | Container-specific work |
|---|---|---|
| Plain `java -jar` | any | None. The baseline and the fast test target |
| Spring Boot fat jar | Logback (default), Log4j 2 | Nested-jar classloader; `LoggingSystem` re-initialisation; devtools restart |
| Tomcat | JULI, plus whatever the WAR ships | Per-webapp classloader config; webapp reload; mixed frameworks in one JVM |
| WildFly | JBoss LogManager | Per-deployment `LogContext`; LogManager install timing; redeploy |
| Quarkus (JVM) | JBoss LogManager | `QuarkusClassLoader`; dev-mode live reload; build-time config baking |
| Quarkus (native) | — | **Not supported** — no JVM, no `-javaagent`, no `Instrumentation` |
| Jetty | varies | Minimal; largely the `none` path |

### 15.4 One JVM, several frameworks, at once

Tomcat makes this unavoidable: the container logs through JULI while the deployed WAR logs through its own Logback in `WEB-INF/lib`. Both are live, both need control, and a user raising a level neither knows nor cares which is which.

Consequences, which §4.4 treated as a classloader concern but which is really a first-class user-facing scenario:

- Adapters are instantiated per `(framework, context)` pair, never globally.
- `top`, `doctor`, and `status` aggregate across every adapter into a single view. A user must never have to ask the same question twice for two frameworks.
- A level change resolves to whichever context owns that logger name, with explicit disambiguation syntax only when more than one does.

**Which backends bind in one JVM** (1.1.0, [`class-loader-detector.md`](specs/class-loader-detector.md) C1). The backend on the *system class path* is still chosen once, up front (Logback if present, else `java.util.logging`; [`plain-jvm-jul.md`](specs/plain-jvm-jul.md) #1). On top of that, the class-loader detector binds every framework it finds in a loader of its own, each when it initialises. One refinement: `java.util.logging` is not bound when `java.util.logging.manager` names the manager of a framework the detector binds (Log4j's `log4j-jul`), because that JUL tree is only a front for it and a second context would list every logger twice.

### 15.5 Assume the hooks will be discarded

Every environment on the list throws away installed filters and wrapped formatters at some point:

- **WildFly** — logging subsystem reconfiguration; redeploy
- **Spring Boot** — `LoggingSystem` re-initialisation during startup; context refresh; devtools restart
- **Tomcat** — webapp reload
- **Quarkus** — dev-mode live reload
- **Every framework** — its own config auto-reload (Logback scanning, Log4j 2 `monitorInterval`)

Rather than enumerate hooks per container, make it an invariant of the core: **the agent must be able to re-establish its entire installed state, idempotently, at any moment, driven by either an event or a periodic verification sweep.**

Idempotence is the hard half. Double-wrapping a formatter on every reload is an easy bug, compounds silently, and is expensive on the hot path — tag wrappers with a marker interface and check before wrapping. "Check before wrapping" means checking the agent's **whole** installed layering at that attach point, not just the outermost wrapper. Where two of the agent's own wrappers share one attach point, each one checking only for itself on the outside means each sees the other there and wraps again. That grows the chain on every tick (issue [#145](https://github.com/ddeuchert/logaperture/issues/145): `StackOverflowError` after a weekend on WildFly). The rule is the one [`doc/specs/rule-pipeline-foundation.md`](specs/rule-pipeline-foundation.md) "Canonical filter layering" sets out: one canonical shape per attach point, rebuilt whenever a tick finds anything else. The periodic sweep is the backstop for containers that offer no usable event, and it means adding a new container starts out working correctly, if slightly late, before anyone writes a single hook.

### 15.6 WildFly

> Implementation spec: [`doc/specs/wildfly-support.md`](specs/wildfly-support.md) — the JBoss LogManager adapter, the `ContainerIntegration` SPI, per-deployment contexts, and the redeploy loop, delivered in three slices.
>
> Handler-level install deferral (a real launch aborted when handler filters/formatters were installed at `premain`): [`doc/specs/wildfly-deferred-handler-install.md`](specs/wildfly-deferred-handler-install.md); findings in [`doc/spikes/early-handler-install.md`](spikes/early-handler-install.md).
>
> Dev environment: [`doc/specs/wildfly-dev-environment.md`](specs/wildfly-dev-environment.md) — a committed, VSCode-integrated Docker Compose environment for manual deploy/run/debug against a real WildFly (the interactive complement to `WildFlyContainerIT`).

WildFly installs **JBoss LogManager** as the `java.util.logging.LogManager` and routes deployment logging — SLF4J, Log4j, commons-logging, JUL — into it through the logging subsystem. That is a significant simplification: **one backend adapter covers most of a WildFly estate**, rather than four. The exception is a deployment using `use-deployment-logging-config` with its own bundled configuration, which gets its own isolated setup.

The relevant API surface is `org.jboss.logmanager.LogContext` and `LogContextSelector`. <cite index="4-1">A `LogContext` is a logging context that produces an isolated logging environment</cite>, and <cite index="1-1">WildFly creates a new `LogContext` per deployment, selected by the deployment's classloader</cite> — <cite index="3-1">`WildFlyLogContextSelector` registers and unregisters log contexts against the deployment module's classloader as deployments come and go</cite>. <cite index="8-1">`ContextClassLoaderLogContextSelector` chooses a context based on the thread context classloader, falling back to the system context when no match is found.</cite>

Practical consequences:

- Enumerate and hook **every** registered `LogContext`, not just the system one.
- `ExtLogRecord` (JBoss LogManager's `LogRecord` subclass) carries MDC, NDC, source class, and thread name — a richer matcher surface than plain JUL, and worth exposing in the rule model.
- Gate stage: `Logger.setFilter` and handler filters. Render stage: wrap the `java.util.logging.Formatter` on each handler — WildFly's `PatternFormatter` / `COLOR-PATTERN` are the ones that matter.

#### The premain gotcha that will cost you a day

WildFly sets `java.util.logging.manager=org.jboss.logmanager.LogManager`. If **anything** causes `java.util.logging` to initialize before that property takes effect, the default `LogManager` is installed instead and the server fails or logs incorrectly. An agent's `premain` runs early enough to trigger exactly this.

The agent must therefore touch no logging class during `premain`. Registration must be lazy — triggered by observing the JBoss LogManager class being defined — never eager. Make this an explicit invariant with a test that boots WildFly with the agent attached and asserts the correct `LogManager` is installed.

On a plain JVM the same trap is open after `premain`: publishing the control surface initialises `java.util.logging`, before an application that sets its manager in code gets to it ([#279](https://github.com/ddeuchert/logaperture/issues/279)). The remedy is opt-in, `--wait-for-log-manager=on`: [`wait-for-log-manager.md`](specs/wait-for-log-manager.md).

#### The redeploy loop

Developers redeploy constantly, and each redeploy discards and re-registers the deployment's `LogContext`. Overrides keyed on classloader identity evaporate. Key them on **deployment name / logging-profile name** instead, and re-apply on context registration. This makes the §6 persistence machinery load-bearing for the dev use case, not just the restart case — arguably it should be validated against redeploy before it's validated against restart.

#### Ephemerality

<cite index="9-1">A logging level change made through the WildFly CLI is written back into the XML configuration.</cite> That is the correct behaviour for a management tool and exactly the wrong behaviour for debugging: a developer bumps a level, forgets, and the change surfaces in a diff, a commit, or a built image.

The agent's overrides live in memory, expire on a timer, and never touch `standalone.xml`. State this in the first paragraph of the README — for a WildFly audience it is a sharper differentiator than the squelch engine.

#### Installation mechanics

- Attach via `JAVA_OPTS` in `standalone.conf` / `standalone.conf.bat`.
- JBoss Modules isolates aggressively; if any agent class must be visible to deployment classloaders, its package prefix has to be appended to `jboss.modules.system.pkgs`. Verify empirically in the M0 spike and document the exact line, because a wrong answer here presents as baffling `ClassNotFoundException`s.
- Domain mode: out of scope for v1. Say so explicitly.

### 15.7 Spring Boot

- Backend is Logback by default, Log4j 2 optionally. The fat jar uses a nested-jar classloader whose URLs do not resolve to real files — the agent must not assume they do.
- **Spring Boot owns Logback**, through its `LoggingSystem` abstraction, and initialises it in phases, re-initialising once the environment is prepared. Hooks installed during `premain` will be discarded. Re-apply on the environment-prepared or context-refresh events, or fall back to the §15.5 sweep.
- Actuator's `/loggers` endpoint already provides level control, so the overlap here is the largest of any container. The differentiators are the persistence tiers, expiry, storm collapse, rules, and not requiring Actuator to be present and exposed. Say so honestly rather than pretending the gap is bigger than it is.
- Devtools' restart classloader is another discard event, and a good cheap test of the sweep.
- An executable WAR deployed into Tomcat or WildFly is a hybrid: detect on the *container*, never on the packaging.
- A framework inside the fat jar's nested-jar loader is found by the class-loader detector ([`class-loader-detector.md`](specs/class-loader-detector.md), 1.1.0), not by anything specific to Spring Boot. Logback in a fat jar follows in 1.2.0.

### 15.8 Tomcat

- JULI (`org.apache.juli.ClassLoaderLogManager`) keys logging configuration by classloader, giving per-webapp contexts structurally similar to WildFly's `LogContext`. Much of the WildFly discovery logic generalises.
- Expect mixed frameworks (§15.4) as the normal case, not the exception.
- Install via `CATALINA_OPTS` in `setenv.sh`.
- A framework bundled in a webapp is found by the class-loader detector ([`class-loader-detector.md`](specs/class-loader-detector.md), 1.1.0): one adapter per webapp loader, released when the framework's own shutdown listener fires, so a redeploy rebinds the new copy. Tomcat's JULI stays the container's own context.
- Webapp reload discards the context. Usefully, Tomcat's own classloader-leak detection will complain loudly if the agent retains references — which makes the weak-reference discipline of §4.4 empirically testable rather than theoretical. **Tomcat is therefore the best environment in which to catch agent memory leaks**, and worth adding to CI early for that reason alone, independent of how many customers run it.

### 15.9 Quarkus

- JVM mode is built on JBoss LogManager, so the WildFly adapter largely applies. This is the cheapest second container you will ever add, and worth doing early purely to prove the axes of §15.1 are genuinely separable.
- `QuarkusClassLoader` and the fast-jar layout; dev mode restarts the runtime classloader on live reload.
- Quarkus bakes much of its configuration at build time, so runtime mutability is more constrained than WildFly's. Set expectations in the documentation rather than letting users find the edges.
- **Spiked 2026-09-27** on Quarkus 3.39.5: [`doc/spikes/quarkus-jvm-mode.md`](spikes/quarkus-jvm-mode.md). The engine works unchanged, but the WildFly readiness gate can pre-empt Quarkus's JUL initialisation and must gain one condition. Quarkus's real handlers sit inside `QuarkusDelayedHandler`, and the build-time `quarkus.log.min-level` floor makes a TRACE override a silent no-op. Spec, signed off 2026-10-18 (release 1.1.0): [`doc/specs/quarkus-support.md`](specs/quarkus-support.md); tracked as [#114](https://github.com/ddeuchert/logaperture/issues/114).
- **Native image is not supported and cannot be.** A GraalVM native executable has no JVM, no `-javaagent`, and no `Instrumentation`. State this in the README instead of letting people discover it. If it ever matters, the only viable route is a build-time Quarkus extension — a different project with a different architecture.

### 15.10 Never mutate the container's configuration

Stated for WildFly above, and it generalises to every target: no tier of §6.1 writes to `standalone.xml`, `logging.properties`, `logback-spring.xml`, `application.properties`, or any other file the container or the application owns. Agent state lives in the agent's own store.

This is a promise none of the built-in mechanisms can make (§3), and on a customer deployment it is the whole difference between a reversible action and a support incident.

---

## 16. Constrained and customer-hosted environments

The developer runs on a workstation with a terminal and disposable state. The customer runs on a box that may have 40 GB of disk, a small heap, no shell tooling, and no network path to your support team. Almost every assumption changes.

### 16.1 Measure before you suppress

> Implementation spec: [`doc/specs/top.md`](specs/top.md) — implemented and verified end-to-end.
> Amendment: [`doc/specs/top-no-file-output.md`](specs/top-no-file-output.md) — `top` explains when no handler writes to a file.

The first question when a customer says "my disk filled up" is *what generated the volume*, and today nobody can answer it without parsing the file. The agent is uniquely positioned to answer it precisely, and this is probably the single most valuable operations feature.

`logctl top` — bytes emitted per logger over a window, sorted, with a projected daily total. Extend to per-throwable-type and per-rule. Byte counting happens at render stage, where you are already wrapping the formatter or encoder, so it is nearly free.

Make the output directly actionable: alongside the top offender, emit the rule that would fix it.

```
org.apache.http.impl.conn   412 MB/h   (9.6 GB/day)   98% stack traces
  suggested: trimStackTrace on org.apache.http — would save ~9.4 GB/day
```

A generated rule stub the user can paste is worth more than a paragraph of documentation.

### 16.2 `logctl doctor` — diagnose the configuration

> Implementation spec: [`doc/specs/doctor.md`](specs/doctor.md) — implemented and verified end-to-end.
> `-javaagent` ordering check (#85): [`doc/specs/doctor-agent-order.md`](specs/doctor-agent-order.md) — implemented.

Multi-GB single files usually mean rotation is misconfigured, not that suppression is missing. Before building any of the rule engine, a read-only checker that flags the common causes would resolve a meaningful share of real incidents:

- File handlers with no size cap, or a `max-backup-index` that permits unbounded total growth
- DEBUG or TRACE left enabled at the root, or on a known-chatty framework logger
- The same content written twice (console *and* file handler at the same level, or duplicate appender references)
- Autoflush on a high-volume handler
- Available disk space on the log volume measured against current write rate, with a time-to-full estimate

This is a few days of work, is read-only, and needs no rule engine. **Read-only diagnostic tools get into customer environments far faster than tools that change behaviour** — which makes `doctor` and `top` the natural first release, and the thing that tells you which suppression features actually matter before you build them.

Adjusting rotation at runtime (`logctl rotate --max-size 50M --keep 3`) is a legitimate follow-on and much easier than editing `standalone.xml` on a customer machine. Implementing rotation is not — every framework already has it.

### 16.3 Volume budgets and adaptive degradation

A primitive distinct from per-rule matching: bound the bytes, and let the tool decide how.

```yaml
budgets:
  - handler: FILE
    maxBytesPerHour: 200MB
    escalate:                    # each stage engages only if the previous is insufficient
      - trimAllStackTraces
      - dedupeAggressively
      - raiseRootLevel: WARN
    announce: true
    relaxAfter: 30m
```

Each stage announces itself in the log when it engages *and* when it relaxes. Silent behaviour change is how a tool like this destroys trust — the customer must be able to see, in the log itself, that the log is being managed.

### 16.4 The disk guard

Poll `FileStore.getUsableSpace()` on the log volume. On crossing a conservative threshold, escalate hard: trim all traces, root to WARN, then ERROR. Announce loudly at each step and record to the audit trail.

Default this **on**, with generous thresholds. The failure it prevents — an application killed by a full disk on a machine nobody is watching — is severe, unrecoverable without intervention, and the exact scenario the customer will blame you for. It is the strongest argument for the whole project in a constrained deployment, and worth leading with in customer-facing material.

### 16.5 Triage capture — bounded, packaged, self-reverting

The support workflow, as one command:

```
logctl capture --profile datasource --for 10m --max-size 20M --out bundle.zip
```

Four properties, all load-bearing:

- **Vendor-supplied named recipes**, not raw logger names. A support engineer should not need to know that the relevant logger is `org.jboss.jca.core.connectionmanager`. Shipping a versioned set of diagnostic recipes turns tribal knowledge into a reviewable artifact — for a product support organisation this may be the highest-leverage feature in the project. (Called *recipes*, not *profiles*, because WildFly already has logging profiles. The level-selection half — recipes a library or vendor ships, discovered and applied with `logctl apply recipe` — is pulled forward as [#92](https://github.com/ddeuchert/logaperture/issues/92), designed in [`doc/specs/vendor-config-epic.md`](specs/vendor-config-epic.md) decisions #14–#21 and specced in [`doc/specs/recipes.md`](specs/recipes.md); `capture --recipe` stays here in M3.)
- **Hard-bounded** by time *and* bytes, stopping at whichever comes first. A capture must never itself become the disk-filling event.
- **Self-reverting**, enforced by the agent, surviving the support engineer closing their laptop and the JVM restarting. This is the expiry machinery from §5 doing its real job. It converts "we asked the customer to turn on DEBUG and they left it on for six months" from a recurring incident into something that cannot happen.
- **Redacted on the way out**, using the same `redact` rules, because the bundle leaves the customer's premises. Compressed and size-bounded so it can be emailed.

### 16.6 Vendor-authored, customer-applied

Consider a deployment mode where rule packs and profiles ship from you and the local user may apply but not author them (`logaperture.rulesReadOnly=true`, rules loaded only from a designated directory). This keeps the support surface predictable, and prevents a customer from silencing output you will later need. Pair it with the protected-logger list (§9) so neither side can suppress audit or security categories.

### 16.7 Footprint is a feature

The customer JVM may have a small heap, and the agent's own memory is a real constraint rather than a rounding error:

- **All state must be size-bounded.** Dedupe maps, rate-limit windows, fingerprint sets, byte counters — every one of them is keyed on something unbounded (message shapes, logger names) and every one is a memory leak with a plausible-looking cause if left uncapped. LRU with an explicit, configurable cap, on all of them.
- Degrade by dropping *agent* state before dropping *log lines*.
- Publish a measured footprint in the README. "Adds under 5 MB and under 1% CPU at 10k events/sec" is a number this audience will look for and that no competing tool advertises.

### 16.8 Named as out of scope

"Too large to open in an editor" is a genuine problem on a customer machine with no `less` and no `tail`, and it is not the agent's job. If it becomes pressing, a small separate slicing utility in the same repository is defensible. Building a log viewer into a logging control agent is not.

---

## 17. Roadmap

The persona ordering has now shifted twice. Rather than reshuffle again, structure the work in layers so that the sequencing question becomes "which layer next" rather than "rewrite the plan".

**Layer 0 — Core.** Adapter SPI, JBoss LogManager adapter, classloader model, rule matchers, level control with enforced expiry, persistence, CLI transport, **and the capability and audit model of §9**. Authorization belongs here and nowhere else: a capability check added after the operations exist is a capability check with holes in it, and the sealed-at-boot settings (§9.4) constrain the shape of every API above them. Building §9 into M1 costs days; retrofitting it costs a redesign.

**Layer 1 — Measurement.** `top`, `doctor`, per-rule metrics, dry-run. Read-only. Useful to all three personas immediately.

**Layer 2 — Volume.** Gate-stage actions, `trimStackTrace`, budgets, disk guard, capture profiles. Serves support and customer.

**Layer 3 — Developer.** Highlight, banner, baselining, shell completion, CLI polish. Serves developers.

| | Scope | Exit criterion |
|---|---|---|
| **M0** | Spike against three points on the grid, deliberately chosen to keep both axes of §15.1 honest: plain JVM + Logback (the `none` baseline), WildFly + JBoss LogManager (the hardest container), Spring Boot + Logback (same adapter, different container). Enumerate contexts, set a level, install a filter, wrap a formatter. | All three work end to end from one adapter/container SPI pair, and WildFly boots correctly with the agent attached (§15.6). |
| **M1** | Layer 0 + Layer 1. Level control, three persistence tiers, CLI, `top`, `doctor`, **storm detection in report-only mode** (§7.1). | A read-only diagnostic release you can hand to support and to a customer without approval anxiety. This is a genuinely useful v0.1 on its own. |
| **M2** | Layer 2 first half: **automatic storm collapse** turned on, then gate-stage actions and `trimStackTrace`. Storm collapse first — it addresses the failure mode that actually fills disks, and needs no rules authored. | A tight-loop exception bug produces one full trace and a running count instead of gigabytes. |
| **M3** | Layer 2 second half: budgets, disk guard, capture profiles, redaction. | A support engineer captures a bounded, redacted bundle and the levels revert without anyone remembering to. |
| **M4** | Layer 3: highlight, banner, baselining, WildFly boot rule pack. | A clean boot on your project shows fewer than ten lines. |
| **M5** | Persistence hardening across redeploy and restart; stray-stdout attribution + companion lint rule. | |
| **M6** | Second and third adapters at depth, HTTP control plane, protected loggers, audit, 1.0. | |

The important change from the previous draft: **M1 ships nothing that modifies behaviour.** A tool that only measures is dramatically easier to get installed — on a customer site, in a support process, and in your own build — and the data it produces tells you which of Layers 2 and 3 to build first, rather than guessing from here.

**Pulled forward: handler-level control (`logctl handler <name> <level>`).** The first behaviour-modifying feature after M1, ahead of the rest of Layer 2. The JBoss LogManager adapter already *detects* when a raised level can't reach a handler (WildFly's `CONSOLE` fixed at `INFO`) and warns; the fix — a first-class command to set that handler's level at runtime, plus turning the detection into a warning that names the exact command — is a key developer workflow, not a support edge case: "make this class TRACE and let me actually see it on the console" is the interaction (§14.1) this project exists to make trivial, and today it still ends at a warning telling the developer to hand-edit `standalone.xml`. Small, high value, console handler first. Spec: [`doc/specs/handler-floor-control.md`](specs/handler-floor-control.md).

**Pulled forward: an environment report for bug reports (`logctl env`).** A read-only command that prints the facts a good issue report needs, so a user filing one can paste a single block instead of being asked follow-up questions: Java version and vendor, OS and architecture, the active logging backend and its version, the detected application framework or container and its version, the LogAperture agent and `logctl` build versions themselves, and the fully-qualified path of the file this JVM persists overrides to. Sibling to `top` and `doctor` in Layer 1 — read-only, no rule engine, only the `VIEW` capability (§9.3) — but aimed at *"paste this into the issue"* rather than at diagnosing configuration, so it stays a separate command rather than a `doctor` finding. Alpha-2; tracked as [#32](https://github.com/ddeuchert/logaperture/issues/32). Spec: [`doc/specs/environment-report.md`](specs/environment-report.md) — real backend/container version detection ships for JBoss LogManager and WildFly this slice; Logback and every other container are a fast-follow (Decision #6).

**Pulled forward: the full-screen terminal UI (`logctl console`).** §8.3 already nominates a full-screen interactive TUI as *"the recommended first interface"*, and §8.5 describes what it is for — the logger tree, the four discovery states, configured-vs-effective level, byte volume in the tree, a permanent active-overrides panel. Alpha-1 regression testing confirmed the need from the other direction: the one-shot `logctl` command line is right for scripting but cumbersome for the interactive "find a logger, see its level, change it" loop (§14.1) this project exists to make trivial. `console` is Layer 3 work pulled into alpha-2 (the developer turnkey release); it is a renderer over the same attach transport and command model as the CLI (§8.1–8.2), adds nothing to the agent, and does not replace the scripting verbs. Capture and open questions: [`doc/specs/console.md`](specs/console.md); tracked as [#33](https://github.com/ddeuchert/logaperture/issues/33). Full spec goes through a sign-off review before implementation.

**Pulled toward the alpha line (blocked on M2): per-category exception-detail threshold.** A second per-logger threshold — set, expired, and persisted like a level override — that decides at which level a logged exception is expanded to a full stack trace versus collapsed to a one-line summary, so an operator can *always record that something threw without paying disk for the trace* and change that later without a redeploy. The control surface (`logctl hello.Worker level=TRACE exceptionDetail=WARN`, a `logctl console` field) is level-control-shaped and worth designing alongside those surfaces; the rendering reuses §7.2's `trimStackTrace` and so cannot function before render-stage interception lands in M2. Full write-up and open questions: §18.8; tracked as [#34](https://github.com/ddeuchert/logaperture/issues/34).

**Pulled forward: pattern-based level targeting (`logctl error <pattern>`).** `logctl levels` already lets a developer find a logger from the abbreviated category a log line actually printed (`*.infinispan`); this closes the loop by letting that same pattern *set* the level, as a standing rule that also catches loggers registered afterward, not just a one-shot over loggers live at call time — reusing the existing glob matcher, override/persistence tiers, and expiry-sweep thread rather than pulling the squelch engine (§7 / Feature 3) forward. Full write-up and open questions: §18.7; tracked as [#41](https://github.com/ddeuchert/logaperture/issues/41).

**Vendor configuration file.** A vendor bundling LogAperture wants to ship default logging settings — level adjustments and keyword-based hiding — via a file referenced on the LogAperture command line, so a customer doesn't inherit noisy defaults or need `logctl` commands run after every install. Spans level-control and squelch/filter (§7 / Feature 3) territory; full write-up and open questions: §18.10; targeted for alpha-3; tracked as [#60](https://github.com/ddeuchert/logaperture/issues/60). Phase 2 — `logctl reset` falls back to the vendor default instead of clearing it, mirroring how reset falls back to native config today — is §18.11, tracked as [#61](https://github.com/ddeuchert/logaperture/issues/61), depending on #60. Phase 3 — a `logctl` command to export current sticky overrides as a vendor config file, so a vendor can tune live and capture the result rather than hand-authoring it — is §18.12, tracked as [#62](https://github.com/ddeuchert/logaperture/issues/62). **Specced 2026-09-24** as an epic: [`doc/specs/vendor-config-epic.md`](specs/vendor-config-epic.md) — #60 and #61 ship as one slice, #62 follows; library-bundled recipes ([#92](https://github.com/ddeuchert/logaperture/issues/92), beta-1) join as a third slice.

**Follow-up to #62: the export round trip leaves the exported settings active twice.** Restarting with a just-exported vendor defaults file still resumes the sticky settings it was exported from: an operator rule runs twice (once as `r<N>` from the state file, once as `vendor:<derived-name>` from the file), and a leftover sticky logger/handler override hides later edits to the file. Fix: an id for each persisted setting, carried into the export, so a vendor file load takes over the matching state entry. Roadmap write-up: §18.16; alpha-3; tracked as [#107](https://github.com/ddeuchert/logaperture/issues/107). Spec: [`doc/specs/export-round-trip.md`](specs/export-round-trip.md), signed off and implemented 2026-09-26.

**Content-based targeting: configure loggers by keyword match on message/exception/stack.** A standalone companion to the above: every targeting mechanism so far selects a logger by name (exact or glob, §18.7 / #41); this lets an operator instead target based on what a logger is actually emitting — a message keyword, an exception type, or a class appearing in a stack trace — reusing §7.2's squelch-engine matcher vocabulary to drive configuration rather than gate/render actions. Full write-up and open questions: §18.13; targeted for alpha-3; tracked as [#63](https://github.com/ddeuchert/logaperture/issues/63).

**Filtering epic: `drop` and `trimStackTrace` rules.** Two behaviour-changing actions from M2 are pulled forward as a deliberately small rule model: `drop` (gate stage) and `trim` (render stage, the per-category exception-detail threshold of §18.8 / #34 reshaped as a rule), sharing one matcher vocabulary (§7.2 subset), with the safety set §9 requires — protected categories and FATAL untouchable, every suppression counted and visible, rules expiring by default. A rule attaches to a specific logger and reaches its descendants by tree inheritance (a `useParentRules` flag modelled on JBoss LogManager's own `use-parent-handlers`), independent of level — not a per-event pattern test. Built on storm detection's gate observer (#26) and `top`'s formatter wrap; validated by [`doc/spikes/rule-pipeline.md`](spikes/rule-pipeline.md). Content-based targeting (§18.13 / #63) is superseded and labelled `obsolete`. Draft, mid sign-off: [`doc/specs/filtering-epic.md`](specs/filtering-epic.md).

**Pulled forward: reset command surface split + `--include-sticky`.** `logctl reset` and `logctl handler <name> reset` grew independently and now can't scope a reset to just loggers or just handlers, and can't protect a deliberately-set `--sticky` override from a broad reset. Restructures reset into `reset logger <pattern>` / `reset loggers` / `reset handler <name>` / `reset handlers`, all taking `--include-sticky` (new default: sticky is skipped unless asked for) — a breaking rename of the already-shipped `handler <name> reset`, accepted pre-1.0. Reuses #41/#49's glob matcher for the logger form rather than duplicating it. Now slice 1 of a broader `set`/`reset`/`list` command-surface refactor. Full write-up: §18.9, [`reset-command-surface.md`](specs/reset-command-surface.md); tracked as [#42](https://github.com/ddeuchert/logaperture/issues/42).

**Pulled toward the alpha line: guided `logctl add rule`.** Manual testing of the filtering epic found that applying a rule was the most laborious step: a log line prints only the last segment of the logger name, so the first step is `logctl list logger '*.Deployer'`, and a conditional `drop`/`trim` is a long command in exact syntax that an operator writes too rarely to memorize. On a terminal, `logctl add rule '*.deployer'` would list the matching loggers to pick from, prompt for the rest, and print the equivalent one-line command before applying it. The pattern expansion it needs is part of the same spec. An AI skill that authors rules from a pasted log line is a named later phase. Roadmap write-up: §18.15; tracked as [#104](https://github.com/ddeuchert/logaperture/issues/104), alpha-3. Spec: [`doc/specs/guided-add-rule.md`](specs/guided-add-rule.md), signed off 2026-09-26; it also takes over #79's pattern-target half.

### 17.1 Release plan to 1.0 (agreed 2026-09-27)

The M0–M6 plan above stays the long-term map. It is too much to build before anyone uses it, so the next releases cut across it: ship the control story that already works, then widen it. Review record: decisions #1–#16 of the "Road to 1.0" review, signed off in the thread on 2026-09-27.

**Versions follow §11.1.** Release 1 is `1.0.0`; Release 2 is `1.1.0`, not `2.0.0`, because adding containers and backends is additive. A major version is kept for a real break in the §11.1 contract.

| Version | Target | Content |
|---|---|---|
| `0.1.0-alpha.3` | ~Oct 1 | Everything on `develop` today, plus guided `list`, `set`, `reset` and `alter rule` (#116), which finished early and was pulled forward from beta 1 (2026-09-28). Last GitHub-only release. |
| `1.0.0-beta.1` | Oct 15 | **Feature freeze.** Adds library recipes (#92), whose spec was signed off in time. First Maven Central publish; docs site live. Released 2026-10-15. |
| `1.0.0-beta.2` | Oct 20 | Fixes and guide only: WildFly `jboss.as` MBeans (#237), override re-apply on WildFly (#232) and Logback (#231), zip file dates (#207), the launcher conf file (#238), Now Showing and the trim recording. Released 2026-10-20. |
| `1.0.0-beta.3` | Oct 21 | `set logger` brings the default handlers along (#210), WildFly handler names within seconds of start (#246), snapshot builds on Maven Central (#248), the Discussions links (#243), and two resume fixes (#251, #253). Released 2026-10-21. |
| `1.0.0-beta.4` | Oct 28 | `logctl` finds a Windows service's JVM from an Administrator prompt (#287, #289). First release cut from `release/1.0`. Released 2026-10-28. |
| `1.0.0-beta.N` | not needed | Not cut: the product did not change after beta.4, so 1.0.0 followed it directly. No release candidate either (decided 2026-11-08). |
| `1.0.0` | Nov 15 | The §11.1 compatibility promise starts; the "not for production" warning comes off within the §11 1.0 matrix. Adds the storm, `doctor` and vendor-defaults export demos (#198, #342, #343) and the Coming in 1.1 page (#353). Released 2026-11-15. |
| `1.1.0-alpha.1` | late Nov / early Dec 2026 (was mid/late Dec; moved 2026-11-08, [#356](https://github.com/ddeuchert/logaperture/issues/356)) | First 1.1.0 build to try: everything merged for 1.1.0, plus the Log4j 2 adapter (#302) on the shared class-loader detector (#301). Both merged by 2026-11-29. Released 2026-11-30. |
| `1.1.0-alpha.2` | Dec 31 | The first build with LogAperture Hub (#448, #473, #474), with `--target` (#429) and the deployment how-tos (#442). Released 2026-12-31. |
| `1.1.0-beta.1` | mid-Feb 2027 (was early Jan; moved 2026-12-04 for the Hub, [#448](https://github.com/ddeuchert/logaperture/issues/448)) | **Feature freeze**, as with 1.0's beta 1, once the Hub is feature complete. The estimate is refined after the Hub's first slice. |
| `1.1.0` | mid-Mar 2027 (was late Jan; moved 2026-12-04, #448) | **The exposure release** (decided 2026-10-25, [#272](https://github.com/ddeuchert/logaperture/issues/272); Log4j 2 added and the dates moved on 2026-11-01 and, for the alpha, on 2026-11-08, [#304](https://github.com/ddeuchert/logaperture/issues/304)): what a new user can find and try without changing how their app starts. Merged: Quarkus JVM mode (#114), the Quarkus extension (#267, #269, [`quarkus-extension.md`](specs/quarkus-extension.md)), plain-JVM JUL (#221), `logctl attach` for WildFly and plain JVMs (#273), attaching when the JVM runs from a network share such as App Service's `/home` ([#468](https://github.com/ddeuchert/logaperture/issues/468), [`attach-on-shared-storage.md`](specs/attach-on-shared-storage.md)), `logctl` through JBang (#274), and configured Quarkus handler names (#222, for parity with WildFly). An opt-in wait for an application's own `LogManager` (#279, [`wait-for-log-manager.md`](specs/wait-for-log-manager.md)). Drop and trim rules in every logging context, under one id ([#79](https://github.com/ddeuchert/logaperture/issues/79), [`rule-multi-context.md`](specs/rule-multi-context.md)). `add rule` refuses a rule no logging framework in the JVM can apply, such as any rule on Logback, instead of reporting success ([#440](https://github.com/ddeuchert/logaperture/issues/440), [`rules-need-support.md`](specs/rules-need-support.md)). Easier logger entry in guided `set` and `add rule`: a recent-loggers list and paged matches ([#402](https://github.com/ddeuchert/logaperture/issues/402), [`easier-logger-entry.md`](specs/easier-logger-entry.md)). The recent list shows each logger's current level ([#406](https://github.com/ddeuchert/logaperture/issues/406), [`recent-list-levels.md`](specs/recent-list-levels.md)). Enter at the `Level?` question takes the last level used ([#407](https://github.com/ddeuchert/logaperture/issues/407), [`remember-last-level.md`](specs/remember-last-level.md)). `logctl env` names the Logback backend (#283). `logctl status`, `env` and the audit line name the instance of a clustered application: the Azure App Service instance or the Kubernetes pod ([#260](https://github.com/ddeuchert/logaperture/issues/260), [`instance-identity.md`](specs/instance-identity.md)). Added: **Log4j 2**, 2.20.0 and later, in a plain JVM, a Spring Boot fat jar, a Tomcat webapp and a WildFly deployment with its own `log4j-core` ([#302](https://github.com/ddeuchert/logaperture/issues/302), spike [`doc/spikes/log4j2-adapter.md`](spikes/log4j2-adapter.md)). It is built on a shared class-loader detector ([#301](https://github.com/ddeuchert/logaperture/issues/301)) that 1.2.0 reuses for Logback. A warning for logger names no backend can reach ([#303](https://github.com/ddeuchert/logaperture/issues/303)) is not in 1.1.0: it moved to `1.x` on 2026-11-16. #301 and #302 are both merged, built to [`class-loader-detector.md`](specs/class-loader-detector.md) and [`log4j2-adapter.md`](specs/log4j2-adapter.md), signed off 2026-11-01. At the release cut: the extension in the Quarkus extension catalog (#277), and `logctl` through SDKMAN (#275) and a Homebrew tap (#276), which need the 1.1.0 artifacts published. Added 2026-12-04: **LogAperture Hub**, which manages a fleet's logging settings centrally for clustered applications on AKS and an App Service Environment ([#448](https://github.com/ddeuchert/logaperture/issues/448), spec [`hub.md`](specs/hub.md), from spike [#428](https://github.com/ddeuchert/logaperture/issues/428)); the dates above moved for it. A standalone WildFly server can be a managed node too ([#473](https://github.com/ddeuchert/logaperture/issues/473), [`hub-wildfly.md`](specs/hub-wildfly.md)). Ready-made test environments on Azure, App Service and AKS, for trying the hub ([#484](https://github.com/ddeuchert/logaperture/issues/484), [`azure-test-environments.md`](specs/azure-test-environments.md)). Not in 1.0.0. |
| `1.2.0` | 2027 | Release 2: Spring Boot, Logback depth (rules, `top`, `doctor`, storms), configurable storm suppression (#27), Tomcat with per-webapp Logback. Spring Boot and Tomcat reuse 1.1.0's class-loader detector (#301). |
| `1.3+` | later | `logctl console` (#33), the rest of §15.3, in the order feedback suggests. |

**Release 1 scope.** Everything the alpha line built (Layer 0, Layer 1, the handler and vendor-defaults work, and the `drop` / `trim` half of M2) plus guided commands (#116), recipes, #85, #31 and #69. #24 and #23 go in only if the overhead measurement shows they matter, by the rule fixed in [`doc/specs/overhead-benchmarks.md`](specs/overhead-benchmarks.md) (#128); #18 is not on the logging path and stays in 1.x. **Measured 2026-10-06** ([run report](overhead/2026-10-06-jdk21/report.md)): #23 goes in (`top`'s second stack-trace render adds +100 % of a call with an exception; the threshold is 25 %); #24 stays out (at 8 threads `idle` scales 1.73×, the baseline itself 1.61×). **Remeasured 2026-10-09**, after #148, #23 and #151: `top`'s layer is down to +8.8 % with an exception, and #24 still stays out (1.87× against the baseline's 1.59×). The checks still over budget, a matched `drop` (#158) and type-bound `trim`s on a record with an exception (#177), are accepted for 1.0 as measured (decided 2026-10-09) and move to `1.x` (since then #158 moved to `1.2.0` on 2026-10-24, and #177 was fixed for `1.1.0`, with #371, on 2026-11-13); #150 is `1.2.0`. Deferred to 1.x: #79, #81, #83, #56, #18 (since then #56 moved to `1.2.0` on 2026-10-24, and #79 was done for `1.1.0` on 2026-11-16). Deferred to Release 2: #27, #77. #63 is closed as obsolete. Storm detection is opt-in in 1.0 (#151, decided 2026-10-06), so the storm filter's remaining cost (#150) no longer blocks 1.0 and goes with the storm-response work: `1.1.0` when that was decided, `1.2.0` since 2026-11-17. Milestones: `1.0.0`, `1.1.0`, `1.x`.

**Beta 1 is a hard feature freeze.** Between beta 1 and 1.0 the only changes are fixes, contract-review renames, docs and packaging. A new idea in that window becomes a 1.1 issue.

**What earns 1.0:**

- **Contract review** before rc.1: every MXBean operation, `logctl` verb and flag, `--json` field, agent option and `-Dlogaperture.*` property, and the vendor-defaults and `recipes.yaml` formats, each marked keep / rename / remove. Plus a state-file migration test: a 1.0 agent loads a state file from each alpha schema without losing sticky overrides.
- **Production readiness**: the §9.12 threat model and control mapping, published overhead numbers (§10) for an idle agent, a `trim` rule, and `top` counting, and a 24-hour soak on WildFly with rules expiring and reapplying.

**Quarkus JVM mode** ([#114](https://github.com/ddeuchert/logaperture/issues/114)) was spiked on 2026-09-27 ([`doc/spikes/quarkus-jvm-mode.md`](spikes/quarkus-jvm-mode.md); spec in [`doc/specs/quarkus-support.md`](specs/quarkus-support.md), signed off 2026-10-18). The engine works unchanged. The WildFly readiness gate needs one more condition, and a usable preview also needs an early re-sweep, Quarkus's hidden handlers made visible, and a warning when the build-time `quarkus.log.min-level` blocks a level. That's about 7 days of work, which didn't fit the Oct 4–13 window next to recipes, so it ships in `1.1.0` (alpha in December 2026, release in late January 2027 since #304, mid-March 2027 since #448), ahead of Spring Boot, which moves to 1.2. The implementation is built against the signed-off spec as a draft PR held until 1.0.0 ships. The same readiness principle later binds the JUL adapter for plain-JVM `java.util.logging` apps ([#221](https://github.com/ddeuchert/logaperture/issues/221), spec [`plain-jvm-jul.md`](specs/plain-jvm-jul.md), signed off 2026-10-25).

**Tomcat** comes in two steps. JULI gives each webapp its own logger tree, which the multi-context core can already broadcast to, but most webapps on Tomcat log through their own Logback or Log4j 2. Webapps on Log4j 2 become reachable in 1.1.0 (#302), through the shared class-loader detector (#301). Webapps on Logback follow in Release 2, with the Logback work Spring Boot needs, on the same detector. Whether Tomcat's own JULI is bound alongside them is an open decision for #301.

**Distribution.** Maven Central under `org.logaperture` from beta 1 (namespace verification by DNS on `logaperture.org` started 2026-09-27), publishing only `logaperture-agent`, `logaperture-cli`, the release zip, and the parent POM they name. Spec: [`doc/specs/maven-central-publishing.md`](specs/maven-central-publishing.md) ([#186](https://github.com/ddeuchert/logaperture/issues/186)). For 1.0: GitHub Releases with checksums, GPG signatures, a CycloneDX SBOM, build-provenance attestation, a `SECURITY.md`, and a small container image holding the agent jar and `logctl` for Kubernetes init containers. SDKMAN (#275) and a Homebrew tap (#276) follow in 1.1.0 (moved from a 1.0.x on 2026-10-25). JBang was dropped on 2026-09-27 because it delivers only `logctl`, which then needed the agent already on `-javaagent`. The dynamic-attach spike ([`doc/spikes/dynamic-attach.md`](spikes/dynamic-attach.md), #219) removed that reason: `logctl attach` (#273) loads the agent into a running JVM, and JBang resolves both jars from Maven Central. So `logctl` through JBang (#274) is in 1.1.0 too. JEP 451 still limits attach: a warning on JDK 21+, refused where the target turned dynamic loading off. A WildFly Galleon feature pack is later, on request.

**User documentation** is a separate tree from the design docs: Markdown in `guide/`, built with MkDocs Material and versioned with `mike` (one version per minor, plus `dev` from `develop`, with `latest` aliased), published on GitHub Pages at `logaperture.org`. The rendered HTML also ships inside the release zip for sites with no network path out. The command reference is generated from `logctl`'s own help. `USER_GUIDE_NOTES.md` is absorbed into it. Once `guide/` exists, a PR that changes user-visible behaviour updates it in the same PR. Spec: [`doc/specs/user-documentation.md`](specs/user-documentation.md), signed off 2026-10-08; tracked as [#159](https://github.com/ddeuchert/logaperture/issues/159). Scripted terminal recordings of three short stories, for the guide and the README, are specified in [`doc/specs/demo-recordings.md`](specs/demo-recordings.md) ([#196](https://github.com/ddeuchert/logaperture/issues/196)). A "Coming in 1.1" page in the 1.0.0 guide, saying what the next release brings and roughly when: [`doc/specs/coming-in-1-1.md`](specs/coming-in-1-1.md) ([#353](https://github.com/ddeuchert/logaperture/issues/353)). A social preview image and favicon for the site: [`doc/specs/social-preview.md`](specs/social-preview.md) ([#413](https://github.com/ddeuchert/logaperture/issues/413)). Canonical links that point at pages that exist: [`doc/specs/guide-canonical.md`](specs/guide-canonical.md) ([#414](https://github.com/ddeuchert/logaperture/issues/414)). Step-by-step pages for installing LogAperture with Terraform, pipelines and Kubernetes manifests: [`doc/specs/deployment-how-tos.md`](specs/deployment-how-tos.md) ([#442](https://github.com/ddeuchert/logaperture/issues/442)).

**Launch.** At beta 1, a quiet call for testers in the WildFly community (Zulip `#wildfly-users`, the Google Group) and among the pilot's peers. At 1.0, a public announcement: a foojay.io article, Show HN, r/java, and suggestions to the InfoQ Java News Roundup and JetBrains' Java Annotated Monthly.

---

## 18. Future enhancements

Deliberately post-1.0. Recorded now because several of them constrain decisions made earlier — §18.1 in particular is not really a future item at all.

### 18.1 The unifying principle: ride-along integrations

Items §18.2 to §18.5 are the same play four times. Each one borrows **distribution**, **security**, and **an existing user base** from a host that already has all three, in exchange for conforming to that host's plugin model. The leverage per unit of effort is high — and entirely contingent on two things being right first.

**They all require §8.1 to hold absolutely.** Every integration must be a client of the same command model, with no privileged path and no reaching into internals. Five plugins each poking at their own entry points is five things to break on every refactor. The prospect of a plugin ecosystem is the best available forcing function for getting that boundary right, and the worst possible thing to build on top of a boundary that is still soft.

**Host authenticates; the agent still authorizes.** Riding along on Hawtio's or an IDE's authentication is legitimate and saves real work. It does *not* transfer the capability model (§9.3) to the host. The agent must independently refuse anything the policy forbids, regardless of how convincingly the caller was authenticated upstream. A host that says "this user is an administrator" is answering a different question from "is this operation permitted on this machine". Trusting the host with authorization would also mean a customer's policy could be bypassed by installing a different console — which is precisely the property §9.2 exists to prevent.

**They also fragment the maintenance surface.** NetBeans platform APIs, Hawtio's Module Federation setup, the VS Code extension API, and the Quarkus extension SPI all evolve on schedules you do not control, in toolchains that are mostly not Java. Each is a standing tax. Pick one, do it properly, and let demand justify the second.

### 18.2 Quarkus extension

The idiomatic path is a Quarkus *extension* rather than a bare Maven plugin — `quarkus ext add logaperture` is about as low as the barrier to entry gets, and the extension catalogue is a genuine discovery channel.

Two things make this more interesting than it first appears:

**It forces the engine to be embeddable, which is worth doing regardless.** Inside a Quarkus application there is no need for a javaagent at all — the process already owns its JBoss LogManager contexts, so the extension can drive `logaperture-core` directly as a library. That should be true by construction: **the agent is one delivery mechanism for the engine, not the engine itself.** The module split in §4.6 already implies this; make it an explicit constraint and test it, because it is what makes a Spring Boot starter, an extension, or any other in-process integration cheap later. If `core` ever acquires a dependency on `agent`, that door closes quietly.

**Quarkus solves the dev-mode problem for you.** Its Dev UI is present only in dev mode, stripped from production builds by build-time augmentation — which is exactly the model §9.11 borrows. A Dev UI card would inherit that guarantee from the platform, along with a Dev UI implementation that has already been through the CVE-2022-4116 hardening (§9.11.1) rather than one you would have to harden yourself.

**Raised 2026-10-24: the extension is wanted, not merely possible.** The maintainer's day-job Quarkus deployments are Azure App Service and Kubernetes ([#114](https://github.com/ddeuchert/logaperture/issues/114) context), where editing the JVM command line (`-javaagent:`, `JAVA_OPTS`) is awkward or owned by a platform team. An extension is an ordinary dependency, bundled into the runnable jar at build time, so it needs no launch-time change at all.

*Motivation.* Quarkus JVM mode (1.1.0, [`doc/specs/quarkus-support.md`](specs/quarkus-support.md)) still requires `-javaagent:` on the command line. Where that is not possible the app cannot use LogAperture. Dynamic attach ([`doc/spikes/dynamic-attach.md`](spikes/dynamic-attach.md), #219) reaches a running JVM from outside but is a different tool, and self-attach from inside would need `-Djdk.attach.allowAttachSelf=true`, which is a command-line flag again.

*What the user would do.* `quarkus ext add logaperture` (or the Maven dependency), rebuild, deploy. Then `logctl` against the running app exactly as with the agent (`logctl set logger org.acme.Foo DEBUG for 30m`). Agent options become `quarkus.logaperture.*` configuration properties, so they can come from `application.properties`, environment variables or a Kubernetes ConfigMap.

*Cost and dependencies.* Layer 3. Blocked on nothing but the `core`-never-depends-on-`agent` rule (§4.6), which the build already asserts; the extension is a new module (runtime plus deployment) with its own release cadence tied to the Quarkus SPI. It reuses the Quarkus integration built for #114 (handler resolution, the readiness gate, the below-floor warning).

**Spiked 2026-10-25; targeted at 1.1.0.** [`doc/spikes/quarkus-extension.md`](spikes/quarkus-extension.md) answers the first three questions below: the unchanged `logctl` discovers and drives an in-process engine; a config default shipped in the extension lowers the `min-level` floor while the application's own setting still wins; and a runtime-init recorder after Quarkus's logging setup needs neither the readiness gate nor the early re-sweep. It lists the decisions the spec must settle. Spec: [`doc/specs/quarkus-extension.md`](specs/quarkus-extension.md), signed off 2026-10-25. Follow-up: vendor defaults bundled in the application jar ([#269](https://github.com/ddeuchert/logaperture/issues/269)).

*Open design questions, all deferred to when this is specced:*

- How `logctl` finds and reaches an in-process engine when there is no agent: the same MXBean and discovery path, or something the extension publishes.
- Whether a build-time extension can close gaps the agent cannot: the build-time `quarkus.log.min-level` floor (reconfigure it at build time, or only warn), per-category `min-level`, and named handlers read from Quarkus config rather than recovered at runtime.
- Whether it can be installed early enough to catch loggers created at startup, or still needs an early re-sweep.
- Request-scoped context. A `ThreadContextProvider` registered with SmallRye Context Propagation (the mechanism the maintainer's perfmon4j uses to carry context across Vert.x worker threads) would make something like "DEBUG for this request only" possible. Whether that is in scope or a later feature.
- Native image. The agent cannot support it (§15.9); a build-time extension might. Out of scope unless the design makes it cheap.
- Dev mode and Dev UI card, and the interaction when both the agent and the extension are present.
- Compatibility window across Quarkus versions (the LTS stream versus current), given the SPI moves on Quarkus's schedule (§18.1).

### 18.3 Hawtio plugin

Best audience fit for the WildFly, Camel, and Fuse ecosystem, which is where this project's first users are likely to come from.

Hawtio reaches JVMs over Jolokia — JMX exposed as HTTP and JSON — which means a Hawtio plugin is a thin frontend over the MBean surface that §8.1 already designates as the reference implementation. If that MBean is complete, the plugin is genuinely mostly presentation.

Two caveats worth recording:

- **It is a frontend project, not a Java one.** Current Hawtio plugins are TypeScript modules loaded through Webpack Module Federation. Different skill set, different toolchain, separate release cadence. Budget it as such rather than as "a bit more Java".
- **Hawtio implies a listening endpoint in the JVM**, which §8.2 says the agent must never add. The distinction is real and worth stating precisely in the documentation: the customer chose to deploy Hawtio and Jolokia; LogAperture did not open that port and does not require it. The agent's "opens no network connections" property survives intact, because the surface belongs to something else the operator installed deliberately.

### 18.4 VisualVM plugin

Probably the cheapest of the four. NetBeans-platform modules are Java and Swing — the same skill set as the rest of the project — and the VisualVM Plugins Center is a real distribution channel to exactly the developer audience of §14.

It also delivers, essentially free, the desktop GUI considered and set aside in §8.4: no browser, no listener, connecting over local attach with the same UID gating the CLI relies on. That makes it complementary to the TUI rather than redundant — the TUI serves a support engineer inside an SSH session, the VisualVM plugin serves a developer at a workstation.

The standing cost is that VisualVM's plugin API tracks NetBeans platform releases, and plugins need revalidation against them.

### 18.5 IDE integrations

**The value here is not the interface — it is the context.** An IDE knows the fully-qualified name of the class under the cursor. "Set this class to DEBUG for fifteen minutes," from a right-click, with no name to type and no logger to look up, is the single interaction that most decisively beats typing `System.out.println` (§14.1). A logger-browsing panel is a distant second; if only one feature ships, ship the right-click.

On ordering: **IntelliJ IDEA is missing from the original list and probably has the largest Java user base of the three.** VS Code is the cheapest to build and publish. Eclipse has the smallest share overall but is disproportionately present in exactly the enterprise WildFly shops this project targets first, so it may still be worth doing out of sequence.

### 18.6 Other candidates

- **The `downgrade` action** deferred from §7.2 — event mutation rather than gate or render, and the hardest of the three stages.
- **A community rule-pack registry.** Shared noise profiles for Hibernate, Apache HttpClient, WildFly boot, and so on. Contributing a rule pack is a far lower barrier than contributing code, and it is how a project like this acquires contributors. Library-bundled recipes ([#92](https://github.com/ddeuchert/logaperture/issues/92)) are a first step: the file format and a recipes directory, without the registry.
- **Metrics export** — the per-rule and per-logger counters through Micrometer or OpenTelemetry, for deployments that do have a pipeline.
- **A container and Kubernetes story.** Ephemeral filesystems break the §6.3 file-based state store, and logs go to stdout rather than to a disk that can fill — the volume concern survives but its symptom becomes cost rather than outage. First step: naming the instance `logctl` is talking to in `status`, `env` and the audit trail ([#260](https://github.com/ddeuchert/logaperture/issues/260), [`doc/specs/instance-identity.md`](specs/instance-identity.md)), groundwork for running one command across a fleet's nodes ([#429](https://github.com/ddeuchert/logaperture/issues/429), spec: [`doc/specs/exec-fan-out.md`](specs/exec-fan-out.md)) and LogAperture Hub (the spike's State Configuration Service), which manages a fleet's settings centrally (spike [#428](https://github.com/ddeuchert/logaperture/issues/428): [`doc/spikes/state-configuration-service.md`](spikes/state-configuration-service.md); moved into 1.1.0 on 2026-12-04, spec signed off 2026-12-04: [`doc/specs/hub.md`](specs/hub.md), [#448](https://github.com/ddeuchert/logaperture/issues/448)).
- **`logctl listen`: stream a logger's output to the terminal or a file** ([#195](https://github.com/ddeuchert/logaperture/issues/195)), post-1.0. `listen` attaches like a native handler to one or more loggers with its own threshold, for as long as `logctl` holds a lease, and a later step adds a lasting `add handler`. Spiked 2026-10-18: [`doc/spikes/logctl-listen.md`](spikes/logctl-listen.md). The agent keeps a bounded ring that `logctl` drains over the existing JMX connection, so the agent still never listens or transmits (§8.2, §9.9). It also needs its own deniable `stream` capability, and listening below the configured level needs a `listen` layer inside level control (on JUL and WildFly) so it can't leave a raised level behind.
- **Time-windowed `logctl top`.** `logctl top 5`, `logctl top 30` rank the worst offenders over the last N minutes from a small fixed set (e.g. 5, 15, 30, 60) rather than only since the context was installed, so a logger that just turned noisy is not hidden by hours of history. Needs per-bucket counters in place of one running total (bounded-state cost, §16.7). Design questions deferred: the window set, the default with no argument, bucket granularity, and short-context behaviour. See [`doc/specs/top.md`](specs/top.md) (deferred scope).
- **Upstream contribution.** As noted in §3.2, if storm collapse belongs in Log4j 2 or Logback core, contributing it there reaches far more users than this project will.

### 18.7 Pattern-based level targeting

The rendered log line often shows only an abbreviated category — WildFly's default console pattern renders `%c{1}`, so a noisy line reads `infinispan`, not `org.jboss.as.clustering.infinispan`. Quieting that noise today means manually resolving the short name to its fully-qualified logger (cross-referencing message-id tables, or turning on a fuller pattern) before `setLevel` will accept it. Two complementary reductions, both pulled forward to alpha-2 and tracked as [#41](https://github.com/ddeuchert/logaperture/issues/41):

- **Glob on lookup** (`logctl levels *.infinispan`). **Shipped; grammar tightened in slice 1 of #41 below.** The `listLoggers(filter)` glob is specified in [`doc/specs/level-control.md`](specs/level-control.md) and [`doc/specs/cli-transport.md`](specs/cli-transport.md), documented in `logctl --help`, and covered end-to-end by tests.
- **Glob on apply** (`logctl error *.infinispan`). A fan-out layer that resolves the pattern against known loggers and applies the level to each match.

  **Scope decision: a standing rule, not one-shot.** The pattern isn't just resolved once against loggers live at call time — it persists, and is applied automatically to loggers discovered afterward too (e.g. a scanner class not yet loaded when the command runs). This does *not* mean pulling the full squelch engine (§7 / Feature 3) forward: no gate/render actions, no per-event counters, no burst detection. It's narrowly *declarative desired level per pattern, persisted, (re-)applied whenever a not-yet-seen logger is discovered that matches it, until reset* — reusing machinery that already exists rather than building new: the glob matcher above, the override/expiry/persistence tiers (Feature 2), and the periodic sweep thread already used to expire overrides (`sweepExpiredOverrides` in `LevelControlService` / `AggregateLevelControl` / `HandlerLevelControlService`, driven by `SweepPolicy`) — extending that same sweep pass to also check newly-discovered loggers against standing patterns is architecturally cheap and needs none of Feature 3's event pipeline.

  **`logctl error <pattern>` previews before applying** — it lists the resolved matches, states that it will also apply to future matches (since it's a standing rule), and asks for confirmation; a flag (name deferred to the spec, e.g. `--yes`) skips the prompt for scripts. **`logctl reset <pattern>` gets the same glob support**, and, since a standing pattern is a persisted rule rather than a one-time application, reset on a pattern retires the rule as well as reverting its current matches — leaving a "zombie" rule that silently reapplies itself later would be a surprising trap. (§18.9 / [#42](https://github.com/ddeuchert/logaperture/issues/42) works out the reset-side command spelling this reaches through.)

  **Grammar — decided, not deferred, and shipping as slice 1.** A pattern is at most one leading `*.` and/or one trailing `.*`, every segment between them plain literal text, nothing else: `org.apache.*`, `*.apache.writer`, `*.apache.writer.*` are valid; `org.*apache` (wildcard mixed into a literal segment), a wildcard segment in the middle (`org.*.writer`), bare `*`, and `*.*` are all rejected as usage errors. `?` is dropped too — it's the same partial-segment mechanism as mid-segment `*`, banned for the same reason. This one grammar replaces the shipped lookup grammar as well as governing the later apply/reset commands (#41, #42) — no second, more permissive grammar kept around for lookup. The restriction isn't just a safety margin: every real abbreviation pattern (Logback's `%logger{length}`, JBoss's `%c{1}`) elides whole *leading* segments and keeps the trailing ones intact, never truncates mid-segment — so segment-anchored matching is the shape the actual problem already has, not an arbitrary limitation on top of a more general feature. Self-contained (`listLoggers`/`NameFilter` only, no API or MXBean change), so it ships alone first: see [`level-control.md`](specs/level-control.md)'s `listLoggers(filter)`.

  A leading/trailing wildcard matches the named logger itself and **zero or more** further segments — `org.apache.*` matches `org.apache` and every descendant of it. This makes it a true superset of today's `includeChildren` (which also covers the named logger and its descendants in one call), not merely an approximation of it: a caller wanting "self and descendants" needs only the one pattern target, not two. (An earlier draft of this section specified one-or-more, never zero, matching a strict-descendants-only reading; slice 1 shipped that way and slices 2–3's design work surfaced that it left no single-target way to express "self and descendants" — corrected here, and in the already-merged `NameFilter`, before slices 2–3 build on top of it.) **`includeChildren` is retired from the operations API entirely** (not just the CLI flag) — but only once the standing-rule apply mechanism below actually ships (a later slice), not alongside the grammar. Retiring it earlier would leave a gap where neither mechanism covers "this logger's descendants" — the grammar and the `includeChildren` replacement are deliberately sequenced apart for exactly this reason. When it does land: one mechanism, glob patterns, for every caller, JMX included; a breaking change to `setLevel`'s wire signature (removes a parameter, not additive) — see the "Superseded (planned, not this slice)" note in [`level-control.md`](specs/level-control.md) and top-level §11.1's component-versioning policy for the MXBean-signature consequence (moot pre-1.0 per §11.1's "no skew guarantee before 1.0," but still worth calling out explicitly rather than incidentally).

  **Slices 2–3, shipped:** [`doc/specs/pattern-level-targeting.md`](specs/pattern-level-targeting.md) works out `includeChildren`'s retirement and the standing-rule apply/reset mechanism together, and both are implemented — `includeChildren` is gone from the operations API, `setLevel`/`resetLevel` accept a pattern target, and it persists as a standing rule the periodic sweep (re-)applies. Layer 2, complete.

  **Standing-rule mechanism since retired.** Field-testing an unmerged exploration of #42's reset-side scoped-exclusion idea against a live WildFly container surfaced a foundational rethink: every framework this project targets already propagates an explicit level down to a descendant logger, present and future, via its own hierarchy — the standing-rule/sweep machinery above duplicates that for no real benefit, at the cost of persisted state a user has no way to distinguish from having typed each match by hand. [`doc/specs/pattern-selection-semantics.md`](specs/pattern-selection-semantics.md) (issue #49) retires slice 3's standing-rule/sweep mechanism entirely: a pattern target is a pure, one-time selection now, on both `setLevel` and `resetLevel`, with a further asymmetry — `setLevel` rejects a **trailing**-wildcard target outright as a usage error (the framework's own inheritance already covers "this logger and its descendants" once the literal ancestor name is set), while `resetLevel` keeps full selection semantics for both wildcard shapes. Slice 1 (grammar) and slice 2 (`includeChildren`'s removal) are unaffected.

### 18.8 Per-category exception-detail threshold

A second per-logger threshold, set and expired exactly like a level override, that controls **at which level a logged exception is expanded to its full stack trace** versus reduced to a one-line summary. The event itself is still emitted at its own level — only the throwable's rendering changes.

The motivation is a real gap in every framework: today "does this exception get logged" and "does its stack trace get rendered" are the same decision. An operator often wants the first without the second — *always record that `com.acme.Worker` threw, never spend the disk on the trace unless I ask for it* — and wants to change their mind later without a redeploy. A `logger.error("...", e)` in a retry loop is the canonical disk-filler, and lowering the logger's level to hide it also hides the fact that anything went wrong.

**The control.** Alongside `level`, a logger carries an optional `exceptionDetail` level (name deferred — see below):

```
logctl hello.LoggerExample level=TRACE exceptionDetail=WARN
```

Every event from that logger is emitted (down to `TRACE`), but an attached throwable renders in full only at `WARN` and above; below it the throwable collapses to `class: message` plus a marker naming the threshold (`— stack trace suppressed below WARN`). Default threshold is the logger's own level, i.e. unchanged from today. Cleared, reset, and persisted through the same tiers and `logctl status` / `logctl reset` surface as a level override, and exposed as a field in `logctl console` (§8.3).

**Relationship to Feature 3.** The *rendering* is exactly §7.2's `trimStackTrace { frames: 0, appendSummary: true }`, made conditional on the event's level relative to the threshold. Feature 3 owns that render action and the encoder/formatter wrapping it needs; this item owns only the per-category control that drives it **without an authored rule** — a level-shaped knob, reusing Feature 1's override/expiry/persistence machinery (`doc/specs/level-control.md`).

**Dependency and placement.** The control surface (the `logctl` syntax, the `console` field, persistence, audit) is level-control-shaped and could be built early; it produces no visible effect until render-stage interception exists, which the roadmap lands in **M2** (Layer 2). Pulled toward the alpha line because exposing the option in `logctl` and `logctl console` is worth designing alongside those surfaces rather than retrofitting — but it cannot *function* before M2's render wrap.

**Open questions, deferred until this is specced:**

- **Name** — `exceptionDetail`, `--exception-detail`, "stack-trace level", "throwable verbosity"; the user who proposed it did not have one.
- **Binary or graded** — full trace vs. one line only, or an intermediate "N frames" band between the two thresholds.
- **Summary-line text** — a fixed string, or reuse `trimStackTrace`'s `appendSummary` wording; what it says exactly.
- **Cause chain** — threshold applies to the whole throwable, or causes can be treated separately; interaction with `collapseCauses`.
- **Composition with authored `trimStackTrace` rules** on the same event — which wins, and whether §7.3's last-write-wins or a most-verbose-wins rule applies here.
- **Suppression floor (§9.5)** — protected categories (security, audit) may not have their traces suppressed; likely the floor must forbid raising this threshold on them, the same way it forbids `drop`.
- **Absolute level vs. offset** from the logger's own level.
- **`top` / `doctor` integration** — surface "suppressing traces below `WARN` on `org.apache.http` would save ~9 GB/day" as a suggestion, alongside the existing `trimStackTrace` hint (§16.1).

### 18.9 Reset command surface: logger/handler split + `--include-sticky`

Today's reset surface is split in an accidental way rather than a useful one. `logctl reset <logger>` reaches one logger by exact name; `logctl reset --all` reverts *every* override, loggers and handlers together, with no way to scope to one namespace; `logctl handler <name> reset` reaches one handler, deliberately kept in a separate namespace ([`handler-floor-control.md`](specs/handler-floor-control.md): "handler resets are always spelled `handler <name> reset` to keep the two namespaces distinct"). There is no way to say "reset every logger override but leave my handler overrides alone" (or the reverse), and no way to protect a deliberately-set `--sticky` override from a broad reset — today `resetLevel`/`resetAll` remove a sticky override exactly like any other tier ([`persistence.md`](specs/persistence.md)'s M1 exit criterion: "removed only by an explicit `resetLevel`/`resetAll`," no special-casing). Pulled forward to alpha-2; tracked as [#42](https://github.com/ddeuchert/logaperture/issues/42).

**Command shape — space-separated subcommands under `reset`, not new top-level verbs**, for the same phone-test reason today's commands are already spelled as words rather than run-together identifiers (cli-transport.md "The phone test, enforced"):

```
logctl reset logger <pattern>     # one logger, or every logger matching a glob (§18.7 / #41)
logctl reset loggers              # every logger override — loggers only
logctl reset handler <name>       # one handler, exact name only — no glob
logctl reset handlers             # every handler override — handlers only
```

`logctl reset handler <name>` replaces `logctl handler <name> reset` — a deliberate breaking change, acceptable pre-1.0, even though the replaced form already shipped across PR #12/#19/#30. `logctl handler <name> <level>` (the level-*setting* form) is untouched; only the reset-shaped commands move. `reset handler`/`reset handlers` stay exact-match only — handler names are short and not deeply-nested the way logger categories are, so the lookup-then-copy friction that motivates logger globbing (§18.7) doesn't apply here.

**Ownership split with §18.7 / #41**, so neither item duplicates the other: #41 owns the pattern-matching mechanics (the glob matcher, and the standing-rule semantics for the *apply* side); `logctl reset logger <pattern>` is this item's command spelling of #41's already-planned "`reset <pattern>` symmetry," reusing #41's matcher rather than building a second one. This item owns the command-surface split and `--ignore-sticky`, which apply to every reset form, not just pattern-based ones.

**`--include-sticky`** (kebab-case, matching the CLI's existing flag convention — `--include-children`, `--json` — renamed from the `--ignore-sticky` originally proposed here, to read as "include the sticky ones" rather than "ignore stickiness"). Every form above takes it. **New default: reset skips `STICKY`-tier overrides** — a sticky override is a considered, "known-noisy, I decided about it" decision (§6.1) that a routine or broad reset shouldn't silently undo — and `--include-sticky` is the explicit escape hatch. This is a genuine behavior change from what's currently shipped and documented; `persistence.md`'s exit-criterion sentence about sticky removal describes the pre-this-item behavior and needs a forward-pointing note once this lands, not a rewrite of what that milestone actually verified at the time.

**Resolved:**

- `logctl reset --all` is **dropped**, not kept — `reset loggers` + `reset handlers` are the only broad forms; nothing reverts both namespaces in one command after this lands.
- Naming one specific target (`reset logger <exact-name>`, `reset handler <name>`) that turns out to be sticky, without `--include-sticky`, is a **refusal** (non-zero exit, nothing mutated) — not a silent no-op. Naming a *set* (`reset logger <pattern>`, `reset loggers`, `reset handlers`) leaves sticky members alone and reports them, since "the pattern/bulk matched nothing to touch" was never an error either. Full write-up: [`reset-command-surface.md`](specs/reset-command-surface.md).
- No confirmation/preview added to the broad forms — `reset loggers`/`reset handlers` keep today's `reset --all` "just works, no prompt" behavior; reverting a bounded, currently-active set is the opposite risk shape from applying a batch mutation (which is what #41/#49's `set` preview guards against).

**Status note.** An implementation of this section was built (issue #42, PR #48) but never merged — closed unmerged after field-testing it surfaced the standing-rule rethink described in §18.7's own note above. Redrafted as slice 1 of a broader `set`/`reset`/`list` command-surface refactor — see [#42](https://github.com/ddeuchert/logaperture/issues/42) — with this section's open questions now resolved above. `reset logger <pattern>` targets [`pattern-selection-semantics.md`](specs/pattern-selection-semantics.md) (issue #49)'s pure-selection `resetLogger` (renamed from `resetLevel` — [`reset-command-surface.md`](specs/reset-command-surface.md)'s Decision #2a), not the standing-rule/`PatternRule` mechanism this section's "Ownership split" paragraph above still describes for historical reference — that mechanism is retired. Slice 1 (reset) is implemented, [PR #53](https://github.com/ddeuchert/logaperture/pull/53); slice 2 (`set logger`/`set handler`, retiring the level-named verbs) is implemented — [`set-command-surface.md`](specs/set-command-surface.md); slice 3 (`list loggers`/`list handlers`, replacing `levels`/`handlers`, plus their new overrides-only default) is implemented — [`list-command-surface.md`](specs/list-command-surface.md).

### 18.10 Vendor configuration file

A vendor bundling LogAperture with a product wants to ship a set of default
logging settings — quieter than the framework's own defaults, or noisier for
categories the vendor's support team routinely needs — without hand-editing
`standalone.xml` or asking every customer to run a batch of `logctl` commands
after every install. The proposal: a file the vendor authors and references
on the LogAperture command line (an agent JVM argument, e.g.
`-javaagent:logaperture-agent.jar=config=/path/to/vendor-defaults.conf`,
exact spelling deferred), holding a set of default overrides applied at
attach: raise or lower a logger's level, and hide output matching a keyword
or pattern. It *extends* the native logging configuration rather than
replacing it — the vendor's file supplies defaults, not a competing
source of truth, and anything it sets is layered under the existing
override/persistence tiers (§6) so a user's own `logctl` commands still win.

**Overlap to resolve when this is specced, not now:**

- **Level defaults** are level-control-shaped ([`level-control.md`](specs/level-control.md))
  — a vendor-authored initial override per logger/pattern, applied once at
  attach, at the bottom of the existing tier stack.
- **Keyword-based hiding** is squelch/filter territory (§7 / Feature 3) —
  "hide output containing X" is a gate- or render-stage rule, not a level
  change, and needs that engine's matcher rather than a new one.
- Whether a vendor default sits *below* every persisted user override (so a
  user who never touched a logger sees the vendor's choice, but any override
  they've made — sticky or not — wins), or is itself expressed as a
  distinct, lowest-priority tier, is an open design question.
- File format is unspecified — reusing an existing rule-pack shape (were
  one to exist, see §18.6's community rule-pack registry, which this item
  is a close cousin of) versus a bespoke vendor format.
- How a vendor default composes with §9's capability/audit model: does
  applying it require a capability check the way a live `logctl` command
  does, and does it show up in `logctl status`/audit as "set by
  vendor-config" rather than "set by user"?

Targeted for **alpha-3**; tracked as [#60](https://github.com/ddeuchert/logaperture/issues/60). Phase 2 — reset falls back to the vendor default instead of clearing it — is a separate item: §18.11.

**Status note.** Specced in [`doc/specs/vendor-config-epic.md`](specs/vendor-config-epic.md), signed off 2026-09-24; the open questions above are resolved there (decisions #2–#11: a baseline layer under persisted state, YAML, `--vendor-defaults=` agent argument, exact names only, all-or-nothing load). Kept here as the roadmap record.

### 18.11 Reset falls back to vendor-config baseline, not native config

Phase 2 of §18.10 / #60, tracked as [#61](https://github.com/ddeuchert/logaperture/issues/61) and
depending on it. Once a vendor-config default exists for a logger or
handler, it should behave the way the *native* logging configuration
behaves today: a floor an operator can freely override with `logctl`, and
the value `reset` returns to — not a one-time initial value that `reset`
discards on the way back to native config.

- `logctl` overrides a target with a vendor default exactly as it does any
  other target; the operator's override always wins, same as it wins over
  native config today.
- `logctl reset` on a target with a vendor default falls back to that
  default rather than clearing to "no override." A target with no vendor
  default resets exactly as it does today (falls through to native
  config).

**Open questions, deferred until this is specced:**

- Where the vendor baseline sits in the tier stack (`persistence.md`) and
  how it interacts with the reset-scoping surface (§18.9 / #42) —
  a new lowest tier, or metadata on "no override"?
- How `logctl status` / audit distinguishes "at vendor default," "at
  native config," and "overridden by operator."
- Whether a vendor default can be pattern/glob-targeted (mirroring
  §18.7's #41/#49) and how that composes with pattern-based user
  overrides.

**Status note.** Specced in [`doc/specs/vendor-config-epic.md`](specs/vendor-config-epic.md), signed off 2026-09-24; the open questions above are resolved there (decisions #1, #2, #4, #10: ships in one slice with #60; vendor rules survive `reset` unless `--include-vendor-defaults`). Kept here as the roadmap record.

### 18.12 `logctl` command to export sticky overrides as a vendor config file

Phase 3 of §18.10 / #60, tracked as [#62](https://github.com/ddeuchert/logaperture/issues/62).
Hand-authoring the vendor config file is friction a vendor shouldn't pay
for: the natural workflow is to start the app, use `logctl` interactively
until the logging output is right, then capture that state as the file to
ship, rather than transcribing commands into the vendor format by hand.

A `logctl` command reads the currently running overrides — **sticky
overrides only** (§6.1's "known-noisy, I decided about it" tier, the same
tier §18.9's `--include-sticky` protects from a routine reset) — and
generates a vendor configuration file in §18.10's format, covering both
logger- and handler-level sticky overrides and whatever keyword/pattern
rules #60 ends up specifying.

**Open questions, deferred until this is specced:**

- Command spelling, fitting the logger/handler command-surface
  conventions from §18.9 / #42's refactor.
- Behavior when the target file already exists — overwrite, merge, or
  refuse.
- Whether vendor-default entries already active (loaded from a config
  file at attach) get re-emitted, or only overrides set live this
  session.
- Round-tripping with §18.11 / #61: a target already at a vendor default
  that's re-stickied and exported should produce a sensible result.

**Status note.** Specced in [`doc/specs/vendor-config-epic.md`](specs/vendor-config-epic.md), signed off 2026-09-24; the open questions above are resolved there (decision #12: `logctl export vendor-defaults`, loaded file plus sticky settings). Kept here as the roadmap record.

### 18.13 Content-based targeting: configure loggers by keyword match on message/exception/stack

Tracked as [#63](https://github.com/ddeuchert/logaperture/issues/63). Every
targeting mechanism on the roadmap so far selects a logger by its *name* —
exact, or glob (§18.7 / #41). None let an operator target based on what a
logger is actually *emitting*: "raise/lower/hide whatever is producing a
message containing X," "whatever is throwing exception type Y," or
"whatever exception's stack trace mentions class Z" — without knowing or
caring which logger category is responsible.

§7.2's squelch engine already has the matcher vocabulary this needs —
`message` (`contains`/`containsIgnoreCase`/`startsWith`/`regex`),
`throwable` (`type`/`message`/`anyCause`), `frame` (stack-frame
class/package match) — but drives gate/render *actions* on individual
events, not logger-level *configuration*. This item reuses that same
content matching to drive configuration decisions instead: which
logger(s) to adjust, based on observed output, rather than name. §7.2's
own prior-art note already points at the precedent to weigh: JBoss/WildFly's
LogManager `filter-spec` grammar (`not(match("UT005108"))` on a
`<logger>` element) is a mature, battle-tested message-regex gate, though
it's a native gate action, not logger-level configuration — this item is
what applying that same content-matching idea to *configuration* would
look like.

**Open questions, deferred until this is specced:**

- Whether this is `logctl`-driven, persisted configuration, or belongs
  entirely inside the squelch engine (§7) as more matcher types on an
  authored rule — the two overlap and one may subsume the other.
- One-shot (apply now, to loggers currently producing a match) vs. a
  standing rule (apply automatically going forward) — §18.7's
  standing-rule mechanism was explored and then retired
  (`pattern-selection-semantics.md`, #49); the same tradeoffs likely
  apply here, more sharply, since content isn't known until an event is
  emitted.
- Performance: content matching runs per-event, unlike a name glob
  resolved once against known loggers — needs the same "expensive,
  opt-in only" treatment §7.2 gives `frame` matching.
- Relationship to §18.10 / #60's keyword-based hiding — likely the same
  underlying mechanism, with vendor-config just one caller of it.
- Interaction with the suppression floor (§9.5) for protected categories.

### 18.14 Filtering events logged before the container's logging is ready

**Motivation.** A sticky `drop`/`trim` rule takes effect only once LogAperture
has installed, and on WildFly install is deliberately deferred until JBoss
LogManager has loaded (`WildFlyLogManagerReadiness`; §15.6, "the premain gotcha")
— touching JUL earlier would install the JDK default manager and break
WildFly's logging bootstrap. Anything logged before that point is untouched by
rules. Real case: a WildFly launch with
`-javaagent:` order `perfmon4j`, `fss-security-agent`, `destiny-agent`,
`logaperture-agent`; `DestinyAgent.premain` logs an `ERROR` (a
`ConnectException` plus stack trace from its auto-update helper) at startup, and
a sticky `trim` rule for it only starts working later in the log. Reordering the
agents does not fix this: every other agent's `premain` completes before the
container's logging exists, and our own install waits for it regardless of
position. Since those events likely go through an early, non-JBoss path (the
agent's own formatter, console, or a buffer — the sample line's format is not
WildFly's), they may never reach a JUL handler we could filter at all.

**What the user would do.** Ideally nothing new: a rule added the usual way,
e.g. `logctl add rule trim com.acme.AutoUpdateHelper --message-contains "Failed to connect" sticky`,
also covers the boot window on the next start. Realistically, some mix of:

- documenting the boundary (`-javaagent` order helps only marginally; pre-container
  output is out of reach) in `logctl doctor` / the README;
- arming persisted sticky rules the instant the LogManager is ready (narrows the
  window, doesn't close it);
- via the vendor config file (§18.10 / #60), arming rules from a file before
  install completes;
- some form of early capture/filter that doesn't touch JUL — only if the events
  are found to reach JUL at all.

**Cost / dependencies.** The documentation and "arm at readiness" parts are small
and mostly clarify an existing contract (Layer 1, `wildfly-support.md`). Anything
that intercepts output before the container is ready is new surface with real
risk — it collides with the premain constraint above — and depends on the
findings below. Overlaps §18.10 / #60, which should own the "rules from a file
at startup" part rather than this item duplicating it.

**Direction (agreed; revised after the early-handler-install spike).** Be as
proactive as is *safe*: arm rules at the earliest point that does not break the
host's own startup, and design the vendor config file (§18.10 / #60) with that in
mind. The spike ([`doc/spikes/early-handler-install.md`](spikes/early-handler-install.md))
found that on one real WildFly launch the handler-level install at `premain` aborted
startup (`ModuleNotFoundException: org.jboss.as.standalone`). The cause was later found
([#87](https://github.com/ddeuchert/logaperture/issues/87)): resolving handler names asked
JBoss Modules for its boot module loader before `org.jboss.modules.Main` had set
`module.path`. With that fixed, the handler-level install runs at `premain` again, so
`trim`/`drop` reach other agents' `premain`-time logging that goes through the JBoss
LogManager's handlers. A delay property from the interim fix
([#86](https://github.com/ddeuchert/logaperture/issues/86)) stays as an off-by-default
safety valve.
Separately, **document the `-javaagent` ordering constraints**: agents listed
before LogAperture run their `premain` first and are out of reach, and ordering
LogAperture first helps (before #87's fix, it turned a rare startup failure into a
certain one on the spike's launch, through the resolver's early lookup, not the
ordering itself). The doc home is the user guide's
[Agent order](../guide/concepts/agent-order.md) page and `logctl doctor` output, which could flag agents
listed ahead of ours ([#85](https://github.com/ddeuchert/logaperture/issues/85)) —
not this section.

**Open questions, deferred until this is specced:**

- Do premain-time events from other agents reach JUL/JBoss LogManager at all,
  or do they go straight to the console/a private logger? (A small spike with
  the real Destiny agent answers this and decides whether the rest is worth doing.)
- How could early events be filtered without touching JUL before the container
  is ready — a pre-install buffering handler, or nothing at all?
- Whether replaying/suppressing already-emitted early events is in scope, or only
  events emitted after the rules are armed.
- Whether the honest answer is "document the limit; fix it in the emitting agent."


### 18.15 Guided `logctl add rule`

Tracked as [#104](https://github.com/ddeuchert/logaperture/issues/104).

**Motivation.** Manual testing of `drop`/`trim` ([`filtering-epic.md`](specs/filtering-epic.md)) showed that applying a rule costs more than it should, for two reasons:

- A log line usually prints only the last segment of its logger category, so the operator first has to run `logctl list logger '*.Deployer'` to find the full name.
- A conditional rule then has to be typed as one long command in exact syntax. An operator writes one of these a few times a year, usually under pressure while looking at the offending line, and won't have that syntax memorized.

**What the user would do.**

```
logctl add rule '*.deployer'
```

On a terminal, an `add rule` command that leaves out a required part prompts for it instead of failing with a usage error:

- The loggers matching the target are shown as a numbered list to pick from (`1,3-5`, `all`, or Enter to cancel). `logctl add rule` with no target asks for a pattern first.
- Then it asks, in order, for:
  - the rule type (`drop` or `trim`), if not given;
  - matchers (`--message-contains`, `--throwable`, …), each optional;
  - `--below`;
  - the type-specific options (sampling for `drop`; `--frames` and `--collapse-causes` for `trim`);
  - the lifetime (session, `for <duration>`, or `sticky`);
  - a reason.
  Each prompt shows its default, and Enter accepts it.
- Before applying, it prints the **equivalent one-line command** and asks for confirmation. The result can be pasted into a script or runbook, and the operator learns the syntax along the way.

A complete command, a stdin that isn't a terminal, or `--yes` behaves exactly as today and never prompts, so scripts are unaffected.

**Cost / dependencies.** This is CLI-only and adds nothing to the agent or its MXBean contract (§8.1). It builds on the leading-star pattern expansion of `add rule` that guided mode itself introduced ([`guided-add-rule.md`](specs/guided-add-rule.md), G2). Attaching a rule in every logging context, not only the first, is [#79](https://github.com/ddeuchert/logaperture/issues/79), specced in [`rule-multi-context.md`](specs/rule-multi-context.md) for 1.1.0. It is Layer 3 CLI polish (§17), aimed at the operator rather than the developer. The CLI has no terminal library today: prompts go through `System.console`. A numbered list with typed answers needs none.

**Later phase: AI-assisted rule authoring.** Guided mode cannot turn a log line into a good matcher; an AI can. The later phase is a skill shipped in the distribution: the operator pastes the offending line and says what they want (for example, "drop these unless WARN or above"). The agent then:

1. resolves the logger (`logctl list logger --json`);
2. proposes the exact `logctl` command and explains it;
3. applies it on approval;
4. checks the result with `list rules --verbose` and `top`.

It drives `logctl --json`, whose shapes are already a compatibility contract (§8.1), so it adds no new surface. An MCP server exposing the rule operations as typed tools could follow if clients without a shell need it. That would be a new component with its own transport and release story, like the ride-along integrations in §18.1.

**Open questions, deferred until this is specced:**

- Whether to add JLine for arrow-key/checkbox selection, or keep numbered lists and no new dependency.
- Whether prompting extends to `set logger` / `alter rule` / `reset`, or stays limited to `add rule`.
- Whether the rule type stays a required word (`add rule drop '*.deployer'`) with only the other parts prompted, or can also be left out (`add rule '*.deployer'`). Leaving it out is a small change to how the command is parsed.
- For the AI phase:
  - whether AI-applied rules are marked in the audit trail (a new audit source, §9);
  - whether they default to `for <duration>` rather than session;
  - where the agent must stop for approval;
  - whether formatter-pattern knowledge from the agent should help parse a pasted line.

**Status note.** Specced in [`doc/specs/guided-add-rule.md`](specs/guided-add-rule.md), signed off 2026-09-26 (G1–G12). The first three open questions above are resolved there: no JLine (G12), `add rule` only (G11), and the rule type may be left out (G3). The AI-phase questions remain open. Kept here as the roadmap record. After manual testing, prompting was extended to `list`, `set`, `reset` and `alter rule` in [`doc/specs/guided-commands.md`](specs/guided-commands.md) ([#116](https://github.com/ddeuchert/logaperture/issues/116)), signed off 2026-09-27 for beta 1 and shipped early, in 0.1.0-alpha.3. Entering loggers was made quicker (recent loggers, paging and narrowing, level letters) in [`doc/specs/easier-logger-entry.md`](specs/easier-logger-entry.md). Asking in every mode, with `--fleet` and `--target` as on one JVM, is [`doc/specs/guided-commands-every-mode.md`](specs/guided-commands-every-mode.md) ([#485](https://github.com/ddeuchert/logaperture/issues/485), 1.1.0, signed off 2026-12-13). The commands a fleet doesn't have yet, such as `set handler`, are in [`doc/specs/hub-more-commands.md`](specs/hub-more-commands.md) ([#474](https://github.com/ddeuchert/logaperture/issues/474), 1.1.0, signed off 2026-12-14).

### 18.16 Restarting with a just-exported vendor file duplicates its sticky sources

Tracked as [#107](https://github.com/ddeuchert/logaperture/issues/107); a follow-up to §18.12 / #62. **Specced and implemented:** [`doc/specs/export-round-trip.md`](specs/export-round-trip.md) chose the id approach below (an id assigned when a setting is first persisted, written as `stateId`); the open questions are settled there as decisions S1–S10.

**Motivation.** The vendor authoring loop §18.12 was built for is a round trip: start the app, tune it with `sticky` logger, handler and rule settings, run `logctl export vendor-defaults --out vendor-defaults.yaml`, then restart with `--vendor-defaults=vendor-defaults.yaml`. After the restart, the exported settings are active twice, because the state file still resumes the sticky settings the file was made from:

- **Rules are duplicated.** An operator rule `r7` is exported under a derived name (`drop-healthcheck`, [`vendor-defaults-export.md`](specs/vendor-defaults-export.md) X3) and loads as `vendor:drop-healthcheck`, while the state file still resumes `r7` as sticky. Two identical rules run, both show in `list rules`, and both have to be reset.
- **Logger and handler overrides are left behind.** These are keyed by exact name, so nothing is duplicated, but the leftover sticky override equals the file's value and wins over it. The next edit the vendor makes to that entry in the file silently has no effect. The vendor-config epic's "a customer's sticky override beats vendor v2" rule is right for a customer, but here it works against the vendor, whose sticky setting has already been folded into the file.

**What the user would do.** Nothing new. Restarting with the file they just exported gives exactly the tuned state: each setting is active once, it comes from the vendor file, and the next edit to the file takes effect.

**Proposal: an id minted at creation.** Every logger override, handler override and rule gets a unique id (a UUID) when it is created. The id is stored in the state file and written into the exported vendor file. When a vendor file loads, a state entry whose id matches a file entry is silently removed and replaced by the file's entry. The operator never types or sees the id; the existing `r<N>` rule ids and `vendor:<name>` ids stay as they are.

**Alternatives, to weigh when this is specced:**

- **Canonical signature.** At load, a state entry equivalent to a file entry (same target and settings, compared in a canonical form) is dropped. The file format doesn't change, and it also catches a rule written into the file by hand. It depends on the comparison keeping up with every rule option.
- **Clean up at export time.** `export vendor-defaults --out` demotes the sticky settings it exported to `session`. The running JVM behaves the same, the state file stops carrying them, and restarting with the new file reproduces the state. No identity scheme is needed, but the export is no longer read-only (today it needs only `VIEW`, X5).

**Cost / dependencies.** A change to the vendor-file load and the state-file resume ([`persistence.md`](specs/persistence.md), [`vendor-defaults.md`](specs/vendor-defaults.md)), and to the export, depending on the approach. Nothing new for the user to type. Layer 0 persistence correctness, found in the alpha-3 vendor workflow.

**Open questions, deferred until this is specced:**

- Which approach, or a combination (for example, an id for rules and name matching for loggers and handlers, which already have a natural key).
- A state entry with a matching id that was changed after the export (`alter rule r7 …`, then a restart with the older file): does the file silently win, does the state entry win, or is it reported?
- Whether the replacement is reported in resume output or the audit trail (§9.7), or is truly silent.
- File format: a new optional field under `schemaVersion: 1`, or a version bump; whether a hand-authored file ever carries ids.
- Whether this should only apply to the file a JVM exported from, or to any vendor file that carries a matching id (a customer's state never shares ids with a vendor's file, so this may not matter).

### 18.17 `set logger --force`: reach descendants that have their own level

Tracked as [#142](https://github.com/ddeuchert/logaperture/issues/142). **Specced and signed off 2026-10-03** for 1.0: [`doc/specs/set-logger-force.md`](specs/set-logger-force.md), decisions F1–F11; the open questions below are settled there.

**Motivation.** `logctl set logger com.mycompany TRACE` reads as "everything under `com.mycompany` at TRACE". It isn't when a descendant has its own explicit level: `com.mycompany.other`, configured at INFO in the native config, keeps INFO, because every framework propagates a level only to descendants with no level of their own (§4.3). Nothing tells the user. This is the gap in [`pattern-selection-semantics.md`](specs/pattern-selection-semantics.md) Decision #5, which refuses a trailing-`.*` `set` target because a bare name "already reaches every descendant". That holds only for descendants without their own level.

**What the user would do.**

- `logctl set logger com.mycompany TRACE --force` sets `com.mycompany` and also brings every descendant that has its own level to TRACE.
- Guided `logctl set logger` lists those descendants (`com.mycompany.other (INFO)`) when it finds them, and asks whether to force them too.
- Possibly, without `--force`, a one-line note after a plain `set logger` naming the descendants that keep their own level, in the manner of the blocking-handler warning.

**Cost / dependencies.** New surface on an existing Layer 0 command (a flag, a guided question, perhaps a note), in `pattern-selection-semantics.md` / [`level-control.md`](specs/level-control.md) territory. Likely an additive option on the MXBean `setLogger`, so it has to land before the 1.0 contract review freezes that surface (§17.1).

**Open questions, deferred until this is specced:**

- What `--force` does to each such descendant: **override it** to the requested level (its own audited override), or **clear its own level** so it inherits from the parent, restored on reset.
- Whether the forced descendants share the parent's tier and expiry, and revert with it.
- Which descendants count: every one with an explicit level, or only those stricter than the requested level; and what happens to one that already carries a LogAperture override.
- One-time, or standing: whether a descendant configured later (a reload adds one at WARN) is caught. Decision #5's case against standing wildcards applies.
- Capability checks per forced descendant, as a pattern target has today, and a "too many to list" threshold for the guided question.
- Whether `reset logger com.mycompany` also reverts the forced descendants, and how `status` / `list loggers` show them.

### 18.18 `set logger`: the default handlers follow the change

Tracked as [#210](https://github.com/ddeuchert/logaperture/issues/210). **Specced and signed off 2026-10-17:** [`doc/specs/default-handlers-follow.md`](specs/default-handlers-follow.md), decisions H1–H12. Release decided on the finished PR (1.0.0-beta.2 as a freeze exception, or 1.1.0).

**Motivation.** After `logctl set logger com.mycompany DEBUG` the records are logged, but the console (usually the one `DEFAULT_HANDLERS` member, at `INFO`) drops them, and the user gets a WARN with a second command to run. In a team demo this two-step was the hardest thing to explain.

**What the user would do.** Just `logctl set logger com.mycompany DEBUG`: the default handlers on its path that would drop DEBUG go to `AUTO` for as long as the change lasts, then back. `--keep-handlers` changes only the logger, as before.

### 18.19 `logctl` against a service running as another account

**Draft, targets `1.0.0` as a freeze exception (maintainer decision 2026-10-28; `logctl` only, agent untouched):** [`doc/specs/service-account-access.md`](specs/service-account-access.md).

**Motivation.** A customer's WildFly runs as a Windows service under `LocalSystem`. `jboss-cli.bat` works from an Administrator prompt; `logctl` did not, and §9.8 said it needs the owner's account.

**Finding (2026-10-28, real Windows service).** The Attach API itself reaches a `LocalSystem` JVM from an elevated Administrator prompt (`jcmd` did). `logctl` failed earlier: discovery does not list a service's JVM, and its `--pid` path reported a live process as "No process with PID". The work is making Windows discovery find that JVM from an elevated prompt (with the existing pick-or-`--pid` rule for several), a fix for the false error (#289) and a guide page, not a new access mechanism.

---

## 19. First deliverables

1. This spec in the repo as `docs/design.md`.
2. The M0 spike as a throwaway branch, answering §13.1 and §15.6 before any architecture is committed to.
3. A `README.md` whose opening example is a WildFly boot log reduced to five lines with the deployment result bannered. For this audience that image sells the project faster than the trimmed-stack-trace example does.
4. A written threat model and compliance control mapping (§9.12), drafted *before* the capability enumeration is frozen — writing down the abuse cases is what reveals which capabilities need splitting.
5. An honest "Related projects" section covering Arthas, Byteman, and the WildFly CLI. Projects that name their neighbours accurately get taken more seriously than ones that don't.
6. An evaluation bundle — `logaperture-dist` produces `logaperture-<version>.zip` (agent jar, `logctl`, and a WildFly install guide) to hand to interested parties for **pre-production** trials. Implementation spec: [`doc/specs/distribution-bundle.md`](specs/distribution-bundle.md).
