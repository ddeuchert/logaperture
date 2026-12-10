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
import org.logaperture.api.Level;
import org.logaperture.api.LoggerInfo;
import org.logaperture.api.PersistenceTier;
import org.logaperture.api.RuleAttachOptions;
import org.logaperture.api.SampleFullPolicy;
import org.logaperture.api.SetLevelOptions;
import org.logaperture.api.SetLevelResult;
import org.logaperture.core.AggregateLevelControl;
import org.logaperture.core.CallOrigin;
import org.logaperture.core.CapabilityDeniedException;
import org.logaperture.core.InstanceName;
import org.logaperture.control.jmx.DoctorFindingData;
import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LevelControlMXBeanImpl;
import org.logaperture.hub.client.NodeEngine;
import org.logaperture.hub.control.OpenJson;
import org.logaperture.hub.protocol.JsonException;
import org.logaperture.hub.protocol.Messages.Answer;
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
            return result;
        };
        LevelControlMXBean wrapped = (LevelControlMXBean) Proxy.newProxyInstance(LevelControlMXBean.class
                .getClassLoader(), new Class<?>[] {LevelControlMXBean.class}, withLinkChecks);
        return new StandardMBean(wrapped, LevelControlMXBean.class, true);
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
                containerId, backends, rulesWork(backends));
    }

    @Override
    public Outcome apply(Setting setting, Duration timeLeft, long revision) {
        if (engine.contextCount() == 0) {
            return Outcome.waiting("No logging context yet.");
        }
        PersistenceTier tier = setting.tier() == Setting.Tier.FOR ? PersistenceTier.FOR : PersistenceTier.STICKY;
        Duration expiresIn = tier == PersistenceTier.FOR ? timeLeft : null;
        Supplier<Outcome> applyIt = () -> {
            switch (setting.kind()) {
                // As an operator's set logger on one JVM: the default handlers that would drop the records follow
                // (doc/specs/default-handlers-follow.md, H9; #478), and stop when the setting is removed or expires.
                case LEVEL -> {
                    SetLevelResult result = engine.setLogger(setting.logger(), Level.valueOf(setting.level()),
                            new SetLevelOptions(setting.reason(), expiresIn, tier, true).withFollowHandlers(true));
                    if (result != null && result.followDenied() != null) {
                        return followDenied(result.followDenied());
                    }
                }
                case DROP -> {
                    if (!rulesWork(backends())) {
                        return rulesUnsupported();
                    }
                    SampleFullPolicy sampleFull = setting.sampleEveryMillis() == null ? SampleFullPolicy.disabled()
                            : SampleFullPolicy.every(Duration.ofMillis(setting.sampleEveryMillis()));
                    engine.addRuleDropWithId(setting.id(), setting.logger(), matchers(setting),
                            new RuleAttachOptions(setting.reason(), expiresIn, tier), sampleFull);
                }
                case TRIM -> {
                    if (!rulesWork(backends())) {
                        return rulesUnsupported();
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
            } else {
                standingRules.put(setting.id(), detail);
            }
        }
        return outcome;
    }

    @Override
    public Outcome remove(Setting setting, long revision, String request, String operator) {
        Supplier<Outcome> removeIt = () -> {
            if (setting.kind() == Setting.Kind.LEVEL) {
                engine.resetLogger(setting.logger(), true);
            } else {
                engine.resetRule(setting.id(), true, false); // already gone (it expired) is fine
            }
            return Outcome.applied();
        };
        Outcome outcome = run(revision, request, operator != null ? operator : setting.operator(), removeIt);
        if (outcome.result() == Result.APPLIED) {
            if (setting.kind() == Setting.Kind.LEVEL) {
                standingLevels.remove(setting.logger());
            } else {
                standingRules.remove(setting.id());
            }
        }
        return outcome;
    }

    /**
     * The details of the fleet setting an audit record re-applies (doc/specs/hub-wildfly.md W4): the rule whose id
     * starts {@code newValue}, else the level on {@code loggerName}. {@link ManagedStart} hands this to {@link
     * CallOrigin#standing} while the client runs.
     */
    String standingDetail(String loggerName, String newValue) {
        return standingDetail(standingLevels, standingRules, loggerName, newValue);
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

    private static Outcome rulesUnsupported() {
        return Outcome.unsupported("rules-unsupported", "Rules aren't available on Logback yet.");
    }

    /** Rules attach on Logback but have no effect there yet (#440), so a node with Logback says it can't. */
    private static boolean rulesWork(List<String> backends) {
        for (String backend : backends) {
            if (backend.toLowerCase(Locale.ROOT).contains("logback")) {
                return false;
            }
        }
        return true;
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
