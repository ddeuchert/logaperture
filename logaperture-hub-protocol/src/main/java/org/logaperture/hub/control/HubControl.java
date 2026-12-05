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

import javax.management.MalformedObjectNameException;
import javax.management.ObjectName;

/**
 * Where {@code logctl} finds a hub (doc/specs/hub.md C5, C15): the hub registers {@link HubControlMXBean} under
 * {@link #OBJECT_NAME} on its platform MBean server and sets {@link #VERSION_PROPERTY} and {@link #NAME_PROPERTY}, which
 * discovery reads. It never sets the agent's {@code logaperture.version} marker or registers {@code LevelControl}, so an
 * older {@code logctl} doesn't mistake it for an agent.
 */
public final class HubControl {

    public static final ObjectName OBJECT_NAME = objectName("org.logaperture:type=Fleets");

    /** Set to the hub's version once its control surface is registered. */
    public static final String VERSION_PROPERTY = "logaperture.hub.version";

    /** The hub's configured name, which {@code logctl --hub <name>} picks it by. */
    public static final String NAME_PROPERTY = "logaperture.hub.name";

    private HubControl() {
    }

    private static ObjectName objectName(String name) {
        try {
            return new ObjectName(name);
        } catch (MalformedObjectNameException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
