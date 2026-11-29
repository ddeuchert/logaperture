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
 * <p>Order (I1, I2): the Azure App Service instance id, then the Kubernetes pod name, then the
 * {@code logaperture.instanceId} system property, which otherwise only names the state file
 * ({@link InstanceIdentity}). A platform name wins over the property because the property is often the
 * same on every instance.
 *
 * @param name   the name as shown: whitespace and control characters replaced by {@code _}, at most
 *               {@value #MAX_LENGTH} characters (I6)
 * @param source {@link #AZURE_APP_SERVICE}, {@link #KUBERNETES} or {@link #CONFIGURED}
 */
public record InstanceName(String name, String source) {

    public static final String AZURE_APP_SERVICE = "azure-app-service";
    public static final String KUBERNETES = "kubernetes";
    public static final String CONFIGURED = "configured";

    /** The longest DNS name, which is what a pod name is (I6). */
    static final int MAX_LENGTH = 253;

    static final String APP_SERVICE_VARIABLE = "WEBSITE_INSTANCE_ID";
    static final String KUBERNETES_MARKER_VARIABLE = "KUBERNETES_SERVICE_HOST";
    static final String HOSTNAME_VARIABLE = "HOSTNAME";

    public InstanceName {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(source, "source");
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
            return Optional.of(new InstanceName(display(appService), AZURE_APP_SERVICE));
        }
        String hostname = environment.apply(HOSTNAME_VARIABLE);
        if (present(environment.apply(KUBERNETES_MARKER_VARIABLE)) && present(hostname)) {
            return Optional.of(new InstanceName(display(hostname), KUBERNETES));
        }
        String configured = properties.apply(InstanceIdentity.INSTANCE_ID_PROPERTY);
        if (present(configured)) {
            return Optional.of(new InstanceName(display(configured), CONFIGURED));
        }
        return Optional.empty();
    }

    /** I6: one token for the audit line, whatever was configured. Display only; the state file hashes the raw value. */
    static String display(String raw) {
        String trimmed = raw.strip();
        StringBuilder shown = new StringBuilder(Math.min(trimmed.length(), MAX_LENGTH));
        trimmed.codePoints().limit(MAX_LENGTH).forEach(c ->
                shown.appendCodePoint(Character.isWhitespace(c) || Character.isISOControl(c) ? '_' : c));
        return shown.toString();
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}
