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
package org.logaperture.cli;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Fan-out to a Kubernetes workload's pods through {@code kubectl exec} (doc/specs/exec-fan-out.md, E6 (a)).
 * The namespace and context are {@code kubectl}'s own when the target names none.
 */
final class KubernetesPlatform implements FanOutPlatform {

    /** How long listing the instances, or asking who the operator is, may take. */
    static final Duration LIST_TIMEOUT = Duration.ofSeconds(60);

    /**
     * The workload's label selector as {@code k=v,k=v}, then a line saying whether it also has {@code
     * matchExpressions}, which a plain {@code -l} selector can't express.
     */
    private static final String SELECTOR_TEMPLATE = "{{range $k, $v := .spec.selector.matchLabels}}{{$k}}={{$v}},"
            + "{{end}}{{\"\\n\"}}{{if .spec.selector.matchExpressions}}expressions{{end}}";

    private static final String PODS_JSONPATH = "{range .items[*]}{.metadata.name}{\"\\t\"}{.status.phase}"
            + "{\"\\t\"}{.metadata.deletionTimestamp}{\"\\n\"}{end}";

    private final ProcessRunner runner;
    /** Whether {@code kubectl} is a Windows program, whose arguments need the C runtime's quoting (#447). */
    private final boolean windows;

    KubernetesPlatform(ProcessRunner runner) {
        this(runner, WindowsArgs.WINDOWS);
    }

    KubernetesPlatform(ProcessRunner runner, boolean windows) {
        this.runner = runner;
        this.windows = windows;
    }

    /** Runs {@code kubectl}: every argument arrives as given, a {@code "} in a reason or a template included. */
    private ProcessRunner.Result kubectlRun(List<String> command, Duration timeout) {
        return runner.run(WindowsArgs.forProcessBuilder(command, windows), Map.of(), timeout);
    }

    @Override
    public Listing list(FanOutTarget target) {
        List<String> getWorkload = kubectl(target, "get", target.kind(), target.name(), "-o",
                "go-template=" + SELECTOR_TEMPLATE);
        String[] selectorLines = listStep(getWorkload).split("\n", -1);
        String selector = selectorLines[0].endsWith(",")
                ? selectorLines[0].substring(0, selectorLines[0].length() - 1) : selectorLines[0];
        if (selectorLines.length > 1 && selectorLines[1].trim().equals("expressions")) {
            throw new CliError(CliError.NO_TARGET, "logctl: " + target.kind() + " " + target.name()
                    + " selects its pods with matchExpressions, which --target can't follow yet. Use --instance with "
                    + "the pod names, or a workload that selects by labels only.");
        }
        if (selector.isBlank()) {
            throw new CliError(CliError.NO_TARGET, "logctl: " + target.kind() + " " + target.name()
                    + " has no label selector, so its pods can't be found.");
        }
        List<String> getPods = kubectl(target, "get", "pods", "-l", selector, "-o", "jsonpath=" + PODS_JSONPATH);
        List<String> instances = new ArrayList<>();
        List<Skipped> skipped = new ArrayList<>();
        for (String line : listStep(getPods).split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            String[] fields = line.split("\t", -1);
            String pod = fields[0];
            String phase = fields.length > 1 && !fields[1].isEmpty() ? fields[1] : "Unknown";
            boolean terminating = fields.length > 2 && !fields[2].isBlank();
            if (terminating) {
                skipped.add(new Skipped(pod, "Terminating"));
            } else if (phase.equals("Running")) {
                instances.add(pod);
            } else {
                skipped.add(new Skipped(pod, phase));
            }
        }
        return new Listing(instances, skipped);
    }

    @Override
    public Reply run(FanOutTarget target, String instance, FanOutRequest request, List<String> args) {
        List<String> exec = kubectl(target, "exec", instance);
        if (request.container() != null) {
            exec.add("-c");
            exec.add(request.container());
        }
        exec.add("--");
        exec.add(request.remoteLogctl() != null ? request.remoteLogctl() : "logctl");
        exec.addAll(args); // separate arguments, never through a shell; on Windows quoted for kubectl.exe (#447)
        ProcessRunner.Result result;
        try {
            result = kubectlRun(exec, request.timeout());
        } catch (ProcessRunner.NotFound e) {
            return Reply.failed("kubectl isn't installed or isn't on the PATH.");
        }
        if (result.timedOut()) {
            return Reply.failed(noReply(request));
        }
        if (result.exitCode() == null) {
            return Reply.failed("stopped.");
        }
        // kubectl adds this line itself whenever the remote command exits non-zero; the exit code says it already
        String stderr = result.stderr().replaceAll("(?m)^command terminated with exit code \\d+\\R?", "");
        if (notFound(stderr, result.exitCode())) {
            return Reply.failed("logctl isn't on the container's PATH"
                    + (request.remoteLogctl() != null ? " at " + request.remoteLogctl() : "")
                    + " (tried: " + (request.remoteLogctl() != null ? request.remoteLogctl() : "logctl on the PATH")
                    + "). Put logctl in the image, or name it with --remote-logctl.");
        }
        if (fromKubectl(stderr)) {
            // kubectl's own failure (the pod went away, exec isn't allowed): the command never ran
            return Reply.failed(firstLine(stderr));
        }
        return new Reply(result.exitCode(), result.stdout(), stderr, null);
    }

    @Override
    public String operator() {
        try {
            ProcessRunner.Result result = kubectlRun(List.of("kubectl", "auth", "whoami", "-o",
                    "jsonpath={.status.userInfo.username}"), LIST_TIMEOUT);
            if (result.exitCode() != null && result.exitCode() == 0 && !result.stdout().isBlank()) {
                return result.stdout().trim();
            }
        } catch (ProcessRunner.NotFound e) {
            // listing would already have failed
        }
        return null;
    }

    private String listStep(List<String> command) {
        ProcessRunner.Result result;
        try {
            result = kubectlRun(command, LIST_TIMEOUT);
        } catch (ProcessRunner.NotFound e) {
            throw new CliError(CliError.NO_TARGET, "logctl: kubectl isn't installed or isn't on the PATH. Nothing ran.");
        }
        if (result.exitCode() == null && !result.timedOut()) {
            throw new CliError(CliError.NO_TARGET, "logctl: stopped. Nothing ran.");
        }
        if (result.timedOut()) {
            throw new CliError(CliError.NO_TARGET, "logctl: kubectl didn't answer within "
                    + LIST_TIMEOUT.toSeconds() + "s. Nothing ran.");
        }
        if (result.exitCode() != 0) {
            throw new CliError(CliError.NO_TARGET, "logctl: couldn't list the target's pods. Nothing ran.\n"
                    + result.stderr().strip());
        }
        return result.stdout();
    }

    private static List<String> kubectl(FanOutTarget target, String... args) {
        List<String> command = new ArrayList<>();
        command.add("kubectl");
        if (target.namespace() != null) {
            command.add("-n");
            command.add(target.namespace());
        }
        command.addAll(List.of(args));
        return command;
    }

    /** The container runtime couldn't start the node-side {@code logctl}. */
    private static boolean notFound(String stderr, int exitCode) {
        return (exitCode == 126 || exitCode == 127 || exitCode == 1) && (stderr.contains("executable file not found")
                || stderr.contains("no such file or directory") || stderr.contains("not found in $PATH"));
    }

    /** A message from {@code kubectl} itself rather than from the node-side {@code logctl}. */
    private static boolean fromKubectl(String stderr) {
        String first = firstLine(stderr);
        return first.startsWith("Error from server") || first.startsWith("error: ");
    }

    static String noReply(FanOutRequest request) {
        return "no reply within " + request.timeoutText() + (request.kind() == FanOutRequest.Kind.CHANGES
                ? "; the change may or may not have been applied." : ".");
    }

    private static String firstLine(String text) {
        String stripped = text.strip();
        int newline = stripped.indexOf('\n');
        return newline < 0 ? stripped : stripped.substring(0, newline);
    }
}
