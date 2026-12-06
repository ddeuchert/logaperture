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

import org.logaperture.hub.control.HubRefusedException;
import org.logaperture.hub.control.HubRepairItemData;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.JsonException;
import org.logaperture.hub.protocol.Names;
import org.logaperture.hub.protocol.Protocol;
import org.logaperture.hub.protocol.Setting;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The backup file of {@code logctl hub backup} (doc/specs/hub.md "Administration", slice 6): every fleet's stored state
 * and the fleet list, as one JSON object with a checksum, like the storage's own files. It holds no secret: join
 * tokens and the TLS key are backed up apart from it, and more strictly.
 *
 * <pre>{"format":1,"kind":"logaperture-hub-backup","hub":"…","version":"…","createdAt":"…","createdAtMillis":…,
 *  "fleets":[{"fleet":"Orders","revision":3,"settings":[…],"request":"…","operator":"…"},
 *            {"fleet":"Billing","unavailable":"its file is missing"}],
 *  "checksum":"sha256:…"}</pre>
 */
final class Backup {

    static final String KIND = "logaperture-hub-backup";
    private static final long FORMAT = 1;

    /** Far above the messages' limits: 100 fleets of 1,000 settings each (C11) and room to spare. */
    static final Json.Limits LIMITS = new Json.Limits(256 << 20, 32, 64 * 1024, 20_000_000);

    /** Two ends this close are the same, as nodes count them (#4). */
    private static final long SAME_END_MILLIS = 2_000;

    /** One fleet in a backup: its state, or why it had none when the backup was made. */
    record Entry(String name, Storage.Fleet fleet, String unavailable) {
    }

    /** A backup, read and checked. */
    record Read(String hub, long createdAtMillis, List<Entry> fleets) {

        Entry find(String name) {
            for (Entry entry : fleets) {
                if (Names.key(entry.name()).equals(Names.key(name))) {
                    return entry;
                }
            }
            return null;
        }
    }

    private Backup() {
    }

    static String write(String hubName, String version, long nowMillis, List<Entry> fleets) {
        List<Object> written = new ArrayList<>();
        for (Entry entry : fleets) {
            Map<String, Object> fleet = new LinkedHashMap<>();
            fleet.put("fleet", entry.name());
            if (entry.fleet() == null) {
                fleet.put("unavailable", entry.unavailable());
            } else {
                fleet.put("revision", entry.fleet().revision());
                fleet.put("settings", entry.fleet().settings());
                if (entry.fleet().request() != null) {
                    fleet.put("request", entry.fleet().request());
                    fleet.put("operator", entry.fleet().operator());
                }
            }
            written.add(fleet);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("format", FORMAT);
        body.put("kind", KIND);
        body.put("hub", hubName);
        body.put("version", version);
        body.put("createdAt", Instant.ofEpochMilli(nowMillis).toString());
        body.put("createdAtMillis", nowMillis);
        body.put("fleets", written);
        return Storage.withChecksum(body);
    }

    /**
     * Reads a backup and checks all of it: its checksum, its names and every stored setting. Nothing is taken from one
     * that fails any check.
     *
     * @throws HubRefusedException {@code NOT_APPLICABLE}, saying what is wrong
     */
    static Read read(String text) {
        Map<String, Object> object;
        try {
            object = Json.asObject(Json.parse(text, LIMITS), "a backup");
        } catch (JsonException e) {
            throw refused("This isn't a hub backup: " + e.getMessage() + ".");
        }
        if (!KIND.equals(object.get("kind"))) {
            throw refused("This isn't a hub backup: it has no \"kind\":\"" + KIND + "\".");
        }
        Map<String, Object> body = new LinkedHashMap<>(object);
        Object checksum = body.remove("checksum");
        if (!(checksum instanceof String) || !checksum.equals(Storage.checksum(body))) {
            throw refused("The backup doesn't match its checksum: it was cut short, damaged or edited.");
        }
        try {
            if (Json.number(body, "format") != FORMAT) {
                throw refused("The backup has a format this hub doesn't know.");
            }
            long now = System.currentTimeMillis();
            List<Entry> fleets = new ArrayList<>();
            Set<String> keys = new TreeSet<>();
            for (Object item : Json.list(body, "fleets")) {
                Map<String, Object> fleet = Json.asObject(item, "a fleet");
                String name = Json.string(fleet, "fleet");
                if (!Names.isValid(name) || !keys.add(Names.key(name))) {
                    throw refused("The backup names '" + name + "', which isn't a valid fleet name or appears twice.");
                }
                String unavailable = Json.stringOr(fleet, "unavailable", null);
                if (unavailable != null) {
                    fleets.add(new Entry(name, null, unavailable));
                    continue;
                }
                long revision = Json.number(fleet, "revision");
                List<Object> settings = Json.list(fleet, "settings");
                if (revision < 0 || settings.size() > Protocol.MAX_SETTINGS) {
                    throw refused("The backup's fleet " + name + " has a revision or a number of settings no hub "
                            + "saves.");
                }
                for (Object setting : settings) {
                    Setting.fromStored(Json.asObject(setting, "a setting"), now);
                }
                fleets.add(new Entry(name, new Storage.Fleet(name, revision, settings,
                        Json.stringOr(fleet, "request", null), Json.stringOr(fleet, "operator", null)), null));
            }
            return new Read(Json.string(body, "hub"), Json.number(body, "createdAtMillis"), List.copyOf(fleets));
        } catch (JsonException | IllegalArgumentException | NullPointerException e) {
            throw refused("The backup can't be used: " + e.getMessage() + ".");
        }
    }

    /** The settings of {@code fleet} that still apply at {@code nowMillis}, in their stored form. */
    static List<Object> stillApplying(Storage.Fleet fleet, long nowMillis) {
        List<Object> kept = new ArrayList<>();
        for (Object stored : fleet.settings()) {
            if (Setting.fromStored(Json.asObject(stored, "a setting"), nowMillis) != null) {
                kept.add(stored);
            }
        }
        return kept;
    }

    /**
     * What making the backup's {@code fleet} the hub's state would change, setting by setting, for one fleet that is
     * available on the hub as {@code current}. Settings that have ended on either side are left out; two settings are
     * the same as nodes count them (#4).
     */
    static List<HubRepairItemData> diff(String name, Storage.Fleet current, Storage.Fleet backup, long nowMillis) {
        List<Setting> now = live(current, nowMillis);
        List<Setting> wanted = live(backup, nowMillis);
        List<HubRepairItemData> items = new ArrayList<>();
        for (Setting setting : wanted) {
            if (!contains(now, setting)) {
                items.add(new HubRepairItemData(name, "add-setting", FleetChanges.describe(setting)));
            }
        }
        for (Setting setting : now) {
            if (!contains(wanted, setting)) {
                items.add(new HubRepairItemData(name, "remove-setting", FleetChanges.describe(setting)));
            }
        }
        if (items.isEmpty()) {
            items.add(new HubRepairItemData(name, "unchanged", "the same " + wanted.size() + " setting"
                    + (wanted.size() == 1 ? "" : "s") + " as the backup"));
        }
        return items;
    }

    /** The backup's settings, one item each, for a fleet the hub doesn't have in a usable form. */
    static List<HubRepairItemData> settingsOf(String name, Storage.Fleet backup, long nowMillis) {
        List<HubRepairItemData> items = new ArrayList<>();
        for (Setting setting : live(backup, nowMillis)) {
            items.add(new HubRepairItemData(name, "add-setting", FleetChanges.describe(setting)));
        }
        return items;
    }

    private static List<Setting> live(Storage.Fleet fleet, long nowMillis) {
        List<Setting> settings = new ArrayList<>();
        for (Object stored : fleet.settings()) {
            Setting setting = Setting.fromStored(Json.asObject(stored, "a setting"), nowMillis);
            if (setting != null) {
                settings.add(setting);
            }
        }
        return settings;
    }

    private static boolean contains(List<Setting> settings, Setting wanted) {
        for (Setting setting : settings) {
            if (setting.sameAs(wanted) && (setting.timeLeftMillis() == null) == (wanted.timeLeftMillis() == null)
                    && (setting.timeLeftMillis() == null
                            || Math.abs(setting.timeLeftMillis() - wanted.timeLeftMillis()) <= SAME_END_MILLIS)) {
                return true;
            }
        }
        return false;
    }

    private static HubRefusedException refused(String message) {
        return new HubRefusedException(HubRefusedException.NOT_APPLICABLE, message);
    }
}
