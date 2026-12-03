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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Pure path/hash/slug logic — see doc/specs/persistence.md "Location and identity". */
class InstanceIdentityTest {

    private final String originalUserDir = System.getProperty("user.dir");

    @AfterEach
    void restoreProperties() {
        System.setProperty("user.dir", originalUserDir);
        System.clearProperty(InstanceIdentity.INSTANCE_ID_PROPERTY);
    }

    @Test
    void resolveIdentityString_noOverride_isTheCanonicalWorkingDirectory() {
        assertEquals(InstanceIdentity.canonicalWorkingDirectory().toString(), InstanceIdentity.resolveIdentityString());
    }

    @Test
    void resolveIdentityString_explicitInstanceId_takesPrecedenceOverPath() {
        System.setProperty(InstanceIdentity.INSTANCE_ID_PROPERTY, "my-fixed-id");

        assertEquals("my-fixed-id", InstanceIdentity.resolveIdentityString());
    }

    @Test
    void hash_sameIdentityString_alwaysYieldsTheSameHash() {
        assertEquals(InstanceIdentity.hash("/var/app"), InstanceIdentity.hash("/var/app"));
    }

    @Test
    void hash_differentIdentityStrings_yieldDifferentHashes() {
        assertNotEquals(InstanceIdentity.hash("/var/app-one"), InstanceIdentity.hash("/var/app-two"));
    }

    @Test
    void hash_isSixteenLowercaseHexCharacters() {
        String hash = InstanceIdentity.hash("/var/app");
        assertEquals(16, hash.length());
        assertTrue(hash.matches("[0-9a-f]{16}"));
    }

    @Test
    void sameCanonicalWorkingDirectory_reachedViaASymlink_yieldsTheSameHash(@TempDir Path tempDir) throws IOException {
        Path real = Files.createDirectory(tempDir.resolve("real-app-dir"));
        Path link = tempDir.resolve("link-to-app");
        try {
            Files.createSymbolicLink(link, real);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            // Windows without admin rights or Developer Mode: "A required privilege is not held".
            assumeTrue(false, "cannot create symbolic links here: " + e);
        }

        System.setProperty("user.dir", real.toString());
        String hashViaReal = InstanceIdentity.hash(InstanceIdentity.resolveIdentityString());

        System.setProperty("user.dir", link.toString());
        String hashViaSymlink = InstanceIdentity.hash(InstanceIdentity.resolveIdentityString());

        assertEquals(hashViaReal, hashViaSymlink);
    }

    @Test
    void differentWorkingDirectories_neverCollide(@TempDir Path tempDir) throws IOException {
        Path first = Files.createDirectory(tempDir.resolve("app-one"));
        Path second = Files.createDirectory(tempDir.resolve("app-two"));

        System.setProperty("user.dir", first.toString());
        String firstHash = InstanceIdentity.hash(InstanceIdentity.resolveIdentityString());

        System.setProperty("user.dir", second.toString());
        String secondHash = InstanceIdentity.hash(InstanceIdentity.resolveIdentityString());

        assertNotEquals(firstHash, secondHash);
    }

    @Test
    void slugOfCanonicalCwd_isLowercasedAndFilesystemSafe(@TempDir Path tempDir) throws IOException {
        Path dir = Files.createDirectory(tempDir.resolve("My App!!"));
        System.setProperty("user.dir", dir.toString());

        String slug = InstanceIdentity.slugOfCanonicalCwd();

        assertTrue(slug.matches("[a-z0-9-]+"));
        assertTrue(slug.contains("my-app"));
    }

    @Test
    void slugOfCanonicalCwd_isNotAffectedByAnInstanceIdOverride(@TempDir Path tempDir) throws IOException {
        Path dir = Files.createDirectory(tempDir.resolve("real-app-dir"));
        System.setProperty("user.dir", dir.toString());
        String slugWithoutOverride = InstanceIdentity.slugOfCanonicalCwd();

        System.setProperty(InstanceIdentity.INSTANCE_ID_PROPERTY, "totally-different-identity");

        assertEquals(slugWithoutOverride, InstanceIdentity.slugOfCanonicalCwd());
    }

    // doc/specs/instance-keyed-state.md

    private static java.util.function.UnaryOperator<String> appService(String instance) {
        return name -> InstanceName.APP_SERVICE_VARIABLE.equals(name) ? instance : null;
    }

    @Test
    void stateBaseName_offAppService_isUnchanged() {
        assertEquals(InstanceIdentity.legacyBaseName(), InstanceIdentity.stateBaseName(name -> null));
        assertEquals(InstanceIdentity.hash(InstanceIdentity.resolveIdentityString()) + "-"
                + InstanceIdentity.slugOfCanonicalCwd(), InstanceIdentity.legacyBaseName());
    }

    @Test
    void stateBaseName_kubernetesAndAConfiguredIdOnly_isUnchanged() {
        System.setProperty(InstanceIdentity.INSTANCE_ID_PROPERTY, "orders");
        java.util.function.UnaryOperator<String> kubernetes =
                name -> switch (name) {
                    case "KUBERNETES_SERVICE_HOST" -> "10.0.0.1";
                    case "HOSTNAME" -> "orders-7d9f6c5b8-x2lqp";
                    default -> null;
                };

        assertEquals(InstanceIdentity.legacyBaseName(), InstanceIdentity.stateBaseName(kubernetes));
    }

    @Test
    void stateBaseName_onAppService_hashesTheInstanceAndTagsTheSlug() {
        String instance = "5c9d1ea0b7f34c2e9a07f";
        String name = InstanceIdentity.stateBaseName(appService(instance));

        assertEquals(InstanceIdentity.hash(InstanceIdentity.resolveIdentityString() + "\nazure-app-service:" + instance)
                + "-" + InstanceIdentity.slugOfCanonicalCwd() + "-5c9d1ea0", name);
        assertNotEquals(InstanceIdentity.legacyBaseName(), name);
    }

    @Test
    void stateBaseName_twoInstancesWithTheSameWorkingDirectoryAndInstanceId_differ() {
        System.setProperty(InstanceIdentity.INSTANCE_ID_PROPERTY, "orders"); // one app setting for every instance

        assertNotEquals(InstanceIdentity.stateBaseName(appService("aaaa1111")),
                InstanceIdentity.stateBaseName(appService("bbbb2222")));
    }

    @Test
    void stateBaseName_blankInstanceId_isTreatedAsOffAppService() {
        assertEquals(InstanceIdentity.legacyBaseName(), InstanceIdentity.stateBaseName(appService("  ")));
    }

    @Test
    void instanceTag_keepsTheFirstEightSafeCharacters() {
        assertEquals("5c9d1ea0", InstanceIdentity.instanceTag("5C9D1EA0B7F3"));
        assertEquals("ab12cd34", InstanceIdentity.instanceTag("ab-12/cd 34ef"));
        assertEquals("abc", InstanceIdentity.instanceTag("abc"));
        assertEquals("instance", InstanceIdentity.instanceTag("--//"));
    }
}
