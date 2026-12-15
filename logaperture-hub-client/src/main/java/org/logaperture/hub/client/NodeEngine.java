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
package org.logaperture.hub.client;

import org.logaperture.hub.protocol.Messages.Result;
import org.logaperture.hub.protocol.Setting;

import java.time.Duration;
import java.util.List;

/**
 * What the client needs of the engine it runs in: who the node is, and applying and removing fleet settings. The agent
 * and the Quarkus extension implement it over their engine, so this module never depends on {@code core} (Q9).
 *
 * <p>Every call comes from the client's own thread, never from the application's. None may throw: a failure is an
 * {@link Outcome}.
 */
public interface NodeEngine {

    /**
     * Who the node is, for its join.
     *
     * @param instance the #260 instance name, else the host name (C9)
     * @param delivery {@code agent} or {@code extension}
     * @param container the container integration, such as {@code none} or {@code quarkus}
     * @param backends the logging frameworks the engine controls, such as {@code jul} or {@code logback}
     * @param rules    whether {@code drop} and {@code trim} rules work here (not on Logback yet, #440)
     */
    record Identity(String instance, String agentVersion, String javaVersion, String delivery, String container,
            List<String> backends, boolean rules) {

        public Identity {
            backends = List.copyOf(backends);
        }
    }

    /**
     * How applying or removing a setting went (#9).
     *
     * @param code    a short code when not applied, such as {@code no-context} or {@code rules-unsupported}
     * @param message for people, or {@code null}
     */
    record Outcome(Result result, String code, String message) {

        public static Outcome applied() {
            return new Outcome(Result.APPLIED, null, null);
        }

        /**
         * Applied, with something the operator should know about it, which the hub shows in the node's row; the
         * setting still counts as applied (doc/specs/hub.md, "Settings on a managed node").
         */
        public static Outcome appliedWithNote(String code, String message) {
            return new Outcome(Result.APPLIED, code, message);
        }

        public static Outcome failed(String code, String message) {
            return new Outcome(Result.FAILED, code, message);
        }

        /** No logging context yet: applied once there is one, at a retry. */
        public static Outcome waiting(String message) {
            return new Outcome(Result.WAITING, "no-context", message);
        }

        /** Waiting for something else, named by {@code code}: applied at a retry once it is there. */
        public static Outcome waiting(String code, String message) {
            return new Outcome(Result.WAITING, code, message);
        }

        public static Outcome unsupported(String code, String message) {
            return new Outcome(Result.UNSUPPORTED, code, message);
        }

        boolean ok() {
            return result == Result.APPLIED;
        }
    }

    Identity identity();

    /**
     * Applies {@code setting}, which then lasts {@code timeLeft} ({@code null} for {@code sticky}). A level replaces
     * any other level on the same logger in place; a rule uses the setting's id as its own. {@code revision} is the
     * fleet revision the setting came in, for the audit record (C17).
     */
    Outcome apply(Setting setting, Duration timeLeft, long revision);

    /**
     * Removes {@code setting}, as it was applied, because fleet revision {@code revision} no longer has it. Removing
     * one that is already gone (expired) is applied.
     *
     * @param request  the {@code logctl} request that removed it, for the audit record (C17); {@code null} when that
     *                 isn't known: it ended by itself, or was removed by a revision this node didn't see
     * @param operator who asked for the removal, or {@code null} when not known: the setting's own operator is
     *                 audited then
     */
    Outcome remove(Setting setting, long revision, String request, String operator);

    /**
     * A handler setting this node applied has ended by itself, its time being up (doc/specs/hub-more-commands.md M5):
     * the engine has already put the handler back. Called once per setting.
     *
     * @param revision the fleet revision the node holds now, for the audit record
     */
    default void ended(Setting setting, long revision) {
    }

    /** The logger's effective level now, or {@code null} when it can't be read. */
    String effectiveLevel(String logger);

    /**
     * A {@code doctor} finding about the node's link to its hub, which the engine adds to its own (doc/specs/hub.md
     * "{@code doctor} on a managed node").
     *
     * @param severity {@code OK}, {@code INFO}, {@code WARNING} or {@code CRITICAL}
     */
    record Check(String check, String severity, String subject, String summary, String detail,
            String suggestedFix) {
    }

    /**
     * What a read gave: {@code result}, a JSON value, or, when {@code code} is set (a {@code Messages.Answer} code),
     * why there is none.
     */
    record ReadAnswer(Object result, String code, String message) {

        public static ReadAnswer of(Object result) {
            return new ReadAnswer(result, null, null);
        }

        public static ReadAnswer refused(String code, String message) {
            return new ReadAnswer(null, code, message);
        }
    }

    /**
     * Runs a read {@code logctl} asked for through the hub (slice 4): one of {@code Protocol.READ_OPERATIONS}, with its
     * arguments as JSON values, giving its result as JSON. Never changes anything.
     *
     * @param checks the hub link's own {@code doctor} findings, for {@code diagnose} to add
     */
    default ReadAnswer read(String operation, List<Object> args, List<Check> checks) {
        return ReadAnswer.refused(org.logaperture.hub.protocol.Messages.Answer.REFUSED,
                "This node doesn't answer reads.");
    }
}
