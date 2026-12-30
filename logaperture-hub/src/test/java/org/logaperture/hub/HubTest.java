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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.logaperture.hub.protocol.Protocol;
import org.junit.jupiter.api.io.TempDir;
import org.logaperture.hub.control.HubFleetData;
import org.logaperture.hub.control.HubProblemData;
import org.logaperture.hub.control.HubRefusedException;
import org.logaperture.hub.control.HubSetupData;
import org.logaperture.hub.control.HubStatusData;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.Setting;

import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hub's states (doc/specs/hub.md; spike Q7.4–Q7.6, Q7.9, Q7.10), each case from the spike's prototype tables, run
 * against the real storage code in a temporary folder.
 */
class HubTest {

    @TempDir
    Path temp;

    private final BlockingQueue<Integer> exits = new LinkedBlockingQueue<>();
    private final List<Hub> hubs = new ArrayList<>();
    private Duration recheck = Duration.ofMillis(50);

    @BeforeAll
    static void quiet() {
        Log.to(new PrintStream(OutputStream.nullOutputStream()));
    }

    @AfterEach
    void closeHubs() {
        hubs.forEach(Hub::close);
    }

    private int maxFleets = 100;

    private HubConfig config(Path storage) {
        Path tokens = temp.resolve("tokens");
        try {
            Files.writeString(tokens, TOKEN + "\n");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return new HubConfig("test-hub", new InetSocketAddress("127.0.0.1", 0), temp.resolve("k.p12"),
                temp.resolve("k.pw"), storage, Duration.ofMillis(50), Duration.ofMillis(400), recheck,
                new HubConfig.NodeSettings(tokens, Duration.ofSeconds(25), Duration.ofSeconds(90), maxFleets, 1000,
                        5000));
    }

    private static final String TOKEN = "join-token-0123456789";

    /** Joins {@code fleet} as node {@code node}; the reply's status. */
    private static int join(Hub hub, String fleet, String node) {
        int[] status = new int[1];
        Nodes.Responder recordStatus = reply -> status[0] = reply.status();
        hub.nodes().join("127.0.0.1", TOKEN, new org.logaperture.hub.protocol.Messages.Join(fleet, node, "r-1",
                node, "1.1.0", "21", "agent", "none", List.of("jul"), List.of("levels")).toJson(), recordStatus);
        return status[0];
    }

    @Test
    void theFirstNodeOfAFleetCreatesItOnDisk() throws Exception {
        Path dir = setUpStorage("state");
        Hub hub = hub(dir);
        assertEquals(200, join(hub, "Orders", "n-1"));
        assertEquals(200, join(hub, "ORDERS", "n-2"));
        assertTrue(Files.exists(dir.resolve(Storage.FLEETS).resolve("orders.json")));
        assertEquals(List.of("Orders"), new Storage(dir).readList());
        HubFleetData fleet = hub.status().getFleets().get(0);
        assertEquals("Orders", fleet.getName(), "the first node's spelling");
        assertEquals(2, fleet.getNodes());
        hub.close();

        Hub again = hub(dir);
        assertEquals(Hub.Mode.SERVING, again.mode(), "a created fleet is in the list and has its file");
        assertEquals(0, again.status().getFleets().get(0).getNodes(), "nodes join again after a restart");
    }

    @Test
    void theFleetLimitIsKept() throws Exception {
        maxFleets = 1;
        Hub hub = hub(setUpStorage("state"));
        assertEquals(200, join(hub, "Orders", "n-1"));
        assertEquals(429, join(hub, "Billing", "n-2"));
        assertEquals(1, hub.status().getFleets().size());
    }

    @Test
    void aFleetThatMayHaveBeenCreatedRestartsTheHub() throws Exception {
        FaultyOps ops = new FaultyOps();
        Hub hub = hub(setUpStorage("state"), ops, false);
        ops.failRename = true;
        assertEquals(503, join(hub, "Orders", "n-1"));
        assertEquals(Hub.EXIT_RESTART, exits.poll(5, TimeUnit.SECONDS));
    }

    @Test
    void aFleetWhoseListCertainlyWasntSavedLeavesNoFileBehind() throws Exception {
        FaultyOps ops = new FaultyOps();
        Path dir = setUpStorage("state");
        Hub hub = hub(dir, ops, false);
        ops.failWriteOf = Storage.LIST;
        assertEquals(503, join(hub, "Billing", "n-1"));
        assertFalse(Files.exists(dir.resolve(Storage.FLEETS).resolve("billing.json")), "taken back");
        assertEquals(Hub.Mode.SERVING, hub.mode());
        assertNull(exits.poll(200, TimeUnit.MILLISECONDS), "nothing may have happened, so no restart");
        hub.close();
        assertEquals(Hub.Mode.SERVING, hub(dir).mode(), "the next start finds no unlisted file");
    }

    @Test
    void aFleetOverTheSettingsLimitIsUnavailableAndCantBeSavedSo() throws Exception {
        Path dir = setUpStorage("state", fleet("KeywordService", 3, Protocol.MAX_SETTINGS + 1),
                fleet("Orders", 1, 0));
        Hub hub = hub(dir);
        HubFleetData keywords = hub.status().getFleets().stream().filter(f -> f.getName().equals("KeywordService"))
                .findFirst().orElseThrow();
        assertFalse(keywords.isAvailable());
        assertTrue(keywords.getReason().contains("more than a fleet may have"), keywords.getReason());
        assertEquals(200, join(hub, "KeywordService", "n-1"), "nodes join, and keep their settings (#8)");
        List<org.logaperture.hub.protocol.Setting> tooMany = new ArrayList<>();
        for (int i = 0; i <= Protocol.MAX_SETTINGS; i++) {
            tooMany.add(new org.logaperture.hub.protocol.Setting("s" + i,
                    org.logaperture.hub.protocol.Setting.Kind.LEVEL, "com.acme." + i, "DEBUG", null, null, 0, false,
                    org.logaperture.hub.protocol.Setting.Tier.STICKY, null, null, "alice", 1L));
        }
        HubRefusedException refused = assertThrows(HubRefusedException.class, () -> hub.saveFleet("Orders", tooMany));
        assertEquals(HubRefusedException.NOT_APPLICABLE, refused.code());
    }

    @Test
    void aDamagedSettingMakesItsFleetUnavailable() throws Exception {
        Path dir = setUpStorage("state", fleet("KeywordService", 3, 1));
        Storage storage = new Storage(dir);
        storage.writeFleet(new Storage.Fleet("KeywordService", 3, List.of(Map.of("id", "s1", "kind", "level"))));
        Hub hub = hub(dir);
        assertEquals(Hub.Mode.SERVING, hub.mode(), "#8: one fleet, not the hub");
        HubFleetData fleet = hub.status().getFleets().get(0);
        assertFalse(fleet.isAvailable());
        assertTrue(fleet.getReason().contains("setting 0"), fleet.getReason());
        assertEquals(200, join(hub, "KeywordService", "n-1"), "nodes still join, and keep their settings");
    }

    private Hub hub(Path storage, FaultyOps ops, boolean maintenance) {
        Hub.Exit recordExit = (code, why) -> exits.add(code);
        Hub hub = new Hub(config(storage), new Storage(storage, ops), "test", List.of("sha256/x"), "127.0.0.1:0",
                maintenance, recordExit);
        hubs.add(hub);
        hub.start();
        return hub;
    }

    private Hub hub(Path storage) {
        return hub(storage, new FaultyOps(), false);
    }

    /** Storage set up as setup leaves it, plus the given fleets. */
    private Path setUpStorage(String folder, Storage.Fleet... fleets) throws Exception {
        Path dir = Files.createDirectories(temp.resolve(folder));
        Storage storage = new Storage(dir);
        storage.setUp();
        List<String> names = new ArrayList<>();
        for (Storage.Fleet fleet : fleets) {
            storage.writeFleet(fleet);
            names.add(fleet.name());
        }
        storage.writeList(names);
        return dir;
    }

    private static Storage.Fleet fleet(String name, long revision, int settings) {
        List<Object> list = new ArrayList<>();
        for (int i = 0; i < settings; i++) {
            list.add(new org.logaperture.hub.protocol.Setting("s" + i,
                    org.logaperture.hub.protocol.Setting.Kind.LEVEL, "com.acme." + i, "DEBUG", null, null, 0, false,
                    org.logaperture.hub.protocol.Setting.Tier.STICKY, null, null, "alice", 1L).toStored(0));
        }
        return new Storage.Fleet(name, revision, list);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out");
            }
            Thread.sleep(10);
        }
    }

    private static List<String> problemCodes(Hub hub) {
        return hub.status().getProblems().stream().map(HubProblemData::getCode).toList();
    }

    @Test
    void setUpStorageServesAtOnce() throws Exception {
        Hub hub = hub(setUpStorage("state", fleet("KeywordService", 3, 2)));

        assertEquals(Hub.Mode.SERVING, hub.mode());
        HubStatusData status = hub.status();
        assertEquals(HubStatusData.SERVING, status.getState());
        assertEquals(List.of(), status.getProblems());
        HubFleetData fleet = status.getFleets().get(0);
        assertEquals("KeywordService", fleet.getName());
        assertEquals(3, fleet.getRevision());
        assertEquals(2, fleet.getSettings());
        assertTrue(fleet.isAvailable());
        assertTrue(hub.ready());
        assertTrue(hub.live());
    }

    @Test
    void newStorageIsSetUpOnlyWhenAskedAndThenWaitsForServe() throws Exception {
        Path dir = Files.createDirectories(temp.resolve("state"));
        Hub hub = hub(dir);
        assertEquals(List.of("not-set-up"), problemCodes(hub));
        assertFalse(hub.ready());
        assertTrue(hub.live(), "Q7.6: a hub in maintenance stays live, so the platform doesn't restart it");
        Thread.sleep(200);
        assertFalse(Files.exists(dir.resolve(Storage.MARKER)), "it never sets up storage by itself");

        HubSetupData preview = hub.setup(false);
        assertFalse(preview.isDone());
        assertTrue(preview.getWarning().contains("right disk"));
        assertFalse(Files.exists(dir.resolve(Storage.MARKER)));

        assertTrue(hub.setup(true).isDone());
        Thread.sleep(200);
        assertEquals(Hub.Mode.MAINTENANCE, hub.mode(), "Q7.10: after a setup it waits for serve");
        assertTrue(hub.status().isWaitingForServe());
        assertEquals(List.of("repaired"), problemCodes(hub));

        assertEquals(HubStatusData.SERVING, hub.serve().getState());
        assertTrue(hub.ready());
        assertThrows(HubRefusedException.class, () -> hub.setup(true), "setup is refused once serving");
    }

    @Test
    void aMissingFolderIsNeverCreatedAndTheHubServesWhenItComesBack() throws Exception {
        Path dir = temp.resolve("disk/state");
        Hub hub = hub(dir);
        assertEquals(List.of("storage-missing"), problemCodes(hub));
        HubRefusedException refused = assertThrows(HubRefusedException.class, () -> hub.setup(true));
        assertEquals(HubRefusedException.UNAVAILABLE, refused.code());
        assertFalse(Files.exists(dir));
        assertEquals(-1, hub.status().getFreeBytes(), "another disk's free space isn't shown as the storage's");
        assertEquals("", hub.status().getStorageDevice());

        // The disk is mounted, with the hub's state on it: no repair, so it serves by itself (Q7.10).
        Path ready = setUpStorage("prepared", fleet("SMTPService", 8, 1));
        Files.createDirectories(dir.getParent());
        Files.move(ready, dir);
        await(hub::ready);
        assertEquals("SMTPService", hub.status().getFleets().get(0).getName());
    }

    @Test
    void maintenanceWhenAskedWaitsForServe() throws Exception {
        Hub hub = hub(setUpStorage("state", fleet("KeywordService", 1, 1)), new FaultyOps(), true);
        Thread.sleep(200);
        assertEquals(Hub.Mode.MAINTENANCE, hub.mode());
        HubStatusData status = hub.status();
        assertTrue(status.isWaitingForServe());
        assertEquals(List.of("requested"), problemCodes(hub));
        assertEquals(1, status.getFleets().size(), "the loaded state can be checked before any node follows it");

        hub.serve();
        assertTrue(hub.ready());
        assertEquals(HubRefusedException.NOT_APPLICABLE,
                assertThrows(HubRefusedException.class, hub::serve).code());
    }

    @Test
    void aSecondHubOnTheSameStorageExits() throws Exception {
        Path dir = setUpStorage("state");
        hub(dir);
        hub(dir);
        assertEquals(Hub.EXIT_REFUSED, exits.poll(5, TimeUnit.SECONDS));
    }

    @Test
    void aNetworkFileSystemIsRefused() throws Exception {
        FaultyOps ops = new FaultyOps();
        ops.fileSystemType = "cifs";
        Hub hub = hub(setUpStorage("state"), ops, false);
        assertEquals(Hub.EXIT_REFUSED, exits.poll(5, TimeUnit.SECONDS));
        assertFalse(hub.live());
    }

    @Test
    void aMissingListStopsEveryFleetUntilRepaired() throws Exception {
        Path dir = setUpStorage("state", fleet("KeywordService", 2, 1));
        Files.delete(dir.resolve(Storage.LIST));
        Hub hub = hub(dir);
        assertEquals(List.of("list-missing"), problemCodes(hub));
        assertEquals(HubRefusedException.UNAVAILABLE, assertThrows(HubRefusedException.class, hub::serve).code());

        // Putting the list back is not a repair the hub made, so it serves by itself.
        new Storage(dir).writeList(List.of("KeywordService"));
        await(hub::ready);
    }

    @Test
    void aFleetFileNotInTheListMeansMaintenance() throws Exception {
        Path dir = setUpStorage("state", fleet("KeywordService", 2, 1));
        new Storage(dir).writeFleet(fleet("SMTPService", 4, 1));
        Hub hub = hub(dir);
        assertEquals(List.of("unlisted-file"), problemCodes(hub));
        assertTrue(hub.status().getProblems().get(0).getMessage().contains("smtpservice"));
    }

    @Test
    void aDamagedOrMissingFleetFileMakesOnlyThatFleetUnavailable() throws Exception {
        Path dir = setUpStorage("state", fleet("KeywordService", 2, 2), fleet("SMTPService", 4, 1),
                fleet("Billing", 1, 1));
        Path keyword = dir.resolve("fleets/keywordservice.json");
        String text = Files.readString(keyword);
        Files.writeString(keyword, text.substring(0, text.length() / 2));
        Path smtp = dir.resolve("fleets/smtpservice.json");
        Files.writeString(smtp, Files.readString(smtp).replace("\"revision\":4", "\"revision\":5"));
        Files.delete(dir.resolve("fleets/billing.json"));

        Hub hub = hub(dir);
        assertTrue(hub.ready(), "an unavailable fleet doesn't stop the others");
        List<HubFleetData> fleets = hub.status().getFleets();
        assertEquals(3, fleets.size());
        for (HubFleetData fleet : fleets) {
            assertFalse(fleet.isAvailable(), fleet.getName());
        }
        assertTrue(fleets.get(0).getReason().contains("not valid"), fleets.get(0).getReason());
        assertTrue(fleets.get(1).getReason().contains("checksum"), fleets.get(1).getReason());
        assertEquals("its file is missing", fleets.get(2).getReason());
    }

    @Test
    void anotherOwnerStopsAServingHub() throws Exception {
        Path dir = setUpStorage("state");
        Hub hub = hub(dir);
        assertTrue(hub.ready());
        Files.writeString(dir.resolve(Storage.OWNER), "someone-else 1\n");
        assertEquals(Hub.EXIT_RESTART, exits.poll(5, TimeUnit.SECONDS));
        assertFalse(hub.ready());
    }

    @Test
    void aFailingStorageCheckStopsAServingHub() throws Exception {
        FaultyOps ops = new FaultyOps();
        Hub hub = hub(setUpStorage("state"), ops, false);
        assertTrue(hub.ready());
        ops.failOwnerWrite = true;
        assertEquals(Hub.EXIT_RESTART, exits.poll(5, TimeUnit.SECONDS));
        assertFalse(hub.ready());
    }

    @Test
    void aHungStorageCheckStopsAServingHubWithinTheLimit() throws Exception {
        FaultyOps ops = new FaultyOps();
        Hub hub = hub(setUpStorage("state"), ops, false);
        assertTrue(hub.ready());
        CountDownLatch hang = new CountDownLatch(1);
        ops.hangOwnerWrite = hang;
        long start = System.nanoTime();
        try {
            assertEquals(Hub.EXIT_RESTART, exits.poll(5, TimeUnit.SECONDS));
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(millis < 2000, "stopped after " + millis + " ms with a 400 ms limit");
            assertFalse(hub.ready());
        } finally {
            hang.countDown();
        }
    }

    @Test
    void aSaveThatMayHaveHappenedIsNotConfirmedAndRestartsTheHub() throws Exception {
        Path dir = Files.createDirectories(temp.resolve("state"));
        FaultyOps ops = new FaultyOps();
        Hub hub = hub(dir, ops, false);
        ops.failRename = true;
        HubRefusedException refused = assertThrows(HubRefusedException.class, () -> hub.setup(true));
        assertEquals(HubRefusedException.NOT_CONFIRMED, refused.code());
        assertEquals(Hub.EXIT_RESTART, exits.poll(5, TimeUnit.SECONDS));
    }

    @Test
    void aSaveThatFailedCleanlyLeavesTheHubRunning() throws Exception {
        Path dir = Files.createDirectories(temp.resolve("state"));
        FaultyOps ops = new FaultyOps();
        Hub hub = hub(dir, ops, false);
        ops.failWrite = true;
        assertEquals(HubRefusedException.UNAVAILABLE,
                assertThrows(HubRefusedException.class, () -> hub.setup(true)).code());
        assertNull(exits.poll(300, TimeUnit.MILLISECONDS));
        ops.failWrite = false;
        assertTrue(hub.setup(true).isDone());
    }

    @Test
    void setupNeedsAnEmptyFolder() throws Exception {
        Path dir = Files.createDirectories(temp.resolve("state"));
        Files.writeString(dir.resolve("notes.txt"), "not the hub's");
        Hub hub = hub(dir);
        HubProblemData problem = hub.status().getProblems().get(0);
        assertEquals("not-set-up", problem.getCode());
        assertTrue(problem.getMessage().contains("notes.txt"));
        assertThrows(HubRefusedException.class, () -> hub.setup(true));
    }

    @Test
    void aSetupCutShortBeforeItsMarkerCanBeRunAgain() throws Exception {
        Path dir = Files.createDirectories(temp.resolve("state"));
        Storage storage = new Storage(dir);
        Files.createDirectories(dir.resolve(Storage.FLEETS));
        storage.writeList(List.of());
        Hub hub = hub(dir);
        assertEquals(List.of("not-set-up"), problemCodes(hub));
        assertTrue(hub.setup(true).isDone());
    }

    @Test
    void savesNeverCreateTheStorageFolder() throws Exception {
        Path dir = temp.resolve("unmounted/state");
        Storage storage = new Storage(dir);
        assertThrows(Storage.SaveFailed.class, storage::setUp);
        assertThrows(Storage.SaveFailed.class, () -> storage.writeFleet(fleet("KeywordService", 1, 1)));
        assertFalse(Files.exists(dir));
        assertFalse(Files.exists(dir.getParent()));
    }

    @Test
    void hungStorageInMaintenanceStopsTheHubWithoutHangingStatus() throws Exception {
        FaultyOps ops = new FaultyOps();
        Hub hub = hub(setUpStorage("state"), ops, true);
        CountDownLatch hang = new CountDownLatch(1);
        ops.hangReads = hang;
        try {
            java.util.concurrent.CompletableFuture<HubStatusData> status =
                    java.util.concurrent.CompletableFuture.supplyAsync(hub::status);
            assertEquals(Hub.EXIT_RESTART, exits.poll(5, TimeUnit.SECONDS));
            assertNotNull(status.get(3, TimeUnit.SECONDS), "status answers while the storage hangs");
            assertFalse(hub.live());
            assertEquals(HubRefusedException.UNAVAILABLE,
                    assertThrows(HubRefusedException.class, hub::serve).code());
        } finally {
            hang.countDown();
        }
    }

    @Test
    void afterAStorageFailureTheLockIsLeftForTheProcessExit() throws Exception {
        Path dir = setUpStorage("state");
        FaultyOps ops = new FaultyOps();
        Hub hub = hub(dir, ops, false);
        ops.failOwnerWrite = true;
        assertEquals(Hub.EXIT_RESTART, exits.poll(5, TimeUnit.SECONDS));
        hub.close();
        assertThrows(Storage.LockHeld.class, () -> new Storage(dir).lock(),
                "closing a file on failed storage could block the exit");
    }

    @Test
    void aCleanCloseReleasesTheLock() throws Exception {
        Path dir = setUpStorage("state");
        Hub hub = hub(dir);
        assertTrue(hub.ready());
        hub.close();
        Storage next = new Storage(dir);
        next.lock();
        next.unlock();
    }

    @Test
    void aHubThatIsStoppingRefusesServeAndSetup() throws Exception {
        Path dir = Files.createDirectories(temp.resolve("state"));
        FaultyOps ops = new FaultyOps();
        Hub hub = hub(dir, ops, false);
        ops.failRename = true;
        assertEquals(HubRefusedException.NOT_CONFIRMED,
                assertThrows(HubRefusedException.class, () -> hub.setup(true)).code());
        ops.failRename = false;
        assertEquals(HubRefusedException.UNAVAILABLE, assertThrows(HubRefusedException.class, hub::serve).code());
        assertEquals(HubRefusedException.UNAVAILABLE,
                assertThrows(HubRefusedException.class, () -> hub.setup(true)).code());
        assertFalse(hub.ready());
        assertEquals(Hub.EXIT_RESTART, exits.poll(5, TimeUnit.SECONDS));
        assertFalse(hub.ready(), "it never started serving on the way out");
    }

    @Test
    void setupTakesTheLockAgainWhenTheFolderWasReplaced() throws Exception {
        recheck = Duration.ofMinutes(1);
        Path dir = Files.createDirectories(temp.resolve("state"));
        Hub hub = hub(dir);
        assertEquals(List.of("not-set-up"), problemCodes(hub));

        // A different disk mounted over the path, already in use by another hub.
        Files.move(dir, temp.resolve("old-state"));
        Files.createDirectories(dir);
        Storage other = new Storage(dir);
        other.lock();
        try {
            HubRefusedException refused = assertThrows(HubRefusedException.class, () -> hub.setup(true));
            assertTrue(refused.getMessage().contains("Another hub"), refused.getMessage());
            assertFalse(Files.exists(dir.resolve(Storage.MARKER)));
            assertFalse(Files.exists(dir.resolve(Storage.LIST)));
        } finally {
            other.unlock();
        }
    }

    @Test
    void theOwnerRecordIsOverwrittenInPlace() throws Exception {
        Path dir = setUpStorage("state");
        Storage storage = new Storage(dir);
        storage.claimOwner("abc");
        long size = Files.size(dir.resolve(Storage.OWNER));
        assertNull(storage.checkOwner("abc"));
        assertNull(storage.checkOwner("abc"));
        assertEquals(size, Files.size(dir.resolve(Storage.OWNER)));
        assertNotNull(storage.checkOwner("other"));
        assertTrue(Files.readString(dir.resolve(Storage.OWNER), StandardCharsets.US_ASCII).startsWith("abc 3"));
    }

    // ---- slice 3: changes from logctl

    private static String setLevel(String logger, String level, String request) {
        return org.logaperture.hub.protocol.Json.write(org.logaperture.hub.protocol.FleetChange.setLevel(logger, level,
                org.logaperture.hub.protocol.Setting.Tier.FOR, 1_800_000L, "incident 4412", "alice", request)
                .toJson());
    }

    @Test
    void aChangeIsSavedAuditedAndSentWithItsRequest() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 1, 0));
        Hub hub = hub(dir);
        assertEquals(200, join(hub, "Orders", "n-1"));
        org.logaperture.hub.control.HubChangeData done = hub.change("ORDERS", setLevel("com.acme", "DEBUG", "req-1"));
        assertTrue(done.isSaved());
        assertEquals("Orders", done.getFleet(), "the hub's spelling");
        assertEquals(2, done.getRevision());
        assertEquals("req-1", done.getRequest());
        assertEquals(List.of("com.acme → DEBUG (for 30m)"), done.getChanges());

        Storage.Fleet saved = new Storage(dir).readFleet("Orders");
        assertEquals(2, saved.revision());
        assertEquals("req-1", saved.request(), "kept, so a restarted hub's snapshots still name it");
        assertEquals("alice", saved.operator());
        List<String> audit = Files.readAllLines(dir.resolve(Storage.AUDIT).resolve("orders.log"));
        assertEquals(1, audit.size());
        Map<String, Object> line = org.logaperture.hub.protocol.Json.parseObject(audit.get(0));
        assertEquals("Orders", line.get("fleet"));
        assertEquals(2L, line.get("revision"));
        assertEquals("req-1", line.get("request"));
        assertEquals("alice", line.get("operator"));
        assertEquals("incident 4412", line.get("reason"));

        org.logaperture.hub.control.HubResultsData results = hub.results("orders", 2);
        assertEquals(1, results.getNodes().size());
        assertEquals(org.logaperture.hub.control.HubNodeResultData.OUT_OF_DATE, results.getNodes().get(0).getState());
        assertEquals("hasn't reported yet", results.getNodes().get(0).getDetail());

        hub.change("Orders", setLevel("com.acme", "TRACE", "req-2"));
        assertEquals(2, Files.readAllLines(dir.resolve(Storage.AUDIT).resolve("orders.log")).size(), "appended");
    }

    @Test
    void aChangeThatChangesNothingSavesNoRevision() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 1, 0));
        Hub hub = hub(dir);
        org.logaperture.hub.control.HubChangeData done = hub.change("Orders", org.logaperture.hub.protocol.Json.write(
                org.logaperture.hub.protocol.FleetChange.resetLogger("com.acme", false, "alice", "req-1").toJson()));
        assertFalse(done.isSaved());
        assertEquals(1, done.getRevision());
        assertFalse(Files.exists(dir.resolve(Storage.AUDIT)), "nothing changed, nothing audited");
    }

    @Test
    void changesAreRefusedForUnknownFleetsAndInMaintenance() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 1, 0));
        Hub hub = hub(dir);
        HubRefusedException unknown = assertThrows(HubRefusedException.class,
                () -> hub.change("Billing", setLevel("com.acme", "DEBUG", "req-1")));
        assertEquals(HubRefusedException.NOT_APPLICABLE, unknown.code(), "exit 2, not 9");
        assertEquals(HubRefusedException.NOT_APPLICABLE, assertThrows(HubRefusedException.class,
                () -> hub.change("Orders", "{\"kind\":\"set-level\"}")).code(), "malformed");
        hub.close();

        Hub inMaintenance = hub(dir, new FaultyOps(), true);
        HubRefusedException refused = assertThrows(HubRefusedException.class,
                () -> inMaintenance.change("Orders", setLevel("com.acme", "DEBUG", "req-1")));
        assertEquals(HubRefusedException.UNAVAILABLE, refused.code());
        assertEquals(1, new Storage(dir).readFleet("Orders").revision(), "nothing changed");
    }

    @Test
    void aChangeWhoseAuditCantBeWrittenIsStillSaved() throws Exception {
        FaultyOps ops = new FaultyOps();
        Path dir = setUpStorage("state", fleet("Orders", 1, 0));
        Hub hub = hub(dir, ops, false);
        ops.failAppend = true;
        org.logaperture.hub.control.HubChangeData done = hub.change("Orders", setLevel("com.acme", "DEBUG", "req-1"));
        assertTrue(done.isSaved());
        assertTrue(done.getNotes().get(0).contains("audit record couldn't be written"), done.getNotes().toString());
        assertEquals(2, new Storage(dir).readFleet("Orders").revision());

        ops.failAppend = false;
        ops.appendThrows = new SecurityException("no write access to audit/");
        org.logaperture.hub.control.HubChangeData next = hub.change("Orders", setLevel("com.acme", "TRACE", "req-2"));
        assertTrue(next.isSaved(), "any failure: never a saved change that looks failed");
        assertTrue(next.getNotes().get(0).contains("no write access to audit/"), next.getNotes().toString());
        assertEquals(3, new Storage(dir).readFleet("Orders").revision());
    }

    @Test
    void settingsListsWhatTheFleetHasNow() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 1, 0));
        Hub hub = hub(dir);
        hub.change("Orders", setLevel("com.acme", "DEBUG", "req-1"));

        Map<String, Object> answer = Json.parseObject(hub.settings("orders"));
        assertEquals(2L, Json.number(answer, "revision"));
        List<Object> settings = Json.list(answer, "settings");
        assertEquals(1, settings.size());
        Setting setting = Setting.read(Json.asObject(settings.get(0), "a setting"));
        assertEquals("com.acme", setting.logger());
        assertEquals("DEBUG", setting.level());
        assertTrue(setting.timeLeftMillis() == null || setting.timeLeftMillis() > 0);

        assertEquals(HubRefusedException.NOT_APPLICABLE,
                assertThrows(HubRefusedException.class, () -> hub.settings("Billing")).code());
        hub.close();
        Hub inMaintenance = hub(dir, new FaultyOps(), true);
        assertEquals(HubRefusedException.UNAVAILABLE,
                assertThrows(HubRefusedException.class, () -> inMaintenance.settings("Orders")).code());
    }

    @Test
    void changesAndResultsCrossJmx() throws Exception {
        Hub hub = hub(setUpStorage("state", fleet("Orders", 1, 0)));
        javax.management.MBeanServer server = javax.management.MBeanServerFactory.newMBeanServer();
        server.registerMBean(hub, org.logaperture.hub.control.HubControl.OBJECT_NAME);
        org.logaperture.hub.control.HubControlMXBean proxy = javax.management.JMX.newMXBeanProxy(server,
                org.logaperture.hub.control.HubControl.OBJECT_NAME,
                org.logaperture.hub.control.HubControlMXBean.class);
        assertEquals(200, join(hub, "Orders", "n-1"));
        org.logaperture.hub.control.HubChangeData done = proxy.change("Orders", setLevel("com.acme", "DEBUG", "req-1"));
        assertEquals(2, done.getRevision());
        assertEquals(List.of(), done.getNotes());
        assertEquals("n-1", proxy.results("Orders", 2).getNodes().get(0).getId());
        HubRefusedException refused = assertThrows(HubRefusedException.class,
                () -> proxy.change("Billing", setLevel("com.acme", "DEBUG", "req-2")));
        assertEquals(HubRefusedException.NOT_APPLICABLE, refused.code(), "the code crosses JMX");
    }

    @Test
    void aReadCrossesJmxToTheNodeAndBack() throws Exception {
        Hub hub = hub(setUpStorage("state", fleet("Orders", 1, 0)));
        javax.management.MBeanServer server = javax.management.MBeanServerFactory.newMBeanServer();
        server.registerMBean(hub, org.logaperture.hub.control.HubControl.OBJECT_NAME);
        org.logaperture.hub.control.HubControlMXBean proxy = javax.management.JMX.newMXBeanProxy(server,
                org.logaperture.hub.control.HubControl.OBJECT_NAME,
                org.logaperture.hub.control.HubControlMXBean.class);
        org.logaperture.hub.protocol.Messages.Joined[] joined = new org.logaperture.hub.protocol.Messages.Joined[1];
        String[] secret = new String[1];
        Nodes.Responder keep = reply -> {
            joined[0] = org.logaperture.hub.protocol.Messages.Joined.read(reply.body());
            secret[0] = reply.secret();
        };
        hub.nodes().join("127.0.0.1", TOKEN, new org.logaperture.hub.protocol.Messages.Join("Orders", "n-1", "r-1",
                "orders-a", "1.1.0", "21", "agent", "none", List.of("jul"),
                List.of("levels", org.logaperture.hub.protocol.Protocol.CAPABILITY_READS)).toJson(), keep);
        assertEquals("orders-a", proxy.nodes("orders").get(0).getNode());
        assertTrue(proxy.nodes("orders").get(0).isReads());

        java.util.concurrent.CompletableFuture<String> answered = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> proxy.read("Orders", "n-1", "{\"operation\":\"topLoggers\",\"args\":[3],"
                        + "\"timeLeftMillis\":5000}"));
        org.logaperture.hub.protocol.Messages.Read read = null;
        long until = System.nanoTime() + 5_000_000_000L;
        while (read == null && System.nanoTime() < until) {
            org.logaperture.hub.protocol.Messages.PollReply[] got = new org.logaperture.hub.protocol.Messages.PollReply[1];
            Nodes.Responder takeReply = reply -> got[0] = org.logaperture.hub.protocol.Messages.PollReply.read(
                    reply.body());
            hub.nodes().poll("127.0.0.1", TOKEN, secret[0], new org.logaperture.hub.protocol.Messages.Poll("Orders",
                    "n-1", joined[0].session(), "p-1", org.logaperture.hub.protocol.Messages.Status.none()).toJson(),
                    takeReply);
            for (int i = 0; i < 100 && got[0] == null; i++) {
                Thread.sleep(10);
            }
            if (got[0] != null && !got[0].reads().isEmpty()) {
                read = got[0].reads().get(0);
            }
        }
        assertNotNull(read, "the node gets the read");
        assertEquals("topLoggers", read.operation());
        assertEquals(List.of(3L), read.args());
        hub.nodes().answer("127.0.0.1", TOKEN, secret[0], org.logaperture.hub.protocol.Messages.Answer.of("Orders",
                "n-1", joined[0].session(), "a-1", read.request(), Map.of("trackedCount", 0L)).toJson(), reply -> { });
        assertEquals("{\"result\":{\"trackedCount\":0}}", answered.get(5, java.util.concurrent.TimeUnit.SECONDS));

        HubRefusedException gone = assertThrows(HubRefusedException.class,
                () -> proxy.read("Orders", "n-9", "{\"operation\":\"diagnose\",\"timeLeftMillis\":1000}"));
        assertEquals(HubRefusedException.UNAVAILABLE, gone.code());
        HubRefusedException notARead = assertThrows(HubRefusedException.class,
                () -> proxy.read("Orders", "n-1", "{\"operation\":\"setLogger\",\"timeLeftMillis\":1000}"));
        assertEquals(HubRefusedException.NOT_APPLICABLE, notARead.code());
        assertEquals(HubRefusedException.NOT_APPLICABLE, assertThrows(HubRefusedException.class,
                () -> proxy.nodes("Billing")).code());
    }

    // --- backup and repair (doc/specs/hub.md "Administration", slice 6) ---------------------------------------------

    private static List<String> actions(org.logaperture.hub.control.HubRepairData data) {
        return data.getItems().stream().map(item -> item.getFleet() + " " + item.getAction()).toList();
    }

    private static org.logaperture.hub.protocol.Setting level(String logger, Long timeLeftMillis) {
        return new org.logaperture.hub.protocol.Setting("id-" + logger.replace('.', '-'), org.logaperture.hub.protocol.Setting.Kind.LEVEL,
                logger, "DEBUG", null, null, 0, false, timeLeftMillis == null
                        ? org.logaperture.hub.protocol.Setting.Tier.STICKY
                        : org.logaperture.hub.protocol.Setting.Tier.FOR, timeLeftMillis, null, "alice", 1L);
    }

    @Test
    void aBackupComparesAndRestoresAsTheNextRevision_withoutWhatHasEnded() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 0), fleet("Billing", 1, 1));
        Hub hub = hub(dir);
        await(hub::ready);
        hub.saveFleet("Orders", List.of(level("com.acme.kept", null), level("com.acme.ending", 300L)));
        String backup = hub.backup();
        assertTrue(backup.contains("\"kind\":\"logaperture-hub-backup\""), backup);
        hub.saveFleet("Orders", List.of());

        var compared = hub.compare(backup);
        assertEquals(List.of("Orders add-setting", "Orders add-setting", "Billing unchanged"), actions(compared));
        assertFalse(compared.isDone());

        Thread.sleep(400); // the for-setting ends
        var preview = hub.restore(backup, "", false, "alice", "");
        assertEquals(List.of("Orders add-setting", "Billing unchanged"), actions(preview));
        assertEquals(4, new Storage(dir).readFleet("Orders").revision(), "a preview changes nothing");

        var done = hub.restore(backup, "", true, "alice", "back to before the incident");
        assertTrue(done.isDone());
        Storage.Fleet restored = new Storage(dir).readFleet("Orders");
        assertEquals(5, restored.revision(), "the next revision");
        assertEquals(1, restored.settings().size(), "what ended stays ended");
        assertEquals(1, new Storage(dir).readFleet("Billing").revision(), "an unchanged fleet isn't written");
        String audit = Files.readString(dir.resolve("audit/orders.log"));
        assertTrue(audit.contains("\"action\":\"restore\"") && audit.contains("back to before the incident"), audit);
    }

    @Test
    void aDamagedOrForeignBackupIsRefused() throws Exception {
        Hub hub = hub(setUpStorage("state", fleet("Orders", 2, 1)));
        await(hub::ready);
        String backup = hub.backup();
        HubRefusedException edited = assertThrows(HubRefusedException.class,
                () -> hub.compare(backup.replace("\"revision\":2", "\"revision\":9")));
        assertEquals(HubRefusedException.NOT_APPLICABLE, edited.code());
        assertTrue(edited.getMessage().contains("checksum"), edited.getMessage());
        assertTrue(assertThrows(HubRefusedException.class, () -> hub.compare("{\"fleets\":[]}")).getMessage()
                .contains("isn't a hub backup"));
        assertTrue(assertThrows(HubRefusedException.class, () -> hub.restore(backup, "Nope", true, "alice", ""))
                .getMessage().contains("no fleet Nope"));
    }

    @Test
    void aWholeRestoreRepairsALostList_thenWaitsForServe() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1), fleet("Billing", 1, 1));
        Hub first = hub(dir);
        await(first::ready);
        String backup = first.backup();
        first.close();
        Files.delete(dir.resolve(Storage.LIST));
        new Storage(dir).writeFleet(fleet("Search", 3, 1)); // a fleet the backup doesn't have

        Hub hub = hub(dir);
        assertEquals(List.of("list-missing"), problemCodes(hub));
        assertThrows(HubRefusedException.class, hub::backup);
        assertEquals(HubRefusedException.NOT_APPLICABLE, assertThrows(HubRefusedException.class,
                () -> hub.restore(backup, "Orders", true, "alice", "")).code(), "one fleet can't mend the list");

        var preview = hub.restore(backup, "", false, "alice", "");
        assertEquals(List.of("Orders unchanged", "Billing unchanged", " list"), actions(preview),
                "files that match the backup still need the list written, so the preview says so");
        var done = hub.restore(backup, "", true, "alice", "");
        assertTrue(done.isDone());
        assertTrue(done.isWaitingForServe(), "a repair in maintenance waits for serve");
        assertFalse(done.isServing(), "so nodes don't take it yet");
        assertEquals(2, new Storage(dir).readFleet("Orders").revision(), "a matching file isn't written");
        assertEquals(List.of("Orders", "Billing", "Search"), new Storage(dir).readList(),
                "the backup's fleets, then the files it doesn't name");
        hub.serve();
        assertTrue(hub.ready());
    }

    @Test
    void aRestoreReplacesADamagedFleetFile_keepingACopy() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1));
        Hub first = hub(dir);
        await(first::ready);
        String backup = first.backup();
        first.close();
        Path file = dir.resolve("fleets/orders.json");
        Files.writeString(file, "{damaged");

        Hub hub = hub(dir);
        await(hub::ready);
        assertFalse(hub.status().getFleets().get(0).isAvailable());
        var done = hub.restore(backup, "orders", true, "alice", "");
        assertTrue(actions(done).contains("Orders replace-unavailable"), actions(done).toString());
        String copy = done.getItems().stream().filter(item -> item.getAction().equals("kept-copy")).findFirst()
                .orElseThrow().getDetail();
        assertEquals("{damaged", Files.readString(Path.of(copy)));
        assertTrue(hub.status().getFleets().get(0).isAvailable(), "serving: it takes effect at once");
        assertEquals(3, new Storage(dir).readFleet("Orders").revision());
    }

    @Test
    void rebuildList_listsTheFilesAndTheNamedMissingOnes() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1), fleet("Billing", 1, 1));
        Hub fine = hub(dir);
        await(fine::ready);
        assertEquals(HubRefusedException.NOT_APPLICABLE, assertThrows(HubRefusedException.class,
                () -> fine.rebuildList(List.of(), false, "alice")).code());
        fine.close();
        Files.delete(dir.resolve(Storage.LIST));

        Hub hub = hub(dir);
        var preview = hub.rebuildList(List.of("Lost"), false, "alice");
        assertEquals(List.of(" list", "Billing list", "Orders list", "Lost missing"), actions(preview));
        assertTrue(preview.getWarnings().get(0).contains("--missing"));
        assertThrows(java.nio.file.NoSuchFileException.class, () -> new Storage(dir).readList());

        hub.rebuildList(List.of("Lost"), true, "alice");
        hub.serve();
        List<HubFleetData> fleets = hub.status().getFleets();
        assertEquals(3, fleets.size());
        assertEquals("its file is missing", fleets.get(2).getReason(), "a missing fleet stays unavailable");
    }

    @Test
    void startEmpty_onlyForAnUnavailableFleet() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1), fleet("Billing", 1, 1));
        Files.delete(dir.resolve("fleets/billing.json"));
        Hub hub = hub(dir);
        await(hub::ready);
        assertEquals(HubRefusedException.NOT_APPLICABLE, assertThrows(HubRefusedException.class,
                () -> hub.startEmpty("Orders", true, "alice", "")).code());

        assertEquals(List.of("Billing start-empty"), actions(hub.startEmpty("billing", false, "alice", "")));
        hub.startEmpty("billing", true, "alice", "lost in the outage");
        HubFleetData billing = hub.status().getFleets().get(1);
        assertTrue(billing.isAvailable());
        assertEquals(0, billing.getSettings());
        assertTrue(Files.readString(dir.resolve("audit/billing.log")).contains("\"action\":\"start-empty\""));
    }

    @Test
    void deleteFleet_onlyWithNoNodeConnected() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1), fleet("Billing", 1, 1));
        Hub hub = hub(dir);
        await(hub::ready);
        assertEquals(200, join(hub, "Orders", "n-1"));
        assertTrue(assertThrows(HubRefusedException.class, () -> hub.deleteFleet("Orders", true, "alice", ""))
                .getMessage().contains("1 connected node"));

        assertEquals(List.of("Billing delete"), actions(hub.deleteFleet("Billing", false, "alice", "")));
        hub.deleteFleet("Billing", true, "alice", "service retired");
        assertEquals(List.of("Orders"), new Storage(dir).readList());
        assertFalse(Files.exists(dir.resolve("fleets/billing.json")));
        assertTrue(Files.readString(dir.resolve("audit/billing.log")).contains("service retired"), "audit is kept");
        assertEquals(1, hub.status().getFleets().size());
    }

    @Test
    void rebuildList_withTheListLoaded_keepsAListedFleetWhoseFileIsGone() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1), fleet("Billing", 1, 1));
        Files.delete(dir.resolve("fleets/billing.json"));
        new Storage(dir).writeFleet(fleet("Payments", 3, 1));
        Hub hub = hub(dir);
        assertEquals(List.of("unlisted-file"), problemCodes(hub));

        var preview = hub.rebuildList(List.of(), false, "alice");
        assertEquals(List.of(" list", "Orders unchanged", "Billing unchanged", "Payments list"), actions(preview));
        hub.rebuildList(List.of(), true, "alice");
        assertEquals(List.of("Orders", "Billing", "Payments"), new Storage(dir).readList());
    }

    @Test
    void anUnusableSettingInAnUnlistedFileMakesItUnavailable_notACrash() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1));
        Hub first = hub(dir);
        await(first::ready);
        String backup = first.backup();
        first.close();
        Files.delete(dir.resolve(Storage.LIST));
        Map<String, Object> bad = new java.util.LinkedHashMap<>(org.logaperture.hub.protocol.Json.asObject(
                fleet("Orders", 2, 1).settings().get(0), "s"));
        bad.put("level", "NOT-A-LEVEL");
        new Storage(dir).writeFleet(new Storage.Fleet("Orders", 2, List.of(bad)));

        Hub hub = hub(dir);
        assertEquals(List.of("Orders replace-unavailable", "Orders add-setting", " list"),
                actions(hub.restore(backup, "", false, "alice", "")));
        assertTrue(hub.restore(backup, "", true, "alice", "").isDone());
        assertEquals(1, new Storage(dir).readFleet("Orders").settings().size());
    }

    @Test
    void fleetFilesThatCantBeListedRefuseTheRepairCleanly() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1));
        Files.delete(dir.resolve(Storage.LIST));
        Hub hub = hub(dir);
        Path folder = dir.resolve("fleets");
        assertTrue(folder.toFile().setReadable(false));
        try {
            HubRefusedException refused = assertThrows(HubRefusedException.class,
                    () -> hub.rebuildList(List.of(), true, "alice"));
            assertEquals(HubRefusedException.UNAVAILABLE, refused.code());
            assertTrue(refused.getMessage().contains("Nothing was changed"), refused.getMessage());
        } finally {
            folder.toFile().setReadable(true);
        }
    }

    @Test
    void aRestoreThatFailsPartwayKeepsWhatItSavedInEffect() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1), fleet("Billing", 1, 1));
        FaultyOps ops = new FaultyOps();
        Hub hub = hub(dir, ops, false);
        await(hub::ready);
        String backup = hub.backup();
        hub.saveFleet("Orders", List.of());
        hub.saveFleet("Billing", List.of());

        ops.failWriteOf = "billing.json";
        HubRefusedException refused = assertThrows(HubRefusedException.class,
                () -> hub.restore(backup, "", true, "alice", ""));
        assertEquals(HubRefusedException.UNAVAILABLE, refused.code());
        assertTrue(refused.getMessage().contains("Restored before it failed, and in effect: Orders (revision 4)"),
                refused.getMessage());
        HubFleetData orders = hub.status().getFleets().get(0);
        assertEquals(4, orders.getRevision(), "the hub serves what it saved");
        assertEquals(1, orders.getSettings());
    }

    @Test
    void aFileWhoseNameIsntAFleetNameIsNeverListed() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1));
        Path stray = dir.resolve("fleets/orders copy.json");
        Files.copy(dir.resolve("fleets/orders.json"), stray);
        Files.copy(dir.resolve("fleets/orders.json"), dir.resolve("fleets/Orders2.json"));
        Hub hub = hub(dir);
        assertEquals(List.of("stray-file"), problemCodes(hub), "not unlisted-file: rebuild-list can't list it");
        hub.close();

        Files.delete(dir.resolve(Storage.LIST));
        Hub lost = hub(dir);
        var preview = lost.rebuildList(List.of(), false, "alice");
        assertEquals(List.of(" list", " stray-file", "Orders list", " stray-file"), actions(preview), "in file-name order");
        lost.rebuildList(List.of(), true, "alice");
        assertEquals(List.of("Orders"), new Storage(dir).readList(), "a list the hub can read");
        assertEquals(List.of("stray-file"), problemCodes(lost));
        Files.delete(stray);
        Files.delete(dir.resolve("fleets/Orders2.json"));
        lost.close();
        Hub mended = hub(dir);
        await(mended::ready);
    }

    @Test
    void aRestoreThatFailsBeforeTheListKeepsAnUnlistedFileThatWasThere() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1), fleet("Payments", 3, 1));
        Hub first = hub(dir);
        await(first::ready);
        String backup = first.backup();
        first.saveFleet("Payments", List.of());
        first.close();
        new Storage(dir).writeList(List.of("Orders"));

        FaultyOps ops = new FaultyOps();
        Hub hub = hub(dir, ops, false);
        assertEquals(List.of("unlisted-file"), problemCodes(hub));
        ops.failWriteOf = Storage.LIST;
        assertThrows(HubRefusedException.class, () -> hub.restore(backup, "", true, "alice", ""));
        assertTrue(Files.exists(dir.resolve("fleets/payments.json")), "a file that was there isn't deleted");
        assertEquals(List.of("Orders"), new Storage(dir).readList());
    }

    @Test
    void aServingRestoreListsAnUnlistedFileThatMatchesTheBackup() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1), fleet("Payments", 3, 1));
        Hub hub = hub(dir);
        await(hub::ready);
        String backup = hub.backup();
        hub.deleteFleet("Payments", true, "alice", "");
        new Storage(dir).writeFleet(fleet("Payments", 3, 1)); // back, as the backup has it, but not listed

        var done = hub.restore(backup, "", true, "alice", "");
        assertTrue(done.isServing());
        assertTrue(actions(done).contains("Payments list"), actions(done).toString());
        assertEquals(List.of("Orders", "Payments"), new Storage(dir).readList());
        assertEquals(List.of("Orders", "Payments"), hub.status().getFleets().stream().map(HubFleetData::getName)
                .toList(), "the hub holds what the list on disk names");
    }

    @Test
    void aFleetCreatedAgainAfterADeleteStartsPastItsOldRevisions() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1), fleet("Billing", 6, 1));
        Hub hub = hub(dir);
        await(hub::ready);
        hub.deleteFleet("Billing", true, "alice", "");
        assertEquals(200, join(hub, "Billing", "n-1"));
        assertEquals(7, new Storage(dir).readFleet("Billing").revision());
        assertEquals(200, join(hub, "Search", "n-2"));
        assertEquals(0, new Storage(dir).readFleet("Search").revision(), "a fleet never seen starts at 0");
    }

    /**
     * The procedure of guide/fleets/backup-and-restore.md, "Archive the audit files": rename the file while the hub
     * runs, then append its last lines to the new one. The last line alone wouldn't do: deleting a fleet whose file is
     * damaged records revision 0.
     */
    @Test
    void anAuditFileArchivedWhileTheHubRunsStillGivesTheLastRevision() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 1, 0), fleet("Billing", 6, 1));
        Hub hub = hub(dir);
        await(hub::ready);
        hub.change("Orders", setLevel("com.acme", "DEBUG", "req-1"));
        hub.change("Billing", setLevel("com.acme", "DEBUG", "req-2"));
        hub.close();
        Files.writeString(dir.resolve("fleets/billing.json"), "damaged");
        Hub again = hub(dir);
        again.deleteFleet("Billing", true, "alice", "");

        for (String log : List.of("orders.log", "billing.log")) {
            Path audit = dir.resolve(Storage.AUDIT).resolve(log);
            Path archived = dir.resolveSibling("archived-" + log);
            Files.move(audit, archived);
            Files.write(audit, Files.readAllLines(archived), java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        }
        List<String> billing = Files.readAllLines(dir.resolve(Storage.AUDIT).resolve("billing.log"));
        assertEquals(0L, org.logaperture.hub.protocol.Json.parseObject(billing.get(billing.size() - 1))
                .get("revision"), "the last line doesn't hold the last revision");
        assertEquals(7, new Storage(dir).lastRecordedRevision("Billing"));

        again.change("Orders", setLevel("com.acme", "TRACE", "req-3"));
        assertEquals(2, Files.readAllLines(dir.resolve(Storage.AUDIT).resolve("orders.log")).size(),
                "the running hub appends to the new file");
        assertEquals(1, Files.readAllLines(dir.resolveSibling("archived-orders.log")).size());
    }

    @Test
    void theLastRecordedRevisionReadsOnlyTheEndOfALongAuditFile() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1));
        Path audit = Files.createDirectories(dir.resolve("audit")).resolve("orders.log");
        StringBuilder log = new StringBuilder("{\"fleet\":\"Orders\",\"revision\":999}\n");
        String filler = "{\"fleet\":\"Orders\",\"note\":\"" + "x".repeat(200) + "\"}\n";
        while (log.length() < 2 * Storage.AUDIT_TAIL_BYTES) {
            log.append(filler);
        }
        log.append("{\"fleet\":\"Orders\",\"revision\":41}\n");
        Files.writeString(audit, log);
        assertEquals(41, new Storage(dir).lastRecordedRevision("Orders"));
    }

    @Test
    void aRepairWhoseAuditCantBeWrittenSaysSo() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1), fleet("Billing", 1, 1));
        FaultyOps ops = new FaultyOps();
        Hub hub = hub(dir, ops, false);
        await(hub::ready);
        ops.failAppend = true;
        var done = hub.deleteFleet("Billing", true, "alice", "");
        assertTrue(done.isDone());
        assertTrue(done.getWarnings().stream().anyMatch(warning -> warning.contains("audit record couldn't be "
                + "written")), done.getWarnings().toString());
    }

    @Test
    void aRestoreKeepsTheFleetLimit() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1), fleet("Billing", 1, 1));
        Hub first = hub(dir);
        await(first::ready);
        String backup = first.backup();
        first.deleteFleet("Billing", true, "alice", "");
        first.close();

        maxFleets = 1;
        Hub hub = hub(dir);
        await(hub::ready);
        HubRefusedException refused = assertThrows(HubRefusedException.class,
                () -> hub.restore(backup, "", false, "alice", ""));
        assertEquals(HubRefusedException.NOT_APPLICABLE, refused.code());
        assertTrue(refused.getMessage().contains("2 fleets, more than it may have"), refused.getMessage());
    }

    @Test
    void aRepairNumbersItsRevisionPastAnyTheFleetHad() throws Exception {
        Path dir = setUpStorage("state", fleet("Orders", 2, 1), fleet("Billing", 50, 1));
        Path billing = dir.resolve("fleets/billing.json");
        Files.writeString(billing, Files.readString(billing).replace("\"checksum\"", "\"damage\""));
        Hub hub = hub(dir);
        await(hub::ready);
        assertFalse(hub.status().getFleets().get(1).isAvailable());

        hub.startEmpty("Billing", true, "alice", "");
        assertEquals(51, new Storage(dir).readFleet("Billing").revision(), "past the damaged file's revision");

        Files.writeString(dir.resolve("fleets/orders.json"), "{damaged");
        Files.writeString(dir.resolve("audit/orders.log"), "{\"fleet\":\"Orders\",\"revision\":77}\n",
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        hub.close();
        Hub again = hub(dir);
        await(again::ready);
        again.startEmpty("Orders", true, "alice", "");
        assertEquals(78, new Storage(dir).readFleet("Orders").revision(), "past the audit file's revision");
    }
}
