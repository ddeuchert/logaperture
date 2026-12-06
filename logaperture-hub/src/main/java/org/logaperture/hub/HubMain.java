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

import org.logaperture.hub.control.HubControl;
import org.logaperture.hub.control.HubControlMXBean;

import javax.management.JMException;
import javax.management.StandardMBean;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * {@code bin/logaperture-hub --config <file> [--maintenance]} (doc/specs/hub.md "Administration"). Exits 0 when stopped,
 * 2 when it must not run (a bad config, the storage locked by another hub or on a network file system, the address in
 * use), and 3 when it stopped answering nodes to be restarted (its storage failed, or a save may have happened).
 */
public final class HubMain {

    private HubMain() {
    }

    public static void main(String[] args) {
        // Q4: without it, jdk.httpserver's replies wait on Nagle's algorithm, adding about 40 ms to every long-poll.
        // Set before any server class loads.
        System.setProperty("sun.net.httpserver.nodelay", "true");
        int code = run(args, System.out, System.err);
        if (code != 0) {
            // A shutdown step stuck on hung storage must not keep the hub from exiting to be restarted.
            Runnable haltIfStuck = () -> {
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    return;
                }
                Runtime.getRuntime().halt(code);
            };
            Thread halt = new Thread(haltIfStuck, "logaperture-hub-halt");
            halt.setDaemon(true);
            halt.start();
            System.exit(code);
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        Path configFile = null;
        boolean maintenance = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--config" -> {
                    if (i + 1 >= args.length) {
                        return usage(err, "--config needs a file.");
                    }
                    configFile = Path.of(args[++i]);
                }
                case "--maintenance" -> maintenance = true;
                case "--version" -> {
                    out.println("logaperture-hub " + version());
                    return 0;
                }
                case "--help", "-h" -> {
                    out.print(USAGE);
                    return 0;
                }
                default -> {
                    return usage(err, "Unknown argument: " + args[i]);
                }
            }
        }
        if (configFile == null) {
            return usage(err, "--config is required.");
        }

        HubConfig config;
        Tls tls;
        try {
            config = HubConfig.load(configFile);
            tls = Tls.load(config.keystore(), config.keystorePasswordFile());
        } catch (HubConfig.Invalid e) {
            err.println("logaperture-hub: " + e.getMessage());
            return Hub.EXIT_REFUSED;
        }

        CountDownLatch stopped = new CountDownLatch(1);
        int[] exitCode = {0};
        Hub.Exit exitProcess = (code, why) -> {
            exitCode[0] = code;
            stopped.countDown();
        };
        String listen = config.listen().getHostString() + ":" + config.listen().getPort();
        Hub hub = new Hub(config, new Storage(config.storage()), version(), List.of(tls.pin()), listen, maintenance,
                exitProcess);

        Listener listener;
        try {
            listener = Listener.start(config.listen(), tls, hub::live, hub::ready, hub.nodes());
        } catch (IOException e) {
            err.println("logaperture-hub: can't listen on " + listen + ": " + e.getMessage());
            return Hub.EXIT_REFUSED;
        }
        try {
            ManagementFactory.getPlatformMBeanServer().registerMBean(
                    new StandardMBean(hub, HubControlMXBean.class, true), HubControl.OBJECT_NAME);
        } catch (JMException e) {
            listener.stop();
            err.println("logaperture-hub: can't register its control surface: " + e.getMessage());
            return Hub.EXIT_REFUSED;
        }
        System.setProperty(HubControl.NAME_PROPERTY, config.name());
        System.setProperty(HubControl.VERSION_PROPERTY, version());

        Log.info("hub '" + config.name() + "' " + version() + " listening on " + listen + "; key pin " + tls.pin()
                + (maintenance ? "; starting in maintenance, as asked" : ""));
        Runnable shutdown = () -> {
            listener.stop();
            hub.close();
        };
        Runtime.getRuntime().addShutdownHook(new Thread(shutdown, "logaperture-hub-shutdown"));

        hub.start();
        try {
            stopped.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        listener.stop();
        hub.close();
        return exitCode[0];
    }

    private static int usage(PrintStream err, String problem) {
        err.println("logaperture-hub: " + problem);
        err.print(USAGE);
        return Hub.EXIT_REFUSED;
    }

    private static final String USAGE = """
            Usage: logaperture-hub --config <file> [--maintenance]

              --config <file>   the hub's config file
              --maintenance     start without answering nodes, to check a restored state first;
                                then run: logctl hub serve

            Manage it with logctl on this host: logctl hub status
            """;

    static String version() {
        String v = HubMain.class.getPackage().getImplementationVersion();
        return v != null ? v : "dev";
    }
}
