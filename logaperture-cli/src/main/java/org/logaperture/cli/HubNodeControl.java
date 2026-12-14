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

import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.hub.control.HubControlMXBean;
import org.logaperture.hub.control.HubRefusedException;
import org.logaperture.hub.control.OpenJson;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.JsonException;
import org.logaperture.hub.protocol.Messages.Answer;
import org.logaperture.hub.protocol.Protocol;

import javax.management.JMX;
import javax.management.MBeanOperationInfo;
import javax.management.MBeanServerConnection;
import javax.management.RuntimeMBeanException;
import javax.management.StandardMBean;
import javax.management.openmbean.OpenType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One managed node's agent, reached through the hub (doc/specs/hub.md slice 4): a {@link LevelControlMXBean} whose
 * operations are sent to the node as reads, so {@code logctl}'s own commands run against it unchanged. Only {@link
 * Protocol#READ_OPERATIONS} are sent; any other operation is refused here, without asking the node, as "not available on
 * managed nodes" (#10), which the commands that look at storms already take as "not there".
 *
 * <p>Once the node fails to answer, every later call fails at once with the same reason ({@link #unanswered}): some
 * commands carry on past a failed call, and the node's read must not then wait again, nor pass as done with a part
 * missing.
 */
final class HubNodeControl {

    /** How long one read waits for its node. */
    static final Duration READ_LIMIT = Duration.ofSeconds(10);

    /** The node didn't answer: disconnected, too old for reads, too slow, or its answer was too large. */
    static class Unanswered extends RuntimeException {
        Unanswered(String message) {
            super(message);
        }
    }

    /** The node is well, but this answer is more than it may send: asking for less works. */
    static final class TooLarge extends Unanswered {
        TooLarge(String message) {
            super(message);
        }
    }

    /** An operation managed nodes don't take (#10). */
    static final class NotAvailable extends RuntimeException {
        NotAvailable(String message) {
            super(message);
        }
    }

    private static final Map<String, OpenType<?>> RETURN_TYPES = returnTypes();

    private final LevelControlMXBean agent;
    private volatile String unanswered;

    private HubNodeControl(HubControlMXBean hub, String fleet, String node, Duration limit) {
        InvocationHandler connection = (proxy, method, args) -> {
            if (!method.getName().equals("invoke") || args.length != 4) {
                throw new UnsupportedOperationException("not through the hub: " + method.getName());
            }
            Object[] params = args[2] == null ? new Object[0] : (Object[]) args[2];
            String failed = unanswered;
            if (failed != null) {
                throw new Unanswered(failed);
            }
            try {
                return invoke(hub, fleet, node, limit, (String) args[1], params);
            } catch (Unanswered e) {
                unanswered = e.getMessage();
                throw e;
            }
        };
        MBeanServerConnection server = (MBeanServerConnection) Proxy.newProxyInstance(
                HubNodeControl.class.getClassLoader(), new Class<?>[] {MBeanServerConnection.class}, connection);
        this.agent = JMX.newMXBeanProxy(server, org.logaperture.control.jmx.JmxRegistrar.OBJECT_NAME,
                LevelControlMXBean.class);
    }

    static HubNodeControl open(HubControlMXBean hub, String fleet, String node, Duration limit) {
        return new HubNodeControl(hub, fleet, node, limit);
    }

    /** The node's agent, through the hub. */
    LevelControlMXBean agent() {
        return agent;
    }

    /** Why the node didn't answer a call, or {@code null} when it answered every one. */
    String unanswered() {
        return unanswered;
    }

    private static Object invoke(HubControlMXBean hub, String fleet, String node, Duration limit, String operation,
            Object[] params) {
        if (!Protocol.READ_OPERATIONS.contains(operation)) {
            throw new NotAvailable("'" + operation + "' isn't available on managed nodes (#10).");
        }
        List<Object> args = new ArrayList<>();
        for (Object param : params) {
            args.add(OpenJson.write(param));
        }
        Map<String, Object> read = new LinkedHashMap<>();
        read.put("operation", operation);
        read.put("args", args);
        read.put("timeLeftMillis", limit.toMillis());
        String reply;
        try {
            reply = hub.read(fleet, node, Json.write(read));
        } catch (RuntimeException e) {
            Throwable t = e instanceof RuntimeMBeanException wrapped && wrapped.getTargetException() != null
                    ? wrapped.getTargetException() : e;
            if (t instanceof HubRefusedException refused) {
                throw new Unanswered(refused.getMessage());
            }
            throw e;
        }
        Map<String, Object> answer = Json.parseObject(reply);
        String code = Json.stringOr(answer, "code", null);
        if (code != null) {
            String message = Json.stringOr(answer, "message", code);
            switch (code) {
                case Answer.REFUSED -> throw new NotAvailable(message);
                // as Main.failureOf maps the same failures on one JVM
                case Answer.INVALID -> throw new CliError(CliError.USAGE, "logctl: " + message);
                case Answer.DENIED -> throw new CliError(CliError.REFUSED, "Refused: this JVM's policy does not grant "
                        + message + ".");
                case Answer.FAILED -> throw new CliError(CliError.UNEXPECTED, "logctl: " + message);
                case Answer.TOO_LARGE -> throw new TooLarge(message);
                default -> throw new Unanswered(message);
            }
        }
        OpenType<?> type = RETURN_TYPES.get(operation + "/" + params.length);
        if (type == null) {
            throw new NotAvailable("'" + operation + "' isn't available on managed nodes (#10).");
        }
        try {
            return OpenJson.read(answer.get("result"), type);
        } catch (JsonException e) {
            throw new Unanswered("the node's answer to '" + operation + "' can't be read: " + e.getMessage());
        }
    }

    /** Each read operation's open return type, as this {@code logctl}'s copy of the interface declares it. */
    private static Map<String, OpenType<?>> returnTypes() {
        InvocationHandler nothing = (proxy, method, args) -> {
            throw new UnsupportedOperationException();
        };
        LevelControlMXBean stub = (LevelControlMXBean) Proxy.newProxyInstance(LevelControlMXBean.class.getClassLoader(),
                new Class<?>[] {LevelControlMXBean.class}, nothing);
        Map<String, OpenType<?>> types = new HashMap<>();
        for (MBeanOperationInfo info : new StandardMBean(stub, LevelControlMXBean.class, true).getMBeanInfo()
                .getOperations()) {
            Object type = info.getDescriptor().getFieldValue("openType");
            if (Protocol.READ_OPERATIONS.contains(info.getName()) && type instanceof OpenType<?> open) {
                types.put(info.getName() + "/" + info.getSignature().length, open);
            }
        }
        return Map.copyOf(types);
    }
}
