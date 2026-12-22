# Deploy to Kubernetes

Two ways to give a Kubernetes workload LogAperture:

- **In the application's image.** The agent and `logctl` are built in, at one version, and the pods
  need nothing else. Use this one if you build the image.
- **From an init container**, when you can't change the image. A small image of LogAperture's own
  copies it into a volume the application's container mounts.

Either way, the agent goes on the application's command, and `logctl --target` then reaches every pod
of the workload ([Run a command on several instances](../how-to/several-instances.md#kubernetes)). The
files are in [`examples/deploy/kubernetes/`](https://github.com/ddeuchert/logaperture/tree/develop/examples/deploy/kubernetes).

## In the application's image

### 1. Add LogAperture to the image

Add a stage that downloads the release and checks it, and copy what it keeps into the application's
image. In your own Dockerfile, the stage goes before the application's `FROM`:

```dockerfile
--8<-- "examples/deploy/kubernetes/in-image/Dockerfile:stage"
```

and these lines after it, below the application's own `FROM` line:

```dockerfile
--8<-- "examples/deploy/kubernetes/in-image/Dockerfile:app"
```

Or build the example Dockerfile on top of an image you already have:

```sh
docker build -f examples/deploy/kubernetes/in-image/Dockerfile \
    --build-arg APP_IMAGE=example.azurecr.io/orders:1.0.0 \
    --build-arg LOGAPERTURE_VERSION={{ logaperture.version }} --build-arg LOGAPERTURE_SHA256=<sha256> \
    -t example.azurecr.io/orders:1.0.0-logaperture examples/deploy/kubernetes/in-image
```

`LOGAPERTURE_SHA256` is the zip's SHA-256 ([Getting the release](index.md#getting-the-release-in-a-script)).
A wrong one stops the build at `sha256sum -c`. To download from a mirror of Maven Central, or from
GitHub, give the whole address as `LOGAPERTURE_URL`.

The application's image needs a JDK, not just a JRE, for `logctl`.

### 2. Put the agent on the command

```yaml
--8<-- "examples/deploy/kubernetes/in-image/deployment.yaml:body"
```

For a [managed instance](../fleets/managed-instances.md), the agent argument also takes the hub's
address, pins and join token.

### 3. Check it

```sh
logctl status --target k8s:orders/deploy/orders
```

```
=== orders-797699c4c-bfk4h ===
Instance: orders-797699c4c-bfk4h (Kubernetes pod)

Storm detection: disabled

No active overrides.

=== orders-797699c4c-m876w ===
Instance: orders-797699c4c-m876w (Kubernetes pod)

Storm detection: disabled

No active overrides.

2 of 2 instances done.
```

### Upgrading

Build the image again with the new `LOGAPERTURE_VERSION` and its SHA-256, and roll it out as you would
any change to the application.

## From an init container

### 1. Build an image of LogAperture

The init container's image holds only LogAperture, on BusyBox, and copies it into the volume it is
given. Build it once for each LogAperture version and push it to your registry:

```sh
docker build -f examples/deploy/kubernetes/init-container/Dockerfile \
    --build-arg LOGAPERTURE_VERSION={{ logaperture.version }} --build-arg LOGAPERTURE_SHA256=<sha256> \
    -t example.azurecr.io/logaperture:{{ logaperture.version }} examples/deploy/kubernetes/init-container
docker push example.azurecr.io/logaperture:{{ logaperture.version }}
```

The pods then need no access to Maven Central or GitHub when they start.

### 2. Add it to the workload

A patch adds the init container, an `emptyDir` it fills, and that volume at `/opt/logaperture` in the
application's container:

```yaml
--8<-- "examples/deploy/kubernetes/init-container/logaperture.yaml:body"
```

The annotation sends `kubectl exec`, and so `--target`, to the application's container rather than
asking which one is meant.

The agent still goes on the application's command. With Kustomize, a second patch puts it first in the
container's arguments:

```yaml
--8<-- "examples/deploy/kubernetes/init-container/kustomization.yaml:body"
```

Its path names the first container: change `containers/0` if the application's container isn't the
first, and `args/0` if options must come before `-javaagent`. If the manifest has no `command`, because
the image's entrypoint starts Java, write that command into the manifest with the agent added
(`docker image inspect` shows it). `JAVA_TOOL_OPTIONS` also works, but every JVM in the container then
loads the agent, a `kubectl exec` shell's included; for a managed instance, see
[why not](../fleets/managed-instances.md#give-the-agent-to-the-application-only).

The application's container needs a JDK, not just a JRE, for `logctl`.

### 3. Check it

`logctl` isn't on the container's `PATH`, so name it:

```sh
logctl status --target k8s:orders/deploy/orders --remote-logctl /opt/logaperture/bin/logctl
```

```
=== orders-649b8d5979-jgpd7 ===
Instance: orders-649b8d5979-jgpd7 (Kubernetes pod)

Storm detection: disabled

No active overrides.

=== orders-649b8d5979-zpjtd ===
Instance: orders-649b8d5979-zpjtd (Kubernetes pod)

Storm detection: disabled

No active overrides.

2 of 2 instances done.
```

Without `--remote-logctl`, each pod fails with `logctl isn't on the container's PATH`.

### Upgrading

Build and push the image of the new version, change the init container's image, and roll the workload
out. Each new pod copies the new version when it starts; the agent and `logctl` in a running pod stay
as they were until it is replaced.
