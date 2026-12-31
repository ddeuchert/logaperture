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

import java.util.Objects;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Which instance of a clustered application this JVM is -- doc/specs/instance-identity.md. Shown in
 * {@code logctl status}, {@code logctl env} and the audit line; worked out once when the agent or the
 * Quarkus extension starts (I7).
 *
 * <p>Order (I1, I2, I8): on Azure App Service the host name, or the instance id when there is none, then the Kubernetes pod name ({@code HOSTNAME},
 * or {@code COMPUTERNAME} in a Windows container), then the
 * {@code logaperture.instanceId} system property, which otherwise only names the state file
 * ({@link InstanceIdentity}). A platform name wins over the property because the property is often the
 * same on every instance.
 *
 * @param name   the name as shown: whitespace and control characters replaced by {@code _}, at most
 *               {@value #MAX_LENGTH} characters (I6)
 * @param source {@link #AZURE_APP_SERVICE}, {@link #KUBERNETES} or {@link #CONFIGURED}
 * @param id     the App Service instance id, which {@code az} takes, shown as {@code name} is (I9); the same as
 *               {@code name} when there is no host name, and {@code null} for any other source
 */
public record InstanceName(String name, String source, String id) {

    public static final String AZURE_APP_SERVICE = "azure-app-service";
    public static final String KUBERNETES = "kubernetes";
    public static final String CONFIGURED = "configured";

    /** The longest DNS name, which is what a pod name is (I6). */
    static final int MAX_LENGTH = 253;

    static final String APP_SERVICE_VARIABLE = "WEBSITE_INSTANCE_ID";
    static final String KUBERNETES_MARKER_VARIABLE = "KUBERNETES_SERVICE_HOST";
    static final String HOSTNAME_VARIABLE = "HOSTNAME";
    /**
     * What a Windows container sets in place of {@code HOSTNAME}: the pod name on a Windows node. App Service sets it
     * too, on Linux as well: the host name its logs carry, where {@code HOSTNAME} is only the container's id (I8).
     */
    static final String COMPUTER_NAME_VARIABLE = "COMPUTERNAME";

    public InstanceName {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(source, "source");
    }

    /** A name from anywhere but App Service. */
    public InstanceName(String name, String source) {
        this(name, source, null);
    }

    /** This JVM's instance name, from its environment variables and system properties. */
    public static Optional<InstanceName> current() {
        return resolve(System::getenv, System::getProperty);
    }

    /**
     * @param environment a lookup of environment variables, {@code null} for one that is not set
     * @param properties  a lookup of system properties, {@code null} for one that is not set
     */
    static Optional<InstanceName> resolve(UnaryOperator<String> environment, UnaryOperator<String> properties) {
        String appService = environment.apply(APP_SERVICE_VARIABLE);
        if (present(appService)) {
            String host = environment.apply(COMPUTER_NAME_VARIABLE);
            return Optional.of(new InstanceName(display(present(host) ? host : appService), AZURE_APP_SERVICE,
                    display(appService)));
        }
        if (present(environment.apply(KUBERNETES_MARKER_VARIABLE))) {
            String hostname = environment.apply(HOSTNAME_VARIABLE);
            if (!present(hostname)) {
                hostname = environment.apply(COMPUTER_NAME_VARIABLE);
            }
            if (present(hostname)) {
                return Optional.of(new InstanceName(display(hostname), KUBERNETES));
            }
        }
        String configured = properties.apply(InstanceIdentity.INSTANCE_ID_PROPERTY);
        if (present(configured)) {
            return Optional.of(new InstanceName(display(configured), CONFIGURED));
        }
        return Optional.empty();
    }

    /**
     * I6: one token for the audit line, whatever was configured, at most {@value #MAX_LENGTH} characters
     * (counted as Unicode code points). Display only; the state file hashes the raw value.
     */
    public static String display(String raw) {
        String trimmed = raw.strip();
        StringBuilder shown = new StringBuilder(Math.min(trimmed.length(), MAX_LENGTH));
        trimmed.codePoints().limit(MAX_LENGTH).forEach(c -> shown.appendCodePoint(unsafe(c) ? '_' : c));
        return shown.toString();
    }

    /**
     * A character that would split the token or change how the line reads: whitespace, including the
     * no-break spaces {@link Character#isWhitespace} leaves out; control characters; and invisible format
     * characters such as a zero-width space or a bidi override.
     */
    private static boolean unsafe(int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c)
                || Character.getType(c) == Character.FORMAT;
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}
