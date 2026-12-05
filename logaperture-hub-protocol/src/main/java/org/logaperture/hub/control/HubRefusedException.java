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
package org.logaperture.hub.control;

/**
 * An operation the hub won't do in its present state (doc/specs/hub.md C5): it carries a code, so {@code logctl} picks
 * its exit code from the code, not from the message. It crosses JMX as itself, because {@code logctl} has this class too.
 */
public final class HubRefusedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The hub is in maintenance, or a problem stops the operation: {@code logctl} exits 9. */
    public static final String UNAVAILABLE = "unavailable";

    /** The request doesn't apply here (setup on a serving hub, say): {@code logctl} exits 2. */
    public static final String NOT_APPLICABLE = "not-applicable";

    /** A save may have happened but couldn't be confirmed; the hub restarts (Q7.9): {@code logctl} exits 10. */
    public static final String NOT_CONFIRMED = "not-confirmed";

    private final String code;

    public HubRefusedException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
