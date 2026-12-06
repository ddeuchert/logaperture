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
package org.logaperture.hub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.logaperture.hub.control.HubControl;
import org.logaperture.hub.control.HubControlMXBean;
import org.logaperture.hub.control.HubStatusData;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.Messages;
import org.logaperture.hub.protocol.Protocol;

import javax.management.JMX;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The launcher, end to end in this JVM: a real key, the HTTPS listener and the registered control surface. */
class HubMainTest {

    @TempDir
    Path temp;

    @Test
    void startsInMaintenanceThenServesOnceSetUp() throws Exception {
        Log.to(new PrintStream(OutputStream.nullOutputStream()));
        Path keystore = temp.resolve("hub.p12");
        Path passwordFile = Files.writeString(temp.resolve("hub.pw"), "changeit\n");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "hub", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=hub.invalid",
                "-ext", "SAN=ip:127.0.0.1", "-validity", "30", "-storetype", "PKCS12", "-keystore", keystore.toString(), "-storepass", "changeit")
                .redirectErrorStream(true).start();
        assertEquals(0, keytool.waitFor(), new String(keytool.getInputStream().readAllBytes()));
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Path storage = Files.createDirectories(temp.resolve("disk/state"));
        Files.writeString(temp.resolve("tokens"), "join-token-0123456789\n");
        Path config = Files.writeString(temp.resolve("hub.conf"), "name=test-hub\nlisten=127.0.0.1:" + port
                + "\ntls.keystore=hub.p12\ntls.keystore.password-file=hub.pw\nstorage=disk/state\ntokens.file=tokens\n"
                + "storage.check.every=100ms\nstorage.check.limit=2s\nmaintenance.recheck.every=100ms\n"
                + "poll.hold=300ms\nnodes.drop-after=2s\n");

        AtomicReference<Integer> exitCode = new AtomicReference<>();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Runnable runHub = () -> exitCode.set(HubMain.run(new String[] {"--config", config.toString()},
                new PrintStream(OutputStream.nullOutputStream()), new PrintStream(err)));
        Thread hubThread = new Thread(runHub, "test-hub");
        hubThread.setDaemon(true);
        hubThread.start();

        HttpClient client = HttpClient.newBuilder().sslContext(trusting(keystore)).build();
        URI ready = URI.create("https://127.0.0.1:" + port + "/ready");
        URI live = URI.create("https://127.0.0.1:" + port + "/live");
        waitFor(() -> System.getProperty(HubControl.VERSION_PROPERTY) != null, err);
        try {
            assertEquals("test-hub", System.getProperty(HubControl.NAME_PROPERTY));
            HubControlMXBean control = JMX.newMXBeanProxy(ManagementFactory.getPlatformMBeanServer(),
                    HubControl.OBJECT_NAME, HubControlMXBean.class);
            waitFor(() -> status(client, live) == 200, err);
            assertEquals(503, status(client, ready), "Q7.6: not ready in maintenance");

            HubStatusData status = control.status();
            assertEquals(HubStatusData.MAINTENANCE, status.getState());
            assertEquals("not-set-up", status.getProblems().get(0).getCode());
            assertEquals(List.of(expectedPin(keystore)), status.getKeyPins());

            control.setup(true);
            control.serve();
            assertEquals(200, status(client, ready));
            assertTrue(Files.exists(storage.resolve(Storage.MARKER)));

            // A node joins over HTTPS, and its poll is held for poll.hold, then answered from another thread.
            HttpResponse<String> joined = post(client, port, Protocol.JOIN_PATH, null, new Messages.Join("Orders",
                    "n-1", "r-1", "orders-0", "1.1.0", "21", "agent", "none", List.of("jul"),
                    List.of(Protocol.CAPABILITY_LEVELS)).toJson());
            assertEquals(200, joined.statusCode(), joined.body());
            Messages.Joined reply = Messages.Joined.read(Json.parseObject(joined.body()));
            String secret = joined.headers().firstValue(Protocol.SECRET_HEADER).orElseThrow();
            assertEquals(1, reply.snapshot().sequence());
            long start = System.nanoTime();
            HttpResponse<String> polled = post(client, port, Protocol.POLL_PATH, secret, new Messages.Poll("Orders",
                    "n-1", reply.session(), "r-2", Messages.Status.none()).toJson());
            long heldMillis = (System.nanoTime() - start) / 1_000_000;
            assertEquals(200, polled.statusCode(), polled.body());
            assertTrue(heldMillis >= 250, "held for about poll.hold, not answered at once: " + heldMillis + " ms");
            assertEquals(1, control.status().getFleets().get(0).getNodes());
            assertEquals("Orders", control.status().getFleets().get(0).getName());
            HttpResponse<String> badToken = client.send(HttpRequest.newBuilder(
                    URI.create("https://127.0.0.1:" + port + Protocol.JOIN_PATH))
                    .header("Authorization", "Bearer not-the-token-at-all")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badToken.statusCode(), "the message is read first: " + badToken.body());
        } finally {
            ManagementFactory.getPlatformMBeanServer().unregisterMBean(HubControl.OBJECT_NAME);
            System.clearProperty(HubControl.VERSION_PROPERTY);
            System.clearProperty(HubControl.NAME_PROPERTY);
        }
    }

    private static HttpResponse<String> post(HttpClient client, int port, String path, String secret,
            java.util.Map<String, Object> body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer join-token-0123456789")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body)));
        if (secret != null) {
            request.header(Protocol.SECRET_HEADER, secret);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String expectedPin(Path keystore) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(keystore)) {
            store.load(in, "changeit".toCharArray());
        }
        Certificate certificate = store.getCertificate("hub");
        return Tls.pin(certificate.getPublicKey().getEncoded());
    }

    private static int status(HttpClient client, URI uri) {
        try {
            return client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.discarding())
                    .statusCode();
        } catch (Exception e) {
            return -1;
        }
    }

    private static void waitFor(java.util.function.BooleanSupplier condition, ByteArrayOutputStream err)
            throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out; hub said: " + err);
            }
            Thread.sleep(20);
        }
    }

    /** Trusts only the hub's own certificate, which names 127.0.0.1, with the JDK's usual checks. */
    private static SSLContext trusting(Path keystore) throws Exception {
        KeyStore hub = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(keystore)) {
            hub.load(in, "changeit".toCharArray());
        }
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("hub", hub.getCertificate("hub"));
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }
}
