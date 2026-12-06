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
}
