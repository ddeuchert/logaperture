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

import java.beans.ConstructorProperties;
import java.util.List;

/** {@code logctl hub status} (doc/specs/hub.md "Administration"). */
public final class HubStatusData {

    /** {@link #getState()} when the hub answers nodes. */
    public static final String SERVING = "serving";

    /** {@link #getState()} when it doesn't, and allows only local repair (Q7.6). */
    public static final String MAINTENANCE = "maintenance";

    private final String name;
    private final String version;
    private final String state;
    private final boolean waitingForServe;
    private final List<HubProblemData> problems;
    private final String storagePath;
    private final String storageDevice;
    private final String fileSystemType;
    private final long freeBytes;
    private final long totalBytes;
    private final String listen;
    private final List<String> keyPins;
    private final long startedAt;
    private final List<HubFleetData> fleets;
    private final List<String> warnings;

    /**
     * @param waitingForServe in maintenance with no problem left, waiting for {@code logctl hub serve} because storage
     *                        was set up or repaired, or maintenance was asked for (Q7.10)
     * @param storageDevice   the file store's name, or an empty string when the folder is missing
     * @param freeBytes       -1 when unknown
     * @param keyPins         the pin of the hub's own TLS key, {@code sha256/<base64>}, for the nodes' options
     * @param startedAt       epoch milliseconds
     */
    @ConstructorProperties({"name", "version", "state", "waitingForServe", "problems", "storagePath", "storageDevice",
            "fileSystemType", "freeBytes", "totalBytes", "listen", "keyPins", "startedAt", "fleets", "warnings"})
    public HubStatusData(String name, String version, String state, boolean waitingForServe,
            List<HubProblemData> problems, String storagePath, String storageDevice, String fileSystemType,
            long freeBytes, long totalBytes, String listen, List<String> keyPins, long startedAt,
            List<HubFleetData> fleets, List<String> warnings) {
        this.name = name;
        this.version = version;
        this.state = state;
        this.waitingForServe = waitingForServe;
        this.problems = problems;
        this.storagePath = storagePath;
        this.storageDevice = storageDevice;
        this.fileSystemType = fileSystemType;
        this.freeBytes = freeBytes;
        this.totalBytes = totalBytes;
        this.listen = listen;
        this.keyPins = keyPins;
        this.startedAt = startedAt;
        this.fleets = fleets;
        this.warnings = warnings;
    }

    public String getName() {
        return name;
    }

    public String getVersion() {
        return version;
    }

    public String getState() {
        return state;
    }

    public boolean isWaitingForServe() {
        return waitingForServe;
    }

    public List<HubProblemData> getProblems() {
        return problems;
    }

    public String getStoragePath() {
        return storagePath;
    }

    public String getStorageDevice() {
        return storageDevice;
    }

    public String getFileSystemType() {
        return fileSystemType;
    }

    public long getFreeBytes() {
        return freeBytes;
    }

    public long getTotalBytes() {
        return totalBytes;
    }

    public String getListen() {
        return listen;
    }

    public List<String> getKeyPins() {
        return keyPins;
    }

    public long getStartedAt() {
        return startedAt;
    }

    public List<HubFleetData> getFleets() {
        return fleets;
    }

    /** Things that don't stop the hub but need attention, such as low disk space. */
    public List<String> getWarnings() {
        return warnings;
    }
}
