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

import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.JsonException;
import org.logaperture.hub.protocol.Names;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * The hub's storage folder (doc/specs/hub.md, spike #8, #16 and Q7.4–Q7.10). Its layout:
 *
 * <pre>
 * hub-storage.json   written last by setup: the folder is set up
 * fleets.json        the list of fleets with saved settings, with each fleet's display name
 * fleets/&lt;key&gt;.json  one fleet's settings and revision
 * hub.lock           held while a hub uses the folder
 * owner              the running hub's random id, overwritten in place by each storage check
 * </pre>
 *
 * Every JSON file carries a checksum of its content; one that doesn't match is damaged. Files are replaced by writing
 * a temporary file, syncing it, renaming it over the old one and syncing the folder; a failure at the rename or later
 * may have left the new file in place ({@link SaveFailed#mayHaveHappened()}).
 */
final class Storage {

    static final String MARKER = "hub-storage.json";
    static final String LIST = "fleets.json";
    static final String FLEETS = "fleets";
    static final String AUDIT = "audit";
    static final String LOCK = "hub.lock";
    static final String OWNER = "owner";

    /**
     * Q7.4: file systems whose locks can't be trusted between machines. Any other type, including an unknown FUSE
     * file system, is allowed; the guide says to use a local disk.
     */
    static final Set<String> NETWORK_FILE_SYSTEMS = Set.of("cifs", "smb", "smb2", "smb3", "smbfs", "nfs", "nfs4",
            "9p", "afs", "ceph", "glusterfs", "fuse.glusterfs", "fuse.sshfs", "sshfs", "fuse.s3fs", "fuse.blobfuse",
            "fuse.blobfuse2", "lustre", "gpfs", "beegfs", "davfs", "fuse.davfs", "ocfs2", "gfs2");

    private static final int FORMAT = 1;
    private static final int OWNER_RECORD_BYTES = 64;

    private final Path dir;
    private final FileOps ops;

    private FileChannel lockChannel;
    private FileLock lock;
    private Object lockedFolderKey;
    private long ownerWrites;

    Storage(Path dir) {
        this(dir, FileOps.REAL);
    }

    Storage(Path dir, FileOps ops) {
        this.dir = dir;
        this.ops = ops;
    }

    Path dir() {
        return dir;
    }

    /** The file system the folder is on, or of its nearest existing parent when it is missing. */
    record Volume(String device, String type, long freeBytes, long totalBytes) {
    }

    /** One saved fleet. {@code settings} is opaque to the storage: their form belongs to the fleet commands. */
    record Fleet(String name, long revision, List<Object> settings, String request, String operator) {

        /** A revision no {@code logctl} change made. */
        Fleet(String name, long revision, List<Object> settings) {
            this(name, revision, settings, null, null);
        }
    }

    /** A file that exists but can't be used: unreadable, malformed, or with a checksum that doesn't match. */
    static final class Damaged extends Exception {
        Damaged(String message) {
            super(message);
        }
    }

    /** A save that failed; if {@code mayHaveHappened}, the new content may be in place (Q7.9). */
    static final class SaveFailed extends IOException {
        private final boolean mayHaveHappened;

        SaveFailed(String message, IOException cause, boolean mayHaveHappened) {
            super(message, cause);
            this.mayHaveHappened = mayHaveHappened;
        }

        boolean mayHaveHappened() {
            return mayHaveHappened;
        }
    }

    /** Another process holds the folder's lock. */
    static final class LockHeld extends Exception {
        LockHeld(String message) {
            super(message);
        }
    }

    boolean folderExists() {
        return Files.isDirectory(dir);
    }

    Volume volume() {
        Path probe = dir;
        while (probe != null && !Files.exists(probe)) {
            probe = probe.getParent();
        }
        if (probe == null) {
            return null;
        }
        try {
            FileStore store = Files.getFileStore(probe);
            return new Volume(store.name(), store.type(), store.getUsableSpace(), store.getTotalSpace());
        } catch (IOException e) {
            return null;
        }
    }

    /** Q7.4: the network file system the folder is on, or {@code null} when it may be used. */
    String refusedFileSystem() {
        try {
            String type = ops.fileSystemType(dir).toLowerCase(Locale.ROOT);
            return NETWORK_FILE_SYSTEMS.contains(type) ? type : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** Identifies the folder itself (its device and inode on Linux), so a disk mounted over it is noticed (Q7.10). */
    Object folderKey() {
        try {
            Object key = Files.readAttributes(dir, BasicFileAttributes.class).fileKey();
            return key != null ? key : dir.toRealPath();
        } catch (IOException e) {
            return null;
        }
    }

    boolean holdsLock() {
        return lock != null && lock.isValid();
    }

    /**
     * Takes the folder's lock, or keeps it if the folder is the one it was taken in. If the folder has been replaced (a
     * disk mounted over it), the old lock protects nothing, so it is released and taken again in the new one.
     */
    void lock() throws LockHeld, IOException {
        Object key = folderKey();
        if (holdsLock() && Objects.equals(key, lockedFolderKey)) {
            return;
        }
        unlock();
        FileChannel channel = FileChannel.open(dir.resolve(LOCK), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock taken;
        try {
            taken = channel.tryLock();
        } catch (OverlappingFileLockException sameJvm) {
            taken = null;
        } catch (IOException e) {
            channel.close();
            throw e;
        }
        if (taken == null) {
            channel.close();
            throw new LockHeld("Another hub is using the storage folder " + dir + ".");
        }
        lockChannel = channel;
        lock = taken;
        lockedFolderKey = key;
    }

    void unlock() {
        try {
            if (lock != null) {
                lock.release();
            }
        } catch (IOException ignored) {
            // the channel's close below releases it too
        }
        try {
            if (lockChannel != null) {
                lockChannel.close();
            }
        } catch (IOException ignored) {
            // nothing more to release
        }
        lock = null;
        lockChannel = null;
        lockedFolderKey = null;
    }

    boolean isSetUp() {
        return Files.exists(dir.resolve(MARKER));
    }

    /** The marker written by setup; damaged if it isn't one this hub wrote. */
    void readMarker() throws Damaged {
        Map<String, Object> marker = readChecked(dir.resolve(MARKER));
        try {
            if (Json.number(marker, "format") != FORMAT) {
                throw new Damaged(MARKER + " has a format this hub doesn't know.");
            }
        } catch (JsonException e) {
            throw new Damaged(MARKER + ": " + e.getMessage());
        }
    }

    /**
     * What stands in the way of setting up the folder: files a hub didn't put there before setup. Empty when it may be
     * set up. A list holding no fleets may be there, left by a setup that stopped before writing its marker.
     */
    List<String> filesBlockingSetup() throws IOException {
        List<String> blocking = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (name.equals(LOCK) || name.equals(OWNER) || name.startsWith(".")) {
                    continue;
                }
                if (name.equals(LIST) && isEmptyList()) {
                    continue;
                }
                if (name.equals(FLEETS) && Files.isDirectory(entry) && isEmptyFolder(entry)) {
                    continue;
                }
                blocking.add(name);
            }
        }
        blocking.sort(null);
        return blocking;
    }

    private boolean isEmptyList() {
        try {
            return readList().isEmpty();
        } catch (Damaged | NoSuchFileException e) {
            return false;
        }
    }

    private static boolean isEmptyFolder(Path folder) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
            return !entries.iterator().hasNext();
        }
    }

    /** Sets up empty storage: the fleet folder, an empty list, and then the marker, so a crash leaves it not set up. */
    void setUp() throws SaveFailed {
        createFleetFolder();
        writeList(List.of());
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("format", FORMAT);
        marker.put("setUpAt", Instant.now().toString());
        save(dir.resolve(MARKER), withChecksum(marker));
    }

    /**
     * Creates {@code fleets/} if it is missing, never the storage folder itself: if that has gone (its disk unmounted),
     * creating it would put the hub's state on whatever disk is underneath.
     */
    private void createFleetFolder() throws SaveFailed {
        Path fleets = dir.resolve(FLEETS);
        if (Files.isDirectory(fleets)) {
            return;
        }
        try {
            Files.createDirectory(fleets);
        } catch (java.nio.file.FileAlreadyExistsException raced) {
            if (!Files.isDirectory(fleets)) {
                throw new SaveFailed(fleets + " is not a folder.", raced, false);
            }
        } catch (IOException e) {
            String why = Files.isDirectory(dir) ? e.toString() : "the storage folder " + dir + " is missing";
            throw new SaveFailed("Couldn't create " + fleets + ": " + why, e, false);
        }
    }

    /** The display names in the fleet list, in its order. */
    List<String> readList() throws Damaged, NoSuchFileException {
        Path file = dir.resolve(LIST);
        if (!Files.exists(file)) {
            throw new NoSuchFileException(file.toString());
        }
        Map<String, Object> list = readChecked(file);
        try {
            if (Json.number(list, "format") != FORMAT) {
                throw new Damaged(LIST + " has a format this hub doesn't know.");
            }
            List<String> names = new ArrayList<>();
            Set<String> keys = new TreeSet<>();
            for (Object item : Json.list(list, "fleets")) {
                String name = Json.string(Json.asObject(item, "a fleet"), "name");
                if (!Names.isValid(name) || !keys.add(Names.key(name))) {
                    throw new Damaged(LIST + " names '" + name + "', which is not a valid fleet name or appears twice.");
                }
                names.add(name);
            }
            return names;
        } catch (JsonException e) {
            throw new Damaged(LIST + ": " + e.getMessage());
        }
    }

    void writeList(List<String> names) throws SaveFailed {
        List<Object> fleets = new ArrayList<>();
        for (String name : names) {
            fleets.add(Map.of("name", name));
        }
        Map<String, Object> list = new LinkedHashMap<>();
        list.put("format", FORMAT);
        list.put("fleets", fleets);
        save(dir.resolve(LIST), withChecksum(list));
    }

    /** The keys of the fleet files present, whatever the list says. */
    Set<String> fleetFileKeys() throws IOException {
        Set<String> keys = new TreeSet<>();
        Path folder = dir.resolve(FLEETS);
        if (!Files.isDirectory(folder)) {
            return keys;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder, "*.json")) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!name.startsWith(".")) {
                    keys.add(name.substring(0, name.length() - ".json".length()));
                }
            }
        }
        return keys;
    }

    Path fleetFile(String name) {
        return dir.resolve(FLEETS).resolve(Names.key(name) + ".json");
    }

    /** One fleet's saved settings. */
    Fleet readFleet(String name) throws Damaged, NoSuchFileException {
        Path file = fleetFile(name);
        if (!Files.exists(file)) {
            throw new NoSuchFileException(file.toString());
        }
        Map<String, Object> fleet = readChecked(file);
        try {
            if (Json.number(fleet, "format") != FORMAT) {
                throw new Damaged(file.getFileName() + " has a format this hub doesn't know.");
            }
            String saved = Json.string(fleet, "fleet");
            if (!Names.key(saved).equals(Names.key(name))) {
                throw new Damaged(file.getFileName() + " holds the fleet '" + saved + "', not '" + name + "'.");
            }
            long revision = Json.number(fleet, "revision");
            return new Fleet(name, revision, Json.list(fleet, "settings"), Json.stringOr(fleet, "request", null),
                    Json.stringOr(fleet, "operator", null));
        } catch (JsonException e) {
            throw new Damaged(file.getFileName() + ": " + e.getMessage());
        }
    }

    void writeFleet(Fleet fleet) throws SaveFailed {
        createFleetFolder();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("format", FORMAT);
        body.put("fleet", fleet.name());
        body.put("revision", fleet.revision());
        body.put("settings", fleet.settings());
        if (fleet.request() != null) {
            body.put("request", fleet.request());
            body.put("operator", fleet.operator());
        }
        save(fleetFile(fleet.name()), withChecksum(body));
    }

    /** The fleet name saved in the file of the fleet with key {@code key}; {@code null} when the file is damaged. */
    String readFleetName(String key) {
        try {
            Map<String, Object> fleet = readChecked(dir.resolve(FLEETS).resolve(key + ".json"));
            String saved = Json.string(fleet, "fleet");
            return Names.isValid(saved) && Names.key(saved).equals(key) ? saved : null;
        } catch (Damaged | JsonException e) {
            return null;
        }
    }

    /**
     * Copies {@code file} aside, as {@code <name>.damaged-<time>} in its folder, before a repair replaces it (spike,
     * "Keep a copy of a damaged file"). The copy's name ends in neither {@code .json} nor {@code .tmp}, so the hub
     * never reads it as state.
     *
     * @return the copy, or {@code null} when there was no file to copy
     */
    Path keepCopy(Path file, java.time.Instant now) throws IOException {
        if (!Files.exists(file)) {
            return null;
        }
        String stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .withZone(java.time.ZoneOffset.UTC).format(now);
        Path copy = file.resolveSibling(file.getFileName() + ".damaged-" + stamp);
        for (int n = 2; Files.exists(copy); n++) {
            copy = file.resolveSibling(file.getFileName() + ".damaged-" + stamp + "-" + n);
        }
        Files.copy(file, copy);
        ops.syncFolder(file.getParent());
        return copy;
    }

    /** Deletes a fleet's file, syncing the folder; a failure after the delete may have happened (Q7.9). */
    void deleteFleetFile(String name) throws SaveFailed {
        Path file = fleetFile(name);
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new SaveFailed("Couldn't delete " + file.getFileName() + ": " + e.getMessage(), e, false);
        }
        try {
            ops.syncFolder(file.getParent());
        } catch (IOException e) {
            throw new SaveFailed("Couldn't finish deleting " + file.getFileName() + ": " + e.getMessage(), e, true);
        }
    }

    private static final java.util.regex.Pattern REVISION = java.util.regex.Pattern.compile(
            "\"revision\"\\s*:\\s*(\\d{1,18})");

    /**
     * How much of the end of a fleet's audit file {@link #lastRecordedRevision} reads: revisions are recorded in the
     * order they are made, so the latest are at the end, and an audit file that is never rotated can't slow a repair.
     */
    static final int AUDIT_TAIL_BYTES = 1 << 20;

    /**
     * The highest revision recorded for the fleet in its file, read as text so a damaged file still tells, and in the
     * last {@link #AUDIT_TAIL_BYTES} of its audit file; 0 when neither has one. A repair, and a fleet created again
     * after it was deleted, numbers its revision past it.
     */
    long lastRecordedRevision(String fleetName) throws IOException {
        long highest = 0;
        Path file = fleetFile(fleetName);
        if (Files.isRegularFile(file)) {
            byte[] saved = Files.readAllBytes(file); // small: a fleet holds at most Protocol.MAX_SETTINGS settings
            highest = highestRevisionIn(saved, 0, saved.length);
        }
        Path audit = dir.resolve(AUDIT).resolve(Names.key(fleetName) + ".log");
        if (Files.isRegularFile(audit)) {
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(audit,
                    java.nio.file.StandardOpenOption.READ)) {
                long size = channel.size();
                java.nio.ByteBuffer tail = java.nio.ByteBuffer.allocate((int) Math.min(size, AUDIT_TAIL_BYTES));
                long from = size - tail.capacity();
                while (tail.hasRemaining() && channel.read(tail, from + tail.position()) >= 0) {
                    // read until the buffer is full
                }
                highest = Math.max(highest, highestRevisionIn(tail.array(), 0, tail.position()));
            }
        }
        return highest;
    }

    private static long highestRevisionIn(byte[] bytes, int from, int length) {
        // Decoding replaces bytes that aren't UTF-8, such as a character cut at the start of an audit tail.
        java.util.regex.Matcher matcher = REVISION.matcher(new String(bytes, from, length, StandardCharsets.UTF_8));
        long highest = 0;
        while (matcher.find()) {
            highest = Math.max(highest, Long.parseLong(matcher.group(1)));
        }
        return highest;
    }

    /**
     * Appends one line to the fleet's audit file, {@code audit/<key>.log} (C17), and syncs it. Only ever appended to:
     * the hub reads it back only as text, for {@link #lastRecordedRevision}, so a damaged line can't stop it. Opened
     * for each line, so an operator can rename it away while the hub runs.
     */
    void appendAudit(String fleetName, String line) throws IOException {
        Path folder = dir.resolve(AUDIT);
        if (!Files.isDirectory(dir)) {
            throw new NoSuchFileException(dir.toString()); // never create the storage folder itself
        }
        Files.createDirectories(folder);
        ops.append(folder.resolve(Names.key(fleetName) + ".log"), (line + "\n").getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Q7.5: records {@code ownerId} as the folder's owner. Done once on starting to serve; {@link #checkOwner} then
     * rewrites the same bytes in place.
     */
    void claimOwner(String ownerId) throws IOException {
        ownerWrites = 0;
        writeOwner(ownerId);
    }

    /**
     * Q7.5: confirms {@code ownerId} still owns the folder and that a small durable write still works. Overwrites one
     * fixed-size file in place, which still works on a full disk.
     *
     * @return {@code null} when all is well, else why the hub must stop
     */
    String checkOwner(String ownerId) {
        try {
            byte[] record = ops.readAll(dir.resolve(OWNER));
            String owner = new String(record, StandardCharsets.US_ASCII).strip();
            int space = owner.indexOf(' ');
            String id = space < 0 ? owner : owner.substring(0, space);
            if (!id.equals(ownerId)) {
                return "Another hub has taken over the storage folder " + dir + " (owner " + id + ").";
            }
            writeOwner(ownerId);
            return null;
        } catch (NoSuchFileException e) {
            return "The storage folder " + dir + " has lost its owner file: was the disk removed?";
        } catch (IOException e) {
            return "The storage folder " + dir + " can't be used: " + e.getMessage();
        }
    }

    private void writeOwner(String ownerId) throws IOException {
        String text = ownerId + " " + Long.toHexString(++ownerWrites);
        byte[] record = new byte[OWNER_RECORD_BYTES];
        java.util.Arrays.fill(record, (byte) ' ');
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, record, 0, Math.min(bytes.length, OWNER_RECORD_BYTES - 1));
        record[OWNER_RECORD_BYTES - 1] = '\n';
        ops.overwriteInPlace(dir.resolve(OWNER), record);
    }

    private Map<String, Object> readChecked(Path file) throws Damaged {
        String text;
        try {
            text = ops.readString(file);
        } catch (IOException e) {
            throw new Damaged("Can't read " + file.getFileName() + ": " + e.getMessage());
        }
        Map<String, Object> object;
        try {
            object = Json.parseObject(text);
        } catch (JsonException e) {
            throw new Damaged(file.getFileName() + " is not valid: " + e.getMessage());
        }
        Object checksum = object.get("checksum");
        Map<String, Object> body = new LinkedHashMap<>(object);
        body.remove("checksum");
        if (!(checksum instanceof String) || !checksum.equals(checksum(body))) {
            throw new Damaged(file.getFileName() + " doesn't match its checksum: it was cut short, damaged or edited.");
        }
        return body;
    }

    static String withChecksum(Map<String, Object> body) {
        Map<String, Object> object = new LinkedHashMap<>(body);
        object.put("checksum", checksum(body));
        return Json.write(object) + "\n";
    }

    static String checksum(Map<String, Object> body) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(Json.write(body).getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this JDK", e);
        }
    }

    /** Replaces {@code file} with {@code text}: temporary file, sync, rename, sync the folder. */
    private void save(Path file, String text) throws SaveFailed {
        Path temporary = file.resolveSibling("." + file.getFileName() + ".tmp");
        try {
            ops.writeAndSync(temporary, text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new SaveFailed("Couldn't write " + file.getFileName() + ": " + e.getMessage(), e, false);
        }
        try {
            ops.rename(temporary, file);
            ops.syncFolder(file.getParent());
        } catch (IOException e) {
            throw new SaveFailed("Couldn't finish saving " + file.getFileName() + ": " + e.getMessage(), e, true);
        }
    }

    /** The file operations a save and a storage check use, so a test can make one fail or hang. */
    interface FileOps {

        void writeAndSync(Path file, byte[] bytes) throws IOException;

        void rename(Path from, Path to) throws IOException;

        void syncFolder(Path folder) throws IOException;

        void overwriteInPlace(Path file, byte[] bytes) throws IOException;

        byte[] readAll(Path file) throws IOException;

        default String fileSystemType(Path folder) throws IOException {
            return Files.getFileStore(folder).type();
        }

        /** Appends {@code bytes} and syncs the file, creating it if missing. */
        default void append(Path file, byte[] bytes) throws IOException {
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(false);
            }
        }

        default String readString(Path file) throws IOException {
            return new String(readAll(file), StandardCharsets.UTF_8);
        }

        FileOps REAL = new FileOps() {
            @Override
            public void writeAndSync(Path file, byte[] bytes) throws IOException {
                try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    writeFully(channel, bytes);
                    channel.force(true);
                }
            }

            @Override
            public void rename(Path from, Path to) throws IOException {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }

            @Override
            public void syncFolder(Path folder) throws IOException {
                if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
                    return; // a folder can't be opened for syncing there; the hub's hosts are Linux (Q7.1)
                }
                try (FileChannel channel = FileChannel.open(folder, StandardOpenOption.READ)) {
                    channel.force(true);
                }
            }

            @Override
            public void overwriteInPlace(Path file, byte[] bytes) throws IOException {
                try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE)) {
                    channel.position(0);
                    writeFully(channel, bytes);
                    channel.force(false);
                }
            }

            @Override
            public byte[] readAll(Path file) throws IOException {
                return Files.readAllBytes(file);
            }

            private void writeFully(FileChannel channel, byte[] bytes) throws IOException {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
            }
        };
    }
}
