# How it connects

This page shows how LogAperture's parts reach each other, on one server, on Kubernetes and on Azure App
Service, with and without a hub. It is the picture to keep in mind when you review LogAperture for
security: [Security](security.md) says who may do what, and this page shows the paths.

## Nothing can reach an instance over the network

LogAperture opens no port on an instance: no JMX connector, no HTTP endpoint, nothing that listens. An
instance with LogAperture can be reached over the network exactly as it could be without it.

Every change starts with a **JVM attach**, the mechanism `jcmd` and debuggers use. An attach works only
on the same host, or in the same container, as the JVM, and only for an account the operating system
lets attach to it:

- **One JVM, or `--target`:** `logctl` attaches to the application's JVM. `--target` only gets `logctl`
  onto each instance, through the platform's own access: `kubectl exec`, or App Service's SSH. That
  access exists without LogAperture, and the platform's sign-in and roles decide who has it. Whoever can
  exec into a pod, or SSH to an instance, can already attach a debugger to its JVM; LogAperture adds
  nothing to that.
- **A fleet:** `logctl` attaches to the hub's JVM, on the hub's host. The hub never connects to an
  instance. Each instance connects out to the hub and takes the fleet's settings over that connection,
  after checking that it is talking to the real hub ([below](#how-an-instance-knows-it-is-the-real-hub)).

The hub is the one LogAperture component that listens: on its HTTPS port, for instances to connect to.
Keep that port reachable from the instances only. The hub's own control, like an instance's, is
attach-only.

In the diagrams, a thick arrow is the attach. No arrow points into an instance.

## One JVM

--8<-- "guide/diagrams/one-jvm.md"

`logctl` runs on the JVM's host, as the JVM's user (or, on Windows, as an Administrator for a service;
see [Security](security.md#who-can-use-logctl)).

## `--target` on Kubernetes

--8<-- "guide/diagrams/target-kubernetes.md"

`logctl` runs `kubectl exec` into each pod, which runs the `logctl` in the container. That `logctl`
attaches, prints its answer and exits. Only someone allowed to exec into the pods can do this. See
[Run a command on several instances](../how-to/several-instances.md#kubernetes).

## `--target` on App Service

--8<-- "guide/diagrams/target-app-service.md"

`az` opens a tunnel, through the app's SCM (Kudu) site, to the instance's own SSH server; `ssh` runs the
`logctl` on the instance through it. Every hop before the attach is App Service's, governed by your Azure
sign-in. See [Run a command on several instances](../how-to/several-instances.md#azure-app-service).

## A hub with Kubernetes pods

--8<-- "guide/diagrams/hub-kubernetes.md"

To change a fleet, you exec into the hub's pod and run `logctl --fleet` there. The application pods
connect out to the hub's Service; nothing connects to them. If the application has a public Service, it
is the application's own: LogAperture adds nothing to it. See [Set up a hub on AKS](../fleets/set-up-a-hub-on-aks.md).

## A hub with App Service instances

--8<-- "guide/diagrams/hub-app-service.md"

To change a fleet, you SSH to the hub's host and run `logctl --fleet` as the hub's account. The app's
instances reach the hub through the app's virtual network integration. On the hub's host, let in SSH
from where you work and the hub's port from the app's subnet, and nothing else. See [Set up a
hub](../fleets/set-up-a-hub.md).

## How an instance knows it is the real hub

An instance is told the hub's address and its **pins**: the SHA-256 of the hub's public key, and of a
spare key. The private key exists only on the hub. Each time an instance connects:

--8<-- "guide/diagrams/hub-key-check.md"

1. **The hub proves it holds the key.** In the TLS handshake, the hub signs with its private key, and the
   instance checks the signature against the public key the hub presents. Only the holder of the private
   key can make that signature.
2. **The instance checks the key is the pinned one.** It hashes that public key and compares the result
   with its pins. If it isn't one of them, the handshake fails.
3. **Only then does the instance send anything:** its join token, then its requests. A server with
   another key, at the hub's address or anywhere else, gets nothing, not even the token.

The pin replaces a certificate authority, the host name and the certificate's dates, so a hub can use a
self-signed key on a private address, and a certificate that expires can't take the fleet down. The
spare key, pinned from the start, lets you replace a lost or exposed key without touching the instances.

The check runs one way. The hub trusts an instance because it has the join token, which lets it into a
fleet but can't change a setting: changes come only from the hub. See [Security](security.md#a-hub) and
[Set up a hub](../fleets/set-up-a-hub.md#2-make-the-hubs-key).
