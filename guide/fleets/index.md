# Manage a fleet

A service often runs as many identical instances: the instances of an App Service app, the pods of a
Kubernetes deployment, the VMs behind a load balancer. **LogAperture Hub** lets you change their
logging as one **fleet**: raise a level or add a rule once, and every instance takes it, including
instances that start later.

```sh
logctl --fleet orders set logger com.acme.orders.Payments DEBUG for 30m --reason "INC-4127 payment retries"
```

```
Fleet orders, revision 1 (saved).
  com.acme.orders.Payments → DEBUG (for 30m)
NODE      STATE    DETAIL
orders-1  applied
orders-2  applied
2 of 2 connected nodes applied it.
```

## How it works

- **The hub** is a small program you run on one Linux host, or in one Kubernetes pod. It keeps each
  fleet's settings on a disk and answers the instances. It is in the [release zip](../get-started/download.md)
  as `bin/logaperture-hub`.
- **A managed node** is an instance started with the agent's `--hub` option, or the Quarkus
  extension's `quarkus.logaperture.hub.url`. It connects out to the hub over HTTPS, joins the fleet
  named in the address, and takes the fleet's settings: at once when it starts, and whenever they
  change. It never listens on a port.
- **`logctl` on the hub's host** changes a fleet's settings and reads from its nodes: `logctl --fleet
  <name> …`. It reaches the hub as it reaches any JVM, so whoever may run commands as the hub's
  account may change every fleet.

Nothing connects to a node: it opens no port, and it sends nothing until the hub has proved, in the TLS
handshake, that it holds the private key matching the node's pins. On Kubernetes:

--8<-- "guide/diagrams/hub-kubernetes.md"

[How it connects](../concepts/architecture.md) has the same picture for App Service, and explains the
key check.

A managed node takes its logging settings from the hub only. `logctl` on the node's own host refuses
it, so nobody changes one instance behind the fleet's back.

If the hub can't be reached, nodes keep the settings they have until those expire or the JVM stops,
and connect again by themselves. The application never waits for the hub: it starts at its own
configured levels and takes the fleet's settings once connected.

## Hub or `--target`?

[`--target`](../how-to/several-instances.md) runs one `logctl` command on every instance through your
own `az` or `kubectl`, and needs nothing new on the instances. Use it when you change instances now
and then. Use a hub when instances come and go and should all carry the same settings, when you want
one record of who changed what across the fleet, or when you can't open a shell on the instances.

<div class="la-cast" data-cast="fleet-new-instance"></div>

## What can be managed

In 1.1.0: plain JVMs (`java.util.logging`, Logback, Log4j 2), standalone WildFly servers, and Quarkus in
JVM mode, with the agent or the Quarkus extension.

Logger levels, handler levels, the default handlers, `drop` and `trim` [rules](../concepts/rules.md) and
storm detection can be set for a fleet, `for` a while or `sticky`. `session` changes can't, and neither can
`reset --to-native` or recipes. No message text goes through the hub: `storms` on a fleet leaves it out.

## Try it on Azure

To see a hub at work before you set up your own, the repository has ready-made test environments for your
own Azure subscription: a hub and a sample shop on three load-balanced instances, on App Service or on AKS, with
their combined logs. One command sets one up, and one deletes it. See
[Getting started](https://github.com/ddeuchert/logaperture/blob/develop/examples/azure/GETTING-STARTED.md), which
also says what it costs.

## In this section

- [Set up a hub](set-up-a-hub.md) on a Linux host, or [on AKS](set-up-a-hub-on-aks.md).
- [Start managed instances](managed-instances.md).
- [Change and read a fleet](daily-use.md): the everyday commands.
- [Back up and restore](backup-and-restore.md) the hub's settings.
- [Repair a hub](repair.md) whose storage was damaged or lost.
- [Troubleshooting](troubleshooting.md): a node that doesn't appear, or doesn't follow.
