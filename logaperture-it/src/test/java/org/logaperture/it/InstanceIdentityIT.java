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
package org.logaperture.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * doc/specs/instance-identity.md "Testing": the real agent and {@code logctl} jars against a plain Logback
 * application whose environment looks like a Kubernetes pod or an App Service instance. The name shows in
 * {@code logctl env}, {@code logctl status} and the audit line. No Docker needed.
 */
class InstanceIdentityIT {

    private static final String FIXTURE = """
            public class InstanceFixture {
                public static void main(String[] args) throws Exception {
                    org.slf4j.LoggerFactory.getLogger("com.acme.Fixture").info("fixture-started");
                    new java.io.BufferedReader(new java.io.InputStreamReader(System.in)).readLine();
                }
            }
            """;

    private static final String POD = "orders-7d9f6c5b8-x2lqp";
    private static final String APP_SERVICE_INSTANCE = "5c9d1ea07f3b2e8a6d4c0f1e9b7a5d3c2e1f0a9b8c7d6e5f4a3b2c1d0e9f8a7b";

    private record Result(int exitCode, String stdout, String stderr) {
    }

    @TempDir
    private Path scratch;

    private Process app;

    private final List<Process> others = new ArrayList<>();

    @AfterEach
    void stopFixture() {
        if (app != null) {
            app.destroyForcibly();
        }
        others.forEach(Process::destroyForcibly);
    }

    @Test
    void aKubernetesPod_isNamedInEnvStatusAndTheAuditLine() throws Exception {
        Path output = scratch.resolve("fixture.out");
        app = startFixture(output, Map.of("KUBERNETES_SERVICE_HOST", "10.0.0.1", "HOSTNAME", POD));
        String pid = Long.toString(app.pid());
        awaitOutput(output, "fixture-started");

        Result env = logctl("env", "--pid", pid);
        assertEquals(0, env.exitCode(), env.stderr());
        assertTrue(env.stdout().contains(POD + "  (Kubernetes pod)"), env.stdout());

        Result set = logctl("set", "logger", "com.acme", "DEBUG", "--pid", pid);
        assertEquals(0, set.exitCode(), set.stdout() + set.stderr());
        awaitOutput(output, "logger=com.acme");
        String auditLine = Files.readString(output).lines().filter(line -> line.contains("logger=com.acme"))
                .findFirst().orElseThrow();
        assertTrue(auditLine.endsWith(" instance=" + POD), auditLine);

        Result status = logctl("status", "--pid", pid);
        assertEquals(0, status.exitCode(), status.stderr());
        assertTrue(status.stdout().startsWith("Instance: " + POD + " (Kubernetes pod)"), status.stdout());
    }

    @Test
    void anAppServiceInstance_isNamedByItsHost_andKeepsItsId() throws Exception {
        Path output = scratch.resolve("fixture.out");
        app = startFixture(output, Map.of("WEBSITE_INSTANCE_ID", APP_SERVICE_INSTANCE,
                "COMPUTERNAME", "lw0sdlwk00044I"));
        awaitOutput(output, "fixture-started");

        Result env = logctl("env", "--json", "--pid", Long.toString(app.pid()));

        assertEquals(0, env.exitCode(), env.stderr());
        assertTrue(env.stdout().contains("\"instance\":\"lw0sdlwk00044I\",\"instanceSource\":\"azure-app-service\","
                + "\"instanceId\":\"" + APP_SERVICE_INSTANCE + "\""), env.stdout());
        assertTrue(env.stdout().contains("-" + APP_SERVICE_INSTANCE.substring(0, 8) + ".state.yaml"),
                "I12: the state file keeps the id: " + env.stdout());
    }

    /**
     * doc/specs/instance-keyed-state.md "Testing": two App Service instances share one {@code /home} (here, one
     * {@code logaperture.home}) and one working directory. Each keeps its own {@code sticky} change across a
     * restart, and neither sees the other's.
     */
    @Test
    void twoAppServiceInstances_sharingAHome_eachKeepTheirOwnStickyChange() throws Exception {
        String first = "aaaa1111bbbb2222";
        String second = "cccc3333dddd4444";
        Process a = startInstance("a1", first);
        Process b = startInstance("b1", second);

        Result setA = logctl("set", "logger", "com.acme.alpha", "DEBUG", "sticky", "--pid", Long.toString(a.pid()));
        assertEquals(0, setA.exitCode(), setA.stdout() + setA.stderr());
        Result setB = logctl("set", "logger", "com.acme.beta", "DEBUG", "sticky", "--pid", Long.toString(b.pid()));
        assertEquals(0, setB.exitCode(), setB.stdout() + setB.stderr());
        a.destroyForcibly().waitFor(30, TimeUnit.SECONDS);
        b.destroyForcibly().waitFor(30, TimeUnit.SECONDS);

        Process a2 = startInstance("a2", first);
        Process b2 = startInstance("b2", second);
        Result statusA = logctl("status", "--json", "--pid", Long.toString(a2.pid()));
        Result statusB = logctl("status", "--json", "--pid", Long.toString(b2.pid()));

        assertEquals(0, statusA.exitCode(), statusA.stderr());
        assertTrue(statusA.stdout().contains("com.acme.alpha") && !statusA.stdout().contains("com.acme.beta"),
                statusA.stdout());
        assertEquals(0, statusB.exitCode(), statusB.stderr());
        assertTrue(statusB.stdout().contains("com.acme.beta") && !statusB.stdout().contains("com.acme.alpha"),
                statusB.stdout());
        Result env = logctl("env", "--json", "--pid", Long.toString(a2.pid()));
        assertEquals(0, env.exitCode(), env.stderr());
        assertTrue(env.stdout().contains("-aaaa1111.state.yaml"), env.stdout());
        for (String run : List.of("a1", "b1", "a2", "b2")) {
            String startup = Files.readString(scratch.resolve(run + ".out"));
            assertFalse(startup.contains("session-only"), run + ": " + startup); // no collision between instances
        }
    }

    /**
     * doc/specs/instance-keyed-state.md K2: without an App Service instance id, two JVMs sharing a home and a
     * working directory still share one state file, and the second still degrades to session-only.
     */
    @Test
    void twoJvmsWithoutAnInstanceId_sharingAHome_stillCollide() throws Exception {
        startInstance("plain1", null);
        startInstance("plain2", null);

        String second = awaitOutput(scratch.resolve("plain2.out"), "session-only");
        assertTrue(second.contains("already locked by live process"), second);
    }

    private Process startInstance(String run, String instance) throws Exception {
        Path output = scratch.resolve(run + ".out");
        Process process = startFixture(output, instance == null ? Map.of() : Map.of("WEBSITE_INSTANCE_ID", instance));
        others.add(process);
        awaitOutput(output, "fixture-started");
        return process;
    }

    @Test
    void noPlatform_printsNoInstance() throws Exception {
        Path output = scratch.resolve("fixture.out");
        app = startFixture(output, Map.of());
        awaitOutput(output, "fixture-started");

        Result status = logctl("status", "--pid", Long.toString(app.pid()));

        assertEquals(0, status.exitCode(), status.stderr());
        assertFalse(status.stdout().contains("Instance:"), status.stdout());
    }

    private Process startFixture(Path output, Map<String, String> platform) throws Exception {
        String agentJar = required("logaperture.agent.jar");
        String classPath = String.join(File.pathSeparator, jarOf(org.slf4j.Logger.class),
                jarOf(ch.qos.logback.classic.Logger.class), jarOf(ch.qos.logback.core.Appender.class));
        Path classes = Files.createDirectories(scratch.resolve("classes"));
        if (!Files.exists(classes.resolve("InstanceFixture.class"))) {
            Path source = Files.writeString(scratch.resolve("InstanceFixture.java"), FIXTURE);
            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            assertNotNull(compiler, "these tests need a JDK");
            assertEquals(0, compiler.run(null, null, null, "-cp", classPath, "-d", classes.toString(), source.toString()));
        }
        ProcessBuilder builder = new ProcessBuilder(javaExecutable(), "-javaagent:" + agentJar,
                "-Dlogaperture.home=" + scratch.resolve("target-home"),
                "-cp", classes + File.pathSeparator + classPath, "InstanceFixture")
                .redirectErrorStream(true).redirectOutput(output.toFile());
        // Whatever machine runs the build, only the variables this test sets describe the platform.
        builder.environment().keySet().removeAll(List.of("WEBSITE_INSTANCE_ID", "KUBERNETES_SERVICE_HOST",
                "COMPUTERNAME"));
        builder.environment().putAll(platform);
        return builder.start();
    }

    private Result logctl(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(javaExecutable(),
                "-Dlogaperture.home=" + scratch.resolve("cli-home"), "-jar", required("logaperture.cli.jar")));
        command.addAll(List.of(args));
        Path out = Files.createTempFile(scratch, "logctl", ".out");
        Path err = Files.createTempFile(scratch, "logctl", ".err");
        Process process = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile())
                .start();
        if (!process.waitFor(90, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("logctl " + String.join(" ", args) + " did not finish in 90 s");
        }
        return new Result(process.exitValue(), Files.readString(out), Files.readString(err));
    }

    private static String awaitOutput(Path output, String text) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        String content = "";
        while (System.nanoTime() < deadline) {
            content = Files.exists(output) ? Files.readString(output) : "";
            if (content.contains(text)) {
                return content;
            }
            Thread.sleep(100);
        }
        return fail("'" + text + "' never appeared in the fixture's output:\n" + content);
    }

    private static String required(String property) {
        String value = System.getProperty(property);
        assertNotNull(value, property + " must be set (reactor build order provides it)");
        assertTrue(Files.isRegularFile(Path.of(value)), "not built: " + value + " -- run `mvn package`");
        return value;
    }

    private static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static String jarOf(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }
}
