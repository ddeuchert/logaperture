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
import org.logaperture.hub.protocol.Messages.Result;

import javax.management.MBeanException;
import javax.management.RuntimeMBeanException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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

    /** #478: a level the default handlers couldn't follow is applied, with the reason, as on one JVM (H7, H13). */
    @Test
    void aStormReadThroughTheHubHasNoMessageText() {
        org.logaperture.control.jmx.StormData storm = new org.logaperture.control.jmx.StormData("com.acme.Svc",
                "ERROR", "java.io.IOException", "lost order <n> for <email>", List.of("com.acme.Svc.save(Svc.java:42)"),
                "ONGOING", "2026-12-15T10:00:00Z", "2026-12-15T10:05:00Z", null, 5_000, "the first record, in full",
                17, "system");
        org.logaperture.control.jmx.StormReportData read = HubEngine.withoutText(
                new org.logaperture.control.jmx.StormReportData(List.of(storm), 1, 1, "2026-12-15T09:00:00Z", 0, true,
                        null));
        org.logaperture.control.jmx.StormData left = read.getStorms().get(0);
        assertNull(left.getNormalizedMessage(), "M11, C13");
        assertNull(left.getFirstOccurrence());
        assertEquals(List.of("com.acme.Svc.save(Svc.java:42)"), left.getTopFrames());
        assertEquals(5_000, left.getEventCount());
        assertEquals("java.io.IOException", left.getThrowableClass());
    }

    @Test
    void aLevelTheHandlersCouldntFollowIsAppliedWithTheReason() {
        NodeEngine.Outcome off = HubEngine.followDenied("-Dlogaperture.followHandlers=false");
        assertEquals(Result.APPLIED, off.result());
        assertEquals("handlers-not-following", off.code());
        assertEquals("the default handlers didn't follow: following is turned off on this node "
                + "(-Dlogaperture.followHandlers=false).", off.message());
        assertEquals("the default handlers didn't follow: the node's policy doesn't grant handler.lower.",
                HubEngine.followDenied("HANDLER_LOWER").message());
    }

    /** doc/specs/hub-wildfly.md W3: platform name, then jboss.node.name, then the host name. */
    @Test
    void aNodeIsNamedByItsPlatformThenItsWildFlyNodeNameThenItsHost() {
        java.util.function.Supplier<String> host = () -> "vm-7";
        assertEquals("orders-5f8c9", HubEngine.instanceName(java.util.Optional.of(new org.logaperture.core.InstanceName(
                "orders-5f8c9", org.logaperture.core.InstanceName.KUBERNETES)), "server-two", host));
        assertEquals("server-two", HubEngine.instanceName(java.util.Optional.empty(), "server-two", host));
        assertEquals("server_two", HubEngine.instanceName(java.util.Optional.empty(), " server two ", host));
        assertEquals("vm-7", HubEngine.instanceName(java.util.Optional.empty(), null, host));
        assertEquals("vm-7", HubEngine.instanceName(java.util.Optional.empty(), " ", host));
    }

    /** doc/specs/hub-wildfly.md W4: a re-apply finds the fleet setting it re-applies, a rule by its id. */
    @Test
    void aReapplyFindsTheFleetSettingItRestores() {
        java.util.Map<String, String> levels = java.util.Map.of("com.acme", "fleet=orders revision=1 operator=dana");
        java.util.Map<String, String> rules = java.util.Map.of("r-6e7d", "fleet=orders revision=2 operator=dana");

        assertEquals("fleet=orders revision=1 operator=dana",
                HubEngine.standingDetail(levels, rules, "com.acme", "DEBUG"));
        assertEquals("fleet=orders revision=2 operator=dana",
                HubEngine.standingDetail(levels, rules, "com.acme", "r-6e7d (drop)"));
        assertEquals("fleet=orders revision=1 operator=dana",
                HubEngine.standingDetail(levels, rules, "com.acme", "r-6e7dx (drop)"), "another rule's id isn't this one");
        assertEquals(null, HubEngine.standingDetail(levels, rules, "com.other", "DEBUG"));
    }
}
