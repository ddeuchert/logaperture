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
package org.logaperture.sample;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Runs a command on every instance (all=true). The load balancer gives a request to one instance, and instances can't
 * call each other on App Service, but they all share /home. So the instance that gets the request leaves a file there,
 * and every instance, itself included, looks for new ones every 2 seconds.
 *
 * <p>Pods on Kubernetes share no disk, but can call each other. There SHOP_PEERS is the host:port of a headless Service,
 * whose name gives every ready pod's address, and the command is posted to each pod's /run.
 */
@ApplicationScoped
public class Everywhere {
    private static final Path DIR = Path.of(System.getenv().getOrDefault("SHOP_SHARED", "/tmp/shop-commands"));
    private static final String PEERS = System.getenv("SHOP_PEERS");
    private final Set<String> seen = new HashSet<>();

    void start(@Observes StartupEvent e) throws IOException {
        if (PEERS != null) return;
        Files.createDirectories(DIR);
        seen.addAll(names()); // commands from before this instance started aren't for it
        Runnable poll = () -> {
            while (true) {
                try {
                    Thread.sleep(2000);
                    for (String name : names()) if (seen.add(name)) run(Files.readString(DIR.resolve(name)));
                } catch (InterruptedException x) {
                    return;
                } catch (Exception x) {
                    org.jboss.logging.Logger.getLogger("shop.everywhere").warn("Couldn't read a shared command: " + x);
                }
            }
        };
        Thread t = new Thread(poll, "everywhere");
        t.setDaemon(true);
        t.start();
    }

    Commands.Result send(String... command) {
        if (PEERS != null) return post(line(command));
        try {
            for (String old : names()) if (System.currentTimeMillis() - Long.parseLong(old.substring(0, old.indexOf('-'))) > 600_000) Files.deleteIfExists(DIR.resolve(old));
            String name = System.currentTimeMillis() + "-" + UUID.randomUUID();
            Path tmp = DIR.resolve(name + ".tmp");
            Files.writeString(tmp, line(command));
            Files.move(tmp, DIR.resolve(name + ".cmd"), StandardCopyOption.ATOMIC_MOVE);
            return new Commands.Result(202, "sent to every instance: each runs it within a few seconds\n");
        } catch (IOException e) {
            return new Commands.Result(500, "couldn't share the command: " + e + "\n");
        }
    }

    private static String line(String... command) {
        List<String> parts = new ArrayList<>();
        for (String p : command) parts.add(p == null ? "" : URLEncoder.encode(p, StandardCharsets.UTF_8));
        return String.join(" ", parts);
    }

    private static Commands.Result post(String line) {
        int colon = PEERS.indexOf(':');
        StringBuilder said = new StringBuilder("ran on:\n");
        boolean all = true;
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            for (InetAddress pod : InetAddress.getAllByName(PEERS.substring(0, colon))) {
                String at = pod instanceof java.net.Inet6Address ? "[" + pod.getHostAddress() + "]" : pod.getHostAddress();
                try {
                    HttpRequest r = HttpRequest.newBuilder(URI.create("http://" + at + PEERS.substring(colon) + "/run"))
                            .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofString(line)).build();
                    said.append("  ").append(client.send(r, HttpResponse.BodyHandlers.ofString()).body());
                } catch (IOException e) {
                    all = false;
                    said.append("  ").append(at).append(" FAILED: ").append(e).append('\n');
                }
            }
            return new Commands.Result(all ? 200 : 502, said.toString());
        } catch (IOException | InterruptedException e) {
            return new Commands.Result(502, "couldn't reach the other pods: " + e + "\n");
        }
    }

    static void run(String line) {
        String[] p = line.split(" ", -1);
        for (int i = 0; i < p.length; i++) p[i] = p[i].isEmpty() ? null : URLDecoder.decode(p[i], StandardCharsets.UTF_8);
        switch (p[0]) {
            case "log" -> Commands.log(p[1], p[2], p[3], p[4], p[5]);
            case "timer" -> Commands.timer(p[1], p[2] == null ? null : Long.valueOf(p[2]), Boolean.parseBoolean(p[3]));
            case "demo" -> Commands.demo(p[1]);
            default -> { }
        }
    }

    private static List<String> names() throws IOException {
        try (Stream<Path> files = Files.list(DIR)) {
            return files.map(f -> f.getFileName().toString()).filter(n -> n.endsWith(".cmd")).sorted().toList();
        }
    }
}
