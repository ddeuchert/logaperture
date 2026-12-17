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

import org.junit.jupiter.api.Test;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.net.ServerSocket;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** doc/specs/hub.md "Why a node isn't connected, in plain words" (issue #486). */
class HubLinkReasonsTest {

    @Test
    void eachKnownCause_isSaidInPlainWords() {
        assertEquals("the hub isn't accepting connections",
                HubLink.plainReason(new ConnectException().initCause(new ClosedChannelException())));
        assertEquals("nothing answered at that address: the host may be off or unreachable",
                HubLink.plainReason(new HttpConnectTimeoutException("HTTP connect timed out")));
        assertEquals("nothing answered at that address: the host may be off or unreachable", HubLink.plainReason(
                new ConnectException("No route to host").initCause(new NoRouteToHostException("No route to host"))),
                "a host off on the same subnet: no ARP answer");
        assertEquals("the hub didn't answer in time", HubLink.plainReason(new HttpTimeoutException("request timed out")));
        assertEquals("the hub closed the connection", HubLink.plainReason(
                new IOException("HTTP/1.1 header parser received no bytes", new EOFException("EOF reached while reading"))));
        assertEquals("something else", HubLink.plainReason(new IOException("something else")), "the JDK's own words");
        assertEquals("ClosedChannelException", HubLink.plainReason(new IOException(null, new ClosedChannelException())),
                "a name, when there is nothing better");
    }

    /** The JDK's real answer for a port nobody listens on, not a hand-built one. */
    @Test
    void aRealRefusedConnection_isSaidInPlainWords() throws Exception {
        int free;
        try (ServerSocket socket = new ServerSocket(0)) {
            free = socket.getLocalPort();
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + free + "/"))
                .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.noBody()).build();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        try {
            http.sendAsync(request, HttpResponse.BodyHandlers.discarding()).get();
            throw new AssertionError("something answered on port " + free);
        } catch (ExecutionException e) {
            assertEquals("the hub isn't accepting connections", HubLink.plainReason(e.getCause()));
        }
    }

    @Test
    void theLine_saysTheNodeKeepsItsSettingsAndTriesAgain() {
        assertEquals("not connected to hub 10.60.2.10:8443: the hub isn't accepting connections. Keeping the current "
                + "settings and trying again.", HubLink.notConnected("10.60.2.10:8443", "the hub isn't accepting connections"));
        assertEquals("not connected to hub 10.1.0.4:8443: The join token isn't one hub prod-hub accepts. (bad-token). "
                + "Keeping the current settings and trying again.",
                HubLink.notConnected("10.1.0.4:8443", "The join token isn't one hub prod-hub accepts. (bad-token)"));
    }
}
