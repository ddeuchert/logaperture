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

import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.JsonException;
import org.logaperture.hub.protocol.Messages.Refusal;
import org.logaperture.hub.protocol.Protocol;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.BooleanSupplier;

/**
 * The hub's HTTPS listener (doc/specs/hub.md "The connection"). TLS ends here, never at a proxy (Q7.2). It answers the
 * platform's health checks (Q7.6): {@code /live} while the process runs, so a hub in maintenance isn't restarted, and
 * {@code /ready} only while it serves. And it hands the nodes' requests ({@link Protocol#JOIN_PATH}, {@link
 * Protocol#POLL_PATH}, {@link Protocol#LEAVE_PATH}, {@link Protocol#ANSWER_PATH}) to {@link Nodes}.
 *
 * <p>A held poll is answered after its handler has returned, from whichever thread completes it, so four threads
 * serve any number of waiting nodes.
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
    static Listener start(InetSocketAddress address, Tls tls, BooleanSupplier live, BooleanSupplier ready,
            Nodes nodes) throws IOException {
        HttpsServer server = HttpsServer.create(address, 256);
        server.setHttpsConfigurator(new HttpsConfigurator(tls.context()));
        server.createContext("/live", health(live));
        server.createContext("/ready", health(ready));
        server.createContext("/v1/", forNodes(nodes));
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

    /** One request from a node, as {@link Nodes} takes it. */
    @FunctionalInterface
    private interface NodeRequest {
        void handle(String peer, String token, String secret, Map<String, Object> body, Nodes.Responder out);
    }

    private static HttpHandler forNodes(Nodes nodes) {
        return exchange -> {
            Nodes.Responder out = responder(exchange);
            String path = exchange.getRequestURI().getPath();
            NodeRequest request;
            switch (path) {
                case Protocol.JOIN_PATH -> request = (peer, token, secret, body, reply) ->
                        nodes.join(peer, token, body, reply);
                case Protocol.POLL_PATH -> request = nodes::poll;
                case Protocol.LEAVE_PATH -> request = nodes::leave;
                case Protocol.ANSWER_PATH -> request = nodes::answer;
                default -> {
                    out.send(refusal(404, Refusal.BAD_MESSAGE, "No such path: " + path));
                    return;
                }
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                out.send(refusal(405, Refusal.BAD_MESSAGE, "Use POST."));
                return;
            }
            Map<String, Object> body;
            try {
                String text = readBody(exchange.getRequestBody());
                if (text == null) {
                    out.send(refusal(413, Refusal.LIMIT, "The message is larger than "
                            + Protocol.MAX_MESSAGE_CHARS + " bytes."));
                    return;
                }
                body = Json.asObject(Json.parse(text, Protocol.LIMITS), "the message");
            } catch (JsonException e) {
                out.send(refusal(400, Refusal.BAD_MESSAGE, "The message isn't JSON this hub can read: "
                        + e.getMessage()));
                return;
            }
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            String token = authorization != null && authorization.startsWith("Bearer ")
                    ? authorization.substring("Bearer ".length()).strip() : null;
            String secret = exchange.getRequestHeaders().getFirst(Protocol.SECRET_HEADER);
            String peer = exchange.getRemoteAddress() == null ? "?"
                    : exchange.getRemoteAddress().getAddress().getHostAddress();
            try {
                request.handle(peer, token, secret, body, out);
            } catch (RuntimeException e) {
                Log.info("unexpected error answering a node at " + peer + ": " + e);
                out.send(refusal(500, Refusal.BAD_MESSAGE, "The hub failed to answer."));
            }
        };
    }

    /** At most {@link Protocol#MAX_MESSAGE_CHARS} bytes as UTF-8, or {@code null} when there are more. */
    private static String readBody(InputStream in) throws IOException {
        try (in) {
            byte[] bytes = in.readNBytes(Protocol.MAX_MESSAGE_CHARS + 1);
            if (bytes.length > Protocol.MAX_MESSAGE_CHARS) {
                return null;
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static Nodes.Reply refusal(int status, String code, String message) {
        return new Nodes.Reply(status, new Refusal(code, message, null).toJson(), null);
    }

    /** Sends one JSON reply and closes the exchange, once; any later call does nothing. */
    private static Nodes.Responder responder(HttpExchange exchange) {
        AtomicBoolean sent = new AtomicBoolean();
        return reply -> {
            if (!sent.compareAndSet(false, true)) {
                return;
            }
            try (exchange) {
                byte[] bytes = Json.write(reply.body()).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                if (reply.secret() != null) {
                    exchange.getResponseHeaders().set(Protocol.SECRET_HEADER, reply.secret());
                }
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            } catch (IOException | RuntimeException e) {
                // the node went away; it will poll or join again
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
