/*
 * Copyright 2026 David Deuchert
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.logaperture.core;

import org.logaperture.bridge.Diagnostics;
import org.logaperture.api.DescendantLevel;
import org.logaperture.api.BackendInfo;
import org.logaperture.api.DoctorFinding;
import org.logaperture.api.EnvironmentReport;
import org.logaperture.api.FollowedHandler;
import org.logaperture.api.HandlerFloor;
import org.logaperture.api.HandlerInfo;
import org.logaperture.api.HandlerLevelOverride;
import org.logaperture.api.HandlerRef;
import org.logaperture.api.HandlerResetOutcome;
import org.logaperture.api.Level;
import org.logaperture.api.LevelOverride;
import org.logaperture.api.LoggerByteCount;
import org.logaperture.api.LoggerInfo;
import org.logaperture.api.PersistenceTier;
import org.logaperture.api.CompiledMatchers;
import org.logaperture.api.ResetOutcome;
import org.logaperture.api.LogRule;
import org.logaperture.api.RuleAttachOptions;
import org.logaperture.api.RuleResetOutcome;
import org.logaperture.api.RuleChange;
import org.logaperture.api.SampleFullPolicy;
import org.logaperture.api.SetHandlerLevelOptions;
import org.logaperture.api.SetLevelOptions;
import org.logaperture.api.SetLevelResult;
import org.logaperture.api.Severity;
import org.logaperture.api.SquelchedLogger;
import org.logaperture.api.Storm;
import org.logaperture.api.StormReport;
import org.logaperture.core.loader.BindFailures;
import org.logaperture.core.spi.ContextHandle;
import org.logaperture.core.spi.RuleUnavailable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Fans {@link LevelControlOperations} out across every logging context a
 * container has — see doc/specs/wildfly-support.md, "Multi-context
 * aggregation in {@code core}". Each context keeps its own untouched
 * single-context {@link LevelControlService}; this class holds the map of
 * them and applies the multi-context semantics on top:
 *
 * <ul>
 *   <li>{@code listLoggers} — concatenate every context's rows, each tagged
 *       with its context's {@code stableKey}.</li>
 *   <li>{@code setLogger} / {@code resetLogger} / {@code resetAllLoggers} —
 *       <b>broadcast</b>: apply to the named logger in <em>every</em>
 *       registered context. There is no per-call context selector (override
 *       scoping is a deferred nice-to-have, doc/specs/wildfly-support.md).</li>
 * </ul>
 *
 * <p>For a plain {@code java -jar} app there is exactly one context
 * ({@code "system"}), so every fan-out here collapses to a single delegate
 * call. The multi-context paths are exercised by tests with fake contexts.
 */
public final class AggregateLevelControl implements LevelControlOperations, HandlerLevelControlOperations,
        DoctorOperations, TopOperations, StormOperations, EnvironmentReportOperations, RuleOperations,
        VendorDefaultsExportOperations {

    /**
     * One context: its {@link ContextHandle}, the single-context logger
     * service, the single-context handler service, the single-context
     * doctor service, the single-context top service, the single-context
     * storm service, the single-context rule service, and the single-context
     * environment-report service that drive it.
     */
    public record ContextControl(ContextHandle handle, LevelControlService service,
            HandlerLevelControlService handlerService, DoctorService doctorService, TopService topService,
            StormService stormService, RuleService ruleService, EnvironmentReportService environmentReportService) {
        public ContextControl {
            Objects.requireNonNull(handle, "handle");
            Objects.requireNonNull(service, "service");
            Objects.requireNonNull(handlerService, "handlerService");
            Objects.requireNonNull(doctorService, "doctorService");
            Objects.requireNonNull(topService, "topService");
            Objects.requireNonNull(stormService, "stormService");
            Objects.requireNonNull(ruleService, "ruleService");
            Objects.requireNonNull(environmentReportService, "environmentReportService");
        }

        String stableKey() {
            return handle.stableKey();
        }
    }

    /**
     * Same property {@code Diagnostics.LEVEL_PROPERTY} in {@code
     * logaperture-bridge} names — duplicated rather than depending on that
     * module for one string, the same independent-duplication precedent
     * {@code AgentBootstrap.VERSION_PROPERTY}/{@code Discovery.MARKER_PROPERTY}
     * already set for {@code "logaperture.version"}.
     */
    private static final String DIAGNOSTICS_LEVEL_PROPERTY = "logaperture.diagnostics.level";

    /**
     * Which route claimed this JVM, {@code agent} or {@code extension} -- the same string
     * {@code EngineStartup.DELIVERY_PROPERTY} in {@code logaperture-startup} names, duplicated for the
     * same reason as above (doc/specs/quarkus-extension.md #7).
     */
    private static final String DELIVERY_PROPERTY = "logaperture.delivery";

    private final Map<String, ContextControl> byKey = new ConcurrentHashMap<>();

    /** The detected container's display name — doc/specs/environment-report.md; {@code null} for {@code none}. */
    private final String containerName;
    /**
     * doc/specs/instance-identity.md: worked out once, when this engine is built (I7) -- a Quarkus
     * dev-mode reload builds a new one, so a changed setting is picked up then. {@code null} when there
     * is no instance name.
     */
    private final InstanceName instance = InstanceName.current().orElse(null);
    /**
     * Its best-effort version — a <em>supplier</em>, re-invoked fresh on
     * every {@link #environmentReport()} call, deliberately not resolved
     * once and cached. {@code WildFlyContainerIntegration.version()}'s own
     * javadoc has the real-WildFly story: at the point a container's
     * composition root would otherwise resolve this eagerly (premain time),
     * the fact often isn't available yet (e.g. {@code jboss.home.dir} is not
     * yet visible to {@code System.getProperty} in every real launch
     * tried) — resolving once here would silently bake in "no version"
     * forever instead of self-healing once the server finishes its own
     * bootstrap.
     */
    private final Supplier<Optional<String>> containerVersion;

    /**
     * The fully-qualified path of this JVM's {@code StateStore} location —
     * doc/specs/environment-report.md "State file". Unlike {@link
     * #containerVersion}, resolved once and stored plainly: it comes from
     * the composition root's already-open {@code StateStore} (opened
     * before this class is ever constructed), not from a fact that might
     * only become resolvable after the container finishes its own
     * bootstrap. {@code null} when this JVM's {@code StateStore} has no
     * single filesystem location to name (session-only degraded mode, or a
     * future non-file-backed store).
     */
    private final String stateFilePath;

    /**
     * Whether {@link #installHandlerLevel()} may run yet -- the container's
     * floor (doc/specs/wildfly-deferred-handler-install.md). Always-true for
     * a container with no reason to defer ({@code none}).
     */
    private final BooleanSupplier handlerInstallAllowed;

    /**
     * The vendor defaults file this JVM was started with -- doc/specs/vendor-defaults.md. Each
     * context applies it at install; this copy is what {@code status}/{@code env}/{@code doctor}
     * report on. {@link VendorDefaults#none()} when no file was configured.
     */
    private final VendorDefaults vendorDefaults;

    /**
     * Whether storm detection is enabled, for every context at once (doc/specs/
     * storm-detection-toggle.md T4). A container hands it to each context's {@link StormService}
     * through {@link #stormDetectionSwitch()}.
     */
    private final StormDetectionSwitch stormDetectionSwitch;

    /**
     * Set once {@link #installHandlerLevel()} has succeeded -- every step, none swallowed -- for at
     * least one context. A context whose steps threw is retried on a later sweep and does not count.
     */
    private volatile boolean handlerLevelInstalled;

    /**
     * Serializes the handler-level installs: the container's installing thread, its one-shot, the
     * sweep and the configuration listener can all reach {@link #installHandlerLevel(ContextControl)},
     * and each step is check-then-wrap, which two concurrent callers could both pass.
     */
    private final Object handlerInstallLock = new Object();

    /**
     * {@code doctor}'s {@code -javaagent} ordering checks -- doc/specs/doctor-agent-order.md. Process-
     * wide, run once per {@link #diagnose()} next to the vendor-defaults findings. Replaceable only by
     * tests ({@link #useAgentOrderCheck}), so they don't depend on the test JVM's own arguments.
     */
    private volatile AgentOrderCheck agentOrderCheck = AgentOrderCheck.forThisJvm();

    /** No container, no known state file — the minimal construction tests reach for; production always supplies both (even {@code none} passes its real {@code StateStore} location through the 3-arg constructor). */
    public AggregateLevelControl() {
        this(null, Optional::empty, null);
    }

    /**
     * @param containerName    the detected container/framework's display
     *                         name, e.g. {@code "WildFly"} — {@code null}
     *                         for {@code none}
     * @param containerVersion supplies its best-effort version on demand,
     *                         or {@code Optional.empty()}; see the field doc
     * @param stateFilePath    this JVM's {@code StateStore} location,
     *                         fully qualified, or {@code null}; see the
     *                         field doc
     */
    public AggregateLevelControl(String containerName, Supplier<Optional<String>> containerVersion,
            String stateFilePath) {
        this(containerName, containerVersion, stateFilePath, () -> true);
    }

    /**
     * @param handlerInstallAllowed gates {@link #installHandlerLevel()} and the
     *                              handler-level half of {@link #verificationSweep};
     *                              see the field doc
     */
    public AggregateLevelControl(String containerName, Supplier<Optional<String>> containerVersion,
            String stateFilePath, BooleanSupplier handlerInstallAllowed) {
        this(containerName, containerVersion, stateFilePath, handlerInstallAllowed, VendorDefaults.none());
    }

    /**
     * @param vendorDefaults the vendor defaults file this JVM was started with; see the field doc
     */
    public AggregateLevelControl(String containerName, Supplier<Optional<String>> containerVersion,
            String stateFilePath, BooleanSupplier handlerInstallAllowed, VendorDefaults vendorDefaults) {
        this(containerName, containerVersion, stateFilePath, handlerInstallAllowed, vendorDefaults,
                StormDetectionSwitch.alwaysEnabled());
    }

    /**
     * @param stormDetectionSwitch the agent's one storm-detection switch; see the field doc
     */
    public AggregateLevelControl(String containerName, Supplier<Optional<String>> containerVersion,
            String stateFilePath, BooleanSupplier handlerInstallAllowed, VendorDefaults vendorDefaults,
            StormDetectionSwitch stormDetectionSwitch) {
        this.stormDetectionSwitch = Objects.requireNonNull(stormDetectionSwitch, "stormDetectionSwitch");
        this.vendorDefaults = Objects.requireNonNull(vendorDefaults, "vendorDefaults");
        this.containerName = containerName;
        this.containerVersion = Objects.requireNonNull(containerVersion, "containerVersion");
        this.stateFilePath = stateFilePath;
        this.handlerInstallAllowed = Objects.requireNonNull(handlerInstallAllowed, "handlerInstallAllowed");
    }

    /** Q4, Q9: how often the drop summary is written, from {@code -Dlogaperture.drop.summaryInterval}. */
    private final Duration dropSummaryInterval = DropSummary.intervalFromProperty();
    /** The first summary is due one interval after this control is created -- none during startup. */
    private Instant nextDropSummaryAt = Instant.now().plus(dropSummaryInterval);
    private volatile Consumer<String> dropSummarySink = Diagnostics::warn;

    /** How many saved settings the first context's resume put back in force (quieter-output.md Q2, Q3). */
    private final AtomicInteger restoredSettings = new AtomicInteger();

    /**
     * One audit record for the whole resume (doc/specs/quieter-output.md Q2), written once per JVM --
     * a later context shares the same state file and would only count the same entries again. Also
     * keeps the total for the startup banner.
     *
     * @param location the state file the settings came from
     */
    public void recordResume(AuditLog auditLog, String principal, String location, int loggers, int handlers,
            int rules) {
        int total = loggers + handlers + rules;
        if (total == 0 || !restoredSettings.compareAndSet(0, total)) {
            return;
        }
        auditLog.record(new AuditRecord(Instant.now(), principal, "resume", location, null,
                "restored " + count(loggers, "logger override") + ", " + count(handlers, "handler override") + ", "
                        + count(rules, "rule"), null, AuditRecord.Action.MUTATION)
                .withTarget(AuditRecord.Target.FILE));
    }

    private static String count(int n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    /** How many saved settings the resume restored -- the startup banner's "N sticky settings restored". */
    public int restoredSettings() {
        return restoredSettings.get();
    }

    /** The vendor defaults file this JVM was started with ({@link VendorDefaults#none()} if none). */
    public VendorDefaults vendorDefaults() {
        return vendorDefaults;
    }

    /**
     * Adds a context discovered during the container's initial sweep. The
     * context's {@link LevelControlService} is expected to have already
     * resumed its persisted state (the composition root does that before
     * calling here).
     */
    public void register(ContextControl control) {
        // Under the rule lock, and carrying the live rules over, so a context found while an operator is already
        // adding rules cannot be missed (doc/specs/rule-multi-context.md M4). Nearly always none at startup.
        synchronized (ruleLock) {
            List<RuleView> liveRules = liveRulesOfEveryContext(Instant.now());
            byKey.put(control.stableKey(), control);
            adoptLiveRules(control, liveRules);
        }
    }

    /**
     * The union of every registered context's live operator rules, by key order -- one that failed to apply a rule, or
     * registered before it existed, must not hide it from the next context.
     */
    private List<RuleView> liveRulesOfEveryContext(Instant now) {
        Map<String, RuleView> liveRules = new LinkedHashMap<>();
        for (ContextControl existing : sortedByKey()) {
            for (RuleView live : existing.ruleService().liveOperatorRules(now)) {
                liveRules.putIfAbsent(live.rule().id(), live);
            }
        }
        return List.copyOf(liveRules.values());
    }

    /** Gives a context that has just registered the live rules (same id, tier, deadline; its own hit count). */
    private void adoptLiveRules(ContextControl control, List<RuleView> liveRules) {
        for (RuleView ruleView : liveRules) {
            try {
                control.ruleService().rebroadcast(ruleView.rule(), ruleView.recipe());
            } catch (RuntimeException e) {
                // One rule that cannot be re-applied must not stop the context registering, or its siblings.
                Diagnostics.warn("rule " + ruleView.rule().id() + " could not be applied in the new context '"
                        + control.stableKey() + "', continuing: " + e);
            }
        }
    }

    /**
     * Adds a context that appeared <em>after</em> initial discovery — a
     * redeploy, a reload — and re-broadcasts every currently-active override
     * onto it, so a {@code --sticky} (or still-live {@code --for}) override
     * re-applies itself against the new context without being re-issued
     * (doc/specs/wildfly-support.md, "The redeploy loop"). Slice 1 exercises
     * this with fake contexts only; {@code none} never calls it.
     */
    public void addContext(ContextControl control) {
        // One lock with `add rule`: a rule is either already attached when this reads the live rules, or its fan-out
        // sees this context in its snapshot -- never neither (doc/specs/rule-multi-context.md M4).
        synchronized (ruleLock) {
            addContextLocked(control);
        }
    }

    private void addContextLocked(ContextControl control) {
        Instant now = Instant.now();
        Optional<ContextControl> existingAny = byKey.values().stream().findFirst();
        List<LevelOverride> toRebroadcast = existingAny
                .map(existing -> existing.service().activeOverrides())
                .orElseGet(List::of)
                .stream()
                .filter(override -> isStillLive(override.tier(), override.expiresAt(), now))
                .toList();
        List<HandlerLevelOverride> handlersToRebroadcast = existingAny
                .map(existing -> existing.handlerService().listHandlerOverrides())
                .orElseGet(List::of)
                .stream()
                .filter(override -> isStillLive(override.tier(), override.expiresAt(), now))
                .toList();
        // doc/specs/rule-multi-context.md M4: an operator rule is in every context, so a late one gets the live ones too.
        List<RuleView> rulesToRebroadcast = liveRulesOfEveryContext(now);
        byKey.put(control.stableKey(), control);
        adoptLiveRules(control, rulesToRebroadcast);
        for (LevelOverride override : toRebroadcast) {
            control.service().adoptOverride(override);
        }
        for (HandlerLevelOverride override : handlersToRebroadcast) {
            control.handlerService().adoptOverride(override);
        }
        // A reset --to-native lasts until restart in every context (doc/specs/reset-to-native.md),
        // including one that registers after it -- copied over like the overrides above.
        existingAny.ifPresent(existing -> {
            control.service().adoptResetToNative(existing.service().resetToNativeLoggerNames());
            control.handlerService().adoptResetToNative(existing.handlerService().resetToNativeHandlerRefs(),
                    existing.handlerService().defaultHandlersResetToNative());
        });
        // One recompute pass now that both halves have been rebroadcast onto
        // the new context -- doc/specs/handler-floor-control.md "AUTO
        // handler level", AUTO-5: an AUTO override rebroadcast above carries
        // whatever level its origin context had computed, possibly stale by
        // the time it lands here alongside a freshly-rebroadcast logger
        // override set.
        control.handlerService().recomputeAuto();
    }

    /**
     * A {@code FOR} override whose deadline has already passed is not
     * re-broadcast onto a fresh context — it would be applied and audited as
     * live, then reverted only on the next sweep tick (up to the sweep
     * interval later). The other contexts' expiry sweep handles the real
     * reversion; a context that never held it needs no reversion record.
     */
    private static boolean isStillLive(PersistenceTier tier, Instant expiresAt, Instant now) {
        return tier != PersistenceTier.FOR || !MonotonicExpiry.isDue(expiresAt, now);
    }

    /**
     * Drops a context whose deployment went away. Its persisted overrides
     * stay in the {@code StateStore} — an undeploy is not a reset
     * (doc/specs/wildfly-support.md).
     */
    public void removeContext(String stableKey) {
        byKey.remove(stableKey);
    }

    /** How many contexts are currently registered. */
    public int contextCount() {
        return byKey.size();
    }

    /** Whether a context with this {@code stableKey} is registered. */
    public boolean hasContext(String stableKey) {
        return byKey.containsKey(stableKey);
    }

    /**
     * {@link LevelControlService#restoreNativeLevelsForStop()} in every context: the host is stopping
     * while the JVM keeps running (doc/specs/quarkus-extension.md #4).
     *
     * @return how many {@code SESSION} logger overrides were reverted, over all contexts
     */
    public int restoreNativeLevelsForStop() {
        int reverted = 0;
        for (ContextControl context : sortedByKey()) {
            reverted += context.service().restoreNativeLevelsForStop();
        }
        return reverted;
    }

    /** The registered contexts, ordered by {@code stableKey}. */

    public List<ContextControl> contexts() {
        return sortedByKey();
    }

    @Override
    public List<LoggerInfo> listLoggers(String filter) {
        List<LoggerInfo> result = new ArrayList<>();
        for (ContextControl context : sortedByKey()) {
            String key = context.stableKey();
            for (LoggerInfo info : context.service().listLoggers(filter)) {
                result.add(info.withContext(key));
            }
        }
        return List.copyOf(result);
    }

    /**
     * {@code logctl doctor} across every registered context — the {@link
     * #listLoggers} counterpart for diagnosis (doc/specs/doctor.md). Every
     * context's findings are concatenated, each tagged with its context's
     * {@code stableKey}; unlike {@code listHandlerOverrides}, findings are
     * never unioned/deduped across contexts, since two contexts can
     * legitimately have different underlying configuration to report on.
     * The process-wide rows (vendor defaults, {@code -javaagent} ordering, frameworks found but not bound)
     * come first, once, with no context.
     */
    @Override
    public List<DoctorFinding> diagnose() {
        List<DoctorFinding> result = new ArrayList<>(vendorDefaultsFindings());
        result.addAll(agentOrderCheck.findings());
        result.addAll(HubRoutesCheck.findings());
        result.addAll(BindFailures.findings());
        for (ContextControl context : sortedByKey()) {
            String key = context.stableKey();
            for (DoctorFinding finding : context.doctorService().diagnose()) {
                result.add(finding.withContext(key));
            }
            for (HandlerRef pending : context.handlerService().pendingVendorHandlers()) {
                result.add(new DoctorFinding("vendor-defaults.unresolved-handler", Severity.INFO, pending.value(),
                        "the vendor defaults file sets handler '" + pending.value() + "', but no such handler "
                                + "exists in this context yet.",
                        "it will be applied as soon as the handler appears; if it never does, check the name "
                                + "against 'logctl list handlers --show-all'.",
                        null).withContext(key));
            }
        }
        result.addAll(rulesNotApplied());
        return List.copyOf(result);
    }

    /**
     * {@code rules.not-applied} -- doc/specs/rules-need-support.md R7: each rule a context holds but whose action its
     * framework doesn't apply (R3), and each vendor or saved rule a context left out at startup (R5, R6). Nothing
     * when there is none, as for {@code vendor-defaults.unresolved-handler}: a framework without rules is not a
     * problem when nobody asked it for one.
     */
    private List<DoctorFinding> rulesNotApplied() {
        List<DoctorFinding> findings = new ArrayList<>();
        for (ContextControl context : sortedByKey()) {
            RuleService rules = context.ruleService();
            for (RuleView view : rules.listRules()) {
                LogRule rule = view.rule();
                Optional<RuleUnavailable> unavailable = rules.unavailable(rule.actionName());
                if (unavailable.isPresent()) {
                    findings.add(new DoctorFinding("rules.not-applied", Severity.WARNING, rule.id(),
                            "rule " + rule.id() + " (" + rule.actionName() + " on " + rule.loggerName()
                                    + ") is in place but does nothing in this context.",
                            rules.framework() + ": " + unavailable.get().reason() + ".",
                            "if no other context needs it, remove it (logctl reset rule " + rule.id()
                                    + ") and raise the logger's level instead.").withContext(context.stableKey()));
                }
            }
            for (RuleService.LeftOut left : rules.leftOutRules()) {
                boolean vendor = left.source().equals(RuleService.LeftOut.VENDOR_DEFAULTS);
                findings.add(new DoctorFinding("rules.not-applied", Severity.WARNING, left.id(),
                        (vendor ? "the vendor defaults rule " : "the saved rule ") + left.id() + " ("
                                + left.action() + " on " + left.loggerName() + ") was left out in this context.",
                        rules.framework() + ": " + left.reason() + ".",
                        vendor ? "nothing to fix here: the rest of the vendor defaults applies, and the rule applies "
                                + "wherever the framework can."
                                : "it stays in the state file and resumes if the application moves to a framework "
                                + "that can apply it.").withContext(context.stableKey()));
            }
        }
        return findings;
    }

    /** Test seam: swaps in an {@link AgentOrderCheck} fed synthetic JVM arguments. */
    void useAgentOrderCheck(AgentOrderCheck check) {
        this.agentOrderCheck = Objects.requireNonNull(check, "check");
    }

    /**
     * doc/specs/vendor-defaults.md "Surfaces": the file is process-wide, so its findings carry no
     * context. Nothing at all when no file was configured.
     */
    private List<DoctorFinding> vendorDefaultsFindings() {
        String path = vendorDefaults.source().orElse(null);
        return switch (vendorDefaults.status()) {
            case NOT_CONFIGURED -> List.of();
            case REJECTED -> List.of(new DoctorFinding("vendor-defaults.file", Severity.WARNING, path,
                    "the vendor defaults file was rejected -- none of its settings apply.",
                    String.join("\n", vendorDefaults.errors()),
                    "correct the file and restart the application."));
            case LOADED -> {
                List<DoctorFinding> findings = new ArrayList<>();
                findings.add(new DoctorFinding("vendor-defaults.file", Severity.OK, path,
                        "vendor defaults loaded (" + vendorDefaults.summary() + ").", null, null));
                if (vendorDefaults.writable()) {
                    findings.add(new DoctorFinding("vendor-defaults.writable", Severity.WARNING, path,
                            "the vendor defaults file, or its directory, is writable by the account this JVM runs "
                                    + "as.",
                            "anyone who can run code as that account can change the baseline logging "
                                    + "configuration.",
                            "make the file and its directory read-only for this account."));
                }
                yield List.copyOf(findings);
            }
        };
    }

    /**
     * {@code logctl top} across every registered context — the {@link
     * #diagnose} counterpart for byte-volume measurement (doc/specs/top.md).
     * Every context's rows are merged, each tagged with its context's {@code
     * stableKey}, then re-sorted worst-first and truncated to {@code limit}
     * over the merged set (not per context) so a global top-10 is genuinely
     * the ten worst loggers, not the worst ten-per-context.
     *
     * <p>{@code measurementStartedAt} reports the <em>earliest</em> window
     * among registered contexts. A context installed later than that instant
     * under-reports its own rate for as long as its own window is shorter
     * than the merged one shown — the same "give it time" caveat as any
     * freshly-started measurement, not a defect; doc/specs/top.md's own
     * "On interpretation" section covers the broader limits of this number.
     */
    @Override
    public TopReport topLoggers(int limit) {
        List<LoggerByteCount> merged = new ArrayList<>();
        Instant earliest = null;
        for (ContextControl context : sortedByKey()) {
            String key = context.stableKey();
            TopReport report = context.topService().topLoggers(0); // unlimited -- limit applies after merging
            for (LoggerByteCount row : report.loggers()) {
                merged.add(row.withContext(key));
            }
            Instant started = report.measurementStartedAt();
            if (started != null && (earliest == null || started.isBefore(earliest))) {
                earliest = started;
            }
        }
        merged.sort(Comparator.comparingLong(LoggerByteCount::totalBytes).reversed());
        List<LoggerByteCount> limited = limit > 0 && merged.size() > limit ? merged.subList(0, limit) : merged;
        return new TopReport(List.copyOf(limited), earliest, merged.size());
    }

    /**
     * {@code logctl storms} across every registered context — the {@link
     * #topLoggers} counterpart for storm detection (doc/specs/
     * storm-detection.md). Every context's storms are merged, each tagged
     * with its context's {@code stableKey}, then re-sorted worst-first and
     * truncated to {@code limit} over the merged set (not per context).
     * {@code trackedCount}/{@code ongoingCount}/{@code notRetainedCount} are
     * summed across contexts, pre-truncation. {@code measurementStartedAt}
     * reports the earliest window among registered contexts, same convention
     * as {@link #topLoggers}.
     */
    @Override
    public StormReport activeStorms(int limit) {
        List<Storm> merged = new ArrayList<>();
        Instant earliest = null;
        int trackedCount = 0;
        int ongoingCount = 0;
        int notRetainedCount = 0;
        for (ContextControl context : sortedByKey()) {
            String key = context.stableKey();
            StormReport report = context.stormService().activeStorms(0); // unlimited -- limit applies after merging
            for (Storm storm : report.storms()) {
                merged.add(storm.withContext(key));
            }
            trackedCount += report.trackedCount();
            ongoingCount += report.ongoingCount();
            notRetainedCount += report.notRetainedCount();
            Instant started = report.measurementStartedAt();
            if (started != null && (earliest == null || started.isBefore(earliest))) {
                earliest = started;
            }
        }
        merged.sort(StormDetector.worstFirst());
        List<Storm> limited = limit > 0 && merged.size() > limit ? merged.subList(0, limit) : merged;
        return new StormReport(List.copyOf(limited), trackedCount, ongoingCount, earliest, notRetainedCount);
    }

    /** The agent's one storm-detection switch, for each context's {@link StormService}. */
    public StormDetectionSwitch stormDetectionSwitch() {
        return stormDetectionSwitch;
    }

    @Override
    public StormDetectionSwitch.State stormDetection() {
        return stormDetectionSwitch.state();
    }

    /**
     * One switch covers every context (doc/specs/storm-detection-toggle.md T4), so this sets it
     * once; enabling clears and restarts every context's window through the switch's listeners.
     */
    @Override
    public StormDetectionSwitch.Change setStormDetection(boolean enabled, String reason) {
        return stormDetectionSwitch.set(enabled, reason);
    }

    @Override
    public StormDetectionSwitch.Change setStormDetection(boolean enabled, String reason, PersistenceTier tier,
            Duration forDuration) {
        return stormDetectionSwitch.set(enabled, reason, tier, forDuration);
    }

    /**
     * {@code logctl list rules} across every registered context — the
     * {@link #activeStorms} counterpart for the rule pipeline (doc/specs/
     * rule-pipeline-foundation.md "Command surface"). Every context's rules
     * are tagged with its {@code stableKey} via {@link RuleView} (not
     * {@code LogRule::withContext} — see that type's class doc). No
     * re-sorting/truncation the way {@code topLoggers}/{@code activeStorms}
     * do: there is no "worst first" ordering for rules in this slice.
     */
    @Override
    public List<RuleView> listRules() {
        // doc/specs/rule-multi-context.md M7: a rule is one rule to the user, however many contexts carry it. One
        // row per id, in the order the first context holding it lists it, with the hits of every context added up.
        Map<String, List<RuleView>> byId = new LinkedHashMap<>();
        for (ContextControl context : sortedByKey()) {
            for (RuleView view : context.ruleService().listRules()) {
                byId.computeIfAbsent(view.rule().id(), id -> new ArrayList<>()).add(view);
            }
        }
        List<RuleView> result = new ArrayList<>();
        for (List<RuleView> perContext : byId.values()) {
            String id = perContext.get(0).rule().id();
            List<ContextControl> holding = sortedByKey().stream()
                    .filter(context -> context.ruleService().holds(id))
                    .toList();
            result.add(rollUp(perContext).withNotAppliedIn(notAppliedIn(perContext.get(0).rule().actionName(),
                    holding)));
        }
        return List.copyOf(result);
    }

    /**
     * One row for a rule held by several contexts (doc/specs/rule-multi-context.md M7): the first context's row,
     * by key, with {@code hitCount} the sum and {@code context} always {@link ContextHandle#SYSTEM} -- the rule
     * is system-wide, and the documented field keeps a value (DEVELOPMENT.md: narrowing it would be breaking).
     * The re-stamp goes through the full constructor, not the two-arg one, which would reset the hit count
     * (a code-review finding on the per-context version of this method).
     */
    static RuleView rollUp(List<RuleView> perContext) {
        RuleView first = perContext.get(0);
        long hits = 0;
        for (RuleView view : perContext) {
            hits += view.hitCount();
        }
        return new RuleView(first.rule(), ContextHandle.SYSTEM, hits, first.origin(), first.toNative(),
                first.altered(), first.recipe());
    }

    /**
     * {@code reset rule <id>} across every registered context -- doc/specs/rule-multi-context.md M8. A rule is in
     * every context under one id, so it is removed from all of them, and the answer is the one rolled-up rule (hits
     * added up). A vendor defaults rule ({@code vendor:<name>}) always lived in every context and is reset the
     * same way.
     *
     * <p>A {@code STICKY} rule refused without {@code --include-sticky} is refused by every holder alike (they
     * share one tier), so nothing is removed anywhere and the refusal is thrown. A context that does not hold the
     * id is a no-op.
     */
    @Override
    public Optional<RuleView> resetRule(String id, boolean includeSticky, boolean toNative) {
        synchronized (ruleLock) { // with a context registering: it must not adopt a rule this just removed
            return resetRuleLocked(id, includeSticky, toNative);
        }
    }

    private Optional<RuleView> resetRuleLocked(String id, boolean includeSticky, boolean toNative) {
        boolean vendorId = id.startsWith(VendorDefaults.RULE_ID_PREFIX);
        List<ContextControl> ordered = new ArrayList<>(sortedByKey());
        if (!vendorId && !includeSticky) {
            // A STICKY holder refuses before any context removes anything (M8: if one refuses, none is removed).
            // This ordering is the whole guarantee: on this path RuleService.resetRule throws
            // IllegalArgumentException only for that sticky refusal, so a refusal always comes before a removal.
            Comparator<ContextControl> stickyHoldersFirst =
                    Comparator.comparing((ContextControl context) -> !holdsStickyCopy(context, id));
            ordered.sort(stickyHoldersFirst);
        }
        Set<String> audited = new HashSet<>();
        List<RuleView> removed = new ArrayList<>();
        IllegalArgumentException refusal = null;
        for (ContextControl context : ordered) {
            try {
                context.ruleService().resetRule(id, includeSticky, toNative, audited).ifPresent(removed::add);
            } catch (IllegalArgumentException e) {
                if (!vendorId) {
                    throw e; // nothing has been removed yet: the refusing holder went first
                }
                if (refusal == null) {
                    refusal = e;
                }
            }
        }
        if (!removed.isEmpty()) {
            return Optional.of(rollUp(removed));
        }
        if (refusal != null) {
            throw refusal;
        }
        return Optional.empty();
    }

    @Override
    public RuleResetOutcome resetAllRules(boolean includeSticky, boolean toNative) {
        synchronized (ruleLock) {
            return resetAllRulesLocked(includeSticky, toNative);
        }
    }

    private RuleResetOutcome resetAllRulesLocked(boolean includeSticky, boolean toNative) {
        // One id once, however many contexts held the rule (doc/specs/rule-multi-context.md M7).
        Set<String> audited = new HashSet<>();
        Set<String> removed = new LinkedHashSet<>();
        Set<String> skippedSticky = new LinkedHashSet<>();
        Set<String> vendorReset = new LinkedHashSet<>();
        for (ContextControl context : sortedByKey()) {
            RuleResetOutcome outcome = context.ruleService().resetAllRules(includeSticky, toNative, audited);
            removed.addAll(outcome.removedIds());
            skippedSticky.addAll(outcome.skippedStickyIds());
            vendorReset.addAll(outcome.vendorResetIds());
        }
        return new RuleResetOutcome(List.copyOf(removed), List.copyOf(skippedSticky), List.copyOf(vendorReset));
    }

    @Override
    public RuleResetOutcome resetRulesForLogger(String loggerName, boolean includeSticky, boolean toNative) {
        synchronized (ruleLock) {
            return resetRulesForLoggerLocked(loggerName, includeSticky, toNative);
        }
    }

    private RuleResetOutcome resetRulesForLoggerLocked(String loggerName, boolean includeSticky, boolean toNative) {
        Set<String> audited = new HashSet<>();
        Set<String> removed = new LinkedHashSet<>();
        Set<String> skippedSticky = new LinkedHashSet<>();
        Set<String> vendorReset = new LinkedHashSet<>();
        for (ContextControl context : sortedByKey()) {
            RuleResetOutcome outcome =
                    context.ruleService().resetRulesForLogger(loggerName, includeSticky, toNative, audited);
            removed.addAll(outcome.removedIds());
            skippedSticky.addAll(outcome.skippedStickyIds());
            vendorReset.addAll(outcome.vendorResetIds());
        }
        return new RuleResetOutcome(List.copyOf(removed), List.copyOf(skippedSticky), List.copyOf(vendorReset));
    }

    /**
     * {@code logctl alter rule <id>} across the registered contexts -- doc/specs/alter-rule.md. Every context
     * that holds the id gets the same patch (doc/specs/rule-multi-context.md M8): an operator rule is in every
     * context under one id, and a vendor rule always was. A validation error from the first context stops the call
     * before any context changes. The answer is one rolled-up rule, as {@link #listRules} shows it.
     */
    @Override
    public Optional<RuleAlteration> alterRule(String id, RuleChange change, PersistenceTier tier,
            Duration expiresIn) {
        synchronized (ruleLock) { // with a context registering: it must not adopt the pre-alter definition
            return alterRuleLocked(id, change, tier, expiresIn);
        }
    }

    private Optional<RuleAlteration> alterRuleLocked(String id, RuleChange change, PersistenceTier tier,
            Duration expiresIn) {
        List<ContextControl> holders = sortedByKey().stream()
                .filter(context -> context.ruleService().holds(id))
                .toList();
        if (holders.isEmpty()) {
            return Optional.empty();
        }
        Set<String> audited = new HashSet<>();
        List<RuleView> before = new ArrayList<>();
        List<RuleView> after = new ArrayList<>();
        boolean changed = false;
        for (ContextControl context : holders) {
            Optional<RuleAlteration> result = context.ruleService().alterRule(id, change, tier, expiresIn, audited);
            if (result.isPresent()) {
                before.add(result.get().before());
                after.add(result.get().after());
                changed |= result.get().changed();
            }
        }
        if (before.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new RuleAlteration(rollUp(before), rollUp(after), changed));
    }

    /**
     * {@code logctl add rule drop} -- doc/specs/drop-rule.md "Command surface". The rule goes to every
     * registered context under one id (doc/specs/rule-multi-context.md, M1 and M3): the first context by
     * key runs the capability and name checks, writes the state row and the audit record; the others
     * adopt the same rule. If adopting fails somewhere, every context that had it takes it back (M6).
     *
     * @throws IllegalStateException if no context is registered
     */
    @Override
    public RuleView addRuleDrop(String loggerName, CompiledMatchers matchers, RuleAttachOptions options,
            SampleFullPolicy sampleFull) {
        BiFunction<RuleService, String, RuleView> attachDropInFirstContext = (first, id) ->
                first.addRuleDrop(loggerName, matchers, options, sampleFull, id);
        return attachInEveryContext("drop", loggerName, attachDropInFirstContext);
    }

    /**
     * {@code logctl add rule trim} -- doc/specs/trim-rule.md "Command surface". One rule in every context,
     * as {@link #addRuleDrop}.
     *
     * @throws IllegalStateException if no context is registered
     */
    @Override
    public RuleView addRuleTrim(String loggerName, CompiledMatchers matchers, RuleAttachOptions options, int frames,
            boolean collapseCauses) {
        BiFunction<RuleService, String, RuleView> attachTrimInFirstContext = (first, id) ->
                first.addRuleTrim(loggerName, matchers, options, frames, collapseCauses, id);
        return attachInEveryContext("trim", loggerName, attachTrimInFirstContext);
    }

    /**
     * A fleet's {@code drop} rule on a managed node (doc/specs/hub.md "Settings on a managed node"): as {@link
     * #addRuleDrop}, but under the hub's id for it, so the node and the hub name the rule alike. An id this engine
     * mints ({@code r<n>}, {@code vendor:…}) or one a rule in place already has is refused with {@link
     * IllegalArgumentException}.
     */
    public RuleView addRuleDropWithId(String id, String loggerName, CompiledMatchers matchers,
            RuleAttachOptions options, SampleFullPolicy sampleFull) {
        BiFunction<RuleService, String, RuleView> attachDropInFirstContext = (first, ruleId) ->
                first.addRuleDrop(loggerName, matchers, options, sampleFull, ruleId);
        return attachInEveryContext("drop", loggerName, attachDropInFirstContext, id);
    }

    /** As {@link #addRuleDropWithId}, for a {@code trim} rule. */
    public RuleView addRuleTrimWithId(String id, String loggerName, CompiledMatchers matchers,
            RuleAttachOptions options, int frames, boolean collapseCauses) {
        BiFunction<RuleService, String, RuleView> attachTrimInFirstContext = (first, ruleId) ->
                first.addRuleTrim(loggerName, matchers, options, frames, collapseCauses, ruleId);
        return attachInEveryContext("trim", loggerName, attachTrimInFirstContext, id);
    }

    private void requireForeignId(String id) {
        if (id == null || id.isEmpty() || id.matches("r[0-9]+") || id.startsWith(VendorDefaults.RULE_ID_PREFIX)) {
            throw new IllegalArgumentException("'" + id + "' is not an id a fleet rule can have");
        }
        for (ContextControl context : sortedByKey()) {
            if (context.ruleService().holds(id)) {
                throw new IllegalArgumentException("a rule with id '" + id + "' is already in place");
            }
        }
    }

    /**
     * The one fan-out sequence of every {@code add rule} verb (doc/specs/rule-multi-context.md): under the rule lock,
     * mint the id, let the first context run the checks and write the row (a refusal hands the id back), then adopt
     * the rule in the others. {@code attachInFirstContext} is the verb-specific part.
     */
    private RuleView attachInEveryContext(String action, String loggerName,
            BiFunction<RuleService, String, RuleView> attachInFirstContext) {
        return attachInEveryContext(action, loggerName, attachInFirstContext, null);
    }

    /**
     * As above, with {@code fixedId} as the rule's id instead of a minted one, when it isn't {@code null}. A rule no
     * context's framework can apply is refused before an id is minted (doc/specs/rules-need-support.md R2); one
     * that only some can apply is attached everywhere as usual, and the answer names the others (R3).
     */
    private RuleView attachInEveryContext(String action, String loggerName,
            BiFunction<RuleService, String, RuleView> attachInFirstContext, String fixedId) {
        synchronized (ruleLock) {
            if (fixedId != null) {
                requireForeignId(fixedId); // under the rule lock, so two attaches can't both pass it
            }
            List<ContextControl> contexts = contextsForNewRule();
            Optional<String> refusal = refusal(action, loggerName, contexts);
            if (refusal.isPresent()) {
                throw new IllegalArgumentException(refusal.get());
            }
            String id = fixedId != null ? fixedId : mintRuleId(contexts);
            RuleView first;
            try {
                first = attachInFirstContext.apply(contexts.get(0).ruleService(), id);
            } catch (RuntimeException refused) {
                if (fixedId == null) {
                    releaseRuleId(id); // the checks failed: the number was never used
                }
                throw refused;
            }
            return adoptEverywhere(first, contexts).withContext(ContextHandle.SYSTEM)
                    .withNotAppliedIn(notAppliedIn(action, contexts));
        }
    }

    /**
     * {@code add rule}'s refusal when no context's framework applies {@code action} -- doc/specs/rules-need-support.md
     * R2 -- or empty when at least one does. Also asked by a recipe's pre-check (R8).
     */
    @Override
    public Optional<String> ruleRefusal(String action, String loggerName) {
        List<ContextControl> contexts = sortedByKey();
        return contexts.isEmpty() ? Optional.empty() : refusal(action, loggerName, contexts);
    }

    private static Optional<String> refusal(String action, String loggerName, List<ContextControl> contexts) {
        Map<String, RuleUnavailable> byFramework = new LinkedHashMap<>();
        for (ContextControl context : contexts) {
            Optional<RuleUnavailable> unavailable = context.ruleService().unavailable(action);
            if (unavailable.isEmpty()) {
                return Optional.empty();
            }
            byFramework.putIfAbsent(context.ruleService().framework(), unavailable.get());
        }
        StringJoiner why = new StringJoiner("; ");
        Set<String> fixes = new LinkedHashSet<>();
        for (Map.Entry<String, RuleUnavailable> entry : byFramework.entrySet()) {
            why.add(entry.getKey() + " can't apply a " + action + " rule: " + entry.getValue().reason());
            fixes.add(entry.getValue().fix() != null ? entry.getValue().fix()
                    : "raise the logger's level instead (logctl set logger " + loggerName + " <level>)");
        }
        StringJoiner fix = new StringJoiner("; or ");
        fixes.forEach(fix::add);
        return Optional.of(capitalized(why.toString()) + ". " + capitalized(fix.toString()) + ".");
    }

    private static String capitalized(String text) {
        return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    /** The contexts of {@code contexts} whose framework doesn't apply {@code action} (R3). */
    private static List<NotApplied> notAppliedIn(String action, List<ContextControl> contexts) {
        List<NotApplied> result = new ArrayList<>();
        for (ContextControl context : contexts) {
            Optional<RuleUnavailable> unavailable = context.ruleService().unavailable(action);
            if (unavailable.isPresent()) {
                result.add(new NotApplied(context.stableKey(), context.ruleService().framework(),
                        unavailable.get().reason()));
            }
        }
        return result;
    }

    private static boolean holdsStickyCopy(ContextControl context, String ruleId) {
        return context.ruleService().tierOf(ruleId).filter(tier -> tier == PersistenceTier.STICKY).isPresent();
    }

    private List<ContextControl> contextsForNewRule() {
        List<ContextControl> contexts = sortedByKey();
        if (contexts.isEmpty()) {
            throw new IllegalStateException("no logging context registered -- nothing to attach a rule to");
        }
        return contexts;
    }

    /**
     * The next operator rule id, one sequence for the JVM (doc/specs/rule-multi-context.md M3). Starts past
     * every number any context has resumed or minted, so a rule resumed from the state file is never reissued.
     */
    private synchronized String mintRuleId(List<ContextControl> contexts) {
        long next = nextRuleNumber;
        for (ContextControl context : contexts) {
            next = Math.max(next, context.ruleService().nextIdNumber());
        }
        nextRuleNumber = next + 1;
        return "r" + next;
    }

    /** Hands back the number {@link #mintRuleId} just issued when the first context refused the rule, if no later one was issued. */
    private synchronized void releaseRuleId(String id) {
        long number = Long.parseLong(id.substring(1));
        if (nextRuleNumber == number + 1) {
            nextRuleNumber = number;
        }
    }

    /**
     * Copies the rule the first context just attached into every other context. A failure takes the rule
     * back out of every context that already holds it, so a rule is never half in place (M6).
     */
    private RuleView adoptEverywhere(RuleView leader, List<ContextControl> contexts) {
        LogRule model = leader.rule();
        List<ContextControl> holding = new ArrayList<>();
        holding.add(contexts.get(0));
        try {
            for (ContextControl context : contexts.subList(1, contexts.size())) {
                context.ruleService().adopt(model, leader.recipe());
                holding.add(context);
            }
        } catch (RuntimeException failure) {
            String reason = "rolled back: could not attach in every context (" + failure + ")";
            for (ContextControl context : holding) {
                try {
                    context.ruleService().rollBack(model.id(), reason);
                } catch (RuntimeException ignored) {
                    Diagnostics.warn("could not roll back rule " + model.id() + " in context '"
                            + context.stableKey() + "': " + ignored);
                }
            }
            throw failure;
        }
        return leader;
    }

    /**
     * The drop summary's scheduling entry point -- doc/specs/quieter-output.md Q4: called from the
     * sweep tick that already drives expiry, it writes one line for every context's drop rules once
     * per interval, the first one interval after this control was created (so none during startup).
     * A misbehaving context must not stop its siblings from being counted.
     */
    public synchronized void reportDueDropSummaries(Instant now) {
        if (now.isBefore(nextDropSummaryAt)) {
            return;
        }
        nextDropSummaryAt = now.plus(dropSummaryInterval);
        List<RuleService.DropCount> counts = new ArrayList<>();
        for (ContextControl context : sortedByKey()) {
            try {
                counts.addAll(context.ruleService().takeDropCounts());
            } catch (RuntimeException e) {
                Diagnostics.warn("failed to collect drop counts for context '" + context.handle().stableKey()
                        + "', continuing: " + e);
            }
        }
        String line = DropSummary.line(counts, dropSummaryInterval);
        if (line == null) {
            return;
        }
        try {
            dropSummarySink.accept(line);
        } catch (RuntimeException e) {
            Diagnostics.warn(line); // the platform logger failed: never lose the summary (§9.6)
        }
    }

    /**
     * Where the drop summary is written -- doc/specs/quieter-output.md Q5: WildFly passes its
     * platform logger ({@code org.logaperture.drop}); by default it is a {@code Diagnostics} warning,
     * visible at the default level.
     */
    public void setDropSummarySink(Consumer<String> sink) {
        this.dropSummarySink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * {@code logctl env} — doc/specs/environment-report.md. Agent/JVM/OS
     * facts and the detected container are process-wide, computed here
     * directly; the logging backend is the one fact that can, in principle,
     * differ per context (§15.4), so this takes the first non-empty {@link
     * BackendInfo} among registered contexts (in {@code stableKey} order,
     * for determinism) rather than requiring every context to agree — no
     * implemented container actually produces more than one distinct
     * backend today (doc/specs/environment-report.md "Explicitly out of
     * scope"). Zero registered contexts is not an error, unlike a mutation:
     * the report still carries every process-wide fact, just no backend.
     */
    @Override
    public EnvironmentReport environmentReport() {
        BackendInfo backend = BackendInfo.EMPTY;
        for (ContextControl context : sortedByKey()) {
            try {
                BackendInfo candidate = context.environmentReportService().backendInfo();
                if (candidate.name() != null) {
                    backend = candidate;
                    break;
                }
            } catch (RuntimeException e) {
                // A misbehaving adapter must not fail the whole report -- doc/specs/
                // environment-report.md "Failure handling": an unresolved fact is left
                // out, never a command failure. Same per-context isolation as
                // setHandlerLevel/setHandlerAuto's own broadcast loops.
                Diagnostics.warn("backendInfo() failed in context '"
                        + context.stableKey() + "', treating its backend as unresolved: " + e);
            }
        }
        return new EnvironmentReport(
                agentVersion(),
                System.getProperty("java.version"),
                System.getProperty("java.vendor"),
                System.getProperty("os.name"),
                System.getProperty("os.version"),
                System.getProperty("os.arch"),
                backend.name(),
                backend.version(),
                containerName,
                resolveContainerVersion(),
                System.getProperty(DIAGNOSTICS_LEVEL_PROPERTY),
                stateFilePath,
                vendorDefaults.source().orElse(null),
                vendorDefaultsStatusLine(),
                System.getProperty(DELIVERY_PROPERTY),
                instance == null ? null : instance.name(),
                instance == null ? null : instance.source(),
                instance == null ? null : instance.id());
    }

    /**
     * {@link VendorDefaults#statusLine()}, plus how many of its entries are reset to native
     * (doc/specs/reset-to-native.md "Surfaces") -- counted in the first context, since resets
     * broadcast to every context.
     */
    private String vendorDefaultsStatusLine() {
        String line = vendorDefaults.statusLine();
        List<ContextControl> contexts = sortedByKey();
        if (contexts.isEmpty()) {
            return line;
        }
        ContextControl first = contexts.get(0);
        int resetToNative = first.service().resetToNativeCount() + first.handlerService().resetToNativeCount();
        return resetToNative == 0 ? line : line + ", " + resetToNative + " reset to native";
    }

    /** {@link #containerVersion}'s supplier is third-party code (a {@code ContainerIntegration}'s own); a throw there must degrade the same as a throwing adapter, never fail the whole report. */
    private String resolveContainerVersion() {
        try {
            return containerVersion.get().orElse(null);
        } catch (RuntimeException e) {
            Diagnostics.warn("the container version supplier failed, treating it as unresolved: " + e);
            return null;
        }
    }

    /**
     * {@code logctl export vendor-defaults} -- doc/specs/vendor-defaults-export.md. Reads the
     * first context in stable-key order (X8), the same scope {@code add rule} uses; logger and
     * handler overrides are broadcast, so every context holds the same ones anyway.
     */
    @Override
    public String exportVendorDefaults() {
        List<ContextControl> contexts = sortedByKey();
        if (contexts.isEmpty()) {
            throw new IllegalStateException("no logging context is registered yet");
        }
        return VendorDefaultsExporter.export(contexts.get(0), vendorDefaults, agentVersion(), Instant.now(),
                stormDetectionSwitch.current());
    }

    /**
     * Same manifest resolution {@code AgentBootstrap.agentVersion()} uses,
     * read from this class's own package instead — {@code core} must never
     * depend on {@code agent} (§4.6), but both modules are stamped with the
     * same {@code Implementation-Version} from one Maven reactor build
     * (§11.1's "one version number, released together"), so this resolves
     * to the same string.
     */
    private static String agentVersion() {
        String version = AggregateLevelControl.class.getPackage().getImplementationVersion();
        return version != null ? version : "dev"; // null when run from classes dir, e.g. a unit test
    }

    @Override
    public SetLevelResult setLogger(String loggerName, Level level, SetLevelOptions options) {
        List<ContextControl> contexts = sortedByKey();
        if (contexts.isEmpty()) {
            throw new IllegalStateException("no logging context is registered yet");
        }
        SetLevelOptions opts = options == null ? SetLevelOptions.defaults() : options;
        boolean isPattern = NameFilter.isPattern(loggerName);

        // An unconfirmed pattern throws from the very first context checked
        // below otherwise, so its ConfirmationRequiredException would carry
        // only that one context's matches (a code-review finding) -- every
        // context is unconfirmed alike here, so gather each one's matches
        // first and throw a single exception naming the union across the
        // whole aggregate, the real blast radius a caller decides against.
        if (isPattern && !opts.confirmed()) {
            List<String> allMatches = new ArrayList<>();
            for (ContextControl context : contexts) {
                try {
                    context.service().checkSetLevelPermitted(loggerName, level, opts);
                } catch (ConfirmationRequiredException e) {
                    allMatches.addAll(e.matches());
                }
            }
            throw new ConfirmationRequiredException(loggerName, allMatches);
        }

        // Broadcast, "all pass or all fail" (doc/specs/wildfly-support.md):
        // pre-check the capability in *every* context before mutating any,
        // because raise-vs-lower is judged against each context's own current
        // effective level and so can differ per context under a non-trivial
        // policy. A mid-broadcast adapter fault can still leave earlier
        // contexts changed; the verification sweep (Slice 3) reconciles that.
        //
        // Each context's resolved match list is kept, not discarded, and
        // threaded into the apply loop below via setLogger's resolved-match
        // overload -- a code-review finding: resolving a pattern's matches
        // is a full scan of the context's known loggers plus overrides, and
        // the apply loop used to pay for that scan a second time immediately
        // after this pre-flight had already computed the identical answer.
        Map<String, List<String>> resolvedMatchesByContext = new LinkedHashMap<>();
        for (ContextControl context : contexts) {
            resolvedMatchesByContext.put(context.stableKey(),
                    context.service().checkSetLevelPermittedAndResolve(loggerName, level, opts));
        }
        // For a pattern target, every context's current matches, concatenated
        // -- the only shape that makes sense once a single call can produce
        // several overrides in the first place. For an exact-name target,
        // one representative override (preferring SYSTEM), same as every
        // other broadcast operation here -- every context's own
        // LevelControlService still independently creates and persists its
        // own override underneath, this is only what's reported back
        // (doc/specs/pattern-level-targeting.md: "overrides has exactly one
        // entry for an exact-name target").
        List<LevelOverride> allOverrides = new ArrayList<>();
        LevelOverride fromSystem = null;
        LevelOverride fromAny = null;
        // Union of blocking handlers across every context, deduplicated by
        // ref -- a handler named e.g. CONSOLE in more than one context is
        // still just "CONSOLE" to the operator reading the warning.
        Map<HandlerRef, HandlerFloor> blockingByRef = new LinkedHashMap<>();
        // doc/specs/set-logger-force.md: each context forces its own descendants; the caller sees
        // each forced logger, and each one that didn't follow, once by name.
        Map<String, LevelOverride> forcedByName = new LinkedHashMap<>();
        Map<String, DescendantLevel> descendantsByName = new LinkedHashMap<>();
        Map<String, org.logaperture.api.LevelFloor> belowFloorByName = new LinkedHashMap<>();
        // doc/specs/default-handlers-follow.md: each context's default handlers follow on their own; a
        // handler named alike in several is reported once, as the warning does.
        Map<HandlerRef, FollowedHandler> followingByRef = new LinkedHashMap<>();
        String followDenied = null;
        for (ContextControl context : contexts) {
            SetLevelResult result = context.service().setLogger(
                    loggerName, level, opts, resolvedMatchesByContext.get(context.stableKey()));
            for (FollowedHandler followed : result.following()) {
                followingByRef.putIfAbsent(followed.handlerRef(), followed);
            }
            if (followDenied == null) {
                followDenied = result.followDenied();
            }
            for (DescendantLevel descendant : result.descendants()) {
                descendantsByName.putIfAbsent(descendant.loggerName(), descendant);
            }
            for (org.logaperture.api.LevelFloor notice : result.belowFloor()) {
                belowFloorByName.putIfAbsent(notice.loggerName(), notice);
            }
            if (isPattern) {
                allOverrides.addAll(result.overrides());
            } else if (!result.overrides().isEmpty()) {
                for (LevelOverride forced : result.overrides().subList(1, result.overrides().size())) {
                    forcedByName.putIfAbsent(forced.loggerName(), forced);
                }
                LevelOverride override = result.overrides().get(0);
                fromAny = override;
                if (ContextHandle.SYSTEM.equals(context.stableKey())) {
                    fromSystem = override;
                }
            }
            for (HandlerFloor floor : result.blockingHandlers()) {
                // Keep the stricter reading for a ref shared across
                // contexts, not merely the first seen -- same fix as
                // LevelControlService.setLogger's own merge, and for the
                // same reason: WildFly's collapsed ALL_HANDLERS ref can
                // legitimately report different levels from different
                // contexts (code-review finding).
                blockingByRef.merge(floor.handlerRef(), floor, LevelControlService::stricterFloor);
            }
        }
        List<LevelOverride> reportedOverrides = new ArrayList<>();
        if (isPattern) {
            reportedOverrides.addAll(allOverrides);
        } else {
            reportedOverrides.add(fromSystem != null ? fromSystem : fromAny);
            reportedOverrides.addAll(forcedByName.values()); // the target first, then what it forced
        }
        return new SetLevelResult(reportedOverrides, List.copyOf(blockingByRef.values()),
                List.copyOf(descendantsByName.values()), List.copyOf(followingByRef.values()), followDenied,
                List.copyOf(belowFloorByName.values()));
    }

    @Override
    public ResetOutcome resetLogger(String target, boolean includeSticky) {
        return resetLogger(target, includeSticky, false);
    }

    /** doc/specs/reset-to-native.md -- broadcast like every reset. */
    @Override
    public ResetOutcome resetLogger(String target, boolean includeSticky, boolean toNative) {
        // A dedup by name, not a concatenation: two contexts sharing a
        // logger (or matched by the same pattern) each report reverting it
        // independently, and the caller-facing list should name it once,
        // same reasoning as setLogger's one-override-per-logger fix above.
        // No "all pass or all fail" pre-flight for the sticky refusal
        // (Decision #1's IllegalArgumentException) -- same accepted
        // residual-effect convention this broadcast already has for a
        // capability denial part-way through (see the class doc's "a
        // mid-broadcast adapter fault can still leave earlier contexts
        // changed").
        Set<String> reverted = new LinkedHashSet<>();
        Set<String> skippedSticky = new LinkedHashSet<>();
        for (ContextControl context : sortedByKey()) {
            ResetOutcome outcome = context.service().resetLogger(target, includeSticky, toNative);
            reverted.addAll(outcome.revertedLoggerNames());
            skippedSticky.addAll(outcome.skippedStickyLoggerNames());
        }
        return new ResetOutcome(List.copyOf(reverted), List.copyOf(skippedSticky));
    }

    @Override
    public ResetOutcome resetAllLoggers(boolean includeSticky) {
        return resetAllLoggers(includeSticky, false);
    }

    @Override
    public ResetOutcome resetAllLoggers(boolean includeSticky, boolean toNative) {
        Set<String> reverted = new LinkedHashSet<>();
        Set<String> skippedSticky = new LinkedHashSet<>();
        for (ContextControl context : sortedByKey()) {
            ResetOutcome outcome = context.service().resetAllLoggers(includeSticky, toNative);
            reverted.addAll(outcome.revertedLoggerNames());
            skippedSticky.addAll(outcome.skippedStickyLoggerNames());
        }
        return new ResetOutcome(List.copyOf(reverted), List.copyOf(skippedSticky));
    }

    /**
     * Broadcasts {@code setHandlerLevel} across every registered context —
     * the {@link #setLogger} counterpart for handlers (doc/specs/
     * handler-floor-control.md "Multi-context (WildFly)"). Same "all pass or
     * all fail" capability pre-check; unlike {@code setLogger}, a per-context
     * adapter fault here is caught and skipped rather than left for a later
     * sweep to reconcile (doc/specs/handler-floor-control.md "Failure
     * handling") -- there is no handler verification sweep in this slice.
     */
    @Override
    public Optional<HandlerLevelOverride> setHandlerLevel(HandlerRef ref, Level level, SetHandlerLevelOptions options) {
        List<ContextControl> contexts = sortedByKey();
        if (contexts.isEmpty()) {
            throw new IllegalStateException("no logging context is registered yet");
        }
        for (ContextControl context : contexts) {
            // Every context first: a token is unknown everywhere, whichever context judges a capability first.
            context.handlerService().refuseUnstableRef(ref);
        }
        for (ContextControl context : contexts) {
            context.handlerService().checkSetHandlerLevelPermitted(ref, level, options);
        }
        HandlerLevelOverride fromSystem = null;
        HandlerLevelOverride fromAny = null;
        int succeeded = 0;
        for (ContextControl context : contexts) {
            try {
                Optional<HandlerLevelOverride> applied = context.handlerService().setHandlerLevel(ref, level, options);
                succeeded++;
                if (applied.isPresent()) {
                    fromAny = applied.get();
                    if (ContextHandle.SYSTEM.equals(context.stableKey())) {
                        fromSystem = applied.get();
                    }
                }
            } catch (RuntimeException e) {
                Diagnostics.warn("setHandlerLevel(" + ref + ") failed in context '"
                        + context.stableKey() + "', that context is unchanged: " + e);
            }
        }
        if (succeeded == 0) {
            throw new IllegalStateException("setHandlerLevel(" + ref + ") failed in every context");
        }
        // Every context succeeding as a no-op (no handler levels anywhere,
        // e.g. Logback) is not a failure -- doc/specs/handler-floor-control.md
        // "Logback / none".
        return Optional.ofNullable(fromSystem != null ? fromSystem : fromAny);
    }

    /**
     * {@code squelchedByRaise}'s multi-context broadcast (doc/specs/
     * handler-floor-control.md "Squelch warning", issue #16) -- read-only, no
     * capability pre-check needed (nothing is mutated). Same representative-answer
     * preference {@link #setHandlerLevel}/{@link #setHandlerAuto} already use: the
     * {@code system} context's answer when it has one, else the first non-empty
     * answer from any context, since {@code ref}'s pre-raise level (and therefore
     * what counts as newly squelched) can genuinely differ per context.
     */
    @Override
    public List<SquelchedLogger> squelchedByRaise(HandlerRef ref, Level newLevel) {
        List<SquelchedLogger> fromSystem = null;
        List<SquelchedLogger> fromAny = null;
        for (ContextControl context : sortedByKey()) {
            List<SquelchedLogger> squelched = context.handlerService().squelchedByRaise(ref, newLevel);
            if (!squelched.isEmpty()) {
                if (fromAny == null) {
                    fromAny = squelched;
                }
                if (ContextHandle.SYSTEM.equals(context.stableKey())) {
                    fromSystem = squelched;
                }
            }
        }
        return fromSystem != null ? fromSystem : (fromAny != null ? fromAny : List.of());
    }

    /**
     * Broadcasts {@code setHandlerAuto} across every registered context —
     * the {@link #setHandlerLevel} counterpart for {@code AUTO} (doc/specs/
     * handler-floor-control.md "AUTO handler level", issue #20). Same "all
     * pass or all fail" capability pre-check and per-context fault isolation
     * as {@link #setHandlerLevel}.
     */
    @Override
    public Optional<HandlerLevelOverride> setHandlerAuto(HandlerRef ref, SetHandlerLevelOptions options) {
        List<ContextControl> contexts = sortedByKey();
        if (contexts.isEmpty()) {
            throw new IllegalStateException("no logging context is registered yet");
        }
        for (ContextControl context : contexts) {
            // Every context first: a token is unknown everywhere, whichever context judges a capability first.
            context.handlerService().refuseUnstableRef(ref);
        }
        for (ContextControl context : contexts) {
            context.handlerService().checkSetHandlerAutoPermitted(options);
        }
        HandlerLevelOverride fromSystem = null;
        HandlerLevelOverride fromAny = null;
        int succeeded = 0;
        for (ContextControl context : contexts) {
            try {
                Optional<HandlerLevelOverride> applied = context.handlerService().setHandlerAuto(ref, options);
                succeeded++;
                if (applied.isPresent()) {
                    fromAny = applied.get();
                    if (ContextHandle.SYSTEM.equals(context.stableKey())) {
                        fromSystem = applied.get();
                    }
                }
            } catch (RuntimeException e) {
                Diagnostics.warn("setHandlerAuto(" + ref + ") failed in context '"
                        + context.stableKey() + "', that context is unchanged: " + e);
            }
        }
        if (succeeded == 0) {
            throw new IllegalStateException("setHandlerAuto(" + ref + ") failed in every context");
        }
        return Optional.ofNullable(fromSystem != null ? fromSystem : fromAny);
    }

    @Override
    public HandlerResetOutcome resetHandler(HandlerRef ref, boolean includeSticky) {
        return resetHandler(ref, includeSticky, false);
    }

    @Override
    public HandlerResetOutcome resetHandler(HandlerRef ref, boolean includeSticky, boolean toNative) {
        // Same "no pre-flight for the sticky refusal" convention as
        // resetLogger above.
        Set<HandlerRef> reverted = new LinkedHashSet<>();
        Set<HandlerRef> skippedSticky = new LinkedHashSet<>();
        for (ContextControl context : sortedByKey()) {
            HandlerResetOutcome outcome = context.handlerService().resetHandler(ref, includeSticky, toNative);
            reverted.addAll(outcome.revertedHandlerRefs());
            skippedSticky.addAll(outcome.skippedStickyHandlerRefs());
        }
        return new HandlerResetOutcome(List.copyOf(reverted), List.copyOf(skippedSticky));
    }

    @Override
    public HandlerResetOutcome resetAllHandlers(boolean includeSticky) {
        return resetAllHandlers(includeSticky, false);
    }

    @Override
    public HandlerResetOutcome resetAllHandlers(boolean includeSticky, boolean toNative) {
        Set<HandlerRef> reverted = new LinkedHashSet<>();
        Set<HandlerRef> skippedSticky = new LinkedHashSet<>();
        for (ContextControl context : sortedByKey()) {
            HandlerResetOutcome outcome = context.handlerService().resetAllHandlers(includeSticky, toNative);
            reverted.addAll(outcome.revertedHandlerRefs());
            skippedSticky.addAll(outcome.skippedStickyHandlerRefs());
        }
        return new HandlerResetOutcome(List.copyOf(reverted), List.copyOf(skippedSticky));
    }

    /**
     * Every handler override active anywhere in this aggregate — the {@link
     * #listLoggers} counterpart for handlers, feeding {@code logctl status}
     * (doc/specs/handler-floor-control.md "logctl status shows handler
     * overrides too"). Unioned by ref rather than tagged per context, same
     * as {@link #setLogger}'s blocking-handler union: a handler named e.g.
     * CONSOLE in more than one context is still just "CONSOLE" to the
     * operator reading the list, and {@link HandlerLevelOverride} carries no
     * context of its own to tag rows with in the first place.
     */
    @Override
    public List<HandlerLevelOverride> listHandlerOverrides() {
        Map<HandlerRef, HandlerLevelOverride> byRef = new LinkedHashMap<>();
        for (ContextControl context : sortedByKey()) {
            for (HandlerLevelOverride override : context.handlerService().listHandlerOverrides()) {
                byRef.putIfAbsent(override.handlerRef(), override);
            }
        }
        return List.copyOf(byRef.values());
    }

    /**
     * The addressable handler catalog across every registered context — the
     * {@link #listLoggers} counterpart for handlers (doc/specs/
     * handler-floor-control.md "The handler catalog", issue #15). Every row
     * carries its owning context's {@code stableKey}; unlike {@link
     * #listHandlerOverrides} it is <em>not</em> unioned by ref, since a
     * catalog is per context (a handler named {@code CONSOLE} in two
     * contexts is two real handlers). {@code logctl list handlers} shows the
     * {@code [context]} prefix only when the result spans more than one.
     */
    /**
     * Lets the default handlers follow the active changes to {@code loggers} again, in every context, as {@code set
     * logger} does when it makes them: for a fleet whose handler setting ended or was removed while those loggers are
     * still raised (doc/specs/hub-more-commands.md M5). A logger with no active change is skipped.
     *
     * @return the handlers that follow now, once each by name
     */
    public List<org.logaperture.api.FollowedHandler> followAgain(java.util.Collection<String> loggers) {
        Map<HandlerRef, org.logaperture.api.FollowedHandler> following = new LinkedHashMap<>();
        for (ContextControl context : sortedByKey()) {
            List<LevelOverride> changes = new ArrayList<>();
            for (LevelOverride override : context.service().activeOverrides()) {
                if (loggers.contains(override.loggerName())) {
                    changes.add(override);
                }
            }
            if (!changes.isEmpty()) {
                for (org.logaperture.api.FollowedHandler followed : context.handlerService().follow(changes, true)
                        .following()) {
                    following.putIfAbsent(followed.handlerRef(), followed);
                }
            }
        }
        return List.copyOf(following.values());
    }

    @Override
    public List<HandlerInfo> listHandlers() {
        List<HandlerInfo> rows = new ArrayList<>();
        for (ContextControl context : sortedByKey()) {
            for (HandlerInfo info : context.handlerService().listHandlers()) {
                rows.add(info.withContext(context.stableKey()));
            }
        }
        return List.copyOf(rows);
    }

    /**
     * {@code logctl set default-handler <name>...}'s multi-context
     * broadcast (doc/specs/handler-floor-control.md "Default handler
     * group", issue #28) -- membership is assigned per context ("Multi-
     * context (WildFly)": the same real-handler name can validate in one
     * context and not another), so this applies to every context and
     * tolerates one context's {@code UnknownHandlerException}/capability
     * failure without aborting the rest, same fault isolation {@link
     * #setHandlerLevel} uses. Representative answer: the {@code system}
     * context's result when it has one, else the first context's.
     */
    @Override
    public List<HandlerRef> setDefaultHandlerMembers(List<HandlerRef> names) {
        Function<HandlerLevelControlService, List<HandlerRef>> setMembers =
                service -> service.setDefaultHandlerMembers(names);
        return broadcastDefaultHandlers("setDefaultHandlerMembers", setMembers);
    }

    /**
     * A fleet's default handlers on this JVM (doc/specs/hub-more-commands.md M10): each context gets the names it has,
     * where {@link #setDefaultHandlerMembers} leaves a context that lacks any one of them unchanged. A context that has
     * none of them, or refuses them, keeps its members.
     *
     * @return the contexts left unchanged, by their stable key
     * @throws IllegalStateException if no logging context is registered yet
     */
    public List<String> setDefaultHandlerMembersWhereKnown(List<HandlerRef> names) {
        List<ContextControl> contexts = sortedByKey();
        if (contexts.isEmpty()) {
            throw new IllegalStateException("no logging context is registered yet");
        }
        List<String> unchanged = new ArrayList<>();
        for (ContextControl context : contexts) {
            try {
                java.util.Set<String> here = new java.util.HashSet<>();
                for (HandlerInfo info : context.handlerService().listHandlers()) {
                    here.add(info.ref());
                }
                List<HandlerRef> known = names.stream().filter(name -> here.contains(name.value())).toList();
                if (known.isEmpty()) {
                    unchanged.add(context.stableKey());
                } else {
                    context.handlerService().setDefaultHandlerMembers(known);
                }
            } catch (RuntimeException e) {
                Diagnostics.warn("setDefaultHandlerMembers failed in context '" + context.stableKey()
                        + "', that context is unchanged: " + e);
                unchanged.add(context.stableKey());
            }
        }
        return List.copyOf(unchanged);
    }

    /**
     * {@code logctl reset default-handler [--to-native]}'s broadcast (doc/specs/
     * reset-to-native.md) -- the same per-context fault isolation and representative answer as
     * {@link #setDefaultHandlerMembers}.
     */
    @Override
    public List<HandlerRef> resetDefaultHandlerMembers(boolean toNative) {
        Function<HandlerLevelControlService, List<HandlerRef>> resetMembers =
                service -> service.resetDefaultHandlerMembers(toNative);
        return broadcastDefaultHandlers("resetDefaultHandlerMembers", resetMembers);
    }

    /**
     * Applies a {@code DEFAULT_HANDLERS} membership change to every context, tolerating one
     * context's {@code UnknownHandlerException}/capability failure without aborting the rest
     * (membership is per context: the same real-handler name can validate in one context and
     * not another). Representative answer: the {@code system} context's result when it has one,
     * else the first context's.
     */
    private List<HandlerRef> broadcastDefaultHandlers(String operation,
            Function<HandlerLevelControlService, List<HandlerRef>> change) {
        List<ContextControl> contexts = sortedByKey();
        if (contexts.isEmpty()) {
            throw new IllegalStateException("no logging context is registered yet");
        }
        List<HandlerRef> fromSystem = null;
        List<HandlerRef> fromAny = null;
        int succeeded = 0;
        for (ContextControl context : contexts) {
            try {
                List<HandlerRef> result = change.apply(context.handlerService());
                succeeded++;
                if (fromAny == null) {
                    fromAny = result;
                }
                if (ContextHandle.SYSTEM.equals(context.stableKey())) {
                    fromSystem = result;
                }
            } catch (RuntimeException e) {
                Diagnostics.warn(operation + " failed in context '"
                        + context.stableKey() + "', that context is unchanged: " + e);
            }
        }
        if (succeeded == 0) {
            throw new IllegalStateException(operation + " failed in every context");
        }
        return fromSystem != null ? fromSystem : fromAny;
    }

    /**
     * Runs the expiry sweep across every context — the composition root's
     * single scheduled task drives this instead of one-per-context (§15.5;
     * doc/specs/persistence.md's "the composition root owns <em>when</em>").
     * Covers logger and handler overrides alike, and {@code for <duration>} rules (issue #95).
     */
    public void sweepExpiredOverrides(Instant now) {
        // doc/specs/storm-detection-toggle.md T12: one switch for every context, swept once -- first,
        // and on its own guard, so a context whose sweep keeps failing can't hold a 'for' on forever.
        try {
            stormDetectionSwitch.sweepExpired(now);
        } catch (RuntimeException e) {
            Diagnostics.warn("failed to switch over an expired storm-detection setting", e);
        }
        for (ContextControl context : sortedByKey()) {
            context.service().sweepExpiredOverrides(now);
            context.handlerService().sweepExpiredOverrides(now);
        }
        synchronized (ruleLock) { // with a context registering
            Set<String> expiredRuleAudits = new HashSet<>(); // a rule in every context expires once, audited once
            for (ContextControl context : sortedByKey()) {
                context.ruleService().sweepExpiredRules(now, expiredRuleAudits);
            }
        }
    }

    /**
     * Whether some context still has a vendor-defaults handler that hasn't resolved. A container
     * checks this after installing a context to decide whether to start the quick retry (E5).
     */
    public boolean hasPendingVendorHandlers() {
        for (ContextControl context : sortedByKey()) {
            if (!context.handlerService().pendingVendorHandlers().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Retries the pending vendor handlers of every context -- doc/specs/wildfly-early-handler-names.md
     * E5. Never throws.
     *
     * @return whether some context still has one pending afterwards
     */
    public boolean retryPendingVendorHandlers(Instant now) {
        boolean pending = false;
        for (ContextControl context : sortedByKey()) {
            pending |= context.handlerService().retryPendingVendorHandlers(now);
        }
        return pending;
    }

    /**
     * Runs the verification sweep across every context
     * (doc/specs/wildfly-support.md, §15.5) — re-applies any override a
     * framework reconfiguration has silently overwritten. Driven by the
     * composition root, from its periodic tick and (for WildFly) from a
     * `LogManager` configuration-change event. Covers handler overrides too
     * (doc/specs/handler-floor-control.md "Reconfiguration re-application" —
     * previously a documented gap: loggers had this, handlers didn't).
     *
     * <p>Also re-confirms every context's byte-counting wrap is still in
     * place (doc/specs/top.md "Reconfiguration and lifecycle") — {@code top}
     * has no reconfiguration event of its own to hook, so this periodic tick
     * is the mechanism that re-wraps a handler a framework silently replaced,
     * the same floor level-control overrides already rely on here.
     *
     * <p>Then runs what {@link #afterVerificationSweep} was given.
     *
     * @return total overrides re-applied across all contexts, loggers and handlers alike
     */
    public int verificationSweep(Instant now) {
        int reapplied = 0;
        boolean handlersOpen = handlerInstallAllowed.getAsBoolean();
        for (ContextControl context : sortedByKey()) {
            reapplied += context.service().verifyAndReapply(now);
            reapplied += context.handlerService().verifyAndReapply(now);
            if (handlersOpen && installHandlerLevelSerialized(context)) {
                handlerLevelInstalled = true;
            }
        }
        afterVerificationSweep.run();
        return reapplied;
    }

    private volatile Runnable afterVerificationSweep = () -> { };

    /**
     * What to run at the end of every verification sweep, on its thread, holding no lock: the framework may have set up
     * its handlers since the last one (doc/specs/hub.md "Settings on a managed node", #525). Must not throw.
     */
    public void afterVerificationSweep(Runnable task) {
        this.afterVerificationSweep = java.util.Objects.requireNonNull(task, "task");
    }

    /**
     * Phase 2 of a container's install -- the steps that put a filter or
     * formatter on a handler: trim rendering, top's byte counting, storm
     * detection, the rule pipeline, in that order for every registered
     * context (doc/specs/wildfly-deferred-handler-install.md "Two phases").
     * Held back until the container's {@code handlerInstallAllowed} gate opens;
     * every step is idempotent, so this is safe to call from the container, the
     * sweep and the configuration listener alike.
     *
     * @return {@code true} if the gate was open and phase 2 ran; {@code false} if it was held back
     */
    public boolean installHandlerLevel() {
        if (!handlerInstallAllowed.getAsBoolean()) {
            return false;
        }
        for (ContextControl context : sortedByKey()) {
            if (installHandlerLevelSerialized(context)) {
                handlerLevelInstalled = true;
            }
        }
        return true;
    }

    /** {@code true} once {@link #installHandlerLevel()} has fully succeeded for at least one context. */
    public boolean isHandlerLevelInstalled() {
        return handlerLevelInstalled;
    }

    /**
     * Every step is guarded on its own: this runs from a scheduled tick (and the
     * container's one-shot) with nothing above it to catch a throw, and a failure
     * here must neither cancel future ticks nor reach the host server -- it is
     * simply retried on the next tick.
     */
    private boolean installHandlerLevelSerialized(ContextControl context) {
        synchronized (handlerInstallLock) {
            return installHandlerLevel(context);
        }
    }

    /** @return {@code true} if every step completed without throwing */
    private static boolean installHandlerLevel(ContextControl context) {
        boolean allSucceeded = true;
        try {
            // Must run before topService.startMeasuring() below -- doc/specs/trim-rule.md
            // "Interaction with top": trim's formatter wrap installs inside top's, so top
            // measures the bytes actually written post-trim.
            context.ruleService().installTrimRendering();
        } catch (RuntimeException e) {
            allSucceeded = false;
            Diagnostics.warn("failed to (re-)arm trim rendering for context '"
                    + context.stableKey() + "', that context is unchanged: " + e);
        }
        try {
            context.topService().startMeasuring();
        } catch (RuntimeException e) {
            allSucceeded = false;
            Diagnostics.warn("failed to (re-)arm byte counting for context '"
                    + context.stableKey() + "', that context is unchanged: " + e);
        }
        try {
            // doc/specs/storm-detection.md "Failure handling": a detector bug must never break
            // anything else.
            context.stormService().startDetection();
        } catch (RuntimeException e) {
            allSucceeded = false;
            Diagnostics.warn("failed to (re-)arm storm detection for context '"
                    + context.stableKey() + "', that context is unchanged: " + e);
        }
        try {
            // doc/specs/rule-pipeline-foundation.md "Relationship to the storm-detection filter".
            context.ruleService().installPipeline();
        } catch (RuntimeException e) {
            allSucceeded = false;
            Diagnostics.warn("failed to (re-)arm the rule pipeline for context '"
                    + context.stableKey() + "', that context is unchanged: " + e);
        }
        return allSucceeded;
    }

    /** The next operator rule number (doc/specs/rule-multi-context.md M3), raised past every context's own at mint time. */
    private long nextRuleNumber = 1;

    /** Serializes {@code add rule}'s fan-out with a context registering, so a new context cannot miss a rule. */
    private final Object ruleLock = new Object();

    private List<ContextControl> sortedByKey() {
        return byKey.values().stream()
                .sorted(Comparator.comparing(ContextControl::stableKey))
                .toList();
    }

    /** Package-visible view for tests. */
    Collection<ContextControl> rawContexts() {
        return List.copyOf(byKey.values());
    }
}
