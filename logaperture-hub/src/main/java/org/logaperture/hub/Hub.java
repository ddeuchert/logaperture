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

import org.logaperture.hub.control.HubChangeData;
import org.logaperture.hub.control.HubControlMXBean;
import org.logaperture.hub.control.HubFleetData;
import org.logaperture.hub.control.HubProblemData;
import org.logaperture.hub.control.HubRepairData;
import org.logaperture.hub.control.HubRepairItemData;
import org.logaperture.hub.control.HubResultsData;
import org.logaperture.hub.control.HubRefusedException;
import org.logaperture.hub.control.HubSetupData;
import org.logaperture.hub.control.HubStatusData;
import org.logaperture.hub.protocol.FleetChange;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.JsonException;
import org.logaperture.hub.protocol.Messages;
import org.logaperture.hub.protocol.Names;
import org.logaperture.hub.protocol.Protocol;
import org.logaperture.hub.protocol.Setting;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * The hub's state (doc/specs/hub.md "Administration" and "When things go wrong"; spike Q7.5, Q7.6, Q7.9, Q7.10).
 *
 * <p>The hub <b>serves</b> (answers nodes) only when its storage is set up, locked, and its fleet list agrees with its
 * fleet files. Otherwise it is in <b>maintenance</b>: it answers no nodes, which keep their settings, and allows only
 * local {@code logctl hub} commands. It leaves maintenance by itself when a problem goes away with no repair (a disk
 * that comes back); after a setup or repair, or when started with {@code --maintenance}, it waits for {@code logctl hub
 * serve}. It exits (code 2) only when it must not run at all: another hub holds the storage, or the storage is on a
 * network file system. While serving, a storage check that fails, or doesn't finish in time, stops it (code 3) so the
 * platform restarts it and it reads its storage again.
 *
 * <p>Every storage call made while holding the hub's lock runs on a thread of its own and is given at most
 * {@code storage.check.limit} ({@link #timed}). A call that doesn't return in time means the storage has hung, in
 * maintenance as when serving: the hub stops (code 3) rather than hang with it, so neither {@code logctl hub} nor the
 * platform waits on it forever.
 */
final class Hub implements HubControlMXBean {

    /** Exit codes of the hub process. */
    static final int EXIT_REFUSED = 2;
    static final int EXIT_RESTART = 3;

    /** How the hub stops its own process; a test records the call instead. */
    @FunctionalInterface
    interface Exit {
        void exit(int code, String why);
    }

    enum Mode { SERVING, MAINTENANCE, STOPPED }

    private record Problem(String code, String message, String repair) {
        HubProblemData data() {
            return new HubProblemData(code, message, repair);
        }
    }

    /** A fleet in the list; {@code fleet} is {@code null} when it is unavailable, and {@code reason} says why. */
    private record Loaded(String name, Storage.Fleet fleet, String reason) {
    }

    /** What one look at the storage found: a reason not to run at all, or problems, and the fleets. */
    private record Checked(String fatal, List<Problem> problems, List<Loaded> fleets) {
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long LOW_SPACE_BYTES = 256L << 20;

    private final HubConfig config;
    private final Storage storage;
    private final String version;
    private final List<String> keyPins;
    private final String listen;
    private final Exit exit;
    private final long startedAt = System.currentTimeMillis();
    private final ScheduledExecutorService scheduler;
    private final ExecutorService storageCalls;
    private final Tokens tokens;
    private final Nodes nodes;
    /**
     * For each fleet's recent revisions, the ids of the settings that revision's change made or changed
     * (doc/specs/hub-more-commands.md M3): a setting that can never work on a node counts against that change only.
     * Kept in memory, for the last {@link #MADE_KEPT} revisions; guarded by this.
     */
    private final Map<String, Map<Long, Set<String>>> madeBy = new java.util.HashMap<>();
    private static final int MADE_KEPT = 64;

    private volatile Mode mode = Mode.MAINTENANCE;
    private volatile int stopCode = -1;
    private List<Problem> problems = List.of();
    private volatile List<Loaded> fleets = List.of();
    private boolean requested;
    private boolean repaired;
    private String ownerId;
    private volatile long lastGoodCheckStart;
    private volatile boolean checking;

    Hub(HubConfig config, Storage storage, String version, List<String> keyPins, String listen,
            boolean maintenanceRequested, Exit exit) {
        this.config = config;
        this.storage = storage;
        this.version = version;
        this.keyPins = List.copyOf(keyPins);
        this.listen = listen;
        this.requested = maintenanceRequested;
        this.exit = exit;
        ThreadFactory daemons = runnable -> {
            Thread thread = new Thread(runnable, "logaperture-hub-checks");
            thread.setDaemon(true);
            thread.setContextClassLoader(null);
            return thread;
        };
        this.scheduler = Executors.newScheduledThreadPool(4, daemons);
        ThreadFactory storageThreads = runnable -> {
            Thread thread = new Thread(runnable, "logaperture-hub-storage");
            thread.setDaemon(true);
            thread.setContextClassLoader(null);
            return thread;
        };
        // Cached, so one call stuck in a hung storage doesn't hold up the next one's time limit.
        this.storageCalls = Executors.newCachedThreadPool(storageThreads);
        this.tokens = new Tokens(config.nodes().tokensFile());
        this.nodes = new Nodes(config, tokens, new FleetsForNodes(), config.name(), version, System::nanoTime,
                System::currentTimeMillis);
    }

    /** The connected nodes, which the listener hands requests to. */
    Nodes nodes() {
        return nodes;
    }

    /** What {@link Nodes} sees of the hub: whether it serves, and its fleets. */
    private final class FleetsForNodes implements Nodes.Fleets {
        @Override
        public boolean serving() {
            return mode == Mode.SERVING;
        }

        @Override
        public Nodes.FleetView fleet(String key) {
            for (Loaded loaded : fleets) {
                if (Names.key(loaded.name()).equals(key)) {
                    return view(loaded);
                }
            }
            return null;
        }

        @Override
        public Nodes.FleetView fleetForJoin(String name, String byNode) throws Nodes.Refused {
            Nodes.FleetView known = fleet(Names.key(name));
            return known != null ? known : createFleet(name, byNode);
        }
    }

    /** As {@link #saveFleet(String, List, String, String)}, for a revision no {@code logctl} change made. */
    synchronized long saveFleet(String name, List<Setting> settings) {
        return saveFleet(name, settings, null, null);
    }

    /**
     * Saves {@code settings} as the fleet's next revision, durably, then sends them to its nodes (#4, #8, Q7.9).
     *
     * @param request  the {@code logctl} request that made it, sent with the snapshot so nodes audit it (C17)
     * @param operator who asked for it
     * @return the new revision
     * @throws HubRefusedException {@code UNAVAILABLE} when the hub isn't serving or the fleet is unavailable;
     *                             {@code NOT_APPLICABLE} when there is no such fleet or there are too many settings;
     *                             {@code NOT_CONFIRMED} when the save may have happened
     */
    synchronized long saveFleet(String name, List<Setting> settings, String request, String operator) {
        int index = fleets.indexOf(usableFleet(name));
        Loaded current = fleets.get(index);
        if (settings.size() > Protocol.MAX_SETTINGS) {
            throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "A fleet may have at most "
                    + Protocol.MAX_SETTINGS + " settings (C11); this change would leave " + current.name() + " with "
                    + settings.size() + ".");
        }
        long now = System.currentTimeMillis();
        List<Object> stored = new ArrayList<>();
        for (Setting setting : settings) {
            stored.add(setting.toStored(now));
        }
        Storage.Fleet next = new Storage.Fleet(current.name(), current.fleet().revision() + 1, stored, request,
                operator);
        try {
            timed("saving fleet " + current.name(), () -> {
                storage.writeFleet(next);
                return null;
            }, HubRefusedException.NOT_CONFIRMED);
        } catch (StorageCallFailed e) {
            if (e.getCause() instanceof Storage.SaveFailed failed && failed.mayHaveHappened()) {
                notConfirmed(failed);
            }
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "Fleet " + current.name()
                    + " couldn't be saved: " + e.getMessage());
        }
        List<Loaded> updated = new ArrayList<>(fleets);
        updated.set(index, new Loaded(current.name(), next, ""));
        fleets = List.copyOf(updated);
        nodes.fleetChanged(Names.key(name));
        return next.revision();
    }

    /** The fleet named {@code name}, when changes can be made to it; otherwise a refusal saying why. */
    private Loaded usableFleet(String name) {
        refuseIfStopped();
        if (mode != Mode.SERVING) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "The hub is in maintenance: nothing was "
                    + "changed. 'logctl hub status' says why.");
        }
        Loaded found = loaded(name);
        if (found.fleet() == null) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "Fleet " + found.name()
                    + " is unavailable, so nothing was changed: " + found.reason());
        }
        return found;
    }

    /** The fleet named {@code name}, in any case; a refusal when there is none. */
    private Loaded loaded(String name) {
        String key = Names.key(name);
        for (Loaded loaded : fleets) {
            if (Names.key(loaded.name()).equals(key)) {
                return loaded;
            }
        }
        throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "Hub " + config.name() + " has no fleet "
                + name + ".");
    }

    @Override
    public synchronized HubChangeData change(String fleet, String changeJson) {
        FleetChange change;
        try {
            change = FleetChange.read(Json.parseObject(changeJson));
        } catch (JsonException e) {
            throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "The change can't be read: "
                    + e.getMessage() + ".");
        }
        Loaded loaded = usableFleet(fleet);
        long now = System.currentTimeMillis();
        List<Setting> current;
        try {
            current = settingsOf(loaded.fleet(), now);
        } catch (JsonException e) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "Fleet " + loaded.name() + " holds a "
                    + "setting this hub can't read (" + e.getMessage() + "), so nothing was changed. Restore it "
                    + "from a backup.");
        }
        Set<String> taken = new java.util.HashSet<>();
        for (Setting setting : current) {
            taken.add(setting.id());
        }
        String prefix = switch (change.kind()) {
            case ADD_RULE -> "r-";
            case SET_HANDLER -> "h-";
            case SET_DEFAULT_HANDLERS -> "d-";
            case ENABLE_STORMS, DISABLE_STORMS -> "s-";
            default -> "l-";
        };
        Supplier<String> newId = () -> {
            String id;
            do {
                byte[] bytes = new byte[4];
                RANDOM.nextBytes(bytes);
                id = prefix + HexFormat.of().formatHex(bytes);
            } while (!taken.add(id));
            return id;
        };
        FleetChanges.Result result = FleetChanges.apply(loaded.name(), current, change, now, newId);
        if (!result.changed()) {
            return new HubChangeData(loaded.name(), loaded.fleet().revision(), false, change.request(), List.of(),
                    result.notes(), "");
        }
        long revision = saveFleet(loaded.name(), result.next(), change.request(), change.operator());
        rememberMade(Names.key(loaded.name()), revision, current, result.next());
        List<String> notes = new ArrayList<>(result.notes());
        String unaudited = audit(loaded.name(), revision, change, result.changes(), now);
        if (unaudited != null) {
            notes.add(unaudited);
        }
        return new HubChangeData(loaded.name(), revision, true, change.request(), result.changes(), notes,
                result.ruleId());
    }

    /** Remembers which settings {@code revision} made or changed: those of {@code next} that {@code current} hasn't. */
    private void rememberMade(String fleetKey, long revision, List<Setting> current, List<Setting> next) {
        Set<String> made = new java.util.HashSet<>();
        for (Setting setting : next) {
            if (!current.contains(setting)) {
                made.add(setting.id());
            }
        }
        Map<Long, Set<String>> revisions = madeBy.computeIfAbsent(fleetKey, key -> new java.util.LinkedHashMap<>());
        revisions.put(revision, made);
        while (revisions.size() > MADE_KEPT) {
            revisions.remove(revisions.keySet().iterator().next());
        }
    }

    /**
     * Writes the change's audit record (C17): a line in the fleet's audit file and the same line on stdout.
     *
     * @return why the file couldn't be written, or {@code null}; the change is saved either way
     */
    private String audit(String fleet, long revision, FleetChange change, List<String> changes, long nowMillis) {
        Map<String, Object> record = new java.util.LinkedHashMap<>();
        record.put("time", java.time.Instant.ofEpochMilli(nowMillis).toString());
        record.put("fleet", fleet);
        record.put("revision", revision);
        record.put("request", change.request());
        record.put("operator", change.operator());
        if (change.reason() != null) {
            record.put("reason", change.reason());
        }
        record.put("change", change.toJson());
        record.put("result", new ArrayList<Object>(changes));
        String line = Json.write(record);
        Log.info("audit " + line);
        try {
            timed("writing the audit record of fleet " + fleet, () -> {
                storage.appendAudit(fleet, line);
                return null;
            });
            return null;
        } catch (RuntimeException e) {
            // Anything at all: the revision is saved and sent, so the change must not look failed (and be repeated).
            String why = "The change is saved, but its audit record couldn't be written to the hub's storage: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            Log.info(why);
            return why;
        }
    }

    @Override
    public synchronized String settings(String fleet) {
        Loaded loaded = usableFleet(fleet);
        List<Object> settings = new ArrayList<>();
        try {
            for (Setting setting : settingsOf(loaded.fleet(), System.currentTimeMillis())) {
                settings.add(setting.toJson());
            }
        } catch (JsonException e) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "Fleet " + loaded.name() + " holds a "
                    + "setting this hub can't read (" + e.getMessage() + "). Restore it from a backup.");
        }
        Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("revision", loaded.fleet().revision());
        answer.put("settings", settings);
        return Json.write(answer);
    }

    @Override
    public HubResultsData results(String fleet, long revision) {
        Loaded loaded;
        synchronized (this) {
            refuseIfStopped();
            loaded = loaded(fleet);
        }
        Map<String, String> labels = new java.util.HashMap<>();
        if (loaded.fleet() != null) {
            try {
                for (Setting setting : settingsOf(loaded.fleet(), System.currentTimeMillis())) {
                    labels.put(setting.id(), setting.kind() == Setting.Kind.LEVEL ? "level on " + setting.logger()
                            : setting.kind() == Setting.Kind.HANDLER ? "handler " + setting.handler()
                            : setting.kind() == Setting.Kind.DEFAULT_HANDLERS ? "default handlers"
                            : setting.kind() == Setting.Kind.STORMS ? "storm detection"
                            : "rule " + setting.id());
                }
            } catch (JsonException e) {
                // a damaged setting: the rows name settings by id instead
            }
        }
        java.util.function.Function<String, String> label = id -> labels.getOrDefault(id, "setting " + id);
        Set<String> made;
        synchronized (this) {
            Map<Long, Set<String>> revisions = madeBy.get(Names.key(loaded.name()));
            made = revisions == null ? null : revisions.get(revision);
        }
        return new HubResultsData(loaded.name(), revision, nodes.results(Names.key(loaded.name()), revision, label,
                made));
    }

    @Override
    public List<org.logaperture.hub.control.HubNodeData> nodes(String fleet) {
        String key;
        synchronized (this) {
            key = Names.key(readableFleet(fleet).name());
        }
        return nodes.nodes(key);
    }

    @Override
    public String read(String fleet, String node, String readJson) {
        String key;
        synchronized (this) {
            key = Names.key(readableFleet(fleet).name());
        }
        String operation;
        List<Object> args;
        long timeLeft;
        try {
            Map<String, Object> read = Json.parseObject(readJson);
            operation = Json.string(read, "operation");
            args = Json.listOrEmpty(read, "args");
            timeLeft = Json.number(read, "timeLeftMillis");
            new Messages.Read("0", operation, args, timeLeft); // checks the arguments and the time
        } catch (JsonException e) {
            throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "The read can't be read: "
                    + e.getMessage());
        }
        if (!Protocol.READ_OPERATIONS.contains(operation)) {
            throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "'" + operation
                    + "' isn't a read a node answers through the hub.");
        }
        Nodes.Asked asked;
        try {
            asked = nodes.ask(key, node, operation, args, timeLeft);
        } catch (Nodes.Refused e) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, e.getMessage());
        }
        Messages.Answer answer;
        try {
            answer = asked.answer().get(timeLeft, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            nodes.forget(node, asked.id());
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "The node didn't answer within "
                    + FleetChanges.duration(timeLeft) + ".");
        } catch (java.util.concurrent.ExecutionException e) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, e.getCause().getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            nodes.forget(node, asked.id());
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "The read was interrupted.");
        }
        Map<String, Object> reply = new java.util.LinkedHashMap<>();
        reply.put("result", answer.result());
        if (answer.code() != null) {
            reply.put("code", answer.code());
            reply.put("message", answer.message());
        }
        return Json.write(reply);
    }

    /** The fleet named {@code name}, for a read: nodes are read whether its settings are available or not (#8). */
    private Loaded readableFleet(String name) {
        refuseIfStopped();
        if (mode != Mode.SERVING) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "The hub is in maintenance, so no node is "
                    + "connected. 'logctl hub status' says why.");
        }
        return loaded(name);
    }

    /** The fleet's settings now: those of its stored form that haven't ended. */
    private static List<Setting> settingsOf(Storage.Fleet fleet, long nowMillis) {
        List<Setting> settings = new ArrayList<>();
        for (Object stored : fleet.settings()) {
            Setting setting = Setting.fromStored(Json.asObject(stored, "a setting"), nowMillis);
            if (setting != null) {
                settings.add(setting);
            }
        }
        return settings;
    }

    private static Nodes.FleetView view(Loaded loaded) {
        if (loaded.fleet() == null) {
            return new Nodes.FleetView(loaded.name(), 0, List.of(), loaded.reason());
        }
        List<Map<String, Object>> settings = new ArrayList<>();
        for (Object setting : loaded.fleet().settings()) {
            settings.add(Json.asObject(setting, "a setting"));
        }
        return new Nodes.FleetView(loaded.name(), loaded.fleet().revision(), List.copyOf(settings), null,
                loaded.fleet().request(), loaded.fleet().operator());
    }

    /**
     * A fleet created by the first node that joins it (S5, #16): its file first, then the list, so a crash between
     * leaves a file the list doesn't name, which the next start reports, rather than a listed fleet with no file.
     */
    private synchronized Nodes.FleetView createFleet(String name, String byNode) throws Nodes.Refused {
        for (Loaded loaded : fleets) {
            if (Names.key(loaded.name()).equals(Names.key(name))) {
                return view(loaded); // created by another node meanwhile
            }
        }
        if (mode != Mode.SERVING) {
            throw new Nodes.Refused(503, Messages.Refusal.MAINTENANCE, "Hub " + config.name()
                    + " isn't answering nodes now.");
        }
        if (fleets.size() >= config.nodes().maxFleets()) {
            throw new Nodes.Refused(429, Messages.Refusal.LIMIT, "Hub " + config.name() + " has its most fleets ("
                    + HubConfig.MAX_FLEETS + "=" + config.nodes().maxFleets() + "), so fleet " + name
                    + " can't be created.");
        }
        // A fleet deleted before keeps its audit file: the new one starts past it, so no revision is recorded twice
        // and no node that held the old fleet takes the new one for a revision it has.
        StorageCall<Long> readRecorded = () -> storage.lastRecordedRevision(name);
        long recorded;
        try {
            recorded = timed("reading fleet " + name + "'s past revisions", readRecorded);
        } catch (StorageCallFailed | HubRefusedException e) {
            Log.info("fleet " + name + " couldn't be created: " + e.getMessage());
            throw new Nodes.Refused(503, Messages.Refusal.MAINTENANCE, "Fleet " + name + " couldn't be created.");
        }
        Storage.Fleet fleet = new Storage.Fleet(name, recorded == 0 ? 0 : recorded + 1, List.of());
        List<String> names = new ArrayList<>();
        for (Loaded loaded : fleets) {
            names.add(loaded.name());
        }
        names.add(name);
        StorageCall<Void> writeFleetThenList = () -> {
            storage.writeFleet(fleet);
            try {
                storage.writeList(names);
            } catch (Storage.SaveFailed listNotSaved) {
                if (!listNotSaved.mayHaveHappened()) {
                    removeUnlistedFleetFile(name, listNotSaved);
                }
                throw listNotSaved;
            }
            return null;
        };
        try {
            timed("creating fleet " + name, writeFleetThenList, HubRefusedException.NOT_CONFIRMED);
        } catch (StorageCallFailed e) {
            if (e.getCause() instanceof Storage.SaveFailed failed && failed.mayHaveHappened()) {
                try {
                    notConfirmed(failed);
                } catch (HubRefusedException expected) {
                    // the hub restarts; the node joins again
                }
            } else {
                Log.info("fleet " + name + " couldn't be created: " + e.getMessage());
            }
            throw new Nodes.Refused(503, Messages.Refusal.MAINTENANCE, "Fleet " + name + " couldn't be created.");
        } catch (HubRefusedException storageHung) {
            throw new Nodes.Refused(503, Messages.Refusal.MAINTENANCE, "Fleet " + name + " couldn't be created.");
        }
        List<Loaded> updated = new ArrayList<>(fleets);
        Loaded loaded = new Loaded(name, fleet, "");
        updated.add(loaded);
        fleets = List.copyOf(updated);
        Log.info("fleet " + name + " created, as node " + byNode + " joined it");
        for (Loaded other : updated) {
            if (Names.similar(other.name(), name)) {
                // #17: two fleets one letter apart are more often a typo in a node's settings than two services
                Log.info("fleet " + name + " looks like fleet " + other.name() + ": check the fleet in node " + byNode
                        + "'s --hub address if they were meant to be one fleet");
            }
        }
        return view(loaded);
    }

    /**
     * Takes back the file of a fleet whose list entry was certainly not saved, so the next start doesn't find a file
     * the list doesn't name and stop in maintenance. If that fails too, the creation is "not confirmed" (Q7.9).
     */
    private void removeUnlistedFleetFile(String name, Storage.SaveFailed listNotSaved) throws Storage.SaveFailed {
        try {
            Files.deleteIfExists(storage.fleetFile(name));
        } catch (IOException e) {
            throw new Storage.SaveFailed("The fleet list couldn't be saved (" + listNotSaved.getMessage()
                    + "), and fleet " + name + "'s new file couldn't be removed: " + e.getMessage(), e, true);
        }
    }

    /** A storage call, which may throw what the storage throws. */
    @FunctionalInterface
    private interface StorageCall<T> {
        T call() throws Exception;
    }

    /** A {@link StorageCall} that threw a checked exception: the cause is that exception. */
    private static final class StorageCallFailed extends RuntimeException {
        StorageCallFailed(Exception cause) {
            super(cause.getMessage(), cause);
        }
    }

    private <T> T timed(String what, StorageCall<T> call) {
        return timed(what, call, HubRefusedException.UNAVAILABLE);
    }

    /**
     * Runs {@code call} on a storage thread and waits at most {@code storage.check.limit}. When it doesn't return in
     * time, the hub stops (code 3) and the caller gets a refusal with {@code hungCode}: {@code NOT_CONFIRMED} for a
     * save, which may then have happened (Q7.9).
     *
     * @throws StorageCallFailed when the call threw a checked exception
     */
    private <T> T timed(String what, StorageCall<T> call, String hungCode) {
        Callable<T> onStorageThread = call::call;
        Future<T> future;
        try {
            future = storageCalls.submit(onStorageThread);
        } catch (java.util.concurrent.RejectedExecutionException stopping) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "The hub is stopping.");
        }
        try {
            return future.get(config.storageCheckLimit().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException hung) {
            future.cancel(true);
            storageLost("The storage didn't answer within " + format(config.storageCheckLimit()) + " while " + what
                    + ".");
            throw new HubRefusedException(hungCode, (hungCode.equals(HubRefusedException.NOT_CONFIRMED)
                    ? "Not confirmed: " : "") + "The hub's storage isn't answering, so the hub is stopping to be "
                    + "restarted.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "Interrupted while " + what + ".");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new StorageCallFailed((Exception) cause);
        }
    }

    private void refuseIfStopped() {
        if (mode == Mode.STOPPED) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE,
                    "The hub is stopping. Run 'logctl hub status' once it is back.");
        }
    }

    /** Looks at the storage and serves or enters maintenance; then keeps looking while in maintenance. */
    void start() {
        tokens.reload();
        synchronized (this) {
            evaluate();
        }
        Runnable answerDuePolls = () -> nodes.tick(false);
        scheduler.scheduleWithFixedDelay(guarded(answerDuePolls), 250, 250, TimeUnit.MILLISECONDS);
        Runnable rereadTokens = () -> {
            if (tokens.reload()) {
                nodes.tick(true);
            }
        };
        long tokensEvery = config.recheckEvery().toMillis();
        scheduler.scheduleWithFixedDelay(guarded(rereadTokens), tokensEvery, tokensEvery, TimeUnit.MILLISECONDS);
        long recheck = config.recheckEvery().toMillis();
        Runnable recheckInMaintenance = () -> {
            synchronized (this) {
                if (mode == Mode.MAINTENANCE) {
                    try {
                        evaluate();
                    } catch (HubRefusedException storageHung) {
                        // the hub is stopping; storageLost has said why
                    }
                }
            }
        };
        scheduler.scheduleWithFixedDelay(guarded(recheckInMaintenance), recheck, recheck, TimeUnit.MILLISECONDS);
    }

    Mode mode() {
        return mode;
    }

    /** {@code /ready}: answering nodes. */
    boolean ready() {
        return mode == Mode.SERVING;
    }

    /** {@code /live}: running, serving or in maintenance (Q7.6: a health check must not restart it there). */
    boolean live() {
        return mode != Mode.STOPPED;
    }

    private void evaluate() {
        if (mode == Mode.STOPPED) {
            return;
        }
        Checked checked = timed("checking its storage", this::check);
        if (checked.fatal() != null) {
            stop(EXIT_REFUSED, checked.fatal());
            return;
        }
        problems = checked.problems();
        fleets = checked.fleets();
        if (problems.isEmpty() && !requested && !repaired) {
            enterServing();
            return;
        }
        mode = Mode.MAINTENANCE;
    }

    private Checked check() {
        List<Problem> found = new ArrayList<>();
        if (!storage.folderExists()) {
            storage.unlock();
            found.add(new Problem("storage-missing", "The storage folder " + storage.dir() + " is missing.",
                    "Check that the hub's disk is mounted. The hub answers nodes again by itself once the folder "
                            + "is back; it never creates it."));
            return new Checked(null, found, List.of());
        }
        String refused = storage.refusedFileSystem();
        if (refused != null) {
            return new Checked("The storage folder " + storage.dir() + " is on a " + refused + " file system. "
                    + "The hub needs a local disk, whose lock it can trust (Q7.4).", found, List.of());
        }
        try {
            storage.lock();
        } catch (Storage.LockHeld e) {
            return new Checked(e.getMessage() + " Only one hub may use a storage folder.", found, List.of());
        } catch (IOException e) {
            found.add(storageFailed(e));
            return new Checked(null, found, List.of());
        }
        if (!storage.isSetUp()) {
            found.add(notSetUp());
            return new Checked(null, found, List.of());
        }
        try {
            storage.readMarker();
        } catch (Storage.Damaged e) {
            found.add(new Problem("storage-damaged", e.getMessage(),
                    "Restore the storage folder from a backup."));
            return new Checked(null, found, List.of());
        }
        List<String> names;
        try {
            names = storage.readList();
        } catch (NoSuchFileException e) {
            found.add(new Problem("list-missing", "The fleet list " + Storage.LIST + " is missing.",
                    "Until it is back the hub can't tell a new fleet from one whose settings were lost. Restore "
                            + "it from a backup: logctl hub restore <backup>. Or rebuild it from the fleet files: "
                            + "logctl hub rebuild-list"));
            return new Checked(null, found, List.of());
        } catch (Storage.Damaged e) {
            found.add(new Problem("list-damaged", e.getMessage(), "Restore it from a backup: logctl hub restore "
                    + "<backup>. Or rebuild it from the fleet files: logctl hub rebuild-list"));
            return new Checked(null, found, List.of());
        }
        Set<String> unlisted;
        try {
            unlisted = storage.fleetFileKeys();
        } catch (IOException e) {
            found.add(storageFailed(e));
            return new Checked(null, found, List.of());
        }
        List<Loaded> loaded = new ArrayList<>();
        for (String name : names) {
            unlisted.remove(Names.key(name));
            try {
                Storage.Fleet fleet = storage.readFleet(name);
                String damaged = damagedSetting(fleet);
                loaded.add(damaged == null ? new Loaded(name, fleet, "") : new Loaded(name, null, damaged));
            } catch (NoSuchFileException e) {
                loaded.add(new Loaded(name, null, "its file is missing"));
            } catch (Storage.Damaged e) {
                loaded.add(new Loaded(name, null, e.getMessage()));
            }
        }
        Set<String> stray = new TreeSet<>();
        for (String key : unlisted) {
            if (!isFleetFileKey(key)) {
                stray.add(key + ".json");
            }
        }
        unlisted.removeIf(key -> !isFleetFileKey(key));
        if (!unlisted.isEmpty()) {
            found.add(new Problem("unlisted-file", "Fleet files not in the fleet list: " + new TreeSet<>(unlisted)
                    + ".", "List them with: logctl hub rebuild-list. Or move the files out of the folder, if they "
                    + "don't belong to this hub."));
        }
        if (!stray.isEmpty()) {
            found.add(new Problem("stray-file", "Files in " + Storage.FLEETS + " whose names aren't fleet names: "
                    + stray + ".", "Move them out of the folder: no fleet can have them as its file."));
        }
        return new Checked(null, found, loaded);
    }

    /**
     * Whether a {@code .json} file named {@code stem} can be a fleet's file: a fleet's file is named for its key, so
     * the name is a valid fleet name in lower case. Any other file, such as {@code orders copy.json}, is stray.
     */
    private static boolean isFleetFileKey(String stem) {
        return Names.isValid(stem) && Names.key(stem).equals(stem);
    }

    /** Why one of the fleet's settings can't be used, or {@code null} when they all can. */
    private static String damagedSetting(Storage.Fleet fleet) {
        if (fleet.settings().size() > Protocol.MAX_SETTINGS) {
            return "its file holds " + fleet.settings().size() + " settings, more than a fleet may have ("
                    + Protocol.MAX_SETTINGS + ")";
        }
        long now = System.currentTimeMillis();
        int index = 0;
        for (Object setting : fleet.settings()) {
            try {
                Setting.fromStored(Json.asObject(setting, "a setting"), now);
            } catch (JsonException | IllegalArgumentException | NullPointerException e) {
                return "setting " + index + " in its file can't be used: " + e.getMessage();
            }
            index++;
        }
        return null;
    }

    private Problem notSetUp() {
        List<String> blocking;
        try {
            blocking = storage.filesBlockingSetup();
        } catch (IOException e) {
            return storageFailed(e);
        }
        if (!blocking.isEmpty()) {
            return new Problem("not-set-up", "The storage folder " + storage.dir() + " holds files but was never "
                    + "set up: " + blocking + ".", "Check that this is the hub's folder on the right disk. "
                    + "Setup needs an empty folder.");
        }
        return new Problem("not-set-up", "The storage folder " + storage.dir() + " is not set up.",
                "Check that the right disk is mounted, then run: logctl hub setup");
    }

    private static Problem storageFailed(IOException e) {
        return new Problem("storage-failed", "The storage can't be used: " + e.getMessage(),
                "Check the disk. The hub looks again by itself.");
    }

    private void enterServing() {
        String id = HexFormat.of().formatHex(RANDOM.generateSeed(16));
        try {
            timed("claiming its storage", () -> {
                storage.claimOwner(id);
                return null;
            });
        } catch (StorageCallFailed e) {
            problems = List.of(storageFailed(e.getCause() instanceof IOException io ? io
                    : new IOException(e.getMessage())));
            mode = Mode.MAINTENANCE;
            return;
        }
        ownerId = id;
        mode = Mode.SERVING;
        Log.info("serving " + fleets.size() + " fleet" + (fleets.size() == 1 ? "" : "s") + " from " + storage.dir());
        startStorageChecks(id);
    }

    /**
     * Q7.5: a check every {@code storage.check.every} confirms the hub still owns its storage and can write to it; a
     * separate watchdog stops the hub when no check has succeeded within {@code storage.check.limit}, counted from the
     * start of the last good one, so a storage call that hangs stops it too.
     */
    private void startStorageChecks(String id) {
        if (checking) {
            return;
        }
        checking = true;
        lastGoodCheckStart = System.nanoTime();
        long every = config.storageCheckEvery().toMillis();
        Runnable checkStorage = () -> {
            if (mode != Mode.SERVING) {
                return;
            }
            long start = System.nanoTime();
            String problem = storage.checkOwner(id);
            if (problem != null) {
                storageLost(problem);
            } else {
                lastGoodCheckStart = start;
            }
        };
        long limitNanos = config.storageCheckLimit().toNanos();
        Runnable watchdog = () -> {
            if (mode == Mode.SERVING && System.nanoTime() - lastGoodCheckStart > limitNanos) {
                storageLost("No storage check has succeeded in " + format(config.storageCheckLimit())
                        + ": the storage is too slow or not answering.");
            }
        };
        scheduler.scheduleWithFixedDelay(guarded(checkStorage), every, every, TimeUnit.MILLISECONDS);
        long watch = Math.max(50, Math.min(every, 1000));
        scheduler.scheduleWithFixedDelay(guarded(watchdog), watch, watch, TimeUnit.MILLISECONDS);
    }

    /** Called without the hub's lock, which a hung storage call may be holding. */
    private void storageLost(String why) {
        if (mode == Mode.STOPPED) {
            return;
        }
        stop(EXIT_RESTART, why + " The hub has stopped answering nodes, which keep their settings, and exits so "
                + "that it is restarted and reads its storage again.");
    }

    private void stop(int code, String why) {
        stopCode = code;
        mode = Mode.STOPPED;
        nodes.endAll("Hub " + config.name() + " is stopping.");
        Log.info(why);
        exit.exit(code, why);
    }

    /**
     * Stops the checks and releases the storage. After a storage failure the lock is left for the process's exit to
     * release: closing a file on hung storage can block, and the hub must still exit to be restarted. Otherwise the
     * release gets a second, and is then also left to the exit.
     */
    void close() {
        boolean storageFailed = stopCode == EXIT_RESTART;
        mode = Mode.STOPPED;
        nodes.endAll("Hub " + config.name() + " is stopping.");
        scheduler.shutdownNow();
        storageCalls.shutdownNow();
        if (storageFailed) {
            return;
        }
        Thread release = new Thread(storage::unlock, "logaperture-hub-unlock");
        release.setDaemon(true);
        release.start();
        try {
            release.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public synchronized HubStatusData status() {
        List<HubProblemData> shown = new ArrayList<>();
        for (Problem problem : problems) {
            shown.add(problem.data());
        }
        if (requested && mode == Mode.MAINTENANCE) {
            shown.add(new HubProblemData("requested", "Maintenance was asked for (--maintenance).",
                    "Check the loaded state, then run: logctl hub serve"));
        }
        boolean waiting = mode == Mode.MAINTENANCE && problems.isEmpty() && (requested || repaired);
        if (repaired && waiting) {
            shown.add(new HubProblemData("repaired", "Storage was set up or repaired.",
                    "Check it, then run: logctl hub serve"));
        }
        List<HubFleetData> fleetData = new ArrayList<>();
        for (Loaded fleet : fleets) {
            int connected = nodes.connected(Names.key(fleet.name()));
            fleetData.add(fleet.fleet() == null
                    ? new HubFleetData(fleet.name(), 0, false, fleet.reason(), 0, connected)
                    : new HubFleetData(fleet.name(), fleet.fleet().revision(), true, "",
                            fleet.fleet().settings().size(), connected));
        }
        Storage.Volume volume = null;
        if (mode != Mode.STOPPED) {
            try {
                volume = timed("reading its storage", () -> storage.folderExists() ? storage.volume() : null);
            } catch (HubRefusedException storageHung) {
                // shown as unknown; the hub is stopping
            }
        }
        List<String> warnings = new ArrayList<>();
        if (tokens.problem() != null) {
            warnings.add(tokens.problem());
        }
        if (volume != null
                && (volume.freeBytes() < LOW_SPACE_BYTES || volume.freeBytes() < volume.totalBytes() / 20)) {
            warnings.add("Low disk space: " + volume.freeBytes() / (1 << 20) + " MiB free. A change fails on a full "
                    + "disk; the hub keeps answering nodes.");
        }
        String state = mode == Mode.SERVING ? HubStatusData.SERVING : HubStatusData.MAINTENANCE;
        return new HubStatusData(config.name(), version, state, waiting, shown, storage.dir().toString(),
                volume == null ? "" : volume.device(), volume == null ? "" : volume.type(),
                volume == null ? -1 : volume.freeBytes(), volume == null ? -1 : volume.totalBytes(), listen, keyPins,
                startedAt, fleetData, warnings);
    }

    @Override
    public synchronized HubSetupData setup(boolean confirm) {
        refuseIfStopped();
        if (mode == Mode.SERVING) {
            throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE,
                    "The hub's storage is set up and it is serving. Setup is only for new or lost storage.");
        }
        if (!timed("checking the storage folder", storage::folderExists)) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "The storage folder " + storage.dir()
                    + " is missing. Check that the hub's disk is mounted: setup never creates the folder, so that "
                    + "a missing disk can't look like new storage.");
        }
        if (timed("checking the storage folder", storage::isSetUp)) {
            throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE,
                    "The storage folder " + storage.dir() + " is already set up.");
        }
        try {
            // Taken again if the folder was replaced since the last look (a disk mounted over it).
            timed("locking the storage folder", () -> {
                storage.lock();
                return null;
            });
        } catch (StorageCallFailed e) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, e.getCause() instanceof Storage.LockHeld
                    ? e.getMessage() + " Only one hub may use a storage folder."
                    : "The hub can't lock its storage folder " + storage.dir() + ": " + e.getMessage());
        }
        List<String> blocking;
        try {
            blocking = timed("reading the storage folder", storage::filesBlockingSetup);
        } catch (StorageCallFailed e) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE,
                    "The storage folder can't be read: " + e.getMessage());
        }
        if (!blocking.isEmpty()) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "The storage folder " + storage.dir()
                    + " isn't empty: " + blocking + ". Check that it's the right folder on the right disk; setup "
                    + "needs an empty one.");
        }
        Storage.Volume volume = timed("reading the storage folder", storage::volume);
        String warning = "Setting up gives this hub empty storage. A node that joins a fleet then removes the "
                + "settings it holds for that fleet. If this folder should already hold the hub's state, the "
                + "right disk is probably not mounted: check the device and file system before going on.";
        if (!confirm) {
            return setupData(false, volume, warning);
        }
        try {
            timed("setting up storage", () -> {
                storage.setUp();
                return null;
            }, HubRefusedException.NOT_CONFIRMED);
        } catch (StorageCallFailed e) {
            if (e.getCause() instanceof Storage.SaveFailed failed && failed.mayHaveHappened()) {
                notConfirmed(failed);
            }
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, e.getMessage());
        }
        repaired = true;
        Log.info("storage set up in " + storage.dir() + "; waiting for logctl hub serve");
        evaluate();
        return setupData(true, volume, warning);
    }

    private HubSetupData setupData(boolean done, Storage.Volume volume, String warning) {
        return new HubSetupData(done, storage.dir().toString(), volume == null ? "" : volume.device(),
                volume == null ? "" : volume.type(), volume == null ? -1 : volume.freeBytes(), warning);
    }

    /** Q7.9: a save that may have happened. Report it as not confirmed, then restart to read what was saved. */
    private void notConfirmed(Storage.SaveFailed e) {
        String why = "A save may or may not have happened (" + e.getMessage() + "). The hub restarts to read what "
                + "was saved.";
        Runnable stopAfterReplying = () -> stop(EXIT_RESTART, why);
        scheduler.schedule(guarded(stopAfterReplying), 200, TimeUnit.MILLISECONDS);
        mode = Mode.STOPPED;
        nodes.endAll("Hub " + config.name() + " is stopping.");
        throw new HubRefusedException(HubRefusedException.NOT_CONFIRMED, "Not confirmed: " + why);
    }

    @Override
    public synchronized HubStatusData serve() {
        refuseIfStopped();
        if (mode == Mode.SERVING) {
            throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "The hub is already serving.");
        }
        boolean wasRequested = requested;
        boolean wasRepaired = repaired;
        requested = false;
        repaired = false;
        evaluate();
        refuseIfStopped();
        if (mode != Mode.SERVING) {
            requested = wasRequested;
            repaired = wasRepaired;
            List<String> lines = new ArrayList<>();
            for (Problem problem : problems) {
                lines.add(problem.message() + " " + problem.repair());
            }
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE,
                    "The hub can't serve yet:\n" + String.join("\n", lines));
        }
        Log.info("serving, as asked by logctl hub serve");
        return status();
    }

    // --- backup and repair (doc/specs/hub.md "Administration", slice 6) ---------------------------------------------

    private static final Set<String> LIST_PROBLEMS = Set.of("list-missing", "list-damaged");
    private static final Set<String> STORAGE_PROBLEMS = Set.of("storage-missing", "storage-failed", "not-set-up",
            "storage-damaged");

    /** Whether the hub may read and repair its storage now: serving, or in maintenance with set-up storage. */
    private void requireUsableStorage() {
        refuseIfStopped();
        for (Problem problem : problems) {
            if (STORAGE_PROBLEMS.contains(problem.code())) {
                throw new HubRefusedException(HubRefusedException.UNAVAILABLE, problem.message() + " "
                        + problem.repair());
            }
        }
    }

    private boolean listProblem() {
        for (Problem problem : problems) {
            if (LIST_PROBLEMS.contains(problem.code())) {
                return true;
            }
        }
        return false;
    }

    private void requireList(String what) {
        if (listProblem()) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "The fleet list isn't loaded, so " + what
                    + " can't be done. Repair the list first: 'logctl hub restore <backup>' or 'logctl hub "
                    + "rebuild-list'.");
        }
    }

    private boolean waitingForServe() {
        return mode == Mode.MAINTENANCE && problems.isEmpty() && (requested || repaired);
    }

    private HubRepairData repairData(boolean done, List<HubRepairItemData> items, List<String> warnings) {
        return new HubRepairData(done, waitingForServe(), mode == Mode.SERVING, items, warnings);
    }

    /** A storage read a repair needs: one that fails refuses the repair, with nothing saved. */
    private <T> T read(String what, StorageCall<T> call) {
        try {
            return timed(what, call);
        } catch (StorageCallFailed e) {
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "Failed while " + what + ": "
                    + e.getMessage() + " Nothing was changed.");
        }
    }

    @Override
    public synchronized String backup() {
        requireUsableStorage();
        requireList("a backup");
        List<Backup.Entry> entries = new ArrayList<>();
        for (Loaded loaded : fleets) {
            entries.add(new Backup.Entry(loaded.name(), loaded.fleet(), loaded.fleet() == null ? loaded.reason() : null));
        }
        Log.info("backup of " + entries.size() + " fleet" + (entries.size() == 1 ? "" : "s") + " taken");
        return Backup.write(config.name(), version, System.currentTimeMillis(), entries);
    }

    /** A fleet as the hub has it now: listed and loaded, or only a file the list doesn't name, or nothing. */
    private record Current(String name, Storage.Fleet fleet, String unavailable, boolean listed) {
    }

    private Current current(String name) {
        for (Loaded loaded : fleets) {
            if (Names.key(loaded.name()).equals(Names.key(name))) {
                return new Current(loaded.name(), loaded.fleet(), loaded.fleet() == null ? loaded.reason() : null,
                        true);
            }
        }
        Storage.Fleet unlisted;
        try {
            unlisted = timed("reading fleet " + name, () -> storage.readFleet(name));
        } catch (StorageCallFailed e) {
            if (e.getCause() instanceof NoSuchFileException) {
                return null;
            }
            return new Current(name, null, e.getMessage(), false);
        }
        // Checked as the hub checks a listed fleet's file, so a setting it can't use makes the fleet unavailable.
        String damaged = damagedSetting(unlisted);
        return damaged == null ? new Current(unlisted.name(), unlisted, null, false)
                : new Current(unlisted.name(), null, damaged, false);
    }

    /** What making {@code entry} the hub's state would do to that fleet. */
    private List<HubRepairItemData> restoreItems(Backup.Entry entry, Current current, long now) {
        List<HubRepairItemData> items = new ArrayList<>();
        if (current == null) {
            items.add(new HubRepairItemData(entry.name(), "new-fleet", "not on the hub; the restore adds it"));
            items.addAll(Backup.settingsOf(entry.name(), entry.fleet(), now));
        } else if (current.fleet() == null) {
            items.add(new HubRepairItemData(entry.name(), "replace-unavailable", "unavailable on the hub ("
                    + current.unavailable() + "); the restore replaces it, keeping a copy of its file"));
            items.addAll(Backup.settingsOf(entry.name(), entry.fleet(), now));
        } else {
            items.addAll(Backup.diff(entry.name(), current.fleet(), entry.fleet(), now));
        }
        return items;
    }

    private static boolean changes(List<HubRepairItemData> items) {
        for (HubRepairItemData item : items) {
            if (!item.getAction().equals("unchanged")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public synchronized HubRepairData compare(String backupText) {
        requireUsableStorage();
        Backup.Read backup = Backup.read(backupText);
        long now = System.currentTimeMillis();
        List<HubRepairItemData> items = new ArrayList<>();
        for (Backup.Entry entry : backup.fleets()) {
            items.addAll(entry.fleet() == null ? List.of(unavailableInBackup(entry))
                    : restoreItems(entry, current(entry.name()), now));
        }
        items.addAll(onlyOnHub(backup));
        return repairData(false, items, backupWarnings(backup));
    }

    private static HubRepairItemData unavailableInBackup(Backup.Entry entry) {
        return new HubRepairItemData(entry.name(), "unavailable-in-backup", "the backup has no settings for it ("
                + entry.unavailable() + " when it was made); a restore leaves it as it is");
    }

    private List<HubRepairItemData> onlyOnHub(Backup.Read backup) {
        List<HubRepairItemData> items = new ArrayList<>();
        for (Loaded loaded : fleets) {
            if (backup.find(loaded.name()) == null) {
                items.add(new HubRepairItemData(loaded.name(), "only-on-hub", "not in the backup; a restore leaves "
                        + "it as it is"));
            }
        }
        return items;
    }

    private List<String> backupWarnings(Backup.Read backup) {
        List<String> warnings = new ArrayList<>();
        if (!backup.hub().equals(config.name())) {
            warnings.add("The backup was made by hub " + backup.hub() + ", not by this hub (" + config.name() + ").");
        }
        if (listProblem()) {
            warnings.add("The fleet list is missing or damaged. Restoring the whole backup writes it again, keeping "
                    + "a copy of a damaged one; fleets with a file that the backup doesn't name stay listed.");
        }
        return warnings;
    }

    /**
     * The highest revision the fleet is known to have reached: in the hub, in its file (even a damaged one), in its
     * audit file, or at its connected nodes. A repair's revision goes past it, so no node takes the repaired fleet
     * for one it already has, and the fleet's audit file never holds one revision twice.
     */
    private long lastKnownRevision(String name, Storage.Fleet current) {
        long highest = current == null ? 0 : current.revision();
        highest = Math.max(highest, nodes.highestRevision(Names.key(name)));
        StorageCall<Long> readRecorded = () -> storage.lastRecordedRevision(name);
        return Math.max(highest, read("reading fleet " + name + "'s past revisions", readRecorded));
    }

    @Override
    public synchronized HubRepairData restore(String backupText, String fleet, boolean confirm, String operator,
            String reason) {
        requireUsableStorage();
        Backup.Read backup = Backup.read(backupText);
        boolean one = fleet != null && !fleet.isBlank();
        boolean rewriteList = listProblem();
        List<Backup.Entry> scope = new ArrayList<>();
        if (one) {
            if (rewriteList) {
                throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "The fleet list is missing or "
                        + "damaged: restore the whole backup, which writes the list again, or run 'logctl hub "
                        + "rebuild-list'.");
            }
            Backup.Entry entry = backup.find(fleet);
            if (entry == null) {
                throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "The backup has no fleet " + fleet
                        + ".");
            }
            if (entry.fleet() == null) {
                throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "The backup holds no settings for "
                        + "fleet " + entry.name() + ": it was unavailable when the backup was made ("
                        + entry.unavailable() + ").");
            }
            scope.add(entry);
        } else {
            scope.addAll(backup.fleets());
        }
        long now = System.currentTimeMillis();
        List<HubRepairItemData> items = new ArrayList<>();
        List<Backup.Entry> toWrite = new ArrayList<>();
        List<String> toList = new ArrayList<>();
        Map<String, Current> currents = new java.util.HashMap<>();
        int added = 0;
        for (Backup.Entry entry : scope) {
            if (entry.fleet() == null) {
                items.add(unavailableInBackup(entry));
                continue;
            }
            Current current = current(entry.name());
            currents.put(Names.key(entry.name()), current);
            List<HubRepairItemData> fleetItems = restoreItems(entry, current, now);
            items.addAll(fleetItems);
            if (current == null || current.fleet() == null || changes(fleetItems)) {
                toWrite.add(entry);
            }
            if (current == null) {
                added++;
            }
            if (!rewriteList && (current == null || !current.listed())) {
                // An unlisted file keeps the name it holds, as a listed fleet does.
                toList.add(current != null ? current.name() : entry.name());
                if (current != null) {
                    items.add(new HubRepairItemData(entry.name(), "list", "its file isn't in the fleet list; the "
                            + "restore adds it"));
                }
            }
        }
        if (!one) {
            items.addAll(onlyOnHub(backup));
        }
        List<String> list = new ArrayList<>();
        if (rewriteList) {
            list = rebuiltNames(backup);
            items.add(new HubRepairItemData("", "list", "written again, with " + list.size() + " fleet"
                    + (list.size() == 1 ? "" : "s") + ": " + String.join(", ", list)));
        } else {
            for (Loaded loaded : fleets) {
                list.add(loaded.name());
            }
            list.addAll(toList);
        }
        if (added > 0 && list.size() > config.nodes().maxFleets()) {
            throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "The restore would give hub "
                    + config.name() + " " + list.size() + " fleets, more than it may have (" + HubConfig.MAX_FLEETS
                    + "=" + config.nodes().maxFleets() + "). Restore fewer fleets with --fleet, delete some, or "
                    + "raise the limit.");
        }
        List<String> warnings = new ArrayList<>(backupWarnings(backup));
        if (!confirm) {
            return repairData(false, items, warnings);
        }
        String request = UUID.randomUUID().toString();
        java.time.Instant at = java.time.Instant.ofEpochMilli(now);
        Map<String, Storage.Fleet> written = new LinkedHashMap<>();
        List<Loaded> listedAsTheyAre = new ArrayList<>();
        try {
            for (Backup.Entry entry : toWrite) {
                Current current = currents.get(Names.key(entry.name()));
                String name = current != null ? current.name() : entry.name();
                long revision = Math.max(lastKnownRevision(name, current == null ? null : current.fleet()),
                        entry.fleet().revision()) + 1;
                Storage.Fleet next = new Storage.Fleet(name, revision, Backup.stillApplying(entry.fleet(), now),
                        request, operator);
                if (current != null && current.fleet() == null) {
                    StorageCall<java.nio.file.Path> keepDamagedFile = () -> storage.keepCopy(storage.fleetFile(name),
                            at);
                    java.nio.file.Path copy = save("keeping a copy of fleet " + name + "'s file", keepDamagedFile);
                    if (copy != null) {
                        items.add(new HubRepairItemData(name, "kept-copy", copy.toString()));
                    }
                }
                StorageCall<Void> writeRestored = () -> {
                    storage.writeFleet(next);
                    return null;
                };
                save("restoring fleet " + name, writeRestored);
                written.put(Names.key(name), next);
                items.add(new HubRepairItemData(name, "saved", "revision " + revision));
            }
            if (rewriteList) {
                StorageCall<java.nio.file.Path> keepDamagedList = () -> storage.keepCopy(
                        storage.dir().resolve(Storage.LIST), at);
                java.nio.file.Path copy = save("keeping a copy of the fleet list", keepDamagedList);
                if (copy != null) {
                    items.add(new HubRepairItemData("", "kept-copy", copy.toString()));
                }
            }
            if (rewriteList || !toList.isEmpty()) {
                List<String> names = list;
                StorageCall<Void> writeList = () -> {
                    storage.writeList(names);
                    return null;
                };
                save("saving the fleet list", writeList);
            }
            // An unlisted file that already matched the backup is listed now, though it wasn't written.
            for (String name : toList) {
                Current current = currents.get(Names.key(name));
                if (current != null && current.fleet() != null && !written.containsKey(Names.key(name))) {
                    listedAsTheyAre.add(new Loaded(current.name(), current.fleet(), ""));
                }
            }
        } catch (RuntimeException failed) {
            forgetUnlisted(written, toList, currents);
            if (failed instanceof HubRefusedException refused) {
                throw new HubRefusedException(refused.code(), refused.getMessage() + savedBeforeFailure(written));
            }
            throw failed;
        } finally {
            for (Storage.Fleet next : written.values()) {
                String unaudited = auditRepair(next.name(), next.revision(), "restore", request, operator, reason,
                        Map.of("backupOf", backup.hub(), "backupMadeAt",
                                java.time.Instant.ofEpochMilli(backup.createdAtMillis()).toString()), now);
                if (unaudited != null) {
                    warnings.add(unaudited);
                }
            }
            afterRepair(written, listedAsTheyAre);
        }
        Log.info("restored " + written.size() + " fleet" + (written.size() == 1 ? "" : "s") + " from a backup of hub "
                + backup.hub());
        return repairData(true, items, warnings);
    }

    private static String savedBeforeFailure(Map<String, Storage.Fleet> written) {
        if (written.isEmpty()) {
            return " Nothing was restored.";
        }
        List<String> names = new ArrayList<>();
        for (Storage.Fleet fleet : written.values()) {
            names.add(fleet.name() + " (revision " + fleet.revision() + ")");
        }
        return " Restored before it failed, and in effect: " + String.join(", ", names) + ". Run 'logctl hub "
                + "compare' with the backup to see what is left.";
    }

    /**
     * After a restore that failed before the fleet list was saved: a fleet the restore would have listed doesn't take
     * effect. A new fleet's file is removed, as when creating a fleet fails (Q7.9). A file that was there before, unlisted,
     * stays, with the backup's settings: it is no more listed than it was, and removing it would lose the fleet.
     */
    private void forgetUnlisted(Map<String, Storage.Fleet> written, List<String> toList, Map<String, Current> currents) {
        for (String name : toList) {
            Storage.Fleet unlisted = written.remove(Names.key(name));
            if (unlisted == null || currents.get(Names.key(name)) != null || mode == Mode.STOPPED) {
                continue;
            }
            StorageCall<Void> removeFile = () -> {
                Files.deleteIfExists(storage.fleetFile(name));
                return null;
            };
            try {
                timed("removing fleet " + name + "'s unlisted file", removeFile);
            } catch (RuntimeException e) {
                Log.info("Fleet " + name + "'s restored file isn't in the fleet list and couldn't be removed: "
                        + e.getMessage());
            }
        }
    }

    /** The list a whole restore writes when the old one is lost: the backup's fleets, then other files' fleets. */
    private List<String> rebuiltNames(Backup.Read backup) {
        List<String> names = new ArrayList<>();
        for (Backup.Entry entry : backup.fleets()) {
            names.add(entry.name());
        }
        for (String key : read("reading the fleet files", storage::fleetFileKeys)) {
            if (isFleetFileKey(key) && !containsKey(names, key)) {
                String saved = read("reading fleet " + key, () -> storage.readFleetName(key));
                names.add(saved != null ? saved : key);
            }
        }
        return names;
    }

    private static boolean containsKey(List<String> names, String name) {
        for (String listed : names) {
            if (Names.key(listed).equals(Names.key(name))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public synchronized HubRepairData rebuildList(List<String> missing, boolean confirm, String operator) {
        requireUsableStorage();
        boolean lost = listProblem();
        boolean unlistedFiles = false;
        for (Problem problem : problems) {
            unlistedFiles |= problem.code().equals("unlisted-file");
        }
        if (!lost && !unlistedFiles) {
            throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "The fleet list is fine: it names every "
                    + "fleet file, and nothing is missing. There is nothing to rebuild.");
        }
        List<String> names = new ArrayList<>();
        List<HubRepairItemData> items = new ArrayList<>();
        if (!lost) {
            // The list is good: keep every fleet it names, a fleet whose file is gone too (spike, Q7.6).
            for (Loaded loaded : fleets) {
                names.add(loaded.name());
                items.add(new HubRepairItemData(loaded.name(), "unchanged", loaded.fleet() == null
                        ? "listed already; unavailable (" + loaded.reason() + ")" : "listed already"));
            }
        }
        for (String key : read("reading the fleet files", storage::fleetFileKeys)) {
            if (!isFleetFileKey(key)) {
                items.add(new HubRepairItemData("", "stray-file", key + ".json: its name isn't a fleet name, so it "
                        + "isn't listed; move it out of " + Storage.FLEETS));
                continue;
            }
            if (containsKey(names, key)) {
                continue;
            }
            String saved = read("reading fleet " + key, () -> storage.readFleetName(key));
            names.add(saved != null ? saved : key);
            items.add(new HubRepairItemData(saved != null ? saved : key, "list", saved != null ? "from its file"
                    : "its file is damaged, so it is listed unavailable"));
        }
        for (String name : missing == null ? List.<String>of() : missing) {
            String problem = Names.problem(name, "fleet");
            if (problem != null) {
                throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, problem);
            }
            if (containsKey(names, name)) {
                throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "Fleet " + name + " is listed "
                        + "already, from the list or its file; --missing is for a fleet whose file is lost too.");
            }
            names.add(name);
            items.add(new HubRepairItemData(name, "missing", "named with --missing; listed unavailable until it is "
                    + "restored or started empty"));
        }
        items.add(0, new HubRepairItemData("", "list", "written " + (lost ? "again" : "with the files it misses")
                + ", with " + names.size() + " fleet" + (names.size() == 1 ? "" : "s")));
        List<String> warnings = new ArrayList<>();
        if (lost) {
            warnings.add("A fleet that lost both its list entry and its file can't be found from the files. Its "
                    + "nodes would join it as a new, empty fleet and remove their settings. Name each such fleet "
                    + "with --missing, or restore the list from a backup instead: 'logctl hub restore <backup>'.");
        }
        if (names.size() > config.nodes().maxFleets()) {
            warnings.add("The list names " + names.size() + " fleets, more than the hub may have ("
                    + HubConfig.MAX_FLEETS + "=" + config.nodes().maxFleets() + "): no new fleet can be created "
                    + "until some are deleted, or the limit is raised.");
        }
        if (!confirm) {
            return repairData(false, items, warnings);
        }
        java.time.Instant at = java.time.Instant.now();
        if (lost) {
            StorageCall<java.nio.file.Path> keepDamagedList = () -> storage.keepCopy(
                    storage.dir().resolve(Storage.LIST), at);
            java.nio.file.Path copy = save("keeping a copy of the fleet list", keepDamagedList);
            if (copy != null) {
                items.add(new HubRepairItemData("", "kept-copy", copy.toString()));
            }
        }
        StorageCall<Void> writeList = () -> {
            storage.writeList(names);
            return null;
        };
        try {
            save("saving the fleet list", writeList);
        } finally {
            afterRepair(Map.of(), List.of());
        }
        Log.info("fleet list rebuilt by " + operator + ": " + names);
        return repairData(true, items, warnings);
    }

    @Override
    public synchronized HubRepairData startEmpty(String fleet, boolean confirm, String operator, String reason) {
        requireUsableStorage();
        requireList("an empty start");
        Loaded loaded = loaded(fleet);
        if (loaded.fleet() != null) {
            throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "Fleet " + loaded.name() + " is "
                    + "available (revision " + loaded.fleet().revision() + "), so its settings aren't lost. To clear "
                    + "them, reset them: logctl --fleet " + loaded.name() + " reset loggers --include-sticky.");
        }
        List<HubRepairItemData> items = new ArrayList<>(List.of(new HubRepairItemData(loaded.name(), "start-empty",
                "unavailable (" + loaded.reason() + "); it starts again with no settings, and its nodes remove the "
                        + "settings they hold for it")));
        List<String> warnings = new ArrayList<>(List.of("If its settings matter, restore them from a backup instead: "
                + "'logctl hub restore <backup> --fleet " + loaded.name() + "'."));
        if (!confirm) {
            return repairData(false, items, warnings);
        }
        long now = System.currentTimeMillis();
        String request = UUID.randomUUID().toString();
        Storage.Fleet empty = new Storage.Fleet(loaded.name(), lastKnownRevision(loaded.name(), null) + 1, List.of(),
                request, operator);
        StorageCall<java.nio.file.Path> keepDamagedFile = () -> storage.keepCopy(storage.fleetFile(loaded.name()),
                java.time.Instant.ofEpochMilli(now));
        java.nio.file.Path copy = save("keeping a copy of fleet " + loaded.name() + "'s file", keepDamagedFile);
        if (copy != null) {
            items.add(new HubRepairItemData(loaded.name(), "kept-copy", copy.toString()));
        }
        StorageCall<Void> writeEmpty = () -> {
            storage.writeFleet(empty);
            return null;
        };
        save("starting fleet " + loaded.name() + " empty", writeEmpty);
        items.add(new HubRepairItemData(loaded.name(), "saved", "revision " + empty.revision()));
        String unaudited = auditRepair(loaded.name(), empty.revision(), "start-empty", request, operator, reason,
                Map.of(), now);
        if (unaudited != null) {
            warnings.add(unaudited);
        }
        afterRepair(Map.of(Names.key(loaded.name()), empty), List.of());
        return repairData(true, items, warnings);
    }

    @Override
    public synchronized HubRepairData deleteFleet(String fleet, boolean confirm, String operator, String reason) {
        requireUsableStorage();
        requireList("a deletion");
        Loaded loaded = loaded(fleet);
        int connected = nodes.connected(Names.key(loaded.name()));
        if (connected > 0) {
            throw new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "Fleet " + loaded.name() + " has "
                    + connected + " connected node" + (connected == 1 ? "" : "s") + ". Stop " + (connected == 1 ? "it"
                    : "them") + ", or point " + (connected == 1 ? "its" : "their") + " --hub at another fleet, first: a "
                    + "node that joins a deleted fleet creates it again, empty.");
        }
        String what = loaded.fleet() == null ? "unavailable (" + loaded.reason() + ")"
                : "revision " + loaded.fleet().revision() + ", " + loaded.fleet().settings().size() + " setting"
                        + (loaded.fleet().settings().size() == 1 ? "" : "s");
        List<HubRepairItemData> items = new ArrayList<>(List.of(new HubRepairItemData(loaded.name(), "delete",
                what + "; its file and its list entry are deleted, and its audit file is kept")));
        List<String> warnings = new ArrayList<>(List.of("A deleted fleet can only come back from a backup: 'logctl "
                + "hub backup --out <file>' first if it may be needed."));
        if (!confirm) {
            return repairData(false, items, warnings);
        }
        long now = System.currentTimeMillis();
        List<String> names = new ArrayList<>();
        for (Loaded other : fleets) {
            if (other != loaded) {
                names.add(other.name());
            }
        }
        StorageCall<Void> deleteFile = () -> {
            storage.deleteFleetFile(loaded.name());
            return null;
        };
        StorageCall<Void> writeList = () -> {
            storage.writeList(names);
            return null;
        };
        try {
            save("deleting fleet " + loaded.name() + "'s file", deleteFile);
            // From here the file is gone: the hub holds the fleet as disk does, listed with no file, until the list is
            // saved too.
            replaceLoaded(loaded, new Loaded(loaded.name(), null, "its file is missing"));
            save("saving the fleet list", writeList);
            List<Loaded> left = new ArrayList<>(fleets);
            left.removeIf(other -> Names.key(other.name()).equals(Names.key(loaded.name())));
            fleets = List.copyOf(left);
        } finally {
            if (mode == Mode.MAINTENANCE) {
                repaired = true;
                evaluate();
            }
        }
        String unaudited = auditRepair(loaded.name(), loaded.fleet() == null ? 0 : loaded.fleet().revision(),
                "delete", UUID.randomUUID().toString(), operator, reason, Map.of(), now);
        if (unaudited != null) {
            warnings.add(unaudited);
        }
        return repairData(true, items, warnings);
    }

    private void replaceLoaded(Loaded old, Loaded replacement) {
        List<Loaded> updated = new ArrayList<>(fleets);
        updated.replaceAll(each -> each == old ? replacement : each);
        fleets = List.copyOf(updated);
    }

    /**
     * Runs a save on the storage thread: one that may have happened is "not confirmed" and restarts the hub (Q7.9);
     * one that certainly didn't is refused as {@code UNAVAILABLE}.
     */
    private <T> T save(String what, StorageCall<T> call) {
        try {
            return timed(what, call, HubRefusedException.NOT_CONFIRMED);
        } catch (StorageCallFailed e) {
            if (e.getCause() instanceof Storage.SaveFailed failed && failed.mayHaveHappened()) {
                notConfirmed(failed);
            }
            throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "Failed while " + what + ": "
                    + e.getMessage());
        }
    }

    /**
     * Brings the hub up to what a repair saved. Serving, the written fleets take effect at once and their nodes are
     * sent them; in maintenance, the storage is read again and the hub waits for {@code logctl hub serve}, as after any
     * repair (spike, Q7.10). A stopped hub does neither: it is restarting.
     *
     * @param written        the fleets the repair saved
     * @param listedAsTheyAre fleets whose files were there already, unchanged, that the repair added to the list
     */
    private void afterRepair(Map<String, Storage.Fleet> written, List<Loaded> listedAsTheyAre) {
        if (mode == Mode.STOPPED) {
            return;
        }
        if (mode == Mode.MAINTENANCE) {
            repaired = true;
            evaluate();
            return;
        }
        List<Loaded> updated = new ArrayList<>(fleets);
        for (Storage.Fleet next : written.values()) {
            boolean replaced = false;
            for (int i = 0; i < updated.size(); i++) {
                if (Names.key(updated.get(i).name()).equals(Names.key(next.name()))) {
                    updated.set(i, new Loaded(updated.get(i).name(), next, ""));
                    replaced = true;
                }
            }
            if (!replaced) {
                updated.add(new Loaded(next.name(), next, ""));
            }
        }
        for (Loaded listed : listedAsTheyAre) {
            if (!containsKey(names(updated), listed.name())) {
                updated.add(listed);
            }
        }
        fleets = List.copyOf(updated);
        for (String key : written.keySet()) {
            nodes.fleetChanged(key);
        }
    }

    private static List<String> names(List<Loaded> loaded) {
        List<String> names = new ArrayList<>();
        for (Loaded each : loaded) {
            names.add(each.name());
        }
        return names;
    }

    /**
     * A repair's audit record (C17), as a change's: a line in the fleet's audit file and on stdout.
     *
     * @return why the file couldn't be written, for the operator, or {@code null}; the repair is saved either way
     */
    private String auditRepair(String fleet, long revision, String action, String request, String operator,
            String reason, Map<String, Object> extra, long nowMillis) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("time", java.time.Instant.ofEpochMilli(nowMillis).toString());
        record.put("fleet", fleet);
        record.put("revision", revision);
        record.put("request", request);
        record.put("operator", operator);
        if (reason != null && !reason.isBlank()) {
            record.put("reason", reason);
        }
        record.put("action", action);
        record.putAll(extra);
        String line = Json.write(record);
        Log.info("audit " + line);
        StorageCall<Void> appendLine = () -> {
            storage.appendAudit(fleet, line);
            return null;
        };
        try {
            timed("writing the audit record of fleet " + fleet, appendLine);
            return null;
        } catch (RuntimeException e) {
            String why = "The " + action + " of fleet " + fleet + " is saved, but its audit record couldn't be "
                    + "written to the hub's storage: " + (e.getMessage() != null ? e.getMessage()
                            : e.getClass().getSimpleName());
            Log.info(why);
            return why;
        }
    }

    private static String format(Duration duration) {
        long millis = duration.toMillis();
        return millis % 1000 == 0 ? millis / 1000 + " s" : millis + " ms";
    }

    /** Keeps a scheduled task running after an unexpected exception, which it reports. */
    private static Runnable guarded(Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                Log.info("unexpected error in a scheduled check: " + e);
            }
        };
    }
}
