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
package org.logaperture.core;

import org.logaperture.bridge.Diagnostics;
import org.logaperture.api.HandlerLevelOverride;
import org.logaperture.api.HandlerRef;
import org.logaperture.api.LevelOverride;
import org.logaperture.api.PersistedRule;
import org.logaperture.core.spi.StateStore;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * The one {@link StateStore} implementation this slice ships — a single
 * hand-editable YAML file per JVM instance, per doc/specs/persistence.md
 * "State store". {@code core} has no dependency on {@code
 * logaperture-bridge} (see this module's pom, and {@link StderrAuditLog}'s
 * own note on the same constraint), so I/O failures are reported directly
 * to {@code System.err} rather than through {@code Diagnostics} -- the same
 * narrow, one-off exception to that module boundary.
 *
 * <p>Holds the whole persisted set in memory, keyed by logger name, built
 * once from disk at {@link #open()} and kept in sync with every {@link
 * #save}/{@link #remove}/{@link #clear} call -- this instance is the sole
 * writer of its file for the life of the JVM (that exclusivity is exactly
 * what {@link #open()}'s file lock enforces), so there is no concurrent
 * writer to reconcile with between calls.
 */
public final class FileStateStore implements StateStore, Closeable {

    private static final String HOME_PROPERTY = "logaperture.home";

    private final Path stateFile;
    private final FileLock lock;
    private final Map<String, LevelOverride> cache;
    private final Map<HandlerRef, HandlerLevelOverride> handlerCache;
    private final List<String> defaultHandlerMembersCache;
    private String defaultHandlerMembersStateId;
    private final Map<String, PersistedRule> ruleCache;
    private StormDetectionSetting stormDetection;

    private FileStateStore(Path stateFile, FileLock lock, Map<String, LevelOverride> initial,
            Map<HandlerRef, HandlerLevelOverride> initialHandlers, List<String> initialDefaultHandlerMembers,
            String initialDefaultHandlerMembersStateId, Map<String, PersistedRule> initialRules,
            StormDetectionSetting initialStormDetection) {
        this.stateFile = stateFile;
        this.lock = lock;
        this.cache = new LinkedHashMap<>(initial);
        this.handlerCache = new LinkedHashMap<>(initialHandlers);
        this.defaultHandlerMembersCache = new ArrayList<>(initialDefaultHandlerMembers);
        this.defaultHandlerMembersStateId = initialDefaultHandlerMembersStateId;
        this.ruleCache = new LinkedHashMap<>(initialRules);
        this.stormDetection = initialStormDetection;
    }

    /**
     * Resolves this JVM's state file under {@code ${logaperture.home}/instances/}
     * (home defaulting to {@code ${user.home}/.logaperture/}) and acquires
     * its instance lock.
     *
     * @throws InstanceLockedException if another live process already holds
     *                                 this identity's lock — doc/specs/
     *                                 persistence.md "The same-working-directory
     *                                 collision"
     * @throws IOException             on any other failure to create the
     *                                 instances directory or open the lock file
     */
    public static FileStateStore open() throws IOException {
        return open(System::getenv);
    }

    /**
     * {@link #open()} with the environment variables given, so a test can stand in for Azure App Service
     * (doc/specs/instance-keyed-state.md).
     */
    static FileStateStore open(UnaryOperator<String> environment) throws IOException {
        Path home = resolveHome();
        try {
            return open(home, environment);
        } catch (InstanceLockedException collision) {
            throw collision; // a different problem: the identity is taken, and another directory would hide that
        } catch (IOException unusable) {
            if (isExplicitHome()) {
                throw unusable; // the operator named this directory; do not quietly keep state elsewhere
            }
            // doc/specs/logctl-attach.md #8: a default home that cannot be written (a read-only container
            // image, a service account with no home) still gets persistence, in a directory the system may
            // clear, rather than none.
            Path fallback = fallbackHome();
            Diagnostics.warn("cannot use the state directory " + home.resolve("instances") + " (" + unusable
                    + "); keeping state in " + fallback.resolve("instances") + " instead, which the system may "
                    + "clear. Set -D" + HOME_PROPERTY + "=<dir> to choose one.");
            try {
                // The temp directory is shared: only a directory that is ours alone may hold state.
                PrivateDirectory.ensure(fallback.resolve("instances"), Path.of(System.getProperty("java.io.tmpdir")));
                return open(fallback, environment);
            } catch (IOException alsoUnusable) {
                alsoUnusable.addSuppressed(unusable);
                throw alsoUnusable;
            }
        }
    }

    private static FileStateStore open(Path home, UnaryOperator<String> environment) throws IOException {
        Path instancesDir = home.resolve("instances");
        Files.createDirectories(instancesDir);

        String baseName = InstanceIdentity.stateBaseName(environment);
        Path stateFile = instancesDir.resolve(baseName + ".state.yaml");
        Path lockFile = instancesDir.resolve(baseName + ".lock");

        FileLock lock = acquireLock(lockFile);
        try {
            writeOwnPid(lock);
            boolean warned = warnAboutSharedFile(instancesDir, stateFile, environment);
            StateFileFormat.Parsed existing = readExisting(stateFile);
            // doc/specs/export-round-trip.md "State file" (S9): an entry written before state ids
            // existed gets one now, and the file is rewritten once below, so the id an export
            // writes is the one the next start reads back.
            boolean assigned = false;
            Map<String, LevelOverride> initial = new LinkedHashMap<>();
            for (LevelOverride override : existing.overrides()) {
                assigned |= override.stateId() == null;
                initial.put(override.loggerName(),
                        override.stateId() == null ? override.withStateId(newStateId()) : override);
            }
            Map<HandlerRef, HandlerLevelOverride> initialHandlers = new LinkedHashMap<>();
            for (HandlerLevelOverride override : existing.handlerOverrides()) {
                assigned |= override.stateId() == null;
                initialHandlers.put(override.handlerRef(),
                        override.stateId() == null ? override.withStateId(newStateId()) : override);
            }
            Map<String, PersistedRule> initialRules = new LinkedHashMap<>();
            for (PersistedRule rule : existing.rules()) {
                assigned |= rule.stateId() == null;
                initialRules.put(rule.id(), rule.stateId() == null ? rule.withStateId(newStateId()) : rule);
            }
            String membersStateId = existing.defaultHandlerMembersStateId();
            if (!existing.defaultHandlerMembers().isEmpty() && membersStateId == null) {
                assigned = true;
                membersStateId = newStateId();
            }
            FileStateStore store = new FileStateStore(stateFile, lock, initial, initialHandlers,
                    existing.defaultHandlerMembers(), membersStateId, initialRules, existing.stormDetection());
            if (assigned || warned) {
                // After the K5 warning, the instance's own file exists from now on, so the warning is
                // logged once, even if this instance never saves a change.
                store.persist();
            }
            return store;
        } catch (IOException | RuntimeException e) {
            // Don't leak the lock if anything after acquiring it fails --
            // otherwise this identity looks permanently held for the rest
            // of the JVM's life even though no store was ever constructed.
            releaseQuietly(lock);
            throw e;
        }
    }

    /**
     * doc/specs/instance-keyed-state.md K5: the first time an App Service instance starts with its own state
     * file, a file every instance used to share that still holds saved changes is named once and left as it
     * was. Its changes are not carried over, because it holds whichever instance saved last.
     *
     * @return whether the warning was logged; the caller then writes the instance's own file, so it is once
     */
    private static boolean warnAboutSharedFile(Path instancesDir, Path stateFile, UnaryOperator<String> environment) {
        String instance = InstanceIdentity.appServiceInstance(environment);
        if (instance == null || Files.exists(stateFile)) {
            return false;
        }
        Path shared = instancesDir.resolve(InstanceIdentity.legacyBaseName() + ".state.yaml");
        if (!Files.exists(shared) || !holdsChanges(shared)) {
            return false;
        }
        Diagnostics.warn("the state file " + shared + " was shared by every instance of this Azure App Service "
                + "app. This instance (" + InstanceName.display(instance) + ") now keeps its own state in "
                + stateFile + ". Changes saved in the shared file were not carried over: re-apply any sticky "
                + "ones. The shared file was left as it was; delete it once no instance needs it, which also "
                + "stops this warning on instances that start later.");
        return true;
    }

    /** Whether a state file holds any saved change. One that can't be read might, so it counts. */
    private static boolean holdsChanges(Path stateFile) {
        try {
            StateFileFormat.Parsed parsed = StateFileFormat.parse(Files.readString(stateFile, StandardCharsets.UTF_8));
            return !parsed.overrides().isEmpty() || !parsed.handlerOverrides().isEmpty()
                    || !parsed.defaultHandlerMembers().isEmpty() || !parsed.rules().isEmpty()
                    || parsed.stormDetection() != null;
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    private static void releaseQuietly(FileLock lock) {
        try {
            lock.release();
            lock.channel().close();
        } catch (IOException ignored) {
            // best effort -- we're already unwinding from a failure
        }
    }

    @Override
    public synchronized List<LevelOverride> loadAll() {
        return List.copyOf(cache.values());
    }

    @Override
    public synchronized void save(LevelOverride override) {
        LevelOverride existing = cache.get(override.loggerName());
        cache.put(override.loggerName(), override.withStateId(keptOrNew(existing == null ? null : existing.stateId(),
                override.stateId())));
        persist();
    }

    /**
     * The state id an upserted entry keeps -- doc/specs/export-round-trip.md S3: the one the
     * store already has for that key, else the one handed in (a resumed entry's own), else a
     * new one.
     */
    private static String keptOrNew(String existing, String incoming) {
        if (existing != null) {
            return existing;
        }
        return incoming != null ? incoming : newStateId();
    }

    private static String newStateId() {
        return UUID.randomUUID().toString();
    }

    @Override
    public synchronized void remove(String loggerName) {
        if (cache.remove(loggerName) != null) {
            persist();
        }
    }

    @Override
    public synchronized void removeAll(Collection<String> loggerNames) {
        boolean changed = false;
        for (String loggerName : loggerNames) {
            changed |= cache.remove(loggerName) != null;
        }
        if (changed) {
            persist();
        }
    }

    @Override
    public synchronized List<HandlerLevelOverride> loadAllHandlers() {
        return List.copyOf(handlerCache.values());
    }

    @Override
    public synchronized void saveHandler(HandlerLevelOverride override) {
        HandlerLevelOverride existing = handlerCache.get(override.handlerRef());
        handlerCache.put(override.handlerRef(), override.withStateId(
                keptOrNew(existing == null ? null : existing.stateId(), override.stateId())));
        persist();
    }

    @Override
    public synchronized void removeHandler(HandlerRef ref) {
        if (handlerCache.remove(ref) != null) {
            persist();
        }
    }

    @Override
    public synchronized void removeAllHandlers(Collection<HandlerRef> refs) {
        boolean changed = false;
        for (HandlerRef ref : refs) {
            changed |= handlerCache.remove(ref) != null;
        }
        if (changed) {
            persist();
        }
    }

    @Override
    public synchronized List<String> loadDefaultHandlerMembers() {
        return List.copyOf(defaultHandlerMembersCache);
    }

    @Override
    public synchronized void saveDefaultHandlerMembers(Collection<String> memberNames) {
        defaultHandlerMembersCache.clear();
        defaultHandlerMembersCache.addAll(memberNames);
        defaultHandlerMembersStateId = memberNames.isEmpty() ? null : keptOrNew(defaultHandlerMembersStateId, null);
        persist();
    }

    @Override
    public synchronized Optional<String> defaultHandlerMembersStateId() {
        return Optional.ofNullable(defaultHandlerMembersStateId);
    }

    @Override
    public synchronized void removeDefaultHandlerMembers() {
        if (!defaultHandlerMembersCache.isEmpty()) {
            defaultHandlerMembersCache.clear();
            defaultHandlerMembersStateId = null;
            persist();
        }
    }

    @Override
    public synchronized List<PersistedRule> loadAllRules() {
        return List.copyOf(ruleCache.values());
    }

    @Override
    public synchronized void saveRule(PersistedRule rule) {
        PersistedRule existing = ruleCache.get(rule.id());
        ruleCache.put(rule.id(), rule.withStateId(keptOrNew(existing == null ? null : existing.stateId(),
                rule.stateId())));
        persist();
    }

    @Override
    public synchronized void removeRule(String id) {
        if (ruleCache.remove(id) != null) {
            persist();
        }
    }

    @Override
    public synchronized void removeAllRules(Collection<String> ids) {
        boolean changed = false;
        for (String id : ids) {
            changed |= ruleCache.remove(id) != null;
        }
        if (changed) {
            persist();
        }
    }

    @Override
    public synchronized Optional<StormDetectionSetting> loadStormDetection() {
        return Optional.ofNullable(stormDetection);
    }

    @Override
    public synchronized void saveStormDetection(StormDetectionSetting setting) {
        stormDetection = Objects.requireNonNull(setting, "setting");
        persist();
    }

    @Override
    public synchronized void removeStormDetection() {
        if (stormDetection != null) {
            stormDetection = null;
            persist();
        }
    }

    @Override
    public synchronized void clear() {
        if (!cache.isEmpty() || !handlerCache.isEmpty() || !defaultHandlerMembersCache.isEmpty()
                || !ruleCache.isEmpty() || stormDetection != null) {
            cache.clear();
            handlerCache.clear();
            defaultHandlerMembersCache.clear();
            defaultHandlerMembersStateId = null;
            ruleCache.clear();
            stormDetection = null;
            persist();
        }
    }

    /**
     * {@code toAbsolutePath()} is doing real work here, not a defensive
     * no-op: {@link #resolveHome()}'s default ({@code ${user.home}/
     * .logaperture}) is always absolute, but its {@code -Dlogaperture.home}
     * override is used verbatim (no resolution against it) -- a relative
     * value there makes {@code stateFile} itself relative, resolved against
     * whatever the JVM's working directory happens to be. {@code logctl
     * env} promises a *fully-qualified* path (doc/specs/environment-report.md
     * "State file"), so this must stay, even though {@code -Dlogaperture.home}
     * is documented/conventionally used as an absolute path in practice.
     */
    @Override
    public Optional<Path> location() {
        return Optional.of(stateFile.toAbsolutePath());
    }

    /** The held instance lock; package-private so a test can assert where it sits (issue #363). */
    FileLock instanceLock() {
        return lock;
    }

    /**
     * Releases the instance lock. Production never calls this (the OS
     * releases it at process exit); tests do. {@code synchronized} on the
     * same monitor as {@link #save}/{@link #remove}/{@link #clear}/{@link
     * #loadAll} so this can never run concurrently with an in-flight
     * {@link #persist}.
     */
    @Override
    public synchronized void close() throws IOException {
        lock.release();
        lock.channel().close();
    }

    /**
     * Rewrites the whole state file and {@code fsync}s it -- called once per
     * {@link #save}/{@link #remove}/{@link #removeAll}/etc. A pattern {@code
     * setLogger} matching N loggers still does N full rewrite-and-fsync
     * cycles (each is a genuine upsert, so there's no batch primitive for
     * that direction -- doc/specs/persistence.md "Batch removal"), but a
     * bulk revert ({@code resetAll}, either expiry sweep) collapses to one
     * cycle via {@link #removeAll}/{@link #removeAllHandlers} (issue #17).
     */
    private void persist() {
        try {
            String content = StateFileFormat.write(List.copyOf(cache.values()), List.copyOf(handlerCache.values()),
                    List.copyOf(defaultHandlerMembersCache), defaultHandlerMembersStateId,
                    List.copyOf(ruleCache.values()), stormDetection);
            Path tmp = Files.createTempFile(stateFile.getParent(), stateFile.getFileName().toString(), ".tmp");
            try {
                Files.writeString(tmp, content, StandardCharsets.UTF_8);
                try (FileChannel fsync = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                    fsync.force(true);
                }
                Files.move(tmp, stateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp); // no-op once the move above has succeeded
            }
        } catch (IOException e) {
            // One attempt, one diagnostic line, move on -- doc/specs/persistence.md
            // "Failure handling": the in-memory mutation this call followed
            // already succeeded, so degrading silently to session-only
            // behavior here is a safe direction to fail in.
            Diagnostics.warn("failed to persist state file '" + stateFile
                    + "', this change will not survive a restart: " + e);
        }
    }

    private static StateFileFormat.Parsed readExisting(Path stateFile) {
        if (!Files.exists(stateFile)) {
            return new StateFileFormat.Parsed(List.of(), List.of(), List.of(), List.of());
        }
        try {
            return StateFileFormat.parse(Files.readString(stateFile, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            // A JVM that can't read its own state starts clean rather than
            // refusing to start -- fail-open, per doc/logaperture-spec.md §9.
            Diagnostics.warn("failed to load state file '" + stateFile
                    + "', resuming with nothing persisted: " + e);
            return new StateFileFormat.Parsed(List.of(), List.of(), List.of(), List.of());
        }
    }

    static Path resolveHome() {
        String explicit = System.getProperty(HOME_PROPERTY);
        if (explicit != null && !explicit.isBlank()) {
            return Path.of(explicit);
        }
        return Path.of(System.getProperty("user.home"), ".logaperture");
    }

    private static boolean isExplicitHome() {
        String explicit = System.getProperty(HOME_PROPERTY);
        return explicit != null && !explicit.isBlank();
    }

    /**
     * Where state goes when the default home cannot be used (doc/specs/logctl-attach.md #8): a
     * per-user directory under the temp directory. {@code logctl attach} writes the agent jar it
     * loads to the same place when its own home is unwritable.
     */
    static Path fallbackHome() {
        return Path.of(System.getProperty("java.io.tmpdir"), "logaperture-" + System.getProperty("user.name"));
    }

    private static FileLock acquireLock(Path lockFile) throws IOException {
        FileLock lock = tryLockOnce(lockFile);
        if (lock != null) {
            return lock;
        }
        long holderPid = readPidBestEffort(lockFile);
        boolean stale = !ON_WINDOWS && holderPid > 0 && ProcessHandle.of(holderPid).isEmpty();
        if (stale) {
            // The recorded holder is gone -- an abnormal exit that somehow
            // didn't release the OS lock (rare, but possible on some
            // network filesystems). Recreate the file and retry once.
            // Never on Windows: it releases a dead process's locks itself, and
            // ProcessHandle.of() also comes back empty for a live process it may
            // not query (a service JVM, another session), so a live holder could
            // be mistaken for a dead one and have its lock file deleted (issue #363).
            Files.deleteIfExists(lockFile);
            lock = tryLockOnce(lockFile);
            if (lock != null) {
                return lock;
            }
            holderPid = readPidBestEffort(lockFile);
        }
        throw new InstanceLockedException(holderPid);
    }

    /**
     * Where the instance lock sits in the lock file. The holder's pid is written at the start of
     * the file (see {@link #writeOwnPid}), and Windows enforces file locks on every other handle,
     * so a lock over those bytes would make the pid unreadable to the process that needs it:
     * {@code holderPid} came back {@code -1} (issue #363). Locking one byte far past the pid,
     * beyond the end of the file, leaves the pid readable everywhere. Must stay at or beyond
     * {@link #PID_READ_BYTES}, and beyond everything {@link #writeOwnPid} writes: a longer
     * payload would overlap the locked byte and break pid reads on Windows again.
     */
    static final long LOCK_OFFSET = 1024;

    /** Windows releases a dead process's locks itself, so stale-lock recovery is skipped there. */
    private static final boolean ON_WINDOWS = System.getProperty("os.name", "").startsWith("Windows");

    /** The length of the locked region, at {@link #LOCK_OFFSET}. */
    static final long LOCK_SIZE = 1;

    /** How many bytes from the start of the lock file {@link #readPidBestEffort} reads. */
    static final int PID_READ_BYTES = 64;

    private static FileLock tryLockOnce(Path lockFile) throws IOException {
        FileChannel channel = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        // One byte past the pid, not the whole file (LOCK_OFFSET). The JVM itself
        // (not just the OS) tracks locks per file, so a *second* instance racing
        // for the same identity from within this same process throws
        // OverlappingFileLockException rather than returning null --
        // doc/specs/persistence.md's own "two install() calls against the same
        // identity in one test process" case.
        LockAttempt lockPastThePid = () -> channel.tryLock(LOCK_OFFSET, LOCK_SIZE, false);
        return lockOrClose(channel, lockPastThePid);
    }

    /** One attempt to take a lock; {@code channel.tryLock(LOCK_OFFSET, LOCK_SIZE, false)} in production, a stub in tests. */
    @FunctionalInterface
    interface LockAttempt {
        FileLock tryLock() throws IOException;
    }

    /**
     * Runs {@code attempt} and returns its lock, closing {@code channel} on every other exit:
     * contention ({@code null} or {@link OverlappingFileLockException}) returns {@code null}, and
     * any other failure -- {@link IOException} or unchecked -- is rethrown with the channel closed,
     * so a failed attempt never leaks a file handle (issue #365). A failure from {@code close()}
     * is attached to the rethrown exception as suppressed.
     */
    static FileLock lockOrClose(Closeable channel, LockAttempt attempt) throws IOException {
        FileLock lock;
        try {
            lock = attempt.tryLock();
        } catch (OverlappingFileLockException e) {
            channel.close();
            return null;
        } catch (Throwable failure) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
        if (lock == null) {
            channel.close();
            return null;
        }
        return lock;
    }

    private static long readPidBestEffort(Path lockFile) {
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.READ)) {
            ByteBuffer buffer = ByteBuffer.allocate(PID_READ_BYTES);
            int read = channel.read(buffer);
            if (read <= 0) {
                return -1;
            }
            return Long.parseLong(new String(buffer.array(), 0, read, StandardCharsets.UTF_8).trim());
        } catch (IOException | NumberFormatException e) {
            return -1;
        }
    }

    private static void writeOwnPid(FileLock lock) throws IOException {
        FileChannel channel = lock.channel();
        channel.truncate(0);
        channel.position(0);
        channel.write(ByteBuffer.wrap(Long.toString(ProcessHandle.current().pid()).getBytes(StandardCharsets.UTF_8)));
        channel.force(true);
    }

    /**
     * Thrown by {@link #open()} when this identity's lock is held by
     * another live process — doc/specs/persistence.md "The same-working-
     * directory collision". The composition root's response is to degrade
     * to {@link StateStore#noOp()} for this JVM's entire lifetime and log a
     * diagnostic naming {@link InstanceIdentity#INSTANCE_ID_PROPERTY} as
     * the fix; this is not itself an error condition, so it deliberately
     * doesn't extend {@link RuntimeException}.
     */
    public static final class InstanceLockedException extends IOException {

        private final long holderPid;

        InstanceLockedException(long holderPid) {
            super("this JVM's instance identity is already locked by live process pid=" + holderPid
                    + " -- set -D" + InstanceIdentity.INSTANCE_ID_PROPERTY + "=<unique-id> to disambiguate");
            this.holderPid = holderPid;
        }

        public long holderPid() {
            return holderPid;
        }
    }
}
