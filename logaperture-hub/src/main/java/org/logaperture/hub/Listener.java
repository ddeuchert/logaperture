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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.BooleanSupplier;

/**
 * The hub's HTTPS listener (doc/specs/hub.md "The connection"). TLS ends here, never at a proxy (Q7.2). For now it
 * answers only the platform's health checks (Q7.6): {@code /live} while the process runs, so a hub in maintenance isn't
 * restarted, and {@code /ready} only while it serves. The nodes' endpoints join it in slice 2.
 */
final class Listener {

    private final HttpsServer server;
    private final ExecutorService executor;

    private Listener(HttpsServer server, ExecutorService executor) {
        this.server = server;
        this.executor = executor;
    }

    /**
     * @throws IOException when the address can't be bound
     */
    static Listener start(InetSocketAddress address, Tls tls, BooleanSupplier live, BooleanSupplier ready)
            throws IOException {
        HttpsServer server = HttpsServer.create(address, 64);
        server.setHttpsConfigurator(new HttpsConfigurator(tls.context()));
        server.createContext("/live", health(live));
        server.createContext("/ready", health(ready));
        ThreadFactory httpThreads = runnable -> {
            Thread thread = new Thread(runnable, "logaperture-hub-http");
            thread.setDaemon(true);
            thread.setContextClassLoader(null);
            return thread;
        };
        ExecutorService executor = Executors.newFixedThreadPool(4, httpThreads);
        server.setExecutor(executor);
        server.start();
        return new Listener(server, executor);
    }

    int port() {
        return server.getAddress().getPort();
    }

    private static HttpHandler health(BooleanSupplier ok) {
        return exchange -> {
            try (exchange) {
                if (!exchange.getRequestURI().getPath().equals(exchange.getHttpContext().getPath())) {
                    reply(exchange, 404, "not found\n");
                } else if (ok.getAsBoolean()) {
                    reply(exchange, 200, "ok\n");
                } else {
                    reply(exchange, 503, "not ready\n");
                }
            }
        };
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    void stop() {
        server.stop(0);
        executor.shutdownNow();
    }
}
