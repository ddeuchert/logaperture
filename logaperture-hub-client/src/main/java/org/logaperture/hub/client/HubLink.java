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
package org.logaperture.hub.client;

import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.JsonException;
import org.logaperture.hub.protocol.Messages;
import org.logaperture.hub.protocol.Messages.Answer;
import org.logaperture.hub.protocol.Messages.Join;
import org.logaperture.hub.protocol.Messages.Joined;
import org.logaperture.hub.protocol.Messages.Leave;
import org.logaperture.hub.protocol.Messages.Poll;
import org.logaperture.hub.protocol.Messages.PollReply;
import org.logaperture.hub.protocol.Messages.Read;
import org.logaperture.hub.protocol.Messages.Refusal;
import org.logaperture.hub.protocol.Protocol;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * A managed node's connection to its hub (doc/specs/hub.md "The connection"): join, then poll until the session ends,
 * then join again, with backoff and jitter between attempts (C10, Q6). It runs on a daemon thread of its own and never
 * stops trying, more slowly after a refused token or key. A clean stop sends a goodbye with a 500 ms limit (C9).
 *
 * <p>Reads (slice 4) come in poll replies. They run one at a time on a thread of their own, so the next poll is open
 * while they run (doc/specs/hub.md "The connection"), and each answer goes to {@link Protocol#ANSWER_PATH}.
 *
 * <p>It reports through {@code report} only when its state changes, never through the logging it controls (Q3).
 */
public final class HubLink {

    static final Duration FIRST_BACKOFF = Duration.ofMillis(250);
    static final Duration MAX_BACKOFF = Duration.ofSeconds(30);
    /** After a refused token or key: the operator has to change something, so try less often. */
    static final Duration REFUSED_BACKOFF = Duration.ofSeconds(60);
    /** After a protocol version the hub doesn't speak. */
    static final Duration VERSION_BACKOFF = Duration.ofMinutes(5);
    static final Duration GOODBYE_LIMIT = Duration.ofMillis(500);
    static final Duration REQUEST_LIMIT = Duration.ofSeconds(10);
    /** How often a failed or waiting setting is tried again (C22). */
    static final Duration RETRY_EVERY = Duration.ofSeconds(30);

    /** The {@code doctor} checks the link adds (doc/specs/hub.md "{@code doctor} on a managed node"). */
    static final String CONNECTION_CHECK = "hub.connection";
    static final String SETTINGS_CHECK = "hub.settings";
    static final String HTTP_CLIENT_LOG_CHECK = "hub.http-client-log";
    static final String HTTP_CLIENT_LOG_PROPERTY = "jdk.httpclient.HttpClient.log";


    private static final SecureRandom RANDOM = new SecureRandom();

    private final HubSettings settings;
    private final NodeEngine engine;
    private final Consumer<String> report;
    private final Function<String, String> environment;
    private final String nodeId = newId();
    private final SnapshotApplier applier;
    private final ExecutorService httpThreads;
    private final HttpClient http;
    private final Thread thread;
    private final ExecutorService readThread;
    /**
     * Every 2 s: retries what waits for a handler's name in the node's first minute, and notices handler settings that
     * ended (doc/specs/hub-more-commands.md M4, M5).
     */
    private final java.util.concurrent.ScheduledExecutorService soonThread;
    static final Duration SOON_EVERY = Duration.ofSeconds(2);

    private volatile boolean stopped;
    private volatile String hubName;
    private volatile long connectedAtMillis;
    private volatile long lastSnapshotRevision = -1;
    private volatile long lastSnapshotAtMillis;
    private volatile CompletableFuture<?> inFlight;
    private volatile String session;
    private volatile String secret;
    private volatile String lastToken;
    private volatile String lastState = ""; // written by the link thread only
    private long lastRetry;

    private HubLink(HubSettings settings, NodeEngine engine, Consumer<String> report,
            Function<String, String> environment) throws Exception {
        this.settings = settings;
        this.engine = engine;
        this.report = report;
        this.environment = environment;
        this.applier = new SnapshotApplier(engine, System::nanoTime);
        ThreadFactory daemons = runnable -> {
            Thread thread = new Thread(runnable, "logaperture-hub-http");
            thread.setDaemon(true);
            thread.setContextClassLoader(null);
            return thread;
        };
        this.httpThreads = Executors.newCachedThreadPool(daemons);
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .sslContext(PinnedKeys.context(settings.pins())).connectTimeout(Duration.ofSeconds(5))
                .executor(httpThreads).build();
        ThreadFactory reader = runnable -> {
            Thread thread = new Thread(runnable, "logaperture-hub-read");
            thread.setDaemon(true);
            thread.setContextClassLoader(null);
            return thread;
        };
        this.readThread = Executors.newSingleThreadExecutor(reader);
        ThreadFactory soon = runnable -> {
            Thread thread = new Thread(runnable, "logaperture-hub-retry");
            thread.setDaemon(true);
            thread.setContextClassLoader(null);
            return thread;
        };
        this.soonThread = Executors.newSingleThreadScheduledExecutor(soon);
        Runnable connectForever = this::run;
        this.thread = new Thread(connectForever, "logaperture-hub-client");
        this.thread.setDaemon(true);
        this.thread.setContextClassLoader(null);
    }

    /**
     * Starts connecting. {@code settings} must be {@link HubSettings#usable() usable}.
     *
     * @param report      one line for people when the link's state changes
     * @param environment how an environment variable is read ({@code System::getenv})
     */
    public static HubLink start(HubSettings settings, NodeEngine engine, Consumer<String> report,
            Function<String, String> environment) throws Exception {
        if (!settings.usable()) {
            throw new IllegalArgumentException(settings.problem());
        }
        HubLink link = new HubLink(settings, engine, report, environment);
        link.thread.start();
        Runnable retrySoon = () -> {
            if (link.stopped) {
                return; // stop() promises the engine is left alone once it returns
            }
            try {
                link.applier.retrySoon(); // also notices handler settings that ended (M5)
            } catch (RuntimeException e) {
                // never stop the schedule: the 30 s retry still runs
            }
        };
        link.soonThread.scheduleWithFixedDelay(retrySoon, SOON_EVERY.toMillis(), SOON_EVERY.toMillis(),
                TimeUnit.MILLISECONDS);
        return link;
    }

    /** This node's id: random for each start of the engine (C9). */
    public String nodeId() {
        return nodeId;
    }

    /**
     * Stops: no snapshot is applied after this returns. Sends a goodbye if a session is open, waiting at most
     * {@link #GOODBYE_LIMIT}, then closes the connection. The node keeps the settings it holds.
     */
    public void stop() {
        // C9: one 500 ms limit for the whole stop, goodbye included, so a stop never waits on the network for longer.
        long deadline = System.nanoTime() + GOODBYE_LIMIT.toNanos();
        stopped = true;
        // Read before the cancel below: the cancelled poll can fail on the link thread as an ordinary error, and the
        // goodbye must not depend on which side gets there first (#461). run() also keeps the session once stopped.
        String open = session;
        String token = lastToken;
        thread.interrupt();
        CompletableFuture<?> waiting = inFlight;
        if (waiting != null) {
            waiting.cancel(true);
        }
        if (open != null && token != null) {
            Leave leave = new Leave(settings.fleet(), nodeId, open, newId());
            try {
                send(Protocol.LEAVE_PATH, leave.toJson(), token, secret, GOODBYE_LIMIT, false)
                        .get(left(deadline), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException | RuntimeException e) {
                // the hub drops the node after three missed polls instead
            }
        }
        readThread.shutdownNow();
        soonThread.shutdownNow();
        httpThreads.shutdownNow();
        closeHttpClient(deadline);
        try {
            thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(left(deadline))));
            // a retry already under way when stopped was set finishes before stop() returns, as the link thread does
            soonThread.awaitTermination(left(deadline), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long left(long deadline) {
        return Math.max(0, deadline - System.nanoTime());
    }

    /**
     * Ends the {@code HttpClient}'s own selector thread at once (JDK 21 and later), so a stop leaves no thread behind
     * and the JVM's exit doesn't wait for it (spike, "Run inside Quarkus"). JDK 17 has no way to; the build targets 17,
     * hence the reflection. Waits only for what is left of the stop's limit, and keeps an interrupt.
     */
    private void closeHttpClient(long deadline) {
        try {
            HttpClient.class.getMethod("shutdownNow").invoke(http);
            HttpClient.class.getMethod("awaitTermination", Duration.class).invoke(http,
                    Duration.ofNanos(left(deadline)));
        } catch (NoSuchMethodException jdk17) {
            // nothing to call: its thread ends once the client is unreachable
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            // stopping anyway
        }
    }

    /** Why the loop stopped one attempt, and how long to wait before the next. */
    private static final class Retry extends Exception {
        final Duration wait;

        Retry(String message, Duration wait) {
            super(message);
            this.wait = wait;
        }
    }

    private void run() {
        Duration backoff = FIRST_BACKOFF;
        while (!stopped) {
            Duration wait;
            try {
                connectedSession();
                backoff = FIRST_BACKOFF; // the session ended after it was established: join again soon
                wait = FIRST_BACKOFF;
            } catch (Retry e) {
                if (stopped) {
                    return; // the stop's own cancel failed the request: nothing to report, and stop() says goodbye
                }
                state(notConnected(settings.address(), e.getMessage()));
                wait = e.wait != null ? e.wait : backoff;
                backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                if (stopped) {
                    return;
                }
                state(notConnected(settings.address(), e.toString()));
                wait = backoff;
                backoff = MAX_BACKOFF;
            }
            if (stopped) {
                return; // keep the session: stop() may not have read it yet (#461)
            }
            session = null;
            try {
                sleepWithRetries(jitter(wait));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** One session: join, then poll until it ends. Returns when it ended normally (and should be joined again). */
    private void connectedSession() throws Retry, InterruptedException {
        String token = readToken();
        NodeEngine.Identity identity = engine.identity();
        List<String> capabilities = new ArrayList<>(List.of(Protocol.CAPABILITY_LEVELS));
        if (identity.rules()) {
            capabilities.add(Protocol.CAPABILITY_RULES);
        }
        capabilities.add(Protocol.CAPABILITY_READS);
        Join join = new Join(settings.fleet(), nodeId, newId(), identity.instance(), identity.agentVersion(),
                identity.javaVersion(), identity.delivery(), identity.container(), identity.backends(), capabilities);
        HttpResponse<String> response = exchange(Protocol.JOIN_PATH, join.toJson(), token, null, REQUEST_LIMIT);
        if (response.statusCode() != 200) {
            throw refused(response);
        }
        Joined joined;
        try {
            joined = Joined.read(Json.parseObject(response.body()));
        } catch (JsonException e) {
            throw new Retry("the hub's answer can't be read: " + e.getMessage(), null);
        }
        String newSecret = response.headers().firstValue(Protocol.SECRET_HEADER).orElse(null);
        if (newSecret == null) {
            throw new Retry("the hub gave no session secret", null);
        }
        secret = newSecret;
        session = joined.session();
        hubName = joined.hubName();
        connectedAtMillis = System.currentTimeMillis();
        lastSnapshotRevision = -1; // a new session: what the last one received says nothing about this one
        lastSnapshotAtMillis = 0;
        applier.newSession(joined.session());
        if (joined.snapshot() != null) {
            applied(joined.session(), joined.snapshot());
        }
        state("connected to fleet " + joined.fleet() + " on hub " + joined.hubName() + " at " + settings.address()
                + (joined.snapshot() == null ? "; the fleet's settings are unavailable on the hub, so this node "
                + "keeps the ones it has" : ""));
        Duration pollLimit = Duration.ofMillis(joined.pollHoldMillis()).plus(REQUEST_LIMIT);
        while (!stopped) {
            retryIfDue();
            token = readToken();
            Poll poll = new Poll(settings.fleet(), nodeId, joined.session(), newId(), applier.status());
            response = exchange(Protocol.POLL_PATH, poll.toJson(), token, newSecret, pollLimit);
            if (response.statusCode() == 410) {
                return; // the hub ended the session (it restarted, or this node joined again): join again
            }
            if (response.statusCode() != 200) {
                throw refused(response);
            }
            PollReply reply;
            try {
                reply = PollReply.read(Json.parseObject(response.body()));
            } catch (JsonException e) {
                throw new Retry("the hub's answer can't be read: " + e.getMessage(), null);
            }
            if (reply.snapshot() != null) {
                applied(reply.session(), reply.snapshot());
            }
            long receivedAt = System.nanoTime();
            for (Messages.Unreadable unreadable : reply.unreadable()) {
                String readToken = token;
                Runnable refuseIt = () -> sendAnswer(Answer.refused(settings.fleet(), nodeId, joined.session(),
                        newId(), unreadable.request(), Answer.REFUSED, "This node can't take that read: "
                                + unreadable.problem()), newSecret, readToken);
                try {
                    readThread.execute(refuseIt);
                } catch (java.util.concurrent.RejectedExecutionException stopping) {
                    return;
                }
            }
            for (Read read : reply.reads()) {
                String readToken = token;
                Runnable answerIt = () -> answer(read, receivedAt, joined.session(), newSecret, readToken);
                try {
                    readThread.execute(answerIt);
                } catch (java.util.concurrent.RejectedExecutionException stopping) {
                    return;
                }
            }
        }
    }

    private void applied(String session, Messages.Snapshot snapshot) {
        applier.apply(session, snapshot);
        lastSnapshotRevision = snapshot.revision();
        lastSnapshotAtMillis = System.currentTimeMillis();
    }

    /**
     * Runs one read and sends its answer, unless the hub has stopped waiting for it (its time counted from when the
     * poll reply came, Q4). Never throws: an answer that can't be sent is one the hub gives up on.
     */
    private void answer(Read read, long receivedAt, String session, String sessionSecret, String token) {
        if (stopped || System.nanoTime() - receivedAt > TimeUnit.MILLISECONDS.toNanos(read.timeLeftMillis())) {
            return;
        }
        NodeEngine.ReadAnswer result;
        try {
            result = engine.read(read.operation(), read.args(), checks());
        } catch (RuntimeException e) {
            result = NodeEngine.ReadAnswer.refused(Answer.FAILED, String.valueOf(e));
        }
        sendAnswer(answerOf(read, session, result), sessionSecret, token);
    }

    private void sendAnswer(Answer answer, String sessionSecret, String token) {
        try {
            send(Protocol.ANSWER_PATH, answer.toJson(), token, sessionSecret, REQUEST_LIMIT, false)
                    .get(REQUEST_LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            // the hub gives up on the read, and logctl says the node didn't answer
        }
    }

    private Answer answerOf(Read read, String session, NodeEngine.ReadAnswer result) {
        if (result.code() != null) {
            return Answer.refused(settings.fleet(), nodeId, session, newId(), read.request(), result.code(),
                    result.message());
        }
        Answer answer = Answer.of(settings.fleet(), nodeId, session, newId(), read.request(), result.result());
        String problem = unsendable(Json.write(answer.toJson()));
        if (problem != null) {
            return Answer.refused(settings.fleet(), nodeId, session, newId(), read.request(), Answer.TOO_LARGE,
                    problem);
        }
        return answer;
    }

    /**
     * Why the hub would refuse {@code message}, checked as the hub checks it: its size in UTF-8 bytes, then its own
     * reader with its limits (strings, values, unpaired surrogates). {@code null} when it would take it.
     */
    static String unsendable(String message) {
        int bytes = message.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > Protocol.MAX_MESSAGE_CHARS) {
            return "The answer is " + bytes + " bytes; a message to the hub may be at most "
                    + Protocol.MAX_MESSAGE_CHARS + ".";
        }
        try {
            Json.parse(message, Protocol.LIMITS);
            return null;
        } catch (JsonException e) {
            return "The answer can't go to the hub: " + e.getMessage() + ".";
        }
    }

    /** The link's own {@code doctor} findings, as of now (doc/specs/hub.md "{@code doctor} on a managed node"). */
    List<NodeEngine.Check> checks() {
        List<NodeEngine.Check> checks = new ArrayList<>();
        String subject = "hub " + (hubName != null ? hubName : settings.address());
        if (session != null) {
            String detail = lastSnapshotRevision < 0 ? "No snapshot of the fleet's settings yet: the fleet is "
                    + "unavailable on the hub, so this node keeps the ones it has."
                    : "Last snapshot: revision " + lastSnapshotRevision + " at "
                            + java.time.Instant.ofEpochMilli(lastSnapshotAtMillis) + ".";
            checks.add(new NodeEngine.Check(CONNECTION_CHECK, "OK", subject, "Connected to fleet " + settings.fleet()
                    + " on hub " + hubName + " at " + settings.address() + " since "
                    + java.time.Instant.ofEpochMilli(connectedAtMillis) + ".", detail, null));
        } else {
            checks.add(new NodeEngine.Check(CONNECTION_CHECK, "WARNING", subject, "Not connected to hub "
                    + settings.address() + ".", lastState.isEmpty() ? null : lastState, null));
        }
        checks.add(settingsCheck(subject, applier.status()));
        String httpLog = System.getProperty(HTTP_CLIENT_LOG_PROPERTY);
        if (httpLog != null) {
            checks.add(new NodeEngine.Check(HTTP_CLIENT_LOG_CHECK, "WARNING", "-D" + HTTP_CLIENT_LOG_PROPERTY,
                    HTTP_CLIENT_LOG_PROPERTY + " is set (" + httpLog + "), so the hub client's traffic goes to this "
                            + "application's logging.", "The JDK's HTTP client logs through System.Logger, which "
                            + "the application's logging receives.", "remove -D" + HTTP_CLIENT_LOG_PROPERTY + "."));
        } else {
            checks.add(new NodeEngine.Check(HTTP_CLIENT_LOG_CHECK, "OK", "-D" + HTTP_CLIENT_LOG_PROPERTY,
                    "The hub client's traffic stays out of the application's logging.", null, null));
        }
        return checks;
    }

    static NodeEngine.Check settingsCheck(String subject, Messages.Status status) {
        List<String> problems = new ArrayList<>();
        boolean failed = false;
        for (Messages.SettingResult result : status.results()) {
            if (result.result() != Messages.Result.APPLIED) {
                failed |= result.result() == Messages.Result.FAILED;
                problems.add(result.id() + ": " + result.result().name().toLowerCase(java.util.Locale.ROOT)
                        + (result.code() == null ? "" : " (" + result.code() + ")")
                        + (result.message() == null ? "" : ", " + result.message()));
            }
        }
        int all = status.results().size();
        if (problems.isEmpty()) {
            return new NodeEngine.Check(SETTINGS_CHECK, "OK", subject, all == 0 ? "The fleet has no settings here."
                    : all == 1 ? "The fleet's setting is applied." : "All " + all + " of the fleet's settings are "
                    + "applied.", null, null);
        }
        return new NodeEngine.Check(SETTINGS_CHECK, failed ? "WARNING" : "INFO", subject, problems.size() + " of "
                + all + " fleet settings " + (problems.size() == 1 ? "isn't" : "aren't") + " applied.",
                String.join("; ", problems), failed ? "see why in the detail; a failed setting is tried again every "
                + RETRY_EVERY.toSeconds() + " s." : null);
    }

    private void retryIfDue() {
        long now = System.nanoTime();
        if (now - lastRetry >= RETRY_EVERY.toNanos()) {
            lastRetry = now;
            applier.retry();
        }
    }

    /** Waits {@code wait}, retrying failed settings meanwhile (C22: a setting is retried while the hub is away too). */
    private void sleepWithRetries(Duration wait) throws InterruptedException {
        long until = System.nanoTime() + wait.toNanos();
        while (!stopped) {
            long left = until - System.nanoTime();
            if (left <= 0) {
                return;
            }
            Thread.sleep(Math.min(TimeUnit.NANOSECONDS.toMillis(left) + 1, RETRY_EVERY.toMillis()));
            retryIfDue();
        }
    }

    private String readToken() throws Retry {
        String token;
        if (settings.tokenFile() != null) {
            try {
                token = Files.readString(settings.tokenFile(), StandardCharsets.UTF_8).strip();
            } catch (NoSuchFileException e) {
                throw new Retry("the join token file " + settings.tokenFile() + " is missing", null);
            } catch (IOException e) {
                throw new Retry("the join token file " + settings.tokenFile() + " can't be read: " + e, null);
            }
        } else {
            token = environment.apply(settings.tokenEnv());
            token = token == null ? "" : token.strip();
            if (token.isEmpty()) {
                throw new Retry("the environment variable " + settings.tokenEnv() + " holds no join token", null);
            }
        }
        if (token.isEmpty() || token.chars().anyMatch(c -> c < 0x21 || c > 0x7e)) {
            throw new Retry("the join token is empty or holds characters a header can't carry", REFUSED_BACKOFF);
        }
        lastToken = token;
        return token;
    }

    private HttpResponse<String> exchange(String path, Map<String, Object> body, String token, String sessionSecret,
            Duration limit) throws Retry, InterruptedException {
        CompletableFuture<HttpResponse<String>> future = send(path, body, token, sessionSecret, limit, true);
        try {
            return future.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof SSLHandshakeException || hasCertificateProblem(cause)) {
                // The pin check's own message names the key the hub showed; any other handshake failure says so.
                String root = rootMessage(cause);
                throw new Retry(root.contains("isn't one of the pinned keys") ? root
                        : "the TLS handshake with the hub failed (" + root + ")", REFUSED_BACKOFF);
            }
            throw new Retry(plainReason(cause), null);
        } catch (java.util.concurrent.CancellationException e) {
            throw new InterruptedException("stopped");
        } finally {
            inFlight = null;
        }
    }

    private CompletableFuture<HttpResponse<String>> send(String path, Map<String, Object> body, String token,
            String sessionSecret, Duration limit, boolean track) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(settings.base() + path)).timeout(limit)
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8));
        if (sessionSecret != null) {
            request.header(Protocol.SECRET_HEADER, sessionSecret);
        }
        CompletableFuture<HttpResponse<String>> future = http.sendAsync(request.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (track) {
            inFlight = future;
            if (stopped) {
                future.cancel(true);
            }
        }
        return future;
    }

    private static Retry refused(HttpResponse<String> response) {
        String message = "answered " + response.statusCode();
        try {
            Refusal refusal = Refusal.read(Json.parseObject(response.body()));
            message = refusal.message() + " (" + refusal.code() + ")";
        } catch (RuntimeException e) {
            // not one of the hub's refusals: a proxy, or something else at that address
        }
        Duration wait = switch (response.statusCode()) {
            case 401, 403 -> REFUSED_BACKOFF;
            case 409 -> VERSION_BACKOFF;
            default -> null;
        };
        return new Retry(message, wait);
    }

    private static boolean hasCertificateProblem(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof java.security.cert.CertificateException) {
                return true;
            }
        }
        return false;
    }

    /** The stderr line for a node that isn't connected: why, and that it keeps going (doc/specs/hub.md, #486). */
    static String notConnected(String address, String why) {
        return "not connected to hub " + address + ": " + why + (why.endsWith(".") ? " " : ". ")
                + "Keeping the current settings and trying again.";
    }

    /**
     * Why a request to the hub failed, in the reader's words where the cause is a known one -- doc/specs/hub.md
     * "Why a node isn't connected, in plain words" (#486). The causes are as the JDK's HTTP client reports them on
     * Java 17, 21 and 25; anything else keeps the JDK's own message.
     */
    static String plainReason(Throwable cause) {
        if (cause instanceof java.net.http.HttpConnectTimeoutException // before its supertype, below
                || inChain(cause, java.net.NoRouteToHostException.class)) {
            return "nothing answered at that address: the host may be off or unreachable";
        }
        if (cause instanceof java.net.http.HttpTimeoutException) {
            return "the hub didn't answer in time";
        }
        if (inChain(cause, java.io.EOFException.class)) {
            return "the hub closed the connection";
        }
        if (cause instanceof java.net.ConnectException && (inChain(cause, java.nio.channels.ClosedChannelException.class)
                || String.valueOf(cause.getMessage()).contains("Connection refused"))) {
            return "the hub isn't accepting connections";
        }
        return rootMessage(cause);
    }

    private static boolean inChain(Throwable error, Class<? extends Throwable> type) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        return false;
    }

    private static String rootMessage(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
    }

    private void state(String state) {
        if (!state.equals(lastState)) {
            lastState = state;
            report.accept(state);
        }
    }

    private static Duration jitter(Duration wait) {
        if (wait.isZero()) {
            return wait;
        }
        long millis = wait.toMillis();
        return Duration.ofMillis(millis / 2 + ThreadLocalRandom.current().nextLong(millis / 2 + 1));
    }

    private static String newId() {
        byte[] id = new byte[16];
        RANDOM.nextBytes(id);
        return HexFormat.of().formatHex(id);
    }
}
