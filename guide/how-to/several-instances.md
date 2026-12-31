# Run a command on several instances

A clustered application runs many copies of one JVM: the instances of an Azure App Service app, or the
pods of a Kubernetes deployment.
`--target` runs one `logctl` command on every one of them and shows one result per instance, so you
don't open a shell on each and type the command again.

`--target` uses the access you already have. `logctl` runs your own `az` or `kubectl`, with its
current subscription or context and your rights; it stores no credential, and nothing new runs on the
instances. Each
instance runs its own `logctl`, which finds the JVM in its container as it does on a single server. Nothing
new listens on the instances either: `logctl` attaches to the JVM from inside its container
([How it connects](../concepts/architecture.md)).

<div class="la-cast" data-cast="target"></div>

## What each instance needs

- **The agent**, as on a single server.
- **`logctl` on the instance**, at a known path (below, per platform); `--remote-logctl <path>` names
  another place. How it gets there is up to you; [Deploy with your tools](../deploy/index.md) has the
  steps for the usual ways. Like everywhere, `logctl` needs a JDK, not just a JRE.

## Azure App Service

Name the app as `appservice:<resource-group>/<app>`, or `appservice:<resource-group>/<app>/<slot>` for
a deployment slot. The subscription is `az`'s current one; switch it with `az account set`.

```sh
logctl status --target appservice:orders-rg/orders
```

--8<-- "guide/diagrams/target-app-service.md"

`logctl` lists the instances with `az webapp list-instances`. For each one, it opens a tunnel to the
instance's SSH server with `az webapp create-remote-connection`, runs `logctl` there over `ssh` as
`root`, and closes the tunnel. Each result is headed by the instance's id, which is how `az` names it.
`logctl status` and `logctl env` show the id next to the instance's host name, the `Host` in Log
Analytics.

What it needs:

- **Linux App Service**, with SSH: the built-in Java stack has it; a custom container needs
  [Microsoft's SSH setup](https://learn.microsoft.com/azure/app-service/configure-custom-container#enable-ssh).
  The built-in Java stack runs the application from `/home/site/wwwroot`, on a network share where the JVM
  ignores the usual attach request. `logctl` handles that itself, the first time it reaches each JVM. If
  `logctl` still can't attach, start the application with `-XX:+StartAttachListener`.
- **`az`, signed in**, with rights to the app.
- **OpenSSH 8.4 or later** on the machine you run `logctl` on. `logctl` gives `ssh` App Service's fixed
  SSH password through `SSH_ASKPASS`, never on a command line, and that needs 8.4; with an older one,
  `--target appservice:` stops before anything runs and says so. Windows 10's built-in OpenSSH is older:
  install a newer one.
- **`logctl` on each instance**, at `/home/logaperture/bin/logctl` or `/mnt/logaperture/bin/logctl`:
    - **Once per app:** unpack the release zip so that `bin/logctl` ends up at
      `/home/logaperture/bin/logctl`. `/home` is shared by every instance of the app and survives
      redeploys, which replace only `/home/site/wwwroot`. On a custom container, `/home` is shared only
      with `WEBSITES_ENABLE_APP_SERVICE_STORAGE=true`.
    - **Once for many apps:** an Azure Files share with the release unpacked into it, mounted into each
      app at `/mnt/logaperture`.
    - **In the application's own package or image**, at another path, named with `--remote-logctl`.

Each instance's tunnel goes through the app's SCM (Kudu) site. In an App Service Environment with an
internal load balancer, that site is reachable only from inside its virtual network: run `logctl` from
a machine there, or over a VPN that resolves the environment's DNS zone.

Opening the tunnel takes a few seconds for each instance, so a command takes longer than on one JVM.

## Kubernetes

Name the workload as `k8s:[<namespace>/]<kind>/<name>`. The kind is `deployment`, `statefulset` or
`daemonset`, or `deploy`, `sts`, `ds` for short. Without a namespace, `kubectl`'s current one is used.

```sh
logctl status --target k8s:shop/deploy/orders
```

```
=== orders-7568fbc66b-2dzr6 ===
Instance: orders-7568fbc66b-2dzr6 (Kubernetes pod)

Storm detection: disabled

No active overrides.

=== orders-7568fbc66b-gpntz ===
Instance: orders-7568fbc66b-gpntz (Kubernetes pod)

Storm detection: disabled

No active overrides.

=== orders-7568fbc66b-nxz9g ===
Instance: orders-7568fbc66b-nxz9g (Kubernetes pod)

Storm detection: disabled

No active overrides.

3 of 3 instances done.
```

--8<-- "guide/diagrams/target-kubernetes.md"

`logctl` asks `kubectl` for the workload's pods, runs `kubectl exec` into each one that is `Running`,
and prints each pod's output under its name, then a summary line. Each pod needs `logctl` on its
container's `PATH`: in the application's image (which keeps it at the agent's version), or in an
`emptyDir` volume that an init container fills from the release (both on
[Deploy to Kubernetes](../deploy/kubernetes.md)). You need the rights to
`kubectl exec` into the pods (`pods/exec`). A pod that isn't `Running` (still
starting, or shutting down) is skipped and named at the end. The command runs in the pod's default
container; `--container <name>` picks another.

To switch cluster or account, use `kubectl config use-context` as for any other `kubectl` command.
`--target` has no option of its own for it.

A workload that selects its pods with `matchExpressions` can't be followed yet. Name its pods with
`--instance` instead.

## Making a change

A command that changes something lists the instances and asks first:

```sh
logctl set logger org.acme.orders TRACE session --target k8s:shop/deploy/orders --instance orders-7568fbc66b-2dzr6,orders-7568fbc66b-gpntz
```

```
Instances of k8s:shop/deploy/orders:
  orders-7568fbc66b-2dzr6
  orders-7568fbc66b-gpntz
Run 'set logger org.acme.orders TRACE session' on 2 instances of orders? [y/N]
> y
=== orders-7568fbc66b-2dzr6 ===
org.acme.orders → TRACE   (SESSION — until the JVM stops)
handler console → AUTO, currently TRACE   (follows org.acme.orders)

=== orders-7568fbc66b-gpntz ===
org.acme.orders → TRACE   (SESSION — until the JVM stops)
handler console → AUTO, currently TRACE   (follows org.acme.orders)

2 of 2 instances done.
```

On a terminal, leave parts out of a command and `logctl` asks for them, as on one JVM. It lists the instances,
reads their loggers and handlers once, and lets you pick:

```
$ logctl --target k8s:shop/deploy/orders set logger Payments
Instances of k8s:shop/deploy/orders:
  orders-6485858574-cbxdx
  orders-6485858574-ftt76
  orders-6485858574-vq6j4
Reading from 3 instances…
1 logger matches '*.Payments': com.acme.orders.Payments (INFO, native on 2; DEBUG, override on 1)
Level? (i=INFO, d=DEBUG, t=TRACE, w=WARN, e=ERROR, o=OFF)
> d
How long? session, for <duration> (e.g. for 30m), or sticky [for 4h]
> 30m
Reason (optional)
> incident 4412

This is the command:
  logctl --target k8s:shop/deploy/orders set logger com.acme.orders.Payments DEBUG for 30m --reason "incident 4412"
console will follow it (AUTO) until the change ends.
Apply to 3 instances? [Y/n]
```

The list says where the instances differ, as here, and names an instance that doesn't answer. When only some
instances have the handler you pick, the command names those with `--instance`. `set logger` with a pattern
lists what it matches to pick from.

Each instance numbers its own rules, so `r3` on one can be `r5` on another. Without an id, `reset` and
`alter rule` list each rule once, with its ids, and the commands name the instances:

```
$ logctl --target k8s:shop/deploy/orders reset rule
…
Currently changed:
  Rules
    1  r3, r5  drop com.acme.orders.Payments --message-contains "card refused" --below ERROR --sample-full 5m  reverts in 1h 52m
         r3 on orders-6485858574-cbxdx, orders-6485858574-vq6j4; r5 on orders-6485858574-ftt76
Which? (e.g. 1,3 or 1-2 or all; Enter to cancel)
> 1

These are the commands:
  logctl --target k8s:shop/deploy/orders --instance orders-6485858574-cbxdx,orders-6485858574-vq6j4 reset rule r3
  logctl --target k8s:shop/deploy/orders --instance orders-6485858574-ftt76 reset rule r5
Apply to 3 instances? [Y/n]
```

`alter rule r3` without anything to change asks what to change, unless `r3` is a different rule on some
instance: then it says so and stops.

Without a terminal, or with `--json`, it needs `--yes` instead. With `--yes`, a pattern target takes
every match on every instance, as it does on one JVM.

The audit line on each instance names the user the JVM runs as, as it always does. On App Service
that is `root`, since the remote shell runs as `root`. So that it also says who made the change,
`--target` adds your own identity to the reason: the signed-in `az` account, or the Kubernetes user
from `kubectl auth whoami`. It is left out when the platform doesn't say. `alter rule` is the
exception: there `--reason` replaces the rule's own reason, so your identity is added only to a reason
you give, and the rule's reason is otherwise left as it was. After
`logctl set logger org.acme.orders DEBUG for 30m --reason "incident 4412" --target k8s:shop/deploy/orders --yes`,
each pod's audit line reads:

```
[logaperture-audit] 2026-12-05T04:37:33.289449476Z action=MUTATION principal=root source=jmx logger=org.acme.orders previous=INFO new=DEBUG reason=incident 4412 (via logctl --target, by kubernetes-admin) instance=orders-7568fbc66b-gpntz
```

A new pod doesn't get a change made before it started. To keep a change across restarts on each
instance, use `sticky`.

## Choosing instances

`--instance` keeps only the instances named, comma-separated, as the platform names them (the
App Service instance id, or the pod name):

```sh
logctl list loggers org.acme --target k8s:shop/deploy/orders --instance orders-7568fbc66b-gpntz
```

```
=== orders-7568fbc66b-gpntz ===
LOGGER           CONFIGURED  EFFECTIVE  OVERRIDE
org.acme.orders  —           DEBUG      FOR, reverts 05:07:33 (in 29m) — "incident 4412 (via logctl --target, by kubernetes-admin)"

1 of 1 instance done.
```

On App Service, the first characters of an id are enough when only one instance has them:

```sh
logctl status --target appservice:orders-rg/orders --instance 59ed24a7
```

A name that isn't one of the target's instances, or that fits several, is an error, and nothing runs.

## When some instances fail

Each instance succeeds or fails on its own. A failed one is shown with its message, and the others
carry on. The exit code says how it went:

| Code | Means |
|---|---|
| `0` | Every instance succeeded. |
| `8` | Some succeeded and some failed, or they failed in different ways. |
| `9` | The instances couldn't be listed, or none is running. Nothing ran. |
| *the instances' code* | Every instance failed the same way, for example `5` when `logctl` couldn't attach on any of them. |

Up to 8 instances run at once; `--parallel <n>` changes that. Each has 2 minutes to answer
(`--instance-timeout <duration>`). One that doesn't is stopped and shown as failed; a change on it may
or may not have been applied, so check it with `status --instance <name>`. Ctrl-C stops every instance
still running and prints what finished.

## Scripting

`--json` prints one document for all the instances, with each instance's own `--json` reply inside
it. See [JSON output](../reference/json-output.md#several-instances).

## What can't be used with --target

`attach` and `export vendor-defaults`. The recipe commands don't ask for missing parts here: give them in
full.
