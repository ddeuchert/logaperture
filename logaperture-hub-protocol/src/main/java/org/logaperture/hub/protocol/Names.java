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
package org.logaperture.hub.protocol;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Fleet and hub names (doc/specs/hub.md, spike #16 and C15). A name is 1 to 64 characters of ASCII letters, digits,
 * {@code .}, {@code _} and {@code -}, starting with a letter or digit. Case doesn't matter: {@code KeywordService} and
 * {@code keywordservice} are one fleet, compared without regard to the locale. The {@link #key} is what files are named
 * after, so a name can never point outside the hub's storage.
 */
public final class Names {

    public static final int MAX_LENGTH = 64;

    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0," + (MAX_LENGTH - 1) + "}");

    private Names() {
    }

    /** Whether {@code name} is a valid fleet or hub name. */
    public static boolean isValid(String name) {
        return name != null && VALID.matcher(name).matches();
    }

    /**
     * Why {@code name} isn't valid, or {@code null} when it is.
     *
     * @param what "fleet" or "hub", for the message
     */
    public static String problem(String name, String what) {
        if (name == null || name.isEmpty()) {
            return "The " + what + " name is empty.";
        }
        if (name.length() > MAX_LENGTH) {
            return "The " + what + " name is longer than " + MAX_LENGTH + " characters.";
        }
        if (!isValid(name)) {
            return "The " + what + " name '" + name + "' may use only letters, digits, '.', '_' and '-', "
                    + "and must start with a letter or digit.";
        }
        return null;
    }

    /** The case-insensitive form, used to compare names and to name files. */
    public static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    /**
     * Whether two different names look alike enough to be one fleet mistyped (#17): the same once case, {@code .},
     * {@code _} and {@code -} are ignored, or one or two letters apart (one, for names of four letters or fewer).
     */
    public static boolean similar(String a, String b) {
        if (key(a).equals(key(b))) {
            return false;
        }
        String x = bare(a);
        String y = bare(b);
        if (x.equals(y)) {
            return true;
        }
        int allowed = Math.min(x.length(), y.length()) <= 4 ? 1 : 2;
        return Math.abs(x.length() - y.length()) <= allowed && distance(x, y) <= allowed;
    }

    private static String bare(String name) {
        return key(name).replace(".", "").replace("_", "").replace("-", "");
    }

    /** The Levenshtein distance: letters inserted, removed or changed. */
    private static int distance(String x, String y) {
        int[] previous = new int[y.length() + 1];
        int[] current = new int[y.length() + 1];
        for (int j = 0; j <= y.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= x.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= y.length(); j++) {
                int change = previous[j - 1] + (x.charAt(i - 1) == y.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(change, Math.min(previous[j], current[j - 1]) + 1);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[y.length()];
    }
}
