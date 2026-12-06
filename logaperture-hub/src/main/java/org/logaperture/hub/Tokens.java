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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * The join tokens a hub accepts (doc/specs/hub.md S2.1): one per line in {@code tokens.file}, two while one is being
 * replaced. Blank lines and lines starting with {@code #} are skipped. The file is read again by {@link #reload}, and
 * the hub closes the sessions of a token it no longer holds. A file that can't be used (unreadable, empty, or with a
 * bad token) changes nothing once tokens have been accepted: the problem is stated, and the last good tokens stay, so
 * a file caught half rewritten doesn't disconnect the fleet. Tokens are kept only as SHA-256 fingerprints and compared
 * in constant time.
 */
final class Tokens {

    /** The most tokens a file may hold: the current one and the next. */
    static final int MAX_TOKENS = 2;
    static final int MIN_TOKEN_CHARS = 16;
    private static final int MAX_FILE_BYTES = 64 * 1024;

    private final Path file;
    private volatile List<byte[]> accepted = List.of();
    private volatile String problem;

    Tokens(Path file) {
        this.file = file;
    }

    /**
     * Reads the file again.
     *
     * @return {@code true} when what is accepted changed
     */
    synchronized boolean reload() {
        List<byte[]> before = accepted;
        String problemBefore = problem;
        List<byte[]> read = new ArrayList<>();
        String found = null;
        if (file == null) {
            found = "No tokens.file is set, so every node is refused.";
        } else {
            try {
                if (Files.size(file) > MAX_FILE_BYTES) {
                    throw new IOException("it is larger than " + MAX_FILE_BYTES + " bytes");
                }
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    String token = line.strip();
                    if (token.isEmpty() || token.startsWith("#")) {
                        continue;
                    }
                    if (token.length() < MIN_TOKEN_CHARS || token.chars().anyMatch(Character::isWhitespace)) {
                        found = "A token in " + file + " is shorter than " + MIN_TOKEN_CHARS
                                + " characters or holds a space, so every node is refused.";
                        read.clear();
                        break;
                    }
                    read.add(fingerprint(token));
                }
                if (found == null && read.size() > MAX_TOKENS) {
                    found = file + " holds " + read.size() + " tokens; it may hold at most " + MAX_TOKENS
                            + " (the current one and the next), so every node is refused.";
                    read.clear();
                } else if (found == null && read.isEmpty()) {
                    found = file + " holds no token, so every node is refused.";
                }
            } catch (IOException e) {
                found = "The tokens file can't be read (" + e + "), so every node is refused.";
                read.clear();
            }
        }
        if (found != null && !before.isEmpty()) {
            found = found.replace(", so every node is refused.", "; the tokens read before are still accepted.");
        } else {
            accepted = List.copyOf(read);
        }
        problem = found;
        if (found != null && !found.equals(problemBefore)) {
            Log.info(found);
        } else if (found == null && problemBefore != null) {
            Log.info("join tokens read from " + file + ": " + read.size() + " accepted");
        }
        return !same(before, accepted);
    }

    /** The token's fingerprint when it is accepted, else {@code null}. */
    byte[] accept(String token) {
        if (token == null) {
            return null;
        }
        byte[] offered = fingerprint(token);
        byte[] match = null;
        for (byte[] known : accepted) {
            if (MessageDigest.isEqual(known, offered)) {
                match = known; // no early exit: the time taken doesn't say which matched
            }
        }
        return match;
    }

    /** Whether a token with this fingerprint is still accepted. */
    boolean stillAccepted(byte[] fingerprint) {
        boolean found = false;
        for (byte[] known : accepted) {
            found |= MessageDigest.isEqual(known, fingerprint);
        }
        return found;
    }

    /** Why no node can join, or {@code null}. */
    String problem() {
        return problem;
    }

    int count() {
        return accepted.size();
    }

    static byte[] fingerprint(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing", e);
        }
    }

    static String hex(byte[] fingerprint) {
        return HexFormat.of().formatHex(fingerprint, 0, 4);
    }

    private static boolean same(List<byte[]> a, List<byte[]> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!MessageDigest.isEqual(a.get(i), b.get(i))) {
                return false;
            }
        }
        return Objects.equals(a.size(), b.size());
    }
}
