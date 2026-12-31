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
package org.logaperture.startup;

import org.logaperture.api.CompiledMatchers;
import org.logaperture.api.HandlerInfo;
import org.logaperture.api.HandlerRef;
import org.logaperture.api.SetHandlerLevelOptions;
import org.logaperture.api.Level;
import org.logaperture.api.LoggerInfo;
import org.logaperture.api.PersistenceTier;
import org.logaperture.api.RuleAttachOptions;
import org.logaperture.api.SampleFullPolicy;
import org.logaperture.api.SetLevelOptions;
import org.logaperture.api.SetLevelResult;
import org.logaperture.bridge.Diagnostics;
import org.logaperture.core.AggregateLevelControl;
import org.logaperture.core.CallOrigin;
import org.logaperture.core.CapabilityDeniedException;
import org.logaperture.core.InstanceName;
import org.logaperture.core.spi.UnknownHandlerException;
import org.logaperture.control.jmx.DoctorFindingData;
import org.logaperture.control.jmx.StormData;
import org.logaperture.control.jmx.StormReportData;
import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LevelControlMXBeanImpl;
import org.logaperture.hub.client.NodeEngine;
import org.logaperture.hub.control.OpenJson;
import org.logaperture.hub.protocol.JsonException;
import org.logaperture.hub.protocol.Messages.Answer;
import org.logaperture.hub.protocol.Messages.SettingResult;
import org.logaperture.hub.protocol.Messages.Result;
import org.logaperture.hub.protocol.Protocol;
import org.logaperture.hub.protocol.Setting;

import javax.management.MBeanException;
import javax.management.MBeanOperationInfo;
import javax.management.MBeanParameterInfo;
import javax.management.ReflectionException;
import javax.management.StandardMBean;
import javax.management.openmbean.OpenType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * A fleet's settings, applied to this JVM's engine (doc/specs/hub.md "Settings on a managed node"). Each one is a
 * {@code for} or {@code sticky} override or rule like any other, made with source {@code hub} and audited with the
 * fleet, the revision it came in and the operator (C17). Rules keep the hub's ids. On a managed node the state store
 * is a no-op, so {@code sticky} lasts until the hub removes it or the JVM stops.
 */
final class HubEngine implements NodeEngine {

    private final AggregateLevelControl engine;
    private final String fleet;
    private final String delivery;
    private final String containerId;
    /** The fleet's levels and rules applied here, by logger and by rule id, with their details (W4). */
    private final Map<String, String> standingLevels = new ConcurrentHashMap<>();
    private final Map<String, String> standingRules = new ConcurrentHashMap<>();
    /**
     * The loggers the fleet raises here whose default handlers follow (no {@code --keep-handlers}), for following again
     * when a handler setting ends (doc/specs/hub-more-commands.md M5).
     */
    private final java.util.Set<String> followingLoggers = ConcurrentHashMap.newKeySet();
    /** The fleet revision last applied here, for what a sweep makes follow. */
    private volatile long appliedRevision;
    /** The agent's control surface, as an MXBean registered nowhere: reads run against it (slice 4). */
    private final StandardMBean surface;
    /** The link's findings for the read running now; reads run one at a time, on the link's read thread. */
    private volatile List<Check> linkChecks = List.of();

    HubEngine(AggregateLevelControl engine, String fleet, String delivery, String containerId) {
        this.engine = engine;
        this.fleet = fleet;
        this.delivery = delivery;
        this.containerId = containerId;
        this.surface = surface(new LevelControlMXBeanImpl(engine, engine, engine, engine, engine, engine, engine,
                engine, org.logaperture.core.RecipeOperations.none()));
        engine.afterVerificationSweep(this::followWhatIsThereNow);
    }

    /**
     * The fleet's levels can be applied before the framework has set up its handlers: a node that joins while Quarkus
     * starts (#525). So every sweep, the early one included, has the default handlers follow that don't yet; one that
     * follows already is left as it is. Never throws: {@link #run} turns a failure into an outcome.
     */
    private synchronized void followWhatIsThereNow() {
        if (followingLoggers.isEmpty()) {
            return;
        }
        Supplier<Outcome> followThem = () -> {
            followAgain();
            return Outcome.applied();
        };
        Outcome outcome = run(appliedRevision, null, null, followThem);
        if (outcome.result() != Result.APPLIED) {
            Diagnostics.debug("the default handlers couldn't follow the fleet's levels: " + outcome.message());
        }
    }

    /**
     * The surface reads run against: {@code control}, with the hub link's own findings added to {@code diagnose}'s
     * (doc/specs/hub.md "{@code doctor} on a managed node").
     */
    private StandardMBean surface(LevelControlMXBean control) {
        InvocationHandler withLinkChecks = (proxy, method, args) -> {
            Object result;
            try {
                result = method.invoke(control, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            if (method.getName().equals("diagnose") && method.getParameterCount() == 0) {
                List<DoctorFindingData> findings = new ArrayList<>(castFindings(result));
                for (Check check : linkChecks) {
                    findings.add(new DoctorFindingData(check.check(), check.severity(), check.subject(),
                            check.summary(), check.detail(), check.suggestedFix(), null));
                }
                return findings;
            }
            if (method.getName().equals("activeStorms") && result instanceof StormReportData report) {
                return withoutText(report);
            }
            return result;
        };
        LevelControlMXBean wrapped = (LevelControlMXBean) Proxy.newProxyInstance(LevelControlMXBean.class
                .getClassLoader(), new Class<?>[] {LevelControlMXBean.class}, withLinkChecks);
        return new StandardMBean(wrapped, LevelControlMXBean.class, true);
    }

    /**
     * A storm report as a read through the hub gives it (doc/specs/hub-more-commands.md M11): without each storm's
     * message and sample, the two parts that hold message text (C13). The rest says where in the code it is.
     */
    static StormReportData withoutText(StormReportData report) {
        List<StormData> storms = new ArrayList<>();
        for (StormData storm : report.getStorms()) {
            storms.add(new StormData(storm.getLoggerName(), storm.getLevel(), storm.getThrowableClass(), null,
                    storm.getTopFrames(), storm.getStatus(), storm.getFirstEventAt(), storm.getLastEventAt(),
                    storm.getEndedAt(), storm.getEventCount(), null, 0, storm.getContext()));
        }
        return new StormReportData(storms, report.getTrackedCount(), report.getOngoingCount(),
                report.getMeasurementStartedAt(), report.getNotRetainedCount(), report.isDetectionEnabled(),
                report.getDetectionChangedAt());
    }

    @SuppressWarnings("unchecked")
    private static List<DoctorFindingData> castFindings(Object findings) {
        return findings == null ? List.of() : (List<DoctorFindingData>) findings;
    }

    @Override
    public ReadAnswer read(String operation, List<Object> args, List<Check> checks) {
        if (!Protocol.READ_OPERATIONS.contains(operation)) {
            return ReadAnswer.refused(Answer.REFUSED, "'" + operation + "' isn't a read this node answers.");
        }
        MBeanOperationInfo found = null;
        for (MBeanOperationInfo info : surface.getMBeanInfo().getOperations()) {
            if (info.getName().equals(operation) && info.getSignature().length == args.size()) {
                found = info;
            }
        }
        if (found == null) {
            return ReadAnswer.refused(Answer.REFUSED, "This node's agent has no '" + operation + "' with "
                    + args.size() + " arguments.");
        }
        MBeanParameterInfo[] parameters = found.getSignature();
        Object[] values = new Object[parameters.length];
        String[] signature = new String[parameters.length];
        try {
            for (int i = 0; i < parameters.length; i++) {
                values[i] = OpenJson.read(args.get(i), (OpenType<?>) parameters[i].getDescriptor()
                        .getFieldValue("openType"));
                signature[i] = parameters[i].getType();
            }
        } catch (JsonException e) {
            return ReadAnswer.refused(Answer.REFUSED, "The arguments don't fit '" + operation + "': "
                    + e.getMessage());
        }
        linkChecks = List.copyOf(checks);
        try {
            return ReadAnswer.of(OpenJson.write(surface.invoke(operation, values, signature)));
        } catch (MBeanException | ReflectionException | RuntimeException e) {
            return failure(e);
        } finally {
            linkChecks = List.of();
        }
    }

    /**
     * Why the operation failed, by the kind {@code logctl} tells apart on one JVM (Main.failureOf): a refused argument
     * is a usage error there, a policy refusal exit 6, anything else exit 1.
     */
    static ReadAnswer failure(Throwable thrown) {
        Throwable cause = thrown;
        while (true) {
            Throwable inner = cause instanceof MBeanException wrapped ? wrapped.getTargetException()
                    : cause instanceof ReflectionException wrapped ? wrapped.getTargetException()
                    : cause instanceof javax.management.RuntimeMBeanException wrapped ? wrapped.getTargetException()
                    : cause instanceof javax.management.RuntimeErrorException wrapped ? wrapped.getTargetError()
                    : cause instanceof InvocationTargetException wrapped ? wrapped.getTargetException()
                    : cause instanceof java.lang.reflect.UndeclaredThrowableException wrapped
                            ? wrapped.getUndeclaredThrowable() : null;
            if (inner == null || inner == cause) {
                break;
            }
            cause = inner;
        }
        if (cause instanceof CapabilityDeniedException denied) {
            return ReadAnswer.refused(Answer.DENIED, String.valueOf(denied.capability()));
        }
        String message = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
        return ReadAnswer.refused(cause instanceof IllegalArgumentException ? Answer.INVALID : Answer.FAILED, message);
    }

    @Override
    public Identity identity() {
        List<String> backends = backends();
        return new Identity(instanceName(), EngineStartup.version(), System.getProperty("java.version"), delivery,
                containerId, backends, rulesWork());
    }

    @Override
    public synchronized Outcome apply(Setting setting, Duration timeLeft, long revision) {
        appliedRevision = revision;
        if (engine.contextCount() == 0) {
            return Outcome.waiting("No logging context yet.");
        }
        if (setting.kind() == Setting.Kind.HANDLER) {
            Outcome missing = missingHandler(setting.handler());
            if (missing != null) {
                return missing;
            }
        }
        List<String> missingDefaults = new ArrayList<>();
        List<HandlerRef> presentDefaults = new ArrayList<>();
        if (setting.kind() == Setting.Kind.DEFAULT_HANDLERS) {
            Outcome none = sortDefaultHandlers(setting.handlers(), presentDefaults, missingDefaults);
            if (none != null) {
                return none;
            }
        }
        PersistenceTier tier = setting.tier() == Setting.Tier.FOR ? PersistenceTier.FOR : PersistenceTier.STICKY;
        Duration expiresIn = tier == PersistenceTier.FOR ? timeLeft : null;
        Supplier<Outcome> applyIt = () -> {
            switch (setting.kind()) {
                // As an operator's set logger on one JVM: the default handlers that would drop the records follow
                // (doc/specs/default-handlers-follow.md, H9; #478), and stop when the setting is removed or expires.
                case LEVEL -> {
                    SetLevelResult result = engine.setLogger(setting.logger(), Level.valueOf(setting.level()),
                            new SetLevelOptions(setting.reason(), expiresIn, tier, true)
                                    .withFollowHandlers(!setting.keepHandlers()).withForce(setting.force()));
                    if (result != null && result.followDenied() != null) {
                        return followDenied(result.followDenied());
                    }
                    if (result != null && setting.force()) {
                        return forced(result);
                    }
                }
                // As set default-handler on one JVM (M10), with the names this node has; then the loggers the fleet
                // raises are followed by the new default handlers, and no longer by those that left (M5).
                case DEFAULT_HANDLERS -> {
                    List<String> unchanged = engine.setDefaultHandlerMembersWhereKnown(presentDefaults);
                    followAgain();
                    List<String> notes = new ArrayList<>();
                    if (!missingDefaults.isEmpty()) {
                        notes.add("this node has no handler " + String.join(", ", missingDefaults)
                                + ", so its default handlers are " + presentDefaults.stream().map(HandlerRef::value)
                                        .collect(java.util.stream.Collectors.joining(", ")) + ".");
                    }
                    if (!unchanged.isEmpty()) {
                        notes.add("logging context " + String.join(", ", unchanged) + " has none of them and keeps "
                                + "its own.");
                    }
                    if (!notes.isEmpty()) {
                        return Outcome.appliedWithNote(SettingResult.HANDLERS_MISSING, String.join(" ", notes));
                    }
                }
                case DROP -> {
                    Optional<String> refusal = engine.ruleRefusal("drop", setting.logger());
                    if (refusal.isPresent()) {
                        return rulesUnsupported(refusal.get());
                    }
                    SampleFullPolicy sampleFull = setting.sampleEveryMillis() == null ? SampleFullPolicy.disabled()
                            : SampleFullPolicy.every(Duration.ofMillis(setting.sampleEveryMillis()));
                    engine.addRuleDropWithId(setting.id(), setting.logger(), matchers(setting),
                            new RuleAttachOptions(setting.reason(), expiresIn, tier), sampleFull);
                }
                // As enable|disable storms on one JVM (M11), for this run only: the node ends it when the setting
                // ends or is removed, and goes back to the position it started with, as a level goes back to its
                // configured one. The core's own 'for' would switch to the other position instead (T12).
                case STORMS -> engine.stormDetectionSwitch().set(setting.enabled(), setting.reason());
                // As an operator's set handler on one JVM; the most specific override wins whatever the order (#135).
                case HANDLER -> {
                    HandlerRef ref = new HandlerRef(setting.handler());
                    SetHandlerLevelOptions options = new SetHandlerLevelOptions(setting.reason(), expiresIn, tier);
                    if (setting.level().equals("AUTO")) {
                        engine.setHandlerAuto(ref, options);
                    } else {
                        engine.setHandlerLevel(ref, Level.valueOf(setting.level()), options);
                    }
                }
                case TRIM -> {
                    Optional<String> refusal = engine.ruleRefusal("trim", setting.logger());
                    if (refusal.isPresent()) {
                        return rulesUnsupported(refusal.get());
                    }
                    engine.addRuleTrimWithId(setting.id(), setting.logger(), matchers(setting),
                            new RuleAttachOptions(setting.reason(), expiresIn, tier), setting.frames(),
                            setting.collapseCauses());
                }
            }
            return Outcome.applied();
        };
        Outcome outcome = run(revision, setting.request(), setting.operator(), applyIt);
        if (outcome.result() == Result.APPLIED) {
            String detail = detail(revision, setting.request(), setting.operator());
            if (setting.kind() == Setting.Kind.LEVEL) {
                standingLevels.put(setting.logger(), detail);
                if (setting.keepHandlers()) {
                    followingLoggers.remove(setting.logger());
                } else {
                    followingLoggers.add(setting.logger());
                }
            } else if (setting.kind() == Setting.Kind.HANDLER) {
                standingHandlers.put(setting.handler(), detail);
            } else if (setting.kind() == Setting.Kind.DEFAULT_HANDLERS) {
                standingHandlers.put(HandlerRef.DEFAULT_HANDLERS.value(), detail);
            } else if (setting.kind() != Setting.Kind.STORMS) {
                standingRules.put(setting.id(), detail);
            }
        }
        return outcome;
    }

    /**
     * Sorts a default handlers setting's names into those this node has and those it hasn't (M10). An outcome when it
     * can't be applied at all: the handlers have no levels (Logback), or the node has none of the names.
     */
    private Outcome sortDefaultHandlers(List<String> names, List<HandlerRef> present, List<String> missing) {
        List<HandlerInfo> handlers;
        try {
            handlers = engine.listHandlers();
        } catch (RuntimeException e) {
            present.addAll(names.stream().map(HandlerRef::new).toList());
            return null; // let the change itself say what is wrong
        }
        if (handlers.isEmpty()) {
            return Outcome.unsupported(SettingResult.NO_HANDLER_LEVELS,
                    "This framework's handlers have no level of their own.");
        }
        java.util.Set<String> here = new java.util.TreeSet<>();
        for (HandlerInfo handler : handlers) {
            if (!handler.ref().equals(HandlerRef.ALL_HANDLERS.value())
                    && !handler.ref().equals(HandlerRef.DEFAULT_HANDLERS.value())) {
                here.add(handler.ref());
            }
        }
        for (String name : names) {
            if (here.contains(name)) {
                present.add(new HandlerRef(name));
            } else {
                missing.add(name);
            }
        }
        if (present.isEmpty()) {
            return Outcome.failed(SettingResult.NO_SUCH_HANDLER, "this node has none of the handlers "
                    + String.join(", ", names) + (here.isEmpty() ? "." : "; it has " + String.join(", ", here) + "."));
        }
        return null;
    }

    /** A forced level's report: how many loggers under it it set here too (M6), shown with the change that made it. */
    static Outcome forced(SetLevelResult result) {
        long forced = result.overrides().stream().filter(override -> override.forcedBy() != null).count();
        if (forced == 0) {
            return Outcome.applied();
        }
        return Outcome.appliedWithNote(SettingResult.FORCED, "also set " + forced + (forced == 1 ? " logger" : " loggers")
                + " under it.");
    }

    /** The fleet's handler settings applied here, by handler name, with their details (W4). */
    private final Map<String, String> standingHandlers = new ConcurrentHashMap<>();

    /**
     * Why {@code name} can't be set here, or {@code null} when it can (doc/specs/hub-more-commands.md M2): the
     * framework's handlers have no level of their own (Logback), or no context has a handler of that name, or the name
     * is a temporary one (#417). The snapshot's applier turns a missing name into waiting in the node's first minute
     * (M4).
     */
    private Outcome missingHandler(String name) {
        List<HandlerInfo> handlers;
        try {
            handlers = engine.listHandlers();
        } catch (RuntimeException e) {
            return null; // let the change itself say what is wrong
        }
        if (handlers.isEmpty()) {
            return Outcome.unsupported(SettingResult.NO_HANDLER_LEVELS,
                    "This framework's handlers have no level of their own.");
        }
        if (name.equals(HandlerRef.ALL_HANDLERS.value()) || name.equals(HandlerRef.DEFAULT_HANDLERS.value())) {
            return null; // there wherever handlers have levels
        }
        java.util.Set<String> names = new java.util.TreeSet<>();
        for (HandlerInfo handler : handlers) {
            if (handler.ref().equals(name)) {
                return null;
            }
            if (!handler.ref().equals(HandlerRef.ALL_HANDLERS.value())
                    && !handler.ref().equals(HandlerRef.DEFAULT_HANDLERS.value())) {
                names.add(handler.ref());
            }
        }
        return Outcome.failed(SettingResult.NO_SUCH_HANDLER, "this node has no handler " + name
                + (names.isEmpty() ? "." : "; it has " + String.join(", ", names) + "."));
    }

    @Override
    public synchronized Outcome remove(Setting setting, long revision, String request, String operator) {
        Supplier<Outcome> removeIt = () -> {
            if (setting.kind() == Setting.Kind.LEVEL) {
                engine.resetLogger(setting.logger(), true);
            } else if (setting.kind() == Setting.Kind.HANDLER) {
                engine.resetHandler(new HandlerRef(setting.handler()), true);
                // M5: the fleet's settings alone decide, so a logger it still raises has its handlers follow again
                followAgain();
            } else if (setting.kind() == Setting.Kind.DEFAULT_HANDLERS) {
                engine.resetDefaultHandlerMembers(false);
                followAgain();
            } else if (setting.kind() == Setting.Kind.STORMS) {
                stormsAsStarted();
            } else {
                engine.resetRule(setting.id(), true, false); // already gone (it expired) is fine
            }
            return Outcome.applied();
        };
        Outcome outcome = run(revision, request, operator != null ? operator : setting.operator(), removeIt);
        if (outcome.result() == Result.APPLIED) {
            if (setting.kind() == Setting.Kind.LEVEL) {
                standingLevels.remove(setting.logger());
                followingLoggers.remove(setting.logger());
            } else if (setting.kind() == Setting.Kind.HANDLER) {
                standingHandlers.remove(setting.handler());
            } else if (setting.kind() == Setting.Kind.DEFAULT_HANDLERS) {
                standingHandlers.remove(HandlerRef.DEFAULT_HANDLERS.value());
            } else {
                standingRules.remove(setting.id());
            }
        }
        return outcome;
    }

    /**
     * A handler setting ended by itself (doc/specs/hub-more-commands.md M5): the handler goes back, and a logger the
     * fleet still raises has its default handlers follow again.
     */
    @Override
    public synchronized void ended(Setting setting, long revision) {
        if (setting.kind() == Setting.Kind.STORMS) {
            Supplier<Outcome> asStarted = () -> {
                stormsAsStarted();
                return Outcome.applied();
            };
            run(revision, null, setting.operator(), asStarted);
            return;
        }
        if (setting.kind() != Setting.Kind.HANDLER) {
            return;
        }
        standingHandlers.remove(setting.handler());
        // The override ends with the setting, but by the engine's own sweep, which may come later: until then, a
        // follow would lose to it (#135), and the handler would be left at its configured level.
        Supplier<Outcome> followIt = () -> {
            engine.resetHandler(new HandlerRef(setting.handler()), true);
            followAgain();
            return Outcome.applied();
        };
        run(revision, null, setting.operator(), followIt);
    }

    /** Storm detection back to the position this JVM started with (M11): its agent argument, or off. */
    private void stormsAsStarted() {
        org.logaperture.core.StormDetectionSwitch storms = engine.stormDetectionSwitch();
        if (storms.current().enabled() != storms.startedEnabled()) {
            storms.set(storms.startedEnabled(), null);
        }
    }

    private void followAgain() {
        if (!followingLoggers.isEmpty()) {
            engine.followAgain(java.util.Set.copyOf(followingLoggers));
        }
    }

    /**
     * The details of the fleet setting an audit record re-applies (doc/specs/hub-wildfly.md W4): the rule whose id
     * starts {@code newValue}, else the level on {@code loggerName}. {@link ManagedStart} hands this to {@link
     * CallOrigin#standing} while the client runs.
     */
    String standingDetail(String loggerName, String newValue) {
        String detail = standingDetail(standingLevels, standingRules, loggerName, newValue);
        return detail != null || loggerName == null ? detail : standingHandlers.get(loggerName);
    }

    /** A rule's audit value is its id, then its kind ({@code r-6e7d (drop)}); a level's is the level. */
    static String standingDetail(Map<String, String> levels, Map<String, String> rules, String loggerName,
            String newValue) {
        if (newValue != null) {
            for (Map.Entry<String, String> rule : rules.entrySet()) {
                if (newValue.equals(rule.getKey()) || newValue.startsWith(rule.getKey() + " ")) {
                    return rule.getValue();
                }
            }
        }
        return loggerName == null ? null : levels.get(loggerName);
    }

    @Override
    public String effectiveLevel(String logger) {
        try {
            for (LoggerInfo info : engine.listLoggers(logger)) {
                if (info.name().equals(logger) && info.effectiveLevel() != null) {
                    return info.effectiveLevel().name();
                }
            }
        } catch (RuntimeException e) {
            // can't be read: reported as unknown
        }
        return null;
    }

    /** What a fleet change's audit records carry (C17). */
    private String detail(long revision, String request, String operator) {
        return CallOrigin.FLEET_DETAIL_PREFIX + fleet + " revision=" + revision
                + (request == null ? "" : " request=" + request) + " operator=" + operator;
    }

    /** Runs a change as the hub's (C17), turning the engine's refusals into the outcome the hub is told (#9). */
    private Outcome run(long revision, String request, String operator, Supplier<Outcome> change) {
        String detail = detail(revision, request, operator);
        try {
            return CallOrigin.as(CallOrigin.HUB_SOURCE, detail, change);
        } catch (CapabilityDeniedException e) {
            return Outcome.failed("denied", e.getMessage());
        } catch (UnknownHandlerException e) {
            // a name only shown until the handler's own is known (#417), or one gone since it was checked
            return Outcome.failed(SettingResult.NO_SUCH_HANDLER, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Outcome.failed("invalid", e.getMessage());
        } catch (IllegalStateException e) {
            return engine.contextCount() == 0 ? Outcome.waiting("No logging context yet.")
                    : Outcome.failed("error", e.getMessage());
        } catch (RuntimeException e) {
            return Outcome.failed("error", String.valueOf(e));
        }
    }

    private static CompiledMatchers matchers(Setting setting) {
        Setting.Match match = setting.match();
        if (match == null) {
            return CompiledMatchers.matchAll();
        }
        return new CompiledMatchers(match.below() == null ? null : Level.valueOf(match.below()), match.message(),
                match.ignoreCase(), match.throwable(), match.throwableMessage(), match.anyCause());
    }

    /**
     * The level is set, but the default handlers couldn't follow it (H7, H13): said in the node's row, as {@code set
     * logger} says it on one JVM.
     */
    static Outcome followDenied(String denied) {
        String why = denied.startsWith("-D") ? "following is turned off on this node (" + denied + ")."
                : "the node's policy doesn't grant " + denied.toLowerCase(Locale.ROOT).replace('_', '.') + ".";
        return Outcome.appliedWithNote("handlers-not-following", "the default handlers didn't follow: " + why);
    }

    /** A rule no logging framework on this node can apply: the same refusal as {@code add rule} (#440, R8). */
    private static Outcome rulesUnsupported(String refusal) {
        return Outcome.unsupported("rules-unsupported", refusal);
    }

    /** Whether any framework on this node applies rules at all, for the node's identity (rules-need-support.md R1). */
    private boolean rulesWork() {
        return engine.ruleRefusal("drop", "").isEmpty();
    }

    private List<String> backends() {
        List<String> names = new ArrayList<>();
        for (AggregateLevelControl.ContextControl context : engine.contexts()) {
            try {
                String name = context.environmentReportService().backendInfo().name();
                if (name != null && !names.contains(name)) {
                    names.add(name);
                }
            } catch (RuntimeException e) {
                // an adapter that can't say is left out, as in logctl env
            }
        }
        return names;
    }

    /**
     * The #260 instance name, else WildFly's {@code jboss.node.name} (doc/specs/hub-wildfly.md W3: several servers on
     * one host each have their own), else the host name (C9).
     */
    static String instanceName() {
        return instanceName(InstanceName.current(), System.getProperty(JBOSS_NODE_NAME), HubEngine::hostName);
    }

    /** WildFly's name for the server: the host name unless set, and unique per server where several share a host. */
    static final String JBOSS_NODE_NAME = "jboss.node.name";

    static String instanceName(java.util.Optional<InstanceName> platform, String jbossNodeName,
            Supplier<String> hostName) {
        if (platform.isPresent()) {
            return platform.get().name();
        }
        if (jbossNodeName != null && !jbossNodeName.isBlank()) {
            return InstanceName.display(jbossNodeName);
        }
        return hostName.get();
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            String variable = System.getenv("HOSTNAME");
            return variable != null ? variable : System.getenv().getOrDefault("COMPUTERNAME", "unknown");
        }
    }
}
