# Set up a hub on AKS

This page runs LogAperture Hub on Azure Kubernetes Service, from the example manifests in the release
zip's `examples/hub/`. The hub runs as a StatefulSet with one replica, in a namespace of its own, with
its storage on an Azure Disk that is kept when the claim is deleted. The [Linux page](set-up-a-hub.md)
explains what each setting means; this page says how it maps to Kubernetes.

Nothing connects to the application's pods: you reach the hub with `kubectl exec`, and the pods connect
out to it, checking its key before they send anything ([How it connects](../concepts/architecture.md)):

--8<-- "guide/diagrams/hub-kubernetes.md"

The examples are a starting point, written for kustomize (`kubectl apply -k`). How you deploy them,
whether by Helm, Terraform or your own pipeline, is up to you; the comments in each file say what the
hub needs from it.

## 1. Build the image

LogAperture publishes no image. Build one from the release zip and push it to your registry. From the
unpacked release folder:

```sh
docker build -f examples/hub/container/Dockerfile -t myregistry.azurecr.io/logaperture-hub:1.1.0 .
docker push myregistry.azurecr.io/logaperture-hub:1.1.0
```

The image is a JDK, not a JRE, because `logctl` runs in the same container. It runs as user `10001`,
starts the hub as the container's main process, and has `logctl` on its `PATH`. Set the image in
`examples/hub/aks/hub/statefulset.yaml`.

## 2. Make the key and the join token

Make the hub's key, its spare and the join token as on the Linux page ([steps 2 and
3](set-up-a-hub.md#2-make-the-hubs-key)), on a machine of your own. Then put them in a secret in the
hub's namespace:

```sh
kubectl apply -f examples/hub/aks/hub/namespace.yaml
kubectl -n logaperture-hub create secret generic logaperture-hub-keys \
    --from-file=hub.p12 --from-file=hub.p12.password --from-file=join-tokens
```

Keep the spare key out of the cluster, with your other secrets.

## 3. Apply the manifests

```sh
kubectl apply -k examples/hub/aks/hub
```

They create:

- **The namespace** `logaperture-hub`.
- **A StorageClass** for an Azure Disk with `reclaimPolicy: Retain`, so deleting the claim never
  deletes the fleets' settings. The StatefulSet claims 4 GiB as `ReadWriteOncePod`.
- **The config file** as a ConfigMap. The key, its password and the join tokens come from the secret.
  The `storage` setting names a folder on the disk, not the disk's mount point.
- **The StatefulSet**, one replica: a second hub can't use the same storage. The liveness probe is
  `/live` and the readiness probe `/ready`, both HTTPS on the hub's own port. A hub in maintenance is
  live but not ready: Kubernetes keeps it running, so you can repair it, and sends it no instances.
  Its `podManagementPolicy` is `Parallel`, so an update replaces the pod even while it isn't ready.
  The hub's heap is set on its command, not in `JAVA_OPTS`, so that `logctl` runs through
  `kubectl exec` aren't sized like the hub; the memory limit leaves room for one.
- **A Service** with an internal Azure load balancer, for instances elsewhere in the virtual network,
  such as an App Service Environment. Instances in the cluster use
  `logaperture-hub.logaperture-hub.svc:8443`.
- **A Role** that lets its members exec into the hub's pod. Bind your operators' group to it: running
  `logctl` in the pod is how every fleet change and every repair is made.

The pod starts, and stays not ready:

```sh
kubectl -n logaperture-hub get pod
```

```
NAME                READY   STATUS    RESTARTS   AGE
logaperture-hub-0   0/1     Running   0          31s
```

## 4. Set up its storage, once

Every `logctl` command on the hub runs in its pod. Use `kubectl exec -it` when the command asks a
question:

```sh
kubectl -n logaperture-hub exec logaperture-hub-0 -- logctl hub status
```

```
Hub prod-hub 1.1.0-alpha.2-SNAPSHOT: maintenance, not answering nodes
Started 2026-12-08 06:13, listening on 0.0.0.0:8443
Key pin: sha256/xVFcY0us4XP4N0QHK+u5qjebAEsh8dqBgO+iPmTTLQM=
Storage: /var/lib/logaperture-hub/disk/state

Why it isn't serving:
  The storage folder /var/lib/logaperture-hub/disk/state is missing.
    Check that the hub's disk is mounted. The hub answers nodes again by itself
    once the folder is back; it never creates it.

No fleets yet.
```

The hub never creates its storage folder, so that an empty disk is never taken for its state. Create
it once, then set it up and let the hub serve:

```sh
kubectl -n logaperture-hub exec logaperture-hub-0 -- mkdir /var/lib/logaperture-hub/disk/state
kubectl -n logaperture-hub exec -it logaperture-hub-0 -- logctl hub setup
kubectl -n logaperture-hub exec logaperture-hub-0 -- logctl hub serve
```

`setup` shows the disk and asks, as on the Linux page. Then:

```
Hub prod-hub is serving 0 fleets.
```

The pod becomes ready, and the Service sends it the instances. A pod that restarts on its storage
serves at once.

## 5. Start managed instances

`examples/hub/aks/example-node/` is a Deployment for a service of your own, `orders`, in its own
namespace. The application's image carries the agent jar, and the container's command starts the
application with the agent and the hub's address, its two pins and the join token's file, from a
secret in the application's namespace. Put the agent on the application's own command, not in
`JAVA_TOOL_OPTIONS`: every JVM started in the container reads that, so another Java program that logs
would join the fleet too, as an extra instance with the pod's name
([Give the agent to the application only](managed-instances.md#give-the-agent-to-the-application-only)).

```sh
kubectl create namespace orders
kubectl -n orders create secret generic logaperture-join --from-file=join-token=join-tokens
kubectl apply -k examples/hub/aks/example-node
```

Each pod joins under its own name:

```
[logaperture] LogAperture 1.1.0-alpha.2-SNAPSHOT active (JVM): managed by hub logaperture-hub.logaperture-hub.svc:8443, fleet orders
[logaperture] connected to fleet orders on hub prod-hub at logaperture-hub.logaperture-hub.svc:8443
```

See [Start managed instances](managed-instances.md) for the settings, and for the Quarkus extension.

## Change a fleet

Through `kubectl exec`, `logctl` runs as the container's account, so every change's audit records
name `logaperture-hub` as the operator. Put your own name in `--reason`:

```sh
kubectl -n logaperture-hub exec logaperture-hub-0 -- \
    logctl --fleet orders set logger com.acme.orders.Payments DEBUG for 10m --reason "INC-7, dana"
```

```
Fleet orders, revision 8 (saved).
  com.acme.orders.Payments → DEBUG (for 10m)
NODE                    STATE    DETAIL
orders-998589ccd-24stn  applied
orders-998589ccd-lb5l8  applied
2 of 2 connected nodes applied it.
```

Kubernetes keeps its own record of who ran `kubectl exec`, in the cluster's audit log.

## Back up and restore

`backup` writes inside the pod; copy the file out with `kubectl cp`, and keep it outside the cluster:

```sh
kubectl -n logaperture-hub exec logaperture-hub-0 -- logctl hub backup --out /tmp/hub-2026-12-08.json
kubectl -n logaperture-hub cp logaperture-hub-0:/tmp/hub-2026-12-08.json hub-2026-12-08.json
```

To restore, copy it back in first:

```sh
kubectl -n logaperture-hub cp hub-2026-12-08.json logaperture-hub-0:/tmp/hub-2026-12-08.json
kubectl -n logaperture-hub exec -it logaperture-hub-0 -- \
    logctl hub restore /tmp/hub-2026-12-08.json --reason "back to before, dana"
```

```
Fleet orders:
  + level DEBUG on com.acme.orders.Payments (for 9m 33s)

Restore this backup? [y/N]
> y

Fleet orders saved as revision 12; its connected nodes take it now.
Done.
```

`/tmp` is the pod's own: it survives a restart of the hub's container, and is lost when the pod is
deleted or replaced, as on an upgrade. See [Back up and
restore](backup-and-restore.md) and [Repair a hub](repair.md): every repair works the same way through
`kubectl exec`.

To restore a snapshot of the hub's Azure Disk instead, note that AKS installs the snapshot API but no
`VolumeSnapshotClass`: create one for the `disk.csi.azure.com` driver first. Restore the snapshot as a
new claim under the StatefulSet's claim name, `storage-logaperture-hub-0`, with the hub scaled to 0, and
add `--maintenance` to the hub's command, so it waits for you to check the state before it answers
instances ([Repair a hub](repair.md)). Then `restore` a newer backup if you have one, and `serve`.

## Change the join token

The hub reads its secret's files again every few seconds, so a new token needs no restart. Kubernetes
updates a mounted secret within a minute or two, and not at the same moment in every pod, so go one
step at a time:

1. Add the new token to the hub's secret, as a second line of `join-tokens`.
2. Wait until the hub's pod shows both lines:
   `kubectl -n logaperture-hub exec logaperture-hub-0 -- cat /etc/logaperture-hub/secrets/join-tokens`.
3. Put the new token in each application's `logaperture-join` secret, and wait for the pods to show it.
4. Remove the old token from the hub's secret.

An instance that shows the new token before the hub has it is refused, and joins again by itself
once the hub has it.

## Upgrade the hub

Build the new release's image, set it in the StatefulSet and apply. The pod is replaced, even when the
hub is in maintenance; while it restarts, instances keep their settings and connect again by
themselves. Take a backup first.

## If the hub's node is lost

A node that stops answering the cluster goes `NotReady`, and the Service stops sending instances to
the hub on it. Instances keep their settings and try again. The hub's pod is not replaced by itself:
Kubernetes can't tell a node that has stopped from one it can't reach, and the disk is still attached
to the old node.

Usually, wait. AKS's node auto-repair restarts a node that stays `NotReady`, about five minutes
later. When it was tried, a new hub was serving on the same node and disk about 10 minutes after the
node was lost, with no one stepping in.

If you can't wait, and only once you are sure the node is off, deallocate its virtual machine, then
mark the node out of service:

```sh
kubectl taint node <node> node.kubernetes.io/out-of-service=nodeshutdown:NoExecute
```

Kubernetes then deletes the old pod and moves the disk: when it was tried, the new hub was serving on
another node within 30 s of the taint. Never force-delete the hub's pod while its node may still be
running: two hubs could then answer instances at once. Take the taint off once the node is back.

## When the pod keeps restarting

Kubernetes restarts the hub whenever it exits. Exit 3 means it stopped to be restarted, and the
restart is what it needs. Exit 2 means it must not run as it is: a mistake in `hub.conf`, a keystore
it can't read, or its storage in use by another hub or on a network file system. The pod then shows
`CrashLoopBackOff`, and restarting won't help. The last run's log says why:

```sh
kubectl -n logaperture-hub get pod logaperture-hub-0 \
    -o jsonpath='{.status.containerStatuses[0].lastState.terminated.exitCode}'
kubectl -n logaperture-hub logs logaperture-hub-0 --previous
```

Fix the config or the secret, and apply; the next restart picks it up.
