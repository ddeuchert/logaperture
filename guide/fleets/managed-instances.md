# Start managed instances

An instance becomes a **managed node** of a fleet when it starts with the hub's address, the hub's key
pins and the join token. It joins the fleet named in the address; the first instance to join a fleet
creates it.

## With the agent

Add the hub's settings to the agent's argument. [Deploy with your tools](../deploy/index.md) shows
where the agent goes in an image or a Kubernetes workload.

```sh
java '-javaagent:/opt/logaperture/lib/logaperture-agent.jar=--hub=https://10.1.0.4:8443/?fleet=orders,--hub-pin=sha256/ZGQGxOfEJYQX9tmBXPnjLZWihRy17XIHgiDORq4h69I=,--hub-pin=sha256/<spare>,--hub-token-file=/run/secrets/logaperture-join' \
    -Dlogaperture.instanceId=orders-1 -jar orders.jar
```

- `--hub=https://<host>[:<port>]/?fleet=<name>`: the hub, and the fleet to join. Every instance of
  one service names the same fleet.
- `--hub-pin=sha256/<base64>`: the hub's key, as `logctl hub status` shows it on the hub's host, and
  again for the [spare key](set-up-a-hub.md#2-make-the-hubs-key).
- `--hub-token-file=<file>`: the file holding the join token, read at each connection. Where the
  platform hands secrets over as environment variables, as Azure App Service does, use
  `--hub-token-env=<VARIABLE>` instead. The token is never an agent argument or a system property.

All the options are on [Agent options](../reference/agent-options.md).

The instance says on standard error that it is managed, and when it connects:

```
[logaperture] LogAperture 1.1.0-alpha.2-SNAPSHOT active (JVM): managed by hub 10.1.0.4:8443, fleet orders
[logaperture] connected to fleet orders on hub prod-hub at 10.1.0.4:8443
```

On the hub, `logctl list fleets` shows it:

```
FLEET   REVISION  SETTINGS  NODES  STATE
orders  0         0         2      available
```

## With the Quarkus extension

The same settings, in `application.properties` or as environment variables:

```properties
quarkus.logaperture.hub.url=https://10.1.0.4:8443/?fleet=orders
quarkus.logaperture.hub.pins=sha256/ZGQGxOfEJYQX9tmBXPnjLZWihRy17XIHgiDORq4h69I=,sha256/<spare>
quarkus.logaperture.hub.token-file=/run/secrets/logaperture-join
```

In dev and test mode the application doesn't join the hub unless
`quarkus.logaperture.hub.dev-and-test=true`, so a developer's machine never joins a real fleet. See
[Quarkus extension configuration](../reference/quarkus-extension-config.md).

## On WildFly

Put the hub's settings on the agent's line in `$JBOSS_HOME/bin/standalone.conf`, where
[the agent is installed](../get-started/install-wildfly.md):

```sh
JAVA_OPTS="$JAVA_OPTS -javaagent:/opt/logaperture/lib/logaperture-agent.jar=--hub=https://10.1.0.4:8443/?fleet=orders,--hub-pin=sha256/ZGQGxOfEJYQX9tmBXPnjLZWihRy17XIHgiDORq4h69I=,--hub-pin=sha256/<spare>,--hub-token-file=/run/secrets/logaperture-join"
```

The server says it is managed when it starts:

```
[logaperture] LogAperture 1.1.0-alpha.2-SNAPSHOT active (WildFly): managed by hub 10.1.0.4:8443, fleet orders
[logaperture] connected to fleet orders on hub prod-hub at 10.1.0.4:8443
```

Only standalone servers can be managed, as only they run the agent.

A fleet's levels and rules reach the server's own logging and each deployment that brings its own
logging framework, as `logctl` changes do on one server. A fleet `set logger` makes the console
handler follow, so the lines show on the console as well as in `server.log`.

The fleet's settings stay when the server's logging is changed under them, as on one server:

- **A management change** (`jboss-cli.sh`, the management console) to a logger the fleet sets is put
  back within the [sweep interval](../reference/agent-options.md). The audit line names the fleet setting
  it restored:

```
[logaperture-audit] 2026-12-10T02:45:01.905584167Z action=MUTATION principal=jboss source=verification-sweep logger=com.acme previous=WARN new=DEBUG reason=incident 42 fleet=Orders revision=1 request=c6a2b941-1bf3-423e-84b6-6ea9d43d5395 operator=dana
```

- **`:reload`** keeps the JVM, so the server stays in its fleet. Deployments come back with the fleet's
  settings, with `source=resume` and the same fleet fields in the audit.
- **`:shutdown`** says goodbye to the hub; on the next start the server takes the fleet's settings again.

## Name each instance

Each instance shows under a name: the App Service instance id, the Kubernetes pod name, or
`-Dlogaperture.instanceId` when you set it; on WildFly, then `jboss.node.name`; otherwise the host's
name. Instances that share a host need `-Dlogaperture.instanceId` to be told apart, or, on WildFly,
their own `-Djboss.node.name`.

## Give the agent to the application only

Put the agent and its hub settings on the application's own start command: the container's
`command` and `args` on Kubernetes, or the startup command or the `JAVA_OPTS` app setting on App
Service. Don't put them in `JAVA_TOOL_OPTIONS`. Every JVM started where that variable is set reads it,
including a shell opened with `kubectl exec` or App Service's SSH console, and each of those JVMs then
loads the agent with your hub settings:

```
Picked up JAVA_TOOL_OPTIONS: -javaagent:/opt/logaperture/lib/logaperture-agent.jar=--hub=https://…
```

A tool that never starts logging, such as `jcmd`, `java -version` or `logctl`, doesn't join the fleet.
Another Java program that does log joins as a second instance with the same name, until it exits.
Reads, and a change's results, then label each instance with its id, and `--node` asks which one you mean:

```
Several nodes of fleet orders are named pod-a. Give one's id with --node: 31871b59ec0e2f5a64d9733d3f5f6ec7, 8232df6cd6f6b4421e75e67d43f7c539.
```

## What changes on a managed node

- **Its logging settings come from the hub only.** `logctl` on the instance's own host refuses it
  (exit 6) and says where it is managed:

```
Every LogAperture JVM found is managed by LogAperture Hub, so logctl can't change them directly:
PID 1717533: fleet orders on hub 10.1.0.4:8443
PID 1717535: fleet orders on hub 10.1.0.4:8443
Change a fleet's logging on its hub's host with logctl --fleet.
```

- **It keeps no state file.** A restarted instance starts at its configured levels, then takes the
  fleet's settings, `sticky` ones included, as soon as it connects.
- **It says goodbye when it stops**, so the hub knows at once that it has gone. That needs the JVM to
  get the stop signal. On App Service's built-in Java stack it doesn't: App Service runs the application
  under its own start script, which passes no signal on. There, a restarted or redeployed instance is
  dropped about 90 s after it stops. Until the hub forgets it, an hour after it left, a change's results
  list it as disconnected, next to its replacement, with its id.
- **It connects out; it never listens.** If the hub can't be reached, it keeps the settings it has
  until they expire, retries, and says so once on standard error. The application never waits for
  the hub.
- **Its changes are audited as from the hub**, with `source=hub`, the fleet, the revision, and the
  operator who made the change on the hub's host ([Audit log](../reference/audit-log.md)).

A mistake in the hub settings doesn't make the instance fall back to an ordinary, unmanaged one: it
stays managed, runs and logs as usual, and says what is wrong once. See
[Troubleshooting](troubleshooting.md).
