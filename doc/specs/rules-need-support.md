# A rule only where it can work — refusing rules a logging framework can't apply

Status: **signed off 2026-12-16** (decisions R1–R9 below, all as recommended). Tracked as
[#440](https://github.com/ddeuchert/logaperture/issues/440), milestone 1.1.0.
Parent: [`doc/logaperture-spec.md`](../logaperture-spec.md). Related:
[`rule-pipeline-foundation.md`](rule-pipeline-foundation.md) (rule identity, persistence, resume),
[`rule-multi-context.md`](rule-multi-context.md) (one rule in every context),
[`recipes.md`](recipes.md) (#5, all or nothing), [`vendor-defaults.md`](vendor-defaults.md),
[`hub.md`](hub.md) (a node that doesn't apply a change), [`log4j2-adapter.md`](log4j2-adapter.md)
(`log4j2.trim`).

## Functional summary

After this fix, the user will be able to:

- Trust that `logctl add rule drop` or `logctl add rule trim` worked when it says so. On an
  application that logs through Logback, where rules aren't available yet, it refuses, says why and
  what to do instead (raise the logger's level), and changes nothing.
- See the same refusal for a `trim` rule on a Log4j version that can't cut a stack trace (2.25.0 to
  2.25.3), and for a recipe that contains a rule.
- On a server where only some applications can apply rules, add a rule and be told which ones it
  won't reach.
- Find out from `logctl doctor`, and from one line at startup, when rules from vendor defaults or
  rules saved earlier couldn't be put in place.
- See, with `--fleet` and `--target`, which instances refused a rule and why.

Guide pages this changes: [`concepts/rules.md`](../../guide/concepts/rules.md) (the "Not on Logback
yet" box says `add rule` refuses), [`reference/doctor-checks.md`](../../guide/reference/doctor-checks.md)
(one new check), [`reference/json-output.md`](../../guide/reference/json-output.md) (one new field,
R4), and the `add rule` help (`HelpTopics.java`, regenerated into
[`reference/logctl.md`](../../guide/reference/logctl.md)).

## The bug

`LogbackLoggingAdapter` overrides neither rule hook (`installRulePipeline`, `installTrimRendering`), so
it inherits `LoggingAdapter`'s do-nothing defaults. Every container still registers drop and trim
support on the context's `RuleService`, and nothing asks whether the adapter can apply a rule before
accepting one. So `add rule` on Logback mints an id, stores the rule (in the state file too, when it's
sticky), audits it, lists it, and never applies it: an operator believes a flood is stopped when it
isn't. The guide says rules aren't on Logback yet; `logctl` doesn't.

The same shape exists, narrower, on Log4j 2.25.0 to 2.25.3: a `trim` rule is accepted and applied
nowhere, and only `doctor`'s `log4j2.trim` (INFO) hints at it.

## Decisions

| # | Decision | Recommendation |
|---|----------|----------------|
| R1 | How the agent knows | Each adapter says which rule actions it can apply: a new `LoggingAdapter` method, `Set<String> ruleActions()`, default empty. JUL (WildFly, Quarkus, plain JVM) returns `drop` and `trim`; Log4j 2 returns `drop`, plus `trim` except on 2.25.0 to 2.25.3 (the versions `log4j2.trim` names); Logback keeps the default. Per action rather than one yes/no, so the Log4j case falls out of the same check. The SPI is internal, not the control surface, so §11.1 doesn't constrain it. Alternative: one `supportsRules()` boolean, which leaves the Log4j trim case as it is today. |
| R2 | `add rule` where no context can apply it | **Refused** before an id is minted: nothing stored, listed, persisted or audited as a change. The message names the framework and the way out, for example: `Rules aren't available on Logback yet: this JVM logs through Logback 1.5.12, which LogAperture can't apply a drop rule to. Raise the logger's level instead (logctl set logger com.acme.Worker WARN).` For the Log4j case: `… Log4j 2.25.2 can't cut a stack trace; upgrade to 2.25.4 or later, or use a drop rule.` The refusal is the existing usage-error path (an `IllegalArgumentException` from the agent), so **exit 2** and the existing `--json` error shape, as for a rule on a protected category today. No new exit code. |
| R3 | Several contexts, only some can apply it (a Tomcat whose own logging is JUL, with a Logback web app) | **Accepted**, in every context as today (one id, one row, rule-multi-context.md), and `add rule` prints one more line per context it won't reach: `Not applied in /shop (Logback 1.5.12): rules aren't available on Logback yet.` Refusing would block the contexts it does help; leaving the rule out of those contexts would split the one-rule model for no gain, since a hit count of zero there is true. |
| R4 | `--json` for R3 | An added field on `add rule`'s reply: `notAppliedIn`, a list of `{context, framework, reason}`, empty when the rule applies everywhere. Additive, so allowed within 1.x (§11.1). An older `logctl` against a newer agent simply doesn't print the line. |
| R5 | Rules from vendor defaults | Not refused at startup (startup never fails, §9): a vendor rule no context can apply is **left out**, as an unresolved handler is today, and the rest of the vendor defaults (levels, handlers, other rules) still apply. One startup line says so (`LogAperture: 2 vendor-defaults rules left out: rules aren't available on Logback yet`), and `doctor` reports it (R7). The vendor file stays valid: the same file serves JUL and Logback deployments. |
| R6 | Rules resumed from the state file | A saved rule no context can apply is **not resumed**, through resume's existing "not resumed" path, and left in the state file untouched (if the application later moves to a framework that can apply it, it resumes then; nothing an operator saved is deleted behind their back). The startup line and `doctor` report it (R7). Such a rule can only exist from a build before this fix. |
| R7 | `doctor` | One new check, `rules.not-applied` (WARNING): lists each rule that is held or was given but can't apply in some context, with where it came from (operator, vendor defaults, saved state) and why. Nothing when there is none (as `vendor-defaults.unresolved-handler`; an `OK` row would change every `doctor` report, revised in implementation). It doesn't fire merely because the JVM logs through Logback with no rules: that is the guide's job, not a problem. `log4j2.trim` stays as it is (it covers a trim rule added before an upgrade, or from a vendor file). |
| R8 | Recipes, `--fleet`, `--target` | Nothing of their own: each goes through R2. A recipe whose rule entry is refused is refused whole, in its existing pre-check (recipes.md #5). A hub change carrying a rule: a Logback node refuses it and its row reads `failed` with R2's message, the change stays saved for the fleet, exit 8 (hub.md), as for any node that can't apply a change. `--target`: each instance's own refusal; 2 when all refuse, 8 when mixed (exec-fan-out.md E9). |
| R9 | Release line | **1.1.0 only**, as the issue's milestone. The bug is in 1.0 too, but the fix adds a `doctor` check and a `--json` field, which belong in a minor. A 1.0.x note in the guide isn't needed: 1.0's guide already says rules aren't on Logback. |

## Changes during implementation

- R1's method answers per action with why not and what to do instead,
  `Optional<RuleUnavailable> ruleUnavailable(String action)`, rather than a set of action names: the refusal
  needs the reason (Log4j's probe result) and the fix (upgrade Log4j, or raise the level).
- R8, `--fleet`: a node already answered `rules-unsupported` (result `unsupported`, the row `partly`, exit 8) on
  any node with a Logback context, a stop-gap from the #428 spike. It now asks the same question as `add rule`,
  so a node where another context can apply the rule applies it, and the refusal's text is the detail.
- R5: a vendor rule left out is still written by `export vendor-defaults`, unchanged, so an export from a Logback
  JVM doesn't lose the vendor's rule for the deployments that can apply it.
- A plain JVM with Log4j 2.25.0 to 2.25.3 also has the JVM's own JUL context, which can trim: there a `trim`
  rule is accepted and names the Log4j context (R3); it is refused only where no context can trim.
- Three end-to-end tests on Logback added rules and expected them listed; they only passed because of this bug.
  They now expect the refusal (the issue's reproduction, over real JMX), the vendor rule left out, and the export
  that keeps it.

## Testing

- Core: `add rule drop` and `add rule trim` against a context whose adapter applies no rule actions
  are refused with no id minted (the next accepted rule gets the next number), no state written, no
  audit record; against two contexts where one can't, the rule is accepted and `notAppliedIn` names
  the other. Vendor rules and resumed rules on such a context are left out and counted.
- Logback adapter IT: the issue's reproduction, now refused with exit 2 and `list rules` empty.
- Log4j 2 version matrix: `trim` refused on 2.25.3, accepted on 2.24.3 and 2.25.5.
- `doctor-checks.md` drift test picks up `rules.not-applied`; `HelpReferenceTest` regenerated.
