# Run a command on several instances

A clustered application runs many copies of one JVM: the pods of a Kubernetes deployment, for example.
`--target` runs one `logctl` command on every one of them and shows one result per instance, so you
don't open a shell on each and type the command again.

`--target` uses the access you already have. `logctl` runs your own `kubectl`, with its current
context and your rights; it stores no credential, and nothing new runs on the instances. Each
instance runs its own `logctl`, which finds the JVM in its container as it does on a single server.

## What each instance needs

- **The agent**, as on a single server.
- **`logctl` in the application's container**, at a known path. By default `--target` runs `logctl`
  from the container's `PATH`; `--remote-logctl <path>` names another place. How it gets there is up
  to you: in the application's image (which keeps it at the agent's version), or in an `emptyDir`
  volume that an init container fills from the release.
- **The rights to `kubectl exec`** into the pods (`pods/exec`).

## Kubernetes

Name the workload as `k8s:[<namespace>/]<kind>/<name>`. The kind is `deployment`, `statefulset` or
`daemonset`, or `deploy`, `sts`, `ds` for short. Without a namespace, `kubectl`'s current one is used.

```sh
logctl status --target k8s:shop/deploy/orders
```

`logctl` asks `kubectl` for the workload's pods, runs `kubectl exec` into each one that is `Running`,
and prints each pod's output under its name, then a summary line. A pod that isn't `Running` (still
starting, or shutting down) is skipped and named at the end. The command runs in the pod's default
container; `--container <name>` picks another.

To switch cluster or account, use `kubectl config use-context` as for any other `kubectl` command.
`--target` has no option of its own for it.

A workload that selects its pods with `matchExpressions` can't be followed yet. Name its pods with
`--instance` instead.

## Making a change

A command that changes something lists the instances and asks first:

```sh
logctl set logger org.acme DEBUG for 30m --reason "incident 4412" --target k8s:shop/deploy/orders
```

Without a terminal, or with `--json`, it needs `--yes` instead. With `--yes`, a pattern target takes
every match on every instance, as it does on one JVM.

The audit line on each instance names the user the JVM runs as, as it always does. So that it also
says who made the change, `--target` adds your Kubernetes user to the reason, for example
`reason=incident 4412 (via logctl --target, by ops@example.com)`. The user comes from
`kubectl auth whoami`, and is left out when your cluster doesn't say.

A new pod doesn't get a change made before it started. To keep a change across restarts on each
instance, use `sticky`.

## Choosing instances

`--instance` keeps only the instances named, comma-separated, as `kubectl get pods` names them:

```sh
logctl list loggers org.acme --target k8s:shop/deploy/orders --instance orders-7d9f6c5b8-4kq2n
```

A name that isn't one of the target's instances is an error, and nothing runs.

## When some instances fail

Each instance succeeds or fails on its own. A failed one is shown with its message, and the others
carry on. The exit code says how it went:

| Code | Means |
|---|---|
| `0` | Every instance succeeded. |
| `7` | Some succeeded and some failed, or they failed in different ways. |
| `8` | The instances couldn't be listed, or none is running. Nothing ran. |
| *the instances' code* | Every instance failed the same way, for example `5` when `logctl` couldn't attach on any of them. |

Up to 8 instances run at once; `--parallel <n>` changes that. Each has 2 minutes to answer
(`--instance-timeout <duration>`). One that doesn't is stopped and shown as failed; a change on it may
or may not have been applied, so check it with `status --instance <name>`. Ctrl-C stops every instance
still running and prints what finished.

## Scripting

`--json` prints one document for all the instances, with each instance's own `--json` reply inside
it. See [JSON output](../reference/json-output.md#several-instances).

## What can't be used with --target

`attach`, `export vendor-defaults`, and the guided forms of `list`, `set`, `reset`, `add rule` and
`alter rule`: give the command in full.
