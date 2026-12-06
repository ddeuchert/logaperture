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
import org.logaperture.core.AggregateLevelControl;
import org.logaperture.core.CallOrigin;
import org.logaperture.core.CapabilityDeniedException;
import org.logaperture.core.InstanceName;
import org.logaperture.hub.client.NodeEngine;
import org.logaperture.hub.protocol.Setting;

import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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

    HubEngine(AggregateLevelControl engine, String fleet, String delivery, String containerId) {
        this.engine = engine;
        this.fleet = fleet;
        this.delivery = delivery;
        this.containerId = containerId;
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
                case LEVEL -> engine.setLogger(setting.logger(), Level.valueOf(setting.level()),
                        new SetLevelOptions(setting.reason(), expiresIn, tier, true));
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
        return run(revision, setting.request(), setting.operator(), applyIt);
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
        return run(revision, request, operator != null ? operator : setting.operator(), removeIt);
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

    /** Runs a change as the hub's (C17), turning the engine's refusals into the outcome the hub is told (#9). */
    private Outcome run(long revision, String request, String operator, Supplier<Outcome> change) {
        String detail = "fleet=" + fleet + " revision=" + revision + (request == null ? "" : " request=" + request)
                + " operator=" + operator;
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

    /** The #260 instance name, else the host name (C9). */
    static String instanceName() {
        return InstanceName.current().map(InstanceName::name).orElseGet(HubEngine::hostName);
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
