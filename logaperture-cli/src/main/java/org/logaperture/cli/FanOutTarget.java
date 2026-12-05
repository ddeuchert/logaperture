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
package org.logaperture.cli;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The value of {@code --target <platform>:<address>} (doc/specs/exec-fan-out.md "The target", E1).
 *
 * @param platform  {@link #APP_SERVICE} or {@link #KUBERNETES}
 * @param namespace the Kubernetes namespace, or {@code null} for the current context's; {@code null} on App
 *                  Service
 * @param group     the App Service resource group; {@code null} on Kubernetes
 * @param kind      the Kubernetes workload kind in its full form ({@code deployment}, {@code statefulset}, {@code
 *                  daemonset}); {@code null} on App Service
 * @param name      the App Service app or the Kubernetes workload
 * @param slot      the App Service deployment slot, or {@code null} for the production slot
 * @param text      the value as the operator gave it, for the merged output's {@code target}
 */
record FanOutTarget(String platform, String namespace, String group, String kind, String name, String slot,
        String text) {

    static final String APP_SERVICE = "appservice";
    static final String KUBERNETES = "k8s";

    private static final Map<String, String> KINDS = Map.of(
            "deployment", "deployment", "deploy", "deployment",
            "statefulset", "statefulset", "sts", "statefulset",
            "daemonset", "daemonset", "ds", "daemonset");

    static FanOutTarget parse(String value) {
        int colon = value.indexOf(':');
        if (colon < 0) {
            throw usage("--target needs <platform>:<address>, e.g. appservice:my-rg/my-app or k8s:shop/deploy/orders.");
        }
        String platform = value.substring(0, colon);
        List<String> parts = List.of(value.substring(colon + 1).split("/", -1));
        if (parts.stream().anyMatch(String::isEmpty)) {
            throw usage("--target '" + value + "' has an empty part.");
        }
        return switch (platform) {
            case APP_SERVICE -> {
                if (parts.size() != 2 && parts.size() != 3) {
                    throw usage("--target appservice: needs <resource-group>/<app> or <resource-group>/<app>/<slot>, "
                            + "got '" + value + "'.");
                }
                yield new FanOutTarget(APP_SERVICE, null, parts.get(0), null, parts.get(1),
                        parts.size() == 3 ? parts.get(2) : null, value);
            }
            case KUBERNETES -> {
                if (parts.size() != 2 && parts.size() != 3) {
                    throw usage("--target k8s: needs [<namespace>/]<kind>/<name>, e.g. k8s:shop/deploy/orders, got '"
                            + value + "'.");
                }
                String kindToken = parts.get(parts.size() - 2);
                String kind = KINDS.get(kindToken.toLowerCase(Locale.ROOT));
                if (kind == null) {
                    throw usage("--target k8s: the kind must be deployment, statefulset or daemonset (deploy, sts, ds), "
                            + "got '" + kindToken + "'.");
                }
                yield new FanOutTarget(KUBERNETES, parts.size() == 3 ? parts.get(0) : null, null, kind,
                        parts.get(parts.size() - 1), null, value);
            }
            default -> throw usage("--target platform must be 'appservice' or 'k8s', got '" + platform + "'.");
        };
    }

    private static CliError usage(String message) {
        return new CliError(CliError.USAGE, message);
    }
}
