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

    /**
     * Changes a fleet's settings (slice 3): works out its next settings from {@code change}, saves them as the next
     * revision, audits the change and sends it to the fleet's nodes. A change that changes nothing saves nothing.
     *
     * @param fleet  the fleet's name, in any case
     * @param change a {@link org.logaperture.hub.protocol.FleetChange} in its JSON form
     * @throws HubRefusedException {@code NOT_APPLICABLE} when there is no such fleet or the change doesn't apply to its
     *                             settings (an unknown rule id, say); {@code UNAVAILABLE} when the hub is in
     *                             maintenance or the fleet is unavailable; {@code NOT_CONFIRMED} when the save may
     *                             have happened
     */
    HubChangeData change(String fleet, String change);

    /**
     * The fleet's settings now, for {@code logctl} to choose from (doc/specs/guided-commands-every-mode.md P4). Changes
     * nothing.
     *
     * @return one JSON object: {@code revision}, and {@code settings}, each a {@link
     *     org.logaperture.hub.protocol.Setting} in its wire form; one that has ended isn't listed
     * @throws HubRefusedException as {@link #change} does
     */
    String settings(String fleet);

    /**
     * How each of the fleet's nodes stands with {@code revision}: connected nodes, and those that disconnected in the
     * last hour.
     *
     * @throws HubRefusedException {@code NOT_APPLICABLE} when there is no such fleet
     */
    HubResultsData results(String fleet, long revision);

    /**
     * The nodes connected to {@code fleet} now, by name then id (slice 4). Works in a fleet that is unavailable (#8):
     * its nodes are still there to read.
     *
     * @throws HubRefusedException {@code NOT_APPLICABLE} when there is no such fleet; {@code UNAVAILABLE} when the hub
     *                             isn't answering nodes
     */
    java.util.List<HubNodeData> nodes(String fleet);

    /**
     * Asks node {@code node} of {@code fleet} for a read and waits for its answer (slice 4).
     *
     * @param read one JSON object: {@code operation} (one of {@code Protocol.READ_OPERATIONS}), {@code args} and
     *             {@code timeLeftMillis}
     * @return the node's answer, one JSON object: {@code result}, or {@code code} and {@code message} when the node
     *     didn't run it ({@code refused}, {@code failed}, {@code too-large})
     * @throws HubRefusedException {@code NOT_APPLICABLE} when there is no such fleet or the read can't be read;
     *                             {@code UNAVAILABLE} when the node isn't connected, is too old for reads, left or
     *                             didn't answer in time, or the hub isn't answering nodes
     */
    String read(String fleet, String node, String read);

    // --- backup and repair (doc/specs/hub.md "Administration", slice 6) ---------------------------------------------

    /**
     * Every fleet's state and the fleet list, as one backup file's text, taken consistently. Also in maintenance, of
     * what is loaded. A fleet that is unavailable is named in it, without settings.
     *
     * @throws HubRefusedException {@code UNAVAILABLE} when no fleet list is loaded (it is missing or damaged)
     */
    String backup();

    /** How the backup {@code backup} differs from the hub's state. Changes nothing. */
    HubRepairData compare(String backup);

    /**
     * Makes the backup's settings each fleet's next revision: every fleet in it, or only {@code fleet}. Settings that
     * ended since the backup was made stay ended. A damaged fleet file, or a damaged fleet list, is copied aside first.
     *
     * @param fleet    one fleet only, or empty for all of them
     * @param confirm  {@code false} for the preview only
     * @param operator who asks (C17)
     * @param reason   why, or empty
     */
    HubRepairData restore(String backup, String fleet, boolean confirm, String operator, String reason);

    /**
     * Writes the fleet list again from the fleet files in storage, in maintenance, when the list is missing, damaged or
     * doesn't name every file. {@code missing} names fleets whose files are lost too: they are listed, unavailable.
     */
    HubRepairData rebuildList(java.util.List<String> missing, boolean confirm, String operator);

    /** Gives an unavailable fleet empty settings: its nodes remove the settings they hold for it. */
    HubRepairData startEmpty(String fleet, boolean confirm, String operator, String reason);

    /** Deletes a fleet that has no node connected: its file, then its list entry. */
    HubRepairData deleteFleet(String fleet, boolean confirm, String operator, String reason);
}
