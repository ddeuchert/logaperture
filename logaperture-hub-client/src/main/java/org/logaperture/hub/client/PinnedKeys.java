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

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import java.util.Set;

/**
 * Trusts the hub only by its pinned keys (doc/specs/hub.md S2, Q5): the SHA-256 of the server certificate's public key
 * (its SubjectPublicKeyInfo) must be one of the pins. That replaces the certificate authority, host name and expiry
 * checks, so a hub can use a self-signed key on a private address. A key that isn't pinned fails the handshake, before
 * the node sends its token.
 */
final class PinnedKeys extends X509ExtendedTrustManager {

    private final Set<String> pins;

    PinnedKeys(List<String> pins) {
        this.pins = Set.copyOf(pins);
    }

    /** A TLS context that trusts only these pins. */
    static SSLContext context(List<String> pins) throws GeneralSecurityException {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {new PinnedKeys(pins)}, null);
        return context;
    }

    /** The pin of a public key: Base64 of the SHA-256 of its encoded SubjectPublicKeyInfo. */
    static String pinOf(byte[] subjectPublicKeyInfo) {
        try {
            return Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(subjectPublicKeyInfo));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing", e);
        }
    }

    private void check(X509Certificate[] chain) throws CertificateException {
        if (chain == null || chain.length == 0) {
            throw new CertificateException("The hub sent no certificate.");
        }
        String pin = pinOf(chain[0].getPublicKey().getEncoded());
        if (!pins.contains(pin)) {
            throw new CertificateException("The hub's key (" + HubSettings.PIN_PREFIX + pin + ") isn't one of the "
                    + "pinned keys.");
        }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        check(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        check(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        check(chain);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        throw new CertificateException("A node accepts no clients.");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        throw new CertificateException("A node accepts no clients.");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        throw new CertificateException("A node accepts no clients.");
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
    }
}
