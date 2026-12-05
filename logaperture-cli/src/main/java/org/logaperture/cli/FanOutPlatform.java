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

import java.util.List;

/**
 * How fan-out lists a target's instances and runs a command on one (doc/specs/exec-fan-out.md "Listing the
 * instances" and "Running the command on each instance").
 */
interface FanOutPlatform {

    /** An instance that isn't used, and why (a Kubernetes pod that isn't {@code Running}). */
    record Skipped(String instance, String reason) {
    }

    /** The instances to run on, in the order the platform lists them, and those left out. */
    record Listing(List<String> instances, List<Skipped> skipped) {
    }

    /**
     * What one instance's {@code logctl} did.
     *
     * @param exitCode the node-side {@code logctl}'s exit code, or {@code null} when the command didn't get that
     *                 far or didn't finish (the reason is in {@code error})
     * @param stdout   what the node-side {@code logctl} printed on standard output
     * @param stderr   what it printed on standard error
     * @param error    why the instance failed when {@code exitCode} is {@code null}, else {@code null}
     */
    record Reply(Integer exitCode, String stdout, String stderr, String error) {

        static Reply failed(String error) {
            return new Reply(null, "", "", error);
        }
    }

    /**
     * Lists the target's instances.
     *
     * @throws CliError with {@link CliError#NO_TARGET} when the platform tool is missing, not signed in or can't see
     *                  the target
     */
    Listing list(FanOutTarget target);

    /** Runs {@code logctl} with {@code args} on one instance. Never throws: a failure is a {@link Reply}. */
    Reply run(FanOutTarget target, String instance, FanOutRequest request, List<String> args);

    /** The operator's identity on this platform, for the reason (E10), or {@code null} when it doesn't say. */
    String operator();
}
