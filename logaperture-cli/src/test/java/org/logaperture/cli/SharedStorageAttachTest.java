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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** doc/specs/attach-on-shared-storage.md, issue #468: against a fake {@code /proc}, which takes POSIX paths. */
@EnabledOnOs(OS.LINUX)
class SharedStorageAttachTest {

    private static final long PID = 4242;
    /** SigCgt of a real App Service JVM (2026-12-07): SIGQUIT and SIGTERM among others. */
    private static final String HANDLES_QUIT = "2000000101005ccf";

    @TempDir
    Path tmp;
    private Path proc;
    private Path appDir;
    private Path jvmTmp;
    private final List<Long> quits = new ArrayList<>();
    private boolean triggerSeenAtQuit;

    @BeforeEach
    void fakeProc() throws IOException {
        proc = Files.createDirectories(tmp.resolve("proc"));
        appDir = Files.createDirectories(tmp.resolve("home/site/wwwroot"));
        jvmTmp = Files.createDirectories(proc.resolve(PID + "/root/tmp"));
        Files.createSymbolicLink(proc.resolve(PID + "/cwd"), appDir);
        status(PID, HANDLES_QUIT);
        mounts("cifs");
    }

    private void status(long nsPid, String sigCgt) throws IOException {
        Files.writeString(proc.resolve(PID + "/status"), "Name:\tjava\nNSpid:\t" + PID + (nsPid == PID ? "" : "\t" + nsPid)
                + "\nSigBlk:\t0000000000000000\nSigIgn:\t0000000000000000\nSigCgt:\t" + sigCgt + "\n");
    }

    private void mounts(String typeOfApp) throws IOException {
        Files.write(proc.resolve(PID + "/mountinfo"), List.of(
                "22 1 0:21 / / rw,relatime - overlay overlay rw",
                "35 22 0:30 / " + appDir.getParent().getParent() + " rw,relatime - " + typeOfApp
                        + " //10.0.160.25/volume rw,vers=3.1.1"));
    }

    /** Answers SIGQUIT as HotSpot does when it accepts the trigger: creates the socket. */
    private SharedStorageAttach answering() {
        SharedStorageAttach.Quit hotSpot = pid -> {
            quits.add(pid);
            Path trigger = jvmTmp.resolve(".attach_pid" + nsPidInStatus());
            triggerSeenAtQuit = Files.exists(trigger);
            try {
                Files.createFile(jvmTmp.resolve(".java_pid" + nsPidInStatus()));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            return true;
        };
        return new SharedStorageAttach(proc, hotSpot, 2_000);
    }

    private long nsPidInStatus() {
        try {
            return SharedStorageAttach.nsPid(Files.readString(proc.resolve(PID + "/status")), PID);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void onAShareTheListenerIsStartedWithATriggerInTmp() {
        assertEquals(SharedStorageAttach.Outcome.STARTED, answering().prepare(PID));
        assertEquals(List.of(PID), quits, "one SIGQUIT");
        assertTrue(triggerSeenAtQuit, "the trigger was in the JVM's /tmp when SIGQUIT was sent");
        assertFalse(Files.exists(jvmTmp.resolve(".attach_pid" + PID)), "the trigger is removed afterwards");
    }

    @Test
    void aRunningListenerIsLeftAlone() throws IOException {
        Files.createFile(jvmTmp.resolve(".java_pid" + PID));
        assertEquals(SharedStorageAttach.Outcome.NOT_NEEDED, answering().prepare(PID));
        assertEquals(List.of(), quits, "every command after the first finds the socket and sends nothing");
    }

    @Test
    void otherFileSystemsAreLeftAlone() throws IOException {
        for (String type : List.of("ext4", "nfs", "nfs4", "overlay", "xfs")) {
            mounts(type);
            assertEquals(SharedStorageAttach.Outcome.NOT_NEEDED, answering().prepare(PID), type);
        }
        assertEquals(List.of(), quits);
    }

    @Test
    void eachShareTypeCounts() throws IOException {
        for (String type : SharedStorageAttach.SHARES) {
            mounts(type);
            assertTrue(answering().onShare(PID), type);
        }
    }

    @Test
    void aJvmThatDoesNotHandleSigquitIsNotSignalled() throws IOException {
        status(PID, "2000000101005ccb"); // -Xrs: bit 2 (SIGQUIT) clear
        assertEquals(SharedStorageAttach.Outcome.NO_SIGQUIT, answering().prepare(PID));
        assertEquals(List.of(), quits, "SIGQUIT would end such a process (G3)");
    }

    @Test
    void aStaleTriggerInTheWorkingDirectoryIsRemoved() throws IOException {
        Path stale = Files.createFile(appDir.resolve(".attach_pid" + PID));
        assertEquals(SharedStorageAttach.Outcome.STARTED, answering().prepare(PID));
        assertFalse(Files.exists(stale), "HotSpot would find and reject it before looking in /tmp");
    }

    @Test
    void aSocketThatNeverAppearsGivesUpAndRemovesTheTrigger() {
        SharedStorageAttach.Quit ignored = pid -> {
            quits.add(pid);
            return true;
        };
        assertEquals(SharedStorageAttach.Outcome.NOT_STARTED, new SharedStorageAttach(proc, ignored, 150).prepare(PID));
        assertFalse(Files.exists(jvmTmp.resolve(".attach_pid" + PID)));
    }

    @Test
    void aTriggerAnotherLogctlCreatedIsLeftForIt() throws IOException {
        Path theirs = Files.createFile(jvmTmp.resolve(".attach_pid" + PID));
        assertEquals(SharedStorageAttach.Outcome.STARTED, answering().prepare(PID));
        assertTrue(Files.exists(theirs), "the run that created it removes it");
    }

    @Test
    void aJvmInItsOwnPidNamespaceIsNamedByItsInnerPid() throws IOException {
        status(40, HANDLES_QUIT);
        assertEquals(SharedStorageAttach.Outcome.STARTED, answering().prepare(PID));
        assertTrue(Files.exists(jvmTmp.resolve(".java_pid40")), "the paths use the pid the JVM sees");
    }

    @Test
    void aProcessThatHasGoneIsNotAnError() {
        assertEquals(SharedStorageAttach.Outcome.NOT_NEEDED, answering().prepare(999_999));
    }

    @Test
    void theLongestMountPointWins() {
        List<String> info = List.of(
                "22 1 0:21 / / rw - overlay overlay rw",
                "35 22 0:30 / /home rw - cifs //server/share rw",
                "36 35 0:31 / /home/site/local rw - ext4 /dev/sdb rw",
                "37 22 0:32 / /home2 rw - ext4 /dev/sdc rw",
                "38 22 0:33 / /with\\040space rw - cifs //s/x rw");
        assertEquals("cifs", SharedStorageAttach.fileSystemOf("/home/site/wwwroot", info));
        assertEquals("ext4", SharedStorageAttach.fileSystemOf("/home/site/local/app", info));
        assertEquals("ext4", SharedStorageAttach.fileSystemOf("/home2/app", info), "/home2 isn't under /home");
        assertEquals("overlay", SharedStorageAttach.fileSystemOf("/tmp", info));
        assertEquals("cifs", SharedStorageAttach.fileSystemOf("/with space/app", info));
        assertNull(SharedStorageAttach.fileSystemOf("/x", List.of("garbage")));
    }

    @Test
    void masksAndNamespacePidsAreRead() {
        String status = "NSpid:\t731\t40\nSigCgt:\t2000000101005ccf\n";
        assertEquals(40, SharedStorageAttach.nsPid(status, 731));
        assertEquals(731, SharedStorageAttach.nsPid("Name:\tjava\n", 731), "no NSpid line: the pid itself");
        assertEquals(0x2000000101005ccfL, SharedStorageAttach.mask(status, "SigCgt"));
        assertEquals(0, SharedStorageAttach.mask(status, "SigIgn"));
    }
}
