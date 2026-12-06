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

import org.logaperture.hub.protocol.Names;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * A managed node's hub settings, checked (doc/specs/hub.md "Starting a managed node", #12, #14): the agent's
 * {@code --hub}, {@code --hub-pin}, {@code --hub-token-file} and {@code --hub-token-env}, or the Quarkus extension's
 * {@code quarkus.logaperture.hub.*}.
 *
 * <p>Settings that can't be used still make the node managed: {@link #problem} says why, once, and the node never
 * connects. Nothing here reads the token: it is read at each connection attempt, and never kept in a property.
 *
 * @param base      the hub's address, {@code https://host[:port]}
 * @param fleet     the fleet, as given
 * @param pins      the pinned keys: SHA-256 digests of the hub key's SubjectPublicKeyInfo, as Base64
 * @param tokenFile the file the join token is read from, or {@code null}
 * @param tokenEnv  the environment variable it is read from, or {@code null}
 * @param problem   why the settings can't be used, or {@code null} when they can
 */
public record HubSettings(URI base, String fleet, List<String> pins, Path tokenFile, String tokenEnv,
        String problem) {

    public static final String PIN_PREFIX = "sha256/";

    /** What a route calls each setting, so a problem names the one the user gave. */
    public record Options(String url, String pin, String tokenFile, String tokenEnv) {
    }

    /** The agent's arguments. */
    public static final Options AGENT = new Options("--hub", "--hub-pin", "--hub-token-file", "--hub-token-env");

    /** The Quarkus extension's properties. */
    public static final Options QUARKUS = new Options("quarkus.logaperture.hub.url", "quarkus.logaperture.hub.pins",
            "quarkus.logaperture.hub.token-file", "quarkus.logaperture.hub.token-env");

    public HubSettings {
        pins = List.copyOf(pins);
    }

    /** Whether the node can try to connect. */
    public boolean usable() {
        return problem == null;
    }

    /** {@code host[:port]}, for messages; the address is never secret (#14). */
    public String address() {
        return base == null ? "?" : base.getAuthority();
    }

    /**
     * Checks the settings as given.
     *
     * @param url       {@code https://host[:port]/?fleet=<name>}
     * @param pins      each {@code sha256/<base64>}
     * @param tokenFile the token file's path, or {@code null}
     * @param tokenEnv  the token variable's name, or {@code null}
     */
    public static HubSettings check(String url, List<String> pins, String tokenFile, String tokenEnv) {
        return check(AGENT, url, pins, tokenFile, tokenEnv);
    }

    /** As {@link #check(String, List, String, String)}, with problems naming the settings as {@code named} has them. */
    public static HubSettings check(Options named, String url, List<String> pins, String tokenFile, String tokenEnv) {
        if (url == null || url.isBlank()) {
            return problem(named.url() + " needs the hub's address, https://<host>[:<port>]/?fleet=<name>.");
        }
        URI uri;
        try {
            uri = new URI(url.strip());
        } catch (URISyntaxException e) {
            return problem(named.url() + " isn't an address: it must be https://<host>[:<port>]/?fleet=<name>.");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getFragment() != null || (uri.getPath() != null && !uri.getPath().isEmpty()
                && !uri.getPath().equals("/"))) {
            return problem(named.url() + " must be https://<host>[:<port>]/?fleet=<name>, with nothing else in it.");
        }
        String query = uri.getRawQuery();
        if (query == null || !query.startsWith("fleet=") || query.indexOf('&') >= 0) {
            return problem(named.url() + " names no fleet: add ?fleet=<name>, such as https://" + uri.getAuthority()
                    + "/?fleet=orders.");
        }
        String fleet = query.substring("fleet=".length());
        String nameProblem = Names.problem(fleet, "fleet");
        if (nameProblem != null) {
            return problem(nameProblem);
        }
        List<String> digests = new ArrayList<>();
        for (String pin : pins) {
            String digest = digest(pin);
            if (digest == null) {
                return problem(named.pin() + " must be sha256/<base64 of 32 bytes>, as 'logctl hub status' shows it.");
            }
            digests.add(digest);
        }
        if (digests.isEmpty()) {
            return problem(named.pin() + " is missing: the node trusts only the keys it is given. 'logctl hub status' on "
                    + "the hub shows its pin.");
        }
        boolean file = tokenFile != null && !tokenFile.isBlank();
        boolean env = tokenEnv != null && !tokenEnv.isBlank();
        if (file == env) {
            return problem(file ? "Give " + named.tokenFile() + " or " + named.tokenEnv() + ", not both."
                    : named.tokenFile() + " or " + named.tokenEnv() + " is missing: the node needs the hub's join "
                    + "token.");
        }
        if (env && !tokenEnv.strip().matches("[A-Za-z_][A-Za-z0-9_]*")) {
            return problem(named.tokenEnv() + " must name an environment variable.");
        }
        Path path = null;
        if (file) {
            try {
                path = Path.of(tokenFile.strip());
            } catch (RuntimeException e) {
                return problem(named.tokenFile() + " isn't a path.");
            }
        }
        URI base = URI.create("https://" + uri.getRawAuthority());
        return new HubSettings(base, fleet, digests, path, env ? tokenEnv.strip() : null, null);
    }

    /** The Base64 digest in {@code sha256/<base64>}, or {@code null} when it isn't one. */
    static String digest(String pin) {
        if (pin == null || !pin.strip().startsWith(PIN_PREFIX)) {
            return null;
        }
        String base64 = pin.strip().substring(PIN_PREFIX.length());
        try {
            return Base64.getDecoder().decode(base64).length == 32 ? base64 : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static HubSettings problem(String why) {
        return new HubSettings(null, null, List.of(), null, null, why);
    }
}
