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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.logaperture.hub.client.HubLink;
import org.logaperture.hub.client.HubSettings;
import org.logaperture.hub.client.NodeEngine;
import org.logaperture.hub.protocol.Messages.Result;
import org.logaperture.hub.protocol.Messages.Status;
import org.logaperture.hub.protocol.Setting;

import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The node client against a real hub over TLS (doc/specs/hub.md "The connection", S2, S2.1, #4, #5, C9): join,
 * snapshots on change, goodbye, wrong pin and token, and a hub restart.
 */
class NodeLinkTest {

    private static final String TOKEN = "join-token-0123456789";

    @TempDir
    Path temp;

    private Path keystore;
    private Path passwordFile;
    private Path storage;
    private Path tokenFile;
    private int port;
    private Hub hub;
    private Listener listener;
    private final List<HubLink> links = new ArrayList<>();

    /** An engine that records levels by logger and rules by id. */
    static final class RecordingEngine implements NodeEngine {
        final Map<String, String> levels = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();

        @Override
        public Identity identity() {
            return new Identity("orders-0", "1.1.0", "21", "agent", "none", List.of("jul"), true);
        }

        @Override
        public Outcome apply(Setting setting, Duration timeLeft, long revision) {
            calls.add("apply " + setting.logger() + " " + setting.level());
            levels.put(setting.logger(), setting.level());
            return Outcome.applied();
        }

        @Override
        public Outcome remove(Setting setting, long revision, String request, String operator) {
            calls.add("remove " + setting.logger());
            levels.remove(setting.logger());
            return Outcome.applied();
        }

        @Override
        public String effectiveLevel(String logger) {
            return levels.getOrDefault(logger, "INFO");
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        Log.to(new PrintStream(OutputStream.nullOutputStream()));
        keystore = temp.resolve("hub.p12");
        passwordFile = Files.writeString(temp.resolve("hub.pw"), "changeit\n");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "hub", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=hub",
                "-validity", "30", "-storetype", "PKCS12", "-keystore", keystore.toString(), "-storepass", "changeit")
                .redirectErrorStream(true).start();
        assertEquals(0, keytool.waitFor(), new String(keytool.getInputStream().readAllBytes()));
        storage = Files.createDirectories(temp.resolve("state"));
        new Storage(storage).setUp();
        tokenFile = Files.writeString(temp.resolve("node-token"), TOKEN + "\n");
        Files.writeString(temp.resolve("tokens"), TOKEN + "\n");
        startHub(0);
    }

    private void startHub(int onPort) throws Exception {
        HubConfig config = new HubConfig("test-hub", new InetSocketAddress("127.0.0.1", onPort), keystore,
                passwordFile, storage, Duration.ofMillis(100), Duration.ofSeconds(2), Duration.ofMillis(100),
                new HubConfig.NodeSettings(temp.resolve("tokens"), Duration.ofSeconds(2), Duration.ofSeconds(5), 100,
                        1000, 5000));
        Tls tls = Tls.load(keystore, passwordFile);
        Hub.Exit noExit = (code, why) -> { };
        hub = new Hub(config, new Storage(storage), "1.1.0", List.of(tls.pin()), "127.0.0.1", false, noExit);
        hub.start();
        listener = Listener.start(config.listen(), tls, hub::live, hub::ready, hub.nodes());
        port = listener.port();
    }

    private void stopHub() {
        listener.stop();
        hub.close();
    }

    @AfterEach
    void tearDown() {
        links.forEach(HubLink::stop);
        stopHub();
    }

    private HubLink link(String fleet, List<String> pins, NodeEngine engine, List<String> reports) throws Exception {
        HubSettings settings = HubSettings.check("https://127.0.0.1:" + port + "/?fleet=" + fleet, pins,
                tokenFile.toString(), null);
        HubLink link = HubLink.start(settings, engine, reports::add, System::getenv);
        links.add(link);
        return link;
    }

    private String pin() throws Exception {
        return Tls.load(keystore, passwordFile).pin();
    }

    private static Setting level(String logger, String level) {
        return new Setting("s-" + logger.replace('.', '-'), Setting.Kind.LEVEL, logger, level, null, null, 0, false,
                Setting.Tier.STICKY, null, "incident", "alice", System.currentTimeMillis());
    }

    private static void await(BooleanSupplier condition, Object about) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out: " + about);
            }
            Thread.sleep(20);
        }
    }

    @Test
    void aNodeJoinsTakesChangesAndSaysGoodbye() throws Exception {
        RecordingEngine engine = new RecordingEngine();
        List<String> reports = new CopyOnWriteArrayList<>();
        HubLink link = link("Orders", List.of(pin()), engine, reports);
        await(() -> hub.nodes().connected("orders") == 1 && !reports.isEmpty(), reports);
        assertTrue(reports.get(0).startsWith("connected to fleet Orders on hub test-hub at 127.0.0.1:"), reports.get(0));

        long start = System.nanoTime();
        hub.saveFleet("Orders", List.of(level("com.acme", "DEBUG")));
        await(() -> "DEBUG".equals(engine.levels.get("com.acme")), engine.calls);
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(millis < 1500, "a held poll carries the change at once, not at the end of its hold: " + millis);

        await(() -> {
            Status status = hub.nodes().statuses("orders").get(link.nodeId());
            return status != null && status.revision() == 1 && !status.results().isEmpty();
        }, hub.nodes().statuses("orders"));
        Status status = hub.nodes().statuses("orders").get(link.nodeId());
        assertEquals(Result.APPLIED, status.results().get(0).result());
        assertEquals("DEBUG", status.effective().get(0).level());

        hub.saveFleet("Orders", List.of());
        await(() -> !engine.levels.containsKey("com.acme"), engine.calls);

        link.stop();
        links.remove(link);
        assertEquals(0, hub.nodes().connected("orders"), "the goodbye ends the session at once (C9)");
        assertEquals(1, hub.status().getFleets().size(), "the fleet was created by the join");
    }

    /**
     * C9: a stop says goodbye wherever it lands in a held poll, and reports nothing more. Issue #461 was a race here:
     * the stop's cancel could fail the poll on the link thread as an ordinary error, which cleared the session before
     * the stop read it. That window, seen once in CI on JDK 17, is too narrow to hit from a test (400 stops didn't),
     * so this guards the promise rather than reproducing the race.
     */
    @Test
    void aStopDuringAHeldPollAlwaysSaysGoodbye() throws Exception {
        for (int i = 0; i < 40; i++) {
            List<String> reports = new CopyOnWriteArrayList<>();
            HubLink link = link("Orders", List.of(pin()), new RecordingEngine(), reports);
            await(() -> hub.nodes().connected("orders") == 1 && !reports.isEmpty(), reports);
            Thread.sleep(i % 8 * 15);
            link.stop();
            links.remove(link);
            assertEquals(0, hub.nodes().connected("orders"), "stop " + i + ": the goodbye ends the session (C9)");
            assertEquals(1, reports.size(), "stop " + i + ": a stop reports nothing more: " + reports);
        }
    }

    @Test
    void aWrongPinIsRefusedBeforeTheTokenIsSent() throws Exception {
        List<String> reports = new CopyOnWriteArrayList<>();
        String other = "sha256/" + Base64.getEncoder().encodeToString(new byte[32]);
        link("Orders", List.of(other), new RecordingEngine(), reports);
        await(() -> !reports.isEmpty(), reports);
        assertTrue(reports.get(0).contains("isn't one of the pinned keys"), reports.get(0));
        assertEquals(List.of(), hub.status().getFleets(), "nothing reached the hub");
    }

    @Test
    void aSparePinIsEnough() throws Exception {
        String other = "sha256/" + Base64.getEncoder().encodeToString(new byte[32]);
        link("Orders", List.of(other, pin()), new RecordingEngine(), new CopyOnWriteArrayList<>());
        await(() -> hub.nodes().connected("orders") == 1, "join with the second pin");
    }

    @Test
    void aWrongTokenIsRefused() throws Exception {
        Files.writeString(tokenFile, "not-the-join-token-xyz\n");
        List<String> reports = new CopyOnWriteArrayList<>();
        link("Orders", List.of(pin()), new RecordingEngine(), reports);
        await(() -> !reports.isEmpty(), reports);
        assertTrue(reports.get(0).contains("bad-token"), reports.get(0));
    }

    @Test
    void aNodeKeepsItsSettingsThroughAHubRestartAndJoinsAgain() throws Exception {
        RecordingEngine engine = new RecordingEngine();
        List<String> reports = new CopyOnWriteArrayList<>();
        link("Orders", List.of(pin()), engine, reports);
        await(() -> hub.nodes().connected("orders") == 1, reports);
        hub.saveFleet("Orders", List.of(level("com.acme", "DEBUG")));
        await(() -> "DEBUG".equals(engine.levels.get("com.acme")), engine.calls);

        int samePort = port;
        stopHub();
        await(() -> reports.size() >= 2, reports);
        assertTrue(reports.get(reports.size() - 1).startsWith("not connected to hub"), reports.toString());
        assertEquals("DEBUG", engine.levels.get("com.acme"), "#5: kept while the hub is away");

        engine.calls.clear();
        startHub(samePort);
        await(() -> hub.nodes().connected("orders") == 1, reports);
        Thread.sleep(300);
        assertEquals(List.of(), engine.calls, "the same settings after the restart: nothing to apply (#4)");
        assertEquals("DEBUG", engine.levels.get("com.acme"));
    }
}
