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

import com.sun.tools.attach.VirtualMachine;
import org.logaperture.hub.control.HubControl;
import org.logaperture.hub.control.HubControlMXBean;

import javax.management.JMX;
import javax.management.MBeanServerConnection;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

/**
 * A short-lived connection to a hub's control surface (doc/specs/hub.md C5, C8), made the way {@link AgentConnection}
 * reaches an agent: a local attach, which the operating system authorizes (§9.8), then the JDK's own management agent.
 */
final class HubConnection implements AutoCloseable {

    /** Opens a connection to the hub resolved from {@code --pid} or {@code --hub}; a test supplies a fake. */
    @FunctionalInterface
    interface Connector {
        HubConnection connect(Long pid, String name, Prompter question);

        Connector REAL = (pid, name, question) -> open(HubDiscovery.resolve(pid, name, question, HubDiscovery.SYSTEM));
    }

    private final VirtualMachine vm;
    private final JMXConnector connector;
    private final HubControlMXBean hub;

    HubConnection(VirtualMachine vm, JMXConnector connector, HubControlMXBean hub) {
        this.vm = vm;
        this.connector = connector;
        this.hub = hub;
    }

    HubControlMXBean hub() {
        return hub;
    }

    static HubConnection open(long pid) {
        VirtualMachine vm;
        try {
            SharedStorageAttach.beforeAttach(pid);
            vm = VirtualMachine.attach(Long.toString(pid));
        } catch (Exception e) {
            throw AgentConnection.attachFailure(pid, e, HostProcesses.system());
        }
        JMXConnector connector = null;
        try {
            connector = JMXConnectorFactory.connect(new JMXServiceURL(vm.startLocalManagementAgent()));
            MBeanServerConnection connection = connector.getMBeanServerConnection();
            if (!connection.isRegistered(HubControl.OBJECT_NAME)) {
                throw new CliError(CliError.NO_JVM, "PID " + pid + " is not a LogAperture hub.");
            }
            HubConnection open = new HubConnection(vm, connector,
                    JMX.newMXBeanProxy(connection, HubControl.OBJECT_NAME, HubControlMXBean.class));
            connector = null;
            vm = null;
            return open;
        } catch (CliError e) {
            throw e;
        } catch (Exception e) {
            throw new CliError(CliError.UNEXPECTED, "Couldn't open a management connection to the hub (PID " + pid
                    + "): " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        } finally {
            Quietly.close(connector);
            Quietly.detach(vm);
        }
    }

    @Override
    public void close() {
        Quietly.close(connector);
        Quietly.detach(vm);
    }
}
