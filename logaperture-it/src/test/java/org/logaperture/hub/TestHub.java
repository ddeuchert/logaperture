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

import org.logaperture.hub.control.HubControl;

import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A real hub in the test's JVM, over TLS on a free port, registered as HubMain registers it, so the real
 * {@code logctl} reaches it by attaching to the test's JVM (doc/specs/hub.md slice 3). Polls are held 1 s, and a silent
 * node is dropped only after 60 s, so a node that leaves within a test's wait said goodbye (C9).
 */
final class TestHub implements AutoCloseable {

    static final String TOKEN = "join-token-0123456789";

    final Hub hub;
    final Listener listener;
    final String pin;
    final Path storage;

    private TestHub(Hub hub, Listener listener, String pin, Path storage) {
        this.hub = hub;
        this.listener = listener;
        this.pin = pin;
        this.storage = storage;
    }

    static TestHub start(Path scratch) throws Exception {
        Log.to(new PrintStream(OutputStream.nullOutputStream()));
        Path keystore = scratch.resolve("hub.p12");
        Path passwordFile = Files.writeString(scratch.resolve("hub.pw"), "changeit\n");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "hub", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=hub",
                "-validity", "30", "-storetype", "PKCS12", "-keystore", keystore.toString(), "-storepass", "changeit")
                .redirectErrorStream(true).start();
        assertEquals(0, keytool.waitFor(), new String(keytool.getInputStream().readAllBytes()));
        Path storage = Files.createDirectories(scratch.resolve("state"));
        new Storage(storage).setUp();
        Files.writeString(scratch.resolve("tokens"), TOKEN + "\n");
        HubConfig config = new HubConfig("it-hub", new InetSocketAddress("127.0.0.1", 0), keystore, passwordFile,
                storage, Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(1),
                new HubConfig.NodeSettings(scratch.resolve("tokens"), Duration.ofSeconds(2), Duration.ofSeconds(60),
                        100, 1000, 5000));
        Tls tls = Tls.load(keystore, passwordFile);
        Hub.Exit noExit = (code, why) -> { };
        Hub hub = new Hub(config, new Storage(storage), "it", List.of(tls.pin()), "127.0.0.1", false, noExit);
        hub.start();
        Listener listener = Listener.start(config.listen(), tls, hub::live, hub::ready, hub.nodes());
        ManagementFactory.getPlatformMBeanServer().registerMBean(hub, HubControl.OBJECT_NAME);
        return new TestHub(hub, listener, tls.pin(), storage);
    }

    /** The address a node of {@code fleet} is given. */
    String url(String fleet) {
        return "https://127.0.0.1:" + listener.port() + "/?fleet=" + fleet;
    }

    @Override
    public void close() {
        listener.stop();
        hub.close();
        try {
            ManagementFactory.getPlatformMBeanServer().unregisterMBean(HubControl.OBJECT_NAME);
        } catch (javax.management.JMException e) {
            // not registered
        }
    }
}
