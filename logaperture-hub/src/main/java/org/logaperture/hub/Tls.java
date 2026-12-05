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

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

/**
 * The hub's own TLS key (doc/specs/hub.md S2, Q7.2): one key entry in a PKCS#12 keystore. TLS ends at the hub itself,
 * and nodes pin the SHA-256 of its public key, so the hub shows that pin for the nodes' options.
 *
 * @param pin {@code sha256/<base64>} of the certificate's SubjectPublicKeyInfo
 */
record Tls(SSLContext context, String pin) {

    static Tls load(Path keystore, Path passwordFile) throws HubConfig.Invalid {
        char[] password;
        try {
            password = Files.readString(passwordFile, StandardCharsets.UTF_8).strip().toCharArray();
        } catch (IOException e) {
            throw new HubConfig.Invalid("Can't read the keystore password file " + passwordFile + ": "
                    + e.getMessage());
        }
        try (InputStream in = Files.newInputStream(keystore)) {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(in, password);
            List<String> keys = new ArrayList<>();
            for (String alias : Collections.list(store.aliases())) {
                if (store.isKeyEntry(alias)) {
                    keys.add(alias);
                }
            }
            if (keys.size() != 1) {
                throw new HubConfig.Invalid("The keystore " + keystore + " must hold exactly one key, not "
                        + keys.size() + ".");
            }
            Certificate certificate = store.getCertificate(keys.get(0));
            KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(store, password);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keyManagers.getKeyManagers(), null, null);
            return new Tls(context, pin(certificate.getPublicKey().getEncoded()));
        } catch (IOException | GeneralSecurityException e) {
            throw new HubConfig.Invalid("Can't use the keystore " + keystore + ": " + e.getMessage());
        }
    }

    /** The pin of a DER-encoded SubjectPublicKeyInfo. */
    static String pin(byte[] subjectPublicKeyInfo) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(subjectPublicKeyInfo);
            return "sha256/" + Base64.getEncoder().encodeToString(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is missing from this JDK", e);
        }
    }
}
