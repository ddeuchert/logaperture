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
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * doc/specs/hub-wildfly.md (#473), end to end: a standalone WildFly started with {@code --hub} joins a real hub (in this
 * JVM, reached through Testcontainers' host access), takes the fleet's level and rule in the server's logging and in a
 * deployment's own Log4j 2, keeps them through a management-model change and {@code :reload}, is refused by
 * {@code logctl}, says goodbye when it stops and takes the settings again when it starts. The fleet level reaches the
 * console, so the console handler followed it (#478). Self-skips when Docker is absent.
 */
@Testcontainers(disabledWithoutDocker = true)
class WildFlyHubIT {

    private static final String DEPLOYMENTS = "/opt/jboss/wildfly/standalone/deployments";
    private static final String CLI = "/opt/jboss/wildfly/bin/jboss-cli.sh";
    /** Where the Log4j 2 deployment's own configuration writes. */
    private static final String L4J_LOG = "/opt/jboss/wildfly/standalone/log/l4j.log";
    private static final Pattern IMAGE_VERSION = Pattern.compile(":(?<major>\\d+)[\\w.]*-jdk\\d+$");
    /** WildFly 27 moved from javax.servlet to jakarta.servlet (issue #65). */
    private static final int FIRST_JAKARTA_NAMESPACE_MAJOR = 27;

    @TempDir
    Path scratch;

    private TestHub testHub;
    private GenericContainer<?> wildfly;

    @BeforeEach
    void start() throws Exception {
        testHub = TestHub.start(scratch);
        int port = testHub.listener.port();
        org.testcontainers.Testcontainers.exposeHostPorts(port);
        Path token = Files.writeString(scratch.resolve("join"), TestHub.TOKEN + "\n");

        String image = System.getProperty("logaperture.wildfly.image", "quay.io/wildfly/wildfly:26.1.3.Final-jdk17");
        Matcher version = IMAGE_VERSION.matcher(image);
        assertTrue(version.find(), "a recognizable WildFly version in " + image);
        boolean jakarta = Integer.parseInt(version.group("major")) >= FIRST_JAKARTA_NAMESPACE_MAJOR;

        // Appended to standalone.conf, as the guide says to: this image ignores JAVA_OPTS_APPEND, and a JAVA_OPTS of
        // our own would wipe its --add-opens (as WildFlyContainerIT does).
        String agentLine = "-javaagent:/opt/logaperture-agent.jar=--hub=https://host.testcontainers.internal:" + port
                + "/?fleet=Orders,--hub-pin=" + testHub.pin + ",--hub-token-file=/opt/hub-join"
                + " -Djboss.node.name=server-one -Dlogaperture.sweep.seconds=3";
        // Once only: the container is started again after :shutdown.
        String bootScript = "grep -q logaperture-agent \"$JBOSS_HOME/bin/standalone.conf\" || echo 'JAVA_OPTS=\"$JAVA_OPTS "
                + agentLine + "\"' >> \"$JBOSS_HOME/bin/standalone.conf\"; exec \"$JBOSS_HOME/bin/standalone.sh\" -b 0.0.0.0";
        wildfly = new GenericContainer<>(image)
                .withCopyFileToContainer(MountableFile.forHostPath(required("logaperture.agent.jar")),
                        "/opt/logaperture-agent.jar")
                .withCopyFileToContainer(MountableFile.forHostPath(required("logaperture.cli.jar")), "/opt/logctl.jar")
                .withCopyFileToContainer(MountableFile.forHostPath(token, 0644), "/opt/hub-join")
                .withCopyFileToContainer(MountableFile.forHostPath(buildFixtureWar(jakarta)),
                        DEPLOYMENTS + "/fixture.war")
                .withCopyFileToContainer(MountableFile.forHostPath(buildLog4jWar(jakarta)), DEPLOYMENTS + "/l4j.war")
                .withCommand("sh", "-c", bootScript)
                .withLogConsumer(frame -> System.out.print("[wildfly] " + frame.getUtf8String()))
                .waitingFor(Wait.forLogMessage(".*WFLYSRV0025.*", 1).withStartupTimeout(Duration.ofMinutes(3)));
        wildfly.start();
    }

    @AfterEach
    void stop() {
        if (wildfly != null) {
            wildfly.stop();
        }
        if (testHub != null) {
            testHub.close();
        }
    }

    @Test
    void aWildFlyServerIsManagedByItsFleet() throws Exception {
        await(() -> testHub.hub.nodes().connected("orders") == 1 && logs().contains("connected to fleet Orders"),
                "the server joins");
        assertTrue(logs().contains("active (WildFly): managed by hub host.testcontainers.internal:"), logs());

        ExecResult direct = wildfly.execInContainer("java", "-jar", "/opt/logctl.jar", "status");
        assertEquals(6, direct.getExitCode(), direct.getStdout() + direct.getStderr());
        assertTrue(direct.getStderr().contains("is managed by LogAperture Hub (fleet Orders"), direct.getStderr());

        // The level reaches the console: CONSOLE is at INFO, so it shows DEBUG only by following (#478).
        String self = Long.toString(ProcessHandle.current().pid());
        Ran set = logctl("--pid", self, "--fleet", "Orders", "set", "logger", "com.acme", "DEBUG", "for", "10m",
                "--reason", "incident 42");
        assertEquals(0, set.exitCode(), set.stdout() + set.stderr());
        assertTrue(set.stdout().contains("server-one"), "named by jboss.node.name (W3):\n" + set.stdout());
        await(() -> logs().contains("com.acme.Fixture] (fixture) detail"), "DEBUG reaches the console");
        await(() -> l4jLog().contains("l4j detail"), "DEBUG reaches the deployment's own Log4j 2");

        // --no-sample-full: by default a drop rule lets its first match through in full, which can land after the
        // offset below (#497).
        Ran drop = logctl("--pid", self, "--fleet", "Orders", "add", "rule", "drop", "com.acme", "--message-contains",
                "noise", "--no-sample-full", "for", "10m");
        assertEquals(0, drop.exitCode(), drop.stdout() + drop.stderr());
        int from = logs().length();
        Thread.sleep(1500);
        String since = logs().substring(from);
        assertTrue(since.contains("(fixture) detail"), since);
        assertFalse(since.contains("(fixture) noise"), "the drop rule holds:\n" + since);
        int l4jFrom = l4jLog().length();
        Thread.sleep(1500);
        String l4jSince = l4jLog().substring(l4jFrom);
        assertTrue(l4jSince.contains("l4j detail") && !l4jSince.contains("l4j noise"), "and in Log4j 2:\n" + l4jSince);

        Ran status = logctl("--pid", self, "--fleet", "Orders", "status");
        assertEquals(0, status.exitCode(), status.stdout() + status.stderr());
        assertTrue(status.stdout().contains("com.acme"), "status through the hub:\n" + status.stdout());

        // The management model changes the level under the agent: the sweep puts the fleet's back, and says whose
        // it is (W4).
        ExecResult cli = wildfly.execInContainer(CLI, "-c", "--command=/subsystem=logging/logger=com.acme:add(level=WARN)");
        assertEquals(0, cli.getExitCode(), cli.getStdout() + cli.getStderr());
        await(() -> logs().lines().anyMatch(line -> line.contains("source=verification-sweep logger=com.acme")
                && line.contains("new=DEBUG") && line.contains("fleet=Orders revision=1 request=")),
                "the sweep re-applies the fleet's level, with its fleet fields");

        // :reload keeps the JVM, so the node stays joined, and the fixture's logging is back at DEBUG after it.
        ExecResult reload = wildfly.execInContainer(CLI, "-c", "--command=:reload");
        assertEquals(0, reload.getExitCode(), reload.getStdout() + reload.getStderr());
        int beforeReload = logs().length();
        await(() -> logs().substring(beforeReload).contains("WFLYSRV0025"), "the server reloads");
        int afterReload = logs().length();
        await(() -> logs().substring(afterReload).contains("(fixture) detail"), "DEBUG again after the reload");
        int l4jAfterReload = l4jLog().length();
        await(() -> l4jLog().length() > l4jAfterReload && l4jLog().substring(l4jAfterReload).contains("l4j detail"),
                "the deployment's new Log4j 2 context takes the fleet's level");
        assertEquals(1, testHub.hub.nodes().connected("orders"), "still one node: a reload isn't a new JVM");

        Ran doctor = logctl("--pid", self, "--fleet", "Orders", "doctor");
        assertEquals(0, doctor.exitCode(), doctor.stdout() + doctor.stderr());
        assertTrue(doctor.stdout().contains("Connected to fleet Orders on hub it-hub"), doctor.stdout());

        // A clean stop sends the goodbye: the hub drops a silent node only after 60 s here.
        wildfly.execInContainer(CLI, "-c", "--command=:shutdown"); // its exit code depends on the connection closing
        await(() -> testHub.hub.nodes().connected("orders") == 0, "the goodbye ends the session (C9)");

        // Started again, it keeps no state of its own (S6) and takes the fleet's settings from the hub.
        await(() -> !wildfly.isRunning(), "the server stops");
        int beforeRestart = logs().length();
        wildfly.getDockerClient().startContainerCmd(wildfly.getContainerId()).exec();
        await(() -> testHub.hub.nodes().connected("orders") == 1, "the server joins again");
        await(() -> logs().length() > beforeRestart
                && logs().substring(beforeRestart).contains("(fixture) detail"), "the fleet's level after a restart");
    }

    /**
     * A WAR whose listener logs a DEBUG {@code detail} and an INFO {@code noise} line on {@code com.acme.Fixture},
     * through SLF4J (which WildFly gives every deployment), ten times a second, on a thread named {@code fixture}.
     */
    private Path buildFixtureWar(boolean jakarta) throws Exception {
        String servlet = jakarta ? "jakarta.servlet" : "javax.servlet";
        String source = """
                package com.acme;
                @%1$s.annotation.WebListener
                public class Fixture implements %1$s.ServletContextListener {
                    private volatile boolean running = true;
                    @Override public void contextInitialized(%1$s.ServletContextEvent event) {
                        org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger("com.acme.Fixture");
                        Runnable logging = () -> {
                            for (int n = 0; running; n++) {
                                logger.debug("detail " + n);
                                logger.info("noise " + n);
                                try {
                                    Thread.sleep(100);
                                } catch (InterruptedException e) {
                                    return;
                                }
                            }
                        };
                        Thread thread = new Thread(logging, "fixture");
                        thread.setDaemon(true);
                        thread.start();
                    }
                    @Override public void contextDestroyed(%1$s.ServletContextEvent event) {
                        running = false;
                    }
                }
                """.formatted(servlet);
        String servletApi = System.getProperty(jakarta ? "probe.compile.classpath.jakarta"
                : "probe.compile.classpath.javax", "");
        Path classes = compile("war", "Fixture", source,
                String.join(File.pathSeparator, servletApi, jarOf(org.slf4j.Logger.class)));
        Path war = scratch.resolve("fixture.war");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(war))) {
            add(zip, "WEB-INF/classes/com/acme/Fixture.class",
                    Files.readAllBytes(classes.resolve("com/acme/Fixture.class")));
        }
        return war;
    }

    /**
     * A WAR with its own Log4j 2 (the server's Log4j API module excluded, so the deployment's is used), whose listener
     * logs a DEBUG {@code l4j detail} and an INFO {@code l4j noise} line on {@code com.acme.L4j} ten times a second, to
     * {@link #L4J_LOG} at INFO.
     */
    private Path buildLog4jWar(boolean jakarta) throws Exception {
        String servlet = jakarta ? "jakarta.servlet" : "javax.servlet";
        String source = """
                package com.acme;
                @%1$s.annotation.WebListener
                public class L4j implements %1$s.ServletContextListener {
                    private volatile boolean running = true;
                    @Override public void contextInitialized(%1$s.ServletContextEvent event) {
                        org.apache.logging.log4j.Logger logger = org.apache.logging.log4j.LogManager.getLogger("com.acme.L4j");
                        Runnable logging = () -> {
                            for (int n = 0; running; n++) {
                                logger.debug("l4j detail " + n);
                                logger.info("l4j noise " + n);
                                try {
                                    Thread.sleep(100);
                                } catch (InterruptedException e) {
                                    return;
                                }
                            }
                        };
                        Thread thread = new Thread(logging, "l4j");
                        thread.setDaemon(true);
                        thread.start();
                    }
                    @Override public void contextDestroyed(%1$s.ServletContextEvent event) {
                        running = false;
                    }
                }
                """.formatted(servlet);
        String config = """
                <?xml version="1.0" encoding="UTF-8"?>
                <Configuration status="WARN">
                  <Appenders><File name="F" fileName="%s"><PatternLayout pattern="%%-5level %%c - %%msg%%n"/></File></Appenders>
                  <Loggers><Root level="info"><AppenderRef ref="F"/></Root></Loggers>
                </Configuration>
                """.formatted(L4J_LOG);
        String structure = "<jboss-deployment-structure><deployment><exclusions>"
                + "<module name=\"org.apache.logging.log4j.api\"/></exclusions></deployment></jboss-deployment-structure>";
        String api = jarOf(org.apache.logging.log4j.LogManager.class);
        String core = jarOf(org.apache.logging.log4j.core.Logger.class);
        Path classes = compile("l4j", "L4j", source, System.getProperty(jakarta ? "probe.compile.classpath.jakarta"
                : "probe.compile.classpath.javax", "") + File.pathSeparator + api);
        Path war = scratch.resolve("l4j.war");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(war))) {
            add(zip, "WEB-INF/classes/com/acme/L4j.class", Files.readAllBytes(classes.resolve("com/acme/L4j.class")));
            add(zip, "WEB-INF/classes/log4j2.xml", config.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            add(zip, "WEB-INF/jboss-deployment-structure.xml", structure.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            add(zip, "WEB-INF/lib/log4j-api.jar", Files.readAllBytes(Path.of(api)));
            add(zip, "WEB-INF/lib/log4j-core.jar", Files.readAllBytes(Path.of(core)));
        }
        return war;
    }

    private Path compile(String name, String type, String source, String classpath) {
        try {
            Path src = Files.createDirectories(scratch.resolve(name + "-src/com/acme")).resolve(type + ".java");
            Files.writeString(src, source);
            Path classes = Files.createDirectories(scratch.resolve(name + "-classes"));
            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            assertNotNull(compiler, "a JDK is needed to build the fixture WARs");
            assertEquals(0, compiler.run(null, null, null, "--release", "17", "-classpath", classpath, "-d",
                    classes.toString(), src.toString()), type + " compiles");
            return classes;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void add(ZipOutputStream zip, String name, byte[] bytes) throws java.io.IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(bytes);
        zip.closeEntry();
    }

    private String l4jLog() {
        try {
            return wildfly.execInContainer("sh", "-c", "cat " + L4J_LOG + " 2>/dev/null").getStdout();
        } catch (Exception e) {
            return "";
        }
    }

    private String logs() {
        return wildfly.getLogs();
    }

    private record Ran(int exitCode, String stdout, String stderr) {
    }

    private Ran logctl(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java")
                .toString(), "-Dlogaperture.home=" + scratch.resolve("cli-home"), "-jar",
                required("logaperture.cli.jar")));
        command.addAll(List.of(args));
        Path out = Files.createTempFile(scratch, "logctl", ".out");
        Path err = Files.createTempFile(scratch, "logctl", ".err");
        Process process = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile())
                .start();
        assertTrue(process.waitFor(90, TimeUnit.SECONDS), "logctl timed out");
        return new Ran(process.exitValue(), Files.readString(out), Files.readString(err));
    }

    private void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting until " + what + "; the server wrote:\n" + logs());
            }
            Thread.sleep(200);
        }
    }

    private static String jarOf(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static String required(String property) {
        String value = System.getProperty(property);
        assertNotNull(value, property + " must be set (the failsafe configuration sets it)");
        return value;
    }
}
