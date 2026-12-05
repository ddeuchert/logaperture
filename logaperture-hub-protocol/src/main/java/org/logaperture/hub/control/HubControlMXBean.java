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
package org.logaperture.hub.control;

/**
 * The hub's control surface for {@code logctl} on the hub's host (doc/specs/hub.md "Administration", C5, C8). Reached
 * only by a local attach, so the operating system decides who may use it (§9.8). Operations that can't be done now
 * throw {@link HubRefusedException}.
 *
 * <p>Additive within a major version (§11.1): fleet operations join this interface in later slices.
 */
public interface HubControlMXBean {

    /** Serving or maintenance and why, storage, fleets and the hub's keys. Always available. */
    HubStatusData status();

    /**
     * Sets up empty storage (Q7.6). With {@code confirm} false it only describes what it would set up, including the
     * warning about what an empty hub means for nodes that still hold settings.
     *
     * @throws HubRefusedException when the hub is serving, the storage folder is missing, or the folder isn't empty
     */
    HubSetupData setup(boolean confirm);

    /**
     * Leaves maintenance and starts answering nodes, after running every startup check again.
     *
     * @throws HubRefusedException when a problem remains, listing each
     */
    HubStatusData serve();
}
