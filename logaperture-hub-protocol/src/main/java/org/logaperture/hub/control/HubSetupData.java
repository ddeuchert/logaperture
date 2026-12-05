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

/**
 * What {@code logctl hub setup} sets up, or has set up (doc/specs/hub.md, Q7.6). The device and file system are shown
 * because an unmounted disk looks like storage that isn't set up: the operator must check it's the right disk.
 */
public final class HubSetupData {

    private final boolean done;
    private final String path;
    private final String device;
    private final String fileSystemType;
    private final long freeBytes;
    private final String warning;

    @ConstructorProperties({"done", "path", "device", "fileSystemType", "freeBytes", "warning"})
    public HubSetupData(boolean done, String path, String device, String fileSystemType, long freeBytes,
            String warning) {
        this.done = done;
        this.path = path;
        this.device = device;
        this.fileSystemType = fileSystemType;
        this.freeBytes = freeBytes;
        this.warning = warning;
    }

    /** Whether storage was set up; {@code false} for a preview. */
    public boolean isDone() {
        return done;
    }

    public String getPath() {
        return path;
    }

    public String getDevice() {
        return device;
    }

    public String getFileSystemType() {
        return fileSystemType;
    }

    public long getFreeBytes() {
        return freeBytes;
    }

    public String getWarning() {
        return warning;
    }
}
