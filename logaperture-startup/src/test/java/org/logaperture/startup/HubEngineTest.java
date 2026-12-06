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

import org.junit.jupiter.api.Test;
import org.logaperture.core.Capability;
import org.logaperture.core.CapabilityDeniedException;
import org.logaperture.hub.client.NodeEngine;
import org.logaperture.hub.protocol.Messages.Answer;

import javax.management.MBeanException;
import javax.management.RuntimeMBeanException;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** How a managed node tells a read's failures apart for logctl (doc/specs/hub.md slice 4). */
class HubEngineTest {

    @Test
    void failuresAreToldApartAsOnOneJvm() {
        NodeEngine.ReadAnswer invalid = HubEngine.failure(new RuntimeMBeanException(
                new IllegalArgumentException("invalid filter 'x['")));
        assertEquals(Answer.INVALID, invalid.code());
        assertEquals("invalid filter 'x['", invalid.message());
        NodeEngine.ReadAnswer denied = HubEngine.failure(new MBeanException(
                new CapabilityDeniedException(Capability.VIEW)));
        assertEquals(Answer.DENIED, denied.code());
        assertEquals("VIEW", denied.message());
        assertEquals(Answer.FAILED, HubEngine.failure(new IllegalStateException("no context")).code());
    }
}
