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

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * doc/specs/hub.md slice 5: the Quarkus extension as a managed node, in the sample application built as a packaged jar
 * ({@code java -jar quarkus-run.jar}, production mode), against a real hub in this JVM. Runs only under the
 * {@code quarkus} profile, which builds the sample. Dev and test mode, where the client is off unless opted in (Q9),
 * are covered by ExtensionEngineTest.
 */
class ManagedQuarkusIT {

    private static final String WORKER = "org.logaperture.sample.quarkus.Worker";

    @TempDir
    Path scratch;

    private final HttpClient http = HttpClient.newHttpClient();
    private Path runJar;
    private TestHub testHub;
    private Path tokenFile;
    private Process app;
    private Path output;
    private int port;

    @BeforeEach
    void start() throws Exception {
        String run = System.getProperty("logaperture.quarkus.extension.run.jar", "");
        assumeTrue(!run.isBlank(), "the quarkus profile is not active");
        runJar = Path.of(run);
        assumeTrue(Files.exists(runJar), runJar + " has not been built");
        testHub = TestHub.start(scratch);
        tokenFile = Files.writeString(scratch.resolve("node-token"), TestHub.TOKEN + "\n");
    }

    @AfterEach
    void stop() {
        if (app != null) {
            app.destroyForcibly();
        }
        if (testHub != null) {
            testHub.close();
        }
    }

    @Test
    void theExtensionJoinsItsFleet_followsIt_andSaysGoodbye() throws Exception {
        app = startApp(List.of(), "-Dquarkus.logaperture.hub.url=" + testHub.url("Orders"),
                "-Dquarkus.logaperture.hub.pins=" + testHub.pin,
                "-Dquarkus.logaperture.hub.token-file=" + tokenFile, "-Dquarkus.log.console.level=INFO");
        await(() -> testHub.hub.nodes().connected("orders") == 1 && output().contains("connected to fleet Orders"),
                "the node joins");
        assertTrue(output().contains("managed by hub 127.0.0.1:" + testHub.listener.port() + ", fleet Orders"),
                output());

        Ran refused = logctl("--pid", Long.toString(app.pid()), "status");
        assertEquals(6, refused.exitCode(), refused.stdout() + refused.stderr());
        assertTrue(refused.stderr().contains("is managed by LogAperture Hub (fleet Orders"), refused.stderr());

        String self = Long.toString(ProcessHandle.current().pid());
        Ran set = logctl("--pid", self, "--fleet", "Orders", "set", "logger", WORKER, "TRACE", "for", "5m");
        assertEquals(0, set.exitCode(), set.stdout() + set.stderr());
        await(() -> get("/log?tag=fleet").contains("trace=true"), "the fleet's TRACE reaches the application");
        Ran handlers = logctl("--pid", self, "--fleet", "Orders", "list", "handlers");
        assertTrue(handlers.stdout().contains("follows " + WORKER), "the console follows (#488): " + handlers.stdout());

        Ran doctor = logctl("--pid", self, "--fleet", "Orders", "doctor");
        assertEquals(0, doctor.exitCode(), doctor.stdout() + doctor.stderr());
        assertTrue(doctor.stdout().contains("Connected to fleet Orders on hub it-hub"), doctor.stdout());

        assertFalse(Files.exists(scratch.resolve("app-home").resolve("instances")), "no state file (#15)");

        app.destroy(); // SIGTERM: Quarkus runs the extension's stop, which stops the client first (Q9)
        assertTrue(app.waitFor(30, TimeUnit.SECONDS), output());
        await(() -> testHub.hub.nodes().connected("orders") == 0, "the goodbye ends the session (C9)");
    }

    /**
     * #525: on a small machine the agent joins, and takes the fleet's level, before Quarkus has set up its handlers.
     * The console follows the level once they are there, audited once. Quarkus is held up here by a configuration
     * source that answers only when the node has joined.
     */
    @Test
    void aNodeThatJoinsBeforeQuarkusLoggingIsReady_hasTheConsoleFollowTheFleetsLevel() throws Exception {
        String agent = "-javaagent:" + System.getProperty("logaperture.agent.jar") + "=--hub=" + testHub.url("Orders")
                + ",--hub-pin=" + testHub.pin + ",--hub-token-file=" + tokenFile;
        String console = "-Dquarkus.log.console.level=INFO";
        app = startApp(List.of(agent), console);
        await(() -> testHub.hub.nodes().connected("orders") == 1, "the node joins");
        String self = Long.toString(ProcessHandle.current().pid());
        Ran set = logctl("--pid", self, "--fleet", "Orders", "set", "logger", WORKER, "TRACE", "sticky");
        assertEquals(0, set.exitCode(), set.stdout() + set.stderr());
        app.destroy();
        assertTrue(app.waitFor(30, TimeUnit.SECONDS), output());
        await(() -> testHub.hub.nodes().connected("orders") == 0, "the node leaves");

        AtomicBoolean joinedFirst = new AtomicBoolean();
        HttpServer slowConfig = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpHandler answerOnceJoined = exchange -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!output().contains("connected to fleet Orders") && System.nanoTime() < deadline) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            }
            joinedFirst.set(output().contains("connected to fleet Orders"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        };
        slowConfig.createContext("/", answerOnceJoined);
        slowConfig.start();
        try {
            app = startApp(List.of(agent), console, "-Dquarkus.config.locations=http://127.0.0.1:"
                    + slowConfig.getAddress().getPort() + "/slow.properties");
            assertTrue(joinedFirst.get(), "the node joined before Quarkus had its configuration: " + output());
            await(() -> output().contains("follows " + WORKER), "the console follows");
            Thread.sleep(1_500); // several of the startup sweeps, every 250 ms
        } finally {
            slowConfig.stop(0);
        }
        assertEquals(1, output().lines().filter(line -> line.contains("handler=console")
                && line.contains("follows " + WORKER)).count(), output());
        assertTrue(get("/log?tag=again").contains("trace=true"), "TRACE reaches the application");
        await(() -> output().contains("again"), "and the console");
    }

    /**
     * #12: a blank address is still a hub setting: managed, never connected, said once, application up. It is the only
     * hub setting, and Quarkus reads a blank value as none, so only the scan of the configuration's names finds it.
     */
    @Test
    void aBlankAddressAlone_stillManages() throws Exception {
        app = startApp(List.of(), "-Dquarkus.logaperture.hub.url=");
        await(() -> output().contains("quarkus.logaperture.hub.url needs the hub's address"), "the problem is stated");
        Ran refused = logctl("--pid", Long.toString(app.pid()), "status");
        assertEquals(6, refused.exitCode(), refused.stdout() + refused.stderr());
        assertTrue(get("/log?tag=up").contains("trace="), "the application runs on");
    }

    /** #12, hub.routes: the agent wins; without its own --hub the JVM isn't managed, and doctor says so. */
    @Test
    void withTheAgentToo_theExtensionsHubIsIgnored_andDoctorSaysSo() throws Exception {
        app = startApp(List.of("-javaagent:" + System.getProperty("logaperture.agent.jar")),
                "-Dquarkus.logaperture.hub.url=" + testHub.url("Orders"),
                "-Dquarkus.logaperture.hub.pins=" + testHub.pin,
                "-Dquarkus.logaperture.hub.token-file=" + tokenFile);
        await(() -> output().contains("quarkus.logaperture.hub.* is ignored"), "the warning");
        assertTrue(output().contains("has no --hub, so this JVM isn't managed"), output());
        String pid = Long.toString(app.pid());
        await(() -> logctlQuietly("--pid", pid, "status").exitCode() == 0, "logctl finds the agent");
        Ran doctor = logctl("--pid", pid, "--json", "doctor");
        assertTrue(doctor.stdout().contains("\"hub.routes\""), doctor.stdout());
        assertTrue(doctor.stdout().contains("isn't managed: the agent runs it, without --hub"), doctor.stdout());
        assertEquals(0, testHub.hub.nodes().connected("orders"));
    }

    private Process startApp(List<String> jvmArgs, String... settings) throws Exception {
        port = freePort();
        output = scratch.resolve("app.out");
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java")
                .toString()));
        command.addAll(jvmArgs);
        command.addAll(List.of(settings));
        command.addAll(List.of("-Dquarkus.http.port=" + port, "-Dquarkus.http.host=127.0.0.1",
                "-Dquarkus.logaperture.home=" + scratch.resolve("app-home"), "-jar", runJar.toString()));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(output.toFile());
        builder.environment().keySet().removeAll(List.of("WEBSITE_INSTANCE_ID", "KUBERNETES_SERVICE_HOST"));
        Process started = builder.start();
        await(() -> started.isAlive() && get("/log?tag=ready").contains("trace="), "the application is ready");
        return started;
    }

    private String get(String path) {
        try {
            return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).body();
        } catch (IOException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    private String output() {
        try {
            return Files.readString(output);
        } catch (IOException e) {
            return "";
        }
    }

    private record Ran(int exitCode, String stdout, String stderr) {
    }

    private Ran logctl(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java")
                .toString(), "-Dlogaperture.home=" + scratch.resolve("cli-home"), "-jar",
                System.getProperty("logaperture.cli.jar")));
        command.addAll(List.of(args));
        Path out = Files.createTempFile(scratch, "logctl", ".out");
        Path err = Files.createTempFile(scratch, "logctl", ".err");
        Process process = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile())
                .start();
        assertTrue(process.waitFor(90, TimeUnit.SECONDS), "logctl timed out");
        return new Ran(process.exitValue(), Files.readString(out), Files.readString(err));
    }

    private Ran logctlQuietly(String... args) {
        try {
            return logctl(args);
        } catch (Exception e) {
            return new Ran(-1, "", e.toString());
        }
    }

    private void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting until " + what + "; the application wrote:\n" + output());
            }
            Thread.sleep(100);
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
