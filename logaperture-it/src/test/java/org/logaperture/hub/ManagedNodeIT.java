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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.logaperture.hub.control.HubControl;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.Messages.Result;
import org.logaperture.hub.protocol.Messages.SettingResult;
import org.logaperture.hub.protocol.Messages.Status;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * doc/specs/hub.md slice 2, end to end: an application started with the real agent jar and {@code --hub} joins a real
 * hub over TLS, takes the fleet's settings, reports how they went, is refused by {@code logctl}, keeps no state file,
 * and says goodbye when it stops. Once for each backend a managed node can have (C12). The hub runs in this JVM, in
 * its own package, because fleet changes from {@code logctl} come in slice 3. No Docker needed.
 */
class ManagedNodeIT {

    private static final String TOKEN = "join-token-0123456789";

    private static final String JUL_FIXTURE = """
            public class JulFixture {
                public static void main(String[] args) throws Exception {
                    for (java.util.logging.Handler handler : java.util.logging.Logger.getLogger("").getHandlers()) {
                        handler.setLevel(java.util.logging.Level.ALL);
                    }
                    java.util.logging.Logger logger = java.util.logging.Logger.getLogger("com.acme.Fixture");
                    Fixture.run(debug -> logger.fine(debug), info -> logger.info(info));
                }
            }
            """;

    private static final String LOGBACK_FIXTURE = """
            public class LogbackFixture {
                public static void main(String[] args) throws Exception {
                    org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger("com.acme.Fixture");
                    Fixture.run(logger::debug, logger::info);
                }
            }
            """;

    private static final String LOG4J_FIXTURE = """
            public class Log4jFixture {
                public static void main(String[] args) throws Exception {
                    org.apache.logging.log4j.Logger logger = org.apache.logging.log4j.LogManager.getLogger("com.acme.Fixture");
                    Fixture.run(logger::debug, logger::info);
                }
            }
            """;

    /** Logs a DEBUG {@code detail} and an INFO {@code noise} line ten times a second, until a line on stdin. */
    private static final String FIXTURE = """
            public class Fixture {
                static void run(java.util.function.Consumer<String> debug, java.util.function.Consumer<String> info)
                        throws Exception {
                    java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
                    Runnable waitForStop = () -> {
                        try {
                            System.in.read();
                        } catch (java.io.IOException e) {
                            // stop anyway
                        }
                        stop.set(true);
                    };
                    Thread stopper = new Thread(waitForStop);
                    stopper.setDaemon(true);
                    stopper.start();
                    System.out.println("fixture-started");
                    for (int n = 0; !stop.get(); n++) {
                        debug.accept("detail " + n);
                        info.accept("noise " + n);
                        Thread.sleep(100);
                    }
                }
            }
            """;

    private static final String LOGBACK_XML = """
            <configuration>
              <appender name="OUT" class="ch.qos.logback.core.ConsoleAppender">
                <encoder><pattern>%level %logger %msg%n</pattern></encoder>
              </appender>
              <root level="INFO"><appender-ref ref="OUT"/></root>
            </configuration>
            """;

    private static final String LOG4J2_XML = """
            <Configuration>
              <Appenders>
                <Console name="OUT" target="SYSTEM_OUT"><PatternLayout pattern="%level %logger %msg%n"/></Console>
              </Appenders>
              <Loggers><Root level="INFO"><AppenderRef ref="OUT"/></Root></Loggers>
            </Configuration>
            """;

    @TempDir
    Path scratch;

    private Hub hub;
    private Listener listener;
    private String pin;
    private Process app;
    private Path output;

    @BeforeEach
    void startHub() throws Exception {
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
        pin = tls.pin();
        Hub.Exit noExit = (code, why) -> { };
        hub = new Hub(config, new Storage(storage), "it", List.of(pin), "127.0.0.1", false, noExit);
        hub.start();
        listener = Listener.start(config.listen(), tls, hub::live, hub::ready, hub.nodes());
        // As HubMain does, so the real logctl reaches this hub by attaching to the test's JVM (slice 3).
        ManagementFactory.getPlatformMBeanServer().registerMBean(hub, HubControl.OBJECT_NAME);
    }

    @AfterEach
    void stop() {
        if (app != null) {
            app.destroyForcibly();
        }
        listener.stop();
        hub.close();
        try {
            ManagementFactory.getPlatformMBeanServer().unregisterMBean(HubControl.OBJECT_NAME);
        } catch (javax.management.JMException e) {
            // not registered: the hub didn't start
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"jul", "logback", "log4j2"})
    void aManagedNodeFollowsItsFleet(String backend) throws Exception {
        boolean rulesWork = !backend.equals("logback"); // #440
        app = startFixture(backend);
        String pid = Long.toString(app.pid());
        await(() -> hub.nodes().connected("orders") == 1 && output().contains("connected to fleet Orders"),
                "the node joins");
        assertTrue(output().contains("managed by hub 127.0.0.1:" + listener.port() + ", fleet Orders"), output());

        Ran refused = logctl("status", "--pid", pid);
        assertEquals(6, refused.exitCode(), refused.stdout() + refused.stderr());
        assertTrue(refused.stderr().contains("is managed by LogAperture Hub (fleet Orders on hub 127.0.0.1:"),
                refused.stderr());

        // Changes go through the real logctl, attached to this JVM, where the hub runs (doc/specs/hub.md slice 3).
        String self = Long.toString(ProcessHandle.current().pid());
        Ran set = logctl("--pid", self, "--fleet", "orders", "set", "logger", "com.acme", "DEBUG", "sticky",
                "--reason", "incident 42");
        assertEquals(0, set.exitCode(), set.stdout() + set.stderr());
        assertTrue(set.stdout().startsWith("Fleet Orders, revision 1 (saved).\n  com.acme → DEBUG (sticky)\n"),
                set.stdout());
        assertTrue(set.stdout().contains("1 of 1 connected node applied it."), set.stdout());
        await(() -> output().contains("com.acme.Fixture detail"), "DEBUG reaches the application's output");

        Ran drop = logctl("--pid", self, "--fleet", "Orders", "--json", "add", "rule", "drop", "com.acme",
                "--message-contains", "noise", "for", "5m");
        Map<String, Object> dropped = Json.parseObject(drop.stdout());
        String ruleId = (String) dropped.get("ruleId");
        assertTrue(ruleId.startsWith("r-"), drop.stdout());
        Map<String, Object> row = Json.asObject(Json.list(dropped, "nodes").get(0), "a node");
        Status status = awaitStatus(2);
        assertEquals(Result.APPLIED, status.results().stream().filter(r -> !r.id().equals(ruleId)).findFirst()
                .orElseThrow().result(), "the level");
        if (rulesWork) {
            assertEquals(0, drop.exitCode(), drop.stdout() + drop.stderr());
            assertEquals("applied", row.get("state"));
            assertEquals(Result.APPLIED, result(status, ruleId).result());
            int from = output().length();
            Thread.sleep(800);
            String since = output().substring(from);
            assertTrue(since.contains("com.acme.Fixture detail"), since);
            assertFalse(since.contains("com.acme.Fixture noise"), "the drop rule holds:\n" + since);
        } else {
            assertEquals(8, drop.exitCode(), "C7: saved, but not applied everywhere\n" + drop.stdout());
            assertEquals("partly", row.get("state"));
            assertTrue(((String) row.get("detail")).contains("rules-unsupported"), drop.stdout());
            assertEquals(Result.UNSUPPORTED, result(status, ruleId).result());
        }
        // Reads run on the node, through the hub, with logctl's own commands (doc/specs/hub.md slice 4).
        Ran read = logctl("--pid", self, "--fleet", "Orders", "status");
        assertEquals(0, read.exitCode(), read.stdout() + read.stderr());
        assertTrue(read.stdout().startsWith("=== "), read.stdout());
        assertTrue(read.stdout().contains("com.acme") && read.stdout().contains("STICKY"), read.stdout());
        assertFalse(read.stdout().contains("Storm detection"), "not on managed nodes (#10):\n" + read.stdout());
        assertTrue(read.stdout().endsWith("1 of 1 node done.\n"), read.stdout());
        Ran doctor = logctl("--pid", self, "--fleet", "Orders", "doctor");
        assertEquals(0, doctor.exitCode(), doctor.stdout() + doctor.stderr());
        assertTrue(doctor.stdout().contains("Connected to fleet Orders on hub it-hub at 127.0.0.1:"), doctor.stdout());
        assertTrue(doctor.stdout().contains(rulesWork ? "All 2 of the fleet's settings are applied."
                : "1 of 2 fleet settings isn't applied."), doctor.stdout());
        Ran loggers = logctl("--pid", self, "--fleet", "Orders", "--json", "list", "loggers", "com.acme");
        assertEquals(0, loggers.exitCode(), loggers.stdout() + loggers.stderr());
        Map<String, Object> document = Json.parseObject(loggers.stdout());
        assertEquals("Orders", document.get("fleet"));
        Map<String, Object> only = Json.asObject(Json.list(document, "instances").get(0), "an instance");
        assertEquals(0L, only.get("exitCode"), loggers.stdout());
        assertTrue(Json.write(only.get("result")).contains("\"com.acme\""), loggers.stdout());

        String request = (String) dropped.get("request");
        assertTrue(output().contains("source=hub") && output().contains("fleet=Orders revision=1 request="),
                "the node's audit line names the change (C17):\n" + output());
        if (rulesWork) {
            assertTrue(output().contains("fleet=Orders revision=2 request=" + request + " operator="), output());
        }
        List<String> audit = Files.readAllLines(scratch.resolve("state").resolve("audit").resolve("orders.log"));
        assertEquals(2, audit.size(), "the hub's audit file (C17)");
        assertTrue(audit.get(1).contains("\"request\":\"" + request + "\""), audit.get(1));

        Ran unknown = logctl("--pid", self, "--fleet", "Order", "reset", "loggers");
        assertEquals(2, unknown.exitCode());
        assertTrue(unknown.stderr().contains("Did you mean Orders?"), unknown.stderr());

        Ran reset = logctl("--pid", self, "--fleet", "Orders", "reset", "logger", "com.acme", "--include-sticky");
        assertEquals(0, reset.exitCode(), reset.stdout() + reset.stderr());
        awaitStatus(3);
        int from = output().length();
        await(() -> output().substring(from).contains("com.acme.Fixture noise"), "the drop rule is gone");
        int after = output().length();
        Thread.sleep(800);
        assertFalse(output().substring(after).contains("com.acme.Fixture detail"), "back to INFO:\n" + output());

        assertFalse(Files.exists(scratch.resolve("target-home/instances")), "a managed node keeps no state file");

        app.getOutputStream().write("stop\n".getBytes(StandardCharsets.UTF_8));
        app.getOutputStream().flush();
        assertTrue(app.waitFor(30, TimeUnit.SECONDS), output());
        // The hub drops a silent node only after 60 s here, so ending within await's 30 s proves the goodbye did it (C9).
        await(() -> hub.nodes().connected("orders") == 0, "the goodbye ends the session (C9)");
    }

    private Status awaitStatus(long revision) throws InterruptedException {
        await(() -> {
            Map<String, Status> statuses = hub.nodes().statuses("orders");
            return statuses.size() == 1 && statuses.values().iterator().next().revision() == revision;
        }, "the node reports revision " + revision);
        return hub.nodes().statuses("orders").values().iterator().next();
    }

    private static SettingResult result(Status status, String id) {
        return status.results().stream().filter(result -> result.id().equals(id)).findFirst().orElseThrow();
    }

    private Process startFixture(String backend) throws Exception {
        String main = switch (backend) {
            case "jul" -> "JulFixture";
            case "logback" -> "LogbackFixture";
            default -> "Log4jFixture";
        };
        String all = String.join(File.pathSeparator, jarOf(org.slf4j.Logger.class),
                jarOf(ch.qos.logback.classic.Logger.class), jarOf(ch.qos.logback.core.Appender.class),
                jarOf(org.apache.logging.log4j.LogManager.class), jarOf(org.apache.logging.log4j.core.Logger.class));
        String runtime = switch (backend) {
            case "jul" -> "";
            case "logback" -> String.join(File.pathSeparator, jarOf(org.slf4j.Logger.class),
                    jarOf(ch.qos.logback.classic.Logger.class), jarOf(ch.qos.logback.core.Appender.class));
            default -> String.join(File.pathSeparator, jarOf(org.apache.logging.log4j.LogManager.class),
                    jarOf(org.apache.logging.log4j.core.Logger.class));
        };
        Path classes = Files.createDirectories(scratch.resolve("classes"));
        Path sources = Files.createDirectories(scratch.resolve("src"));
        List<String> compile = new ArrayList<>(List.of("-cp", all, "-d", classes.toString()));
        for (String[] source : new String[][] {{"Fixture", FIXTURE}, {"JulFixture", JUL_FIXTURE},
                {"LogbackFixture", LOGBACK_FIXTURE}, {"Log4jFixture", LOG4J_FIXTURE}}) {
            compile.add(Files.writeString(sources.resolve(source[0] + ".java"), source[1]).toString());
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "these tests need a JDK");
        assertEquals(0, compiler.run(null, null, null, compile.toArray(new String[0])));
        Files.writeString(classes.resolve("logback.xml"), LOGBACK_XML);
        Files.writeString(classes.resolve("log4j2.xml"), LOG4J2_XML);
        Path tokenFile = Files.writeString(scratch.resolve("node-token"), TOKEN + "\n");

        String agent = "-javaagent:" + required("logaperture.agent.jar") + "=--hub=https://127.0.0.1:"
                + listener.port() + "/?fleet=Orders,--hub-pin=" + pin + ",--hub-token-file=" + tokenFile;
        output = scratch.resolve("fixture.out");
        ProcessBuilder builder = new ProcessBuilder(javaExecutable(), agent,
                "-Dlogaperture.home=" + scratch.resolve("target-home"),
                "-Djava.util.logging.SimpleFormatter.format=%4$s %3$s %5$s%n",
                "-cp", runtime.isEmpty() ? classes.toString() : classes + File.pathSeparator + runtime, main)
                .redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().keySet().removeAll(List.of("WEBSITE_INSTANCE_ID", "KUBERNETES_SERVICE_HOST"));
        return builder.start();
    }

    private String output() {
        try {
            return Files.readString(output);
        } catch (java.io.IOException e) {
            return "";
        }
    }

    private record Ran(int exitCode, String stdout, String stderr) {
    }

    private Ran logctl(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(javaExecutable(),
                "-Dlogaperture.home=" + scratch.resolve("cli-home"), "-jar", required("logaperture.cli.jar")));
        command.addAll(List.of(args));
        Path out = Files.createTempFile(scratch, "logctl", ".out");
        Path err = Files.createTempFile(scratch, "logctl", ".err");
        Process process = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile())
                .start();
        assertTrue(process.waitFor(90, TimeUnit.SECONDS), "logctl timed out");
        return new Ran(process.exitValue(), Files.readString(out), Files.readString(err));
    }

    private void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting until " + what + "; the application wrote:\n" + output());
            }
            Thread.sleep(50);
        }
    }

    private static String jarOf(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static String required(String property) {
        String value = System.getProperty(property);
        assertNotNull(value, property + " must be set (the failsafe configuration sets it)");
        return value;
    }
}
