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

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/** The real file operations, with failures and hangs a test can switch on. */
final class FaultyOps implements Storage.FileOps {

    volatile boolean failRename;
    volatile boolean failWrite;
    /** Fails writing only the file of this name, before anything is renamed: a save that certainly didn't happen. */
    volatile String failWriteOf;
    volatile boolean failOwnerWrite;
    volatile CountDownLatch hangOwnerWrite;
    volatile CountDownLatch hangReads;
    volatile String fileSystemType;
    volatile boolean failAppend;
    volatile RuntimeException appendThrows;

    @Override
    public void append(Path file, byte[] bytes) throws IOException {
        if (appendThrows != null) {
            throw appendThrows;
        }
        if (failAppend) {
            throw new IOException("Read-only file system");
        }
        Storage.FileOps.super.append(file, bytes);
    }

    @Override
    public void writeAndSync(Path file, byte[] bytes) throws IOException {
        String only = failWriteOf;
        if (failWrite || (only != null && file.getFileName().toString().equals("." + only + ".tmp"))) {
            throw new IOException("No space left on device");
        }
        Storage.FileOps.REAL.writeAndSync(file, bytes);
    }

    @Override
    public void rename(Path from, Path to) throws IOException {
        Storage.FileOps.REAL.rename(from, to);
        if (failRename) {
            throw new IOException("Input/output error (after the rename)");
        }
    }

    @Override
    public void syncFolder(Path folder) throws IOException {
        Storage.FileOps.REAL.syncFolder(folder);
    }

    @Override
    public void overwriteInPlace(Path file, byte[] bytes) throws IOException {
        CountDownLatch hang = hangOwnerWrite;
        if (hang != null) {
            try {
                hang.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (failOwnerWrite) {
            throw new IOException("Input/output error");
        }
        Storage.FileOps.REAL.overwriteInPlace(file, bytes);
    }

    @Override
    public byte[] readAll(Path file) throws IOException {
        CountDownLatch hang = hangReads;
        if (hang != null) {
            try {
                hang.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return Storage.FileOps.REAL.readAll(file);
    }

    @Override
    public String fileSystemType(Path folder) throws IOException {
        String type = fileSystemType;
        return type != null ? type : Storage.FileOps.REAL.fileSystemType(folder);
    }
}
