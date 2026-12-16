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
package org.logaperture.cli;

import org.logaperture.control.jmx.HandlerInfoData;
import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LoggerInfoData;
import org.logaperture.control.jmx.RuleData;
import org.logaperture.hub.control.HubControlMXBean;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.JsonException;
import org.logaperture.hub.protocol.Setting;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.lang.reflect.UndeclaredThrowableException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A fleet's own settings, from the hub, in the form one JVM's agent lists its changes: what guided {@code reset} and
 * {@code alter rule} choose from with {@code --fleet} (doc/specs/guided-commands-every-mode.md P4).
 */
final class FleetSettings {

    /** Room for the settings of a fleet with many; the hub's own text, not a node's. */
    private static final Json.Limits LIMITS = new Json.Limits(64 << 20, 32, 64 * 1024, 20_000_000);

    private FleetSettings() {
    }

    /** An agent that lists the settings as its changes: loggers, handlers, the default handlers and rules. */
    static LevelControlMXBean agent(HubControlMXBean hub, String fleet) {
        List<LoggerInfoData> loggers = new ArrayList<>();
        List<HandlerInfoData> handlers = new ArrayList<>();
        List<RuleData> rules = new ArrayList<>();
        Instant now = Instant.now();
        for (Setting setting : read(hub, fleet)) {
            String expiresAt = setting.timeLeftMillis() == null ? null
                    : now.plusMillis(setting.timeLeftMillis()).toString();
            if (setting.kind() == Setting.Kind.LEVEL) {
                loggers.add(new LoggerInfoData(setting.logger(), null, setting.level(), true, "hub",
                        setting.reason(), setting.tier().name(), expiresAt));
            } else if (setting.kind() == Setting.Kind.DEFAULT_HANDLERS) {
                // listed as one JVM lists an explicit membership: the plain names (GuidedResetCommand)
                handlers.add(new HandlerInfoData(org.logaperture.api.HandlerRef.DEFAULT_HANDLERS.value(), null, true,
                        null, null, false, null, null, null, null, String.join(", ", setting.handlers()), null, null));
            } else if (setting.kind() == Setting.Kind.HANDLER) {
                boolean auto = setting.level().equals("AUTO");
                handlers.add(new HandlerInfoData(setting.handler(), null, false, null, null, true,
                        auto ? null : setting.level(), auto ? "AUTO" : "FIXED", setting.tier().name(), expiresAt, null,
                        null, null));
            } else if (setting.kind() == Setting.Kind.DROP || setting.kind() == Setting.Kind.TRIM) {
                rules.add(rule(setting, expiresAt));
            } // storm detection has no reset to offer (M11)
        }
        InvocationHandler lists = (proxy, method, args) -> switch (method.getName()) {
            case "listLoggers" -> loggers;
            case "listRules" -> rules;
            case "listHandlers" -> handlers;
            case "environmentReport" -> null;
            default -> throw new UnsupportedOperationException(method.getName() + " of a fleet's settings");
        };
        return (LevelControlMXBean) Proxy.newProxyInstance(FleetSettings.class.getClassLoader(),
                new Class<?>[] {LevelControlMXBean.class}, lists);
    }

    private static List<Setting> read(HubControlMXBean hub, String fleet) {
        String answer;
        try {
            answer = hub.settings(fleet);
        } catch (UndeclaredThrowableException e) {
            // an older hub has no such operation
            throw new CliError(CliError.UNAVAILABLE, "The hub doesn't list its settings for logctl to pick from: it "
                    + "runs another version of LogAperture. Give the command in full; 'logctl --fleet " + fleet
                    + " list rules' shows the ids.");
        }
        try {
            List<Setting> settings = new ArrayList<>();
            for (Object setting : Json.list(Json.asObject(Json.parse(answer, LIMITS), "the answer"), "settings")) {
                settings.add(Setting.read(Json.asObject(setting, "a setting")));
            }
            return settings;
        } catch (JsonException e) {
            throw new CliError(CliError.UNAVAILABLE, "The hub's settings can't be read (" + e.getMessage() + ").");
        }
    }

    private static RuleData rule(Setting setting, String expiresAt) {
        boolean drop = setting.kind() == Setting.Kind.DROP;
        Setting.Match match = setting.match();
        return new RuleData(setting.id(), setting.logger(), drop ? AddRuleRequest.DROP : AddRuleRequest.TRIM,
                match.below(), match.message(), match.ignoreCase(), match.throwable(), match.throwableMessage(),
                match.anyCause(), setting.reason(), setting.tier().name(), expiresAt,
                Instant.ofEpochMilli(setting.setAtMillis()).toString(), null, 0L, drop ? null : setting.frames(),
                drop ? null : setting.collapseCauses(), null, false,
                drop ? setting.sampleEveryMillis() != null : null, setting.sampleEveryMillis(), false);
    }
}
