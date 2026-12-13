# How to use the AKS environment

LogAperture Hub on Azure Kubernetes Service, managing a sample shop in three load-balanced pods, with their combined logs in
Azure Log Analytics. The hub is installed from the release's own manifests, as the guide's
[Set up a hub on AKS](https://logaperture.org/dev/fleets/set-up-a-hub-on-aks/) says.

New here? Follow [Getting started](../GETTING-STARTED.md) first: it has the prerequisites and a first test.

| To | Run |
|---|---|
| Set up | `./setup.sh` |
| Check the status, addresses and cost | `./status.sh` |
| Pause, and carry on later | `./pause.sh`, `./resume.sh` |
| Use `logctl` on the hub | `./logctl.sh` |
| Install another version | `./update.sh` |
| Delete everything | `./teardown.sh` |

## Set up

```sh
./setup.sh                  # installs the release named in ../settings.env
./setup.sh --from-source    # builds this checkout instead
```

It shows the cost and asks before it creates anything, then takes about 15 minutes. If it stops partway, run it again: it
carries on from the step that failed. Docker must be running, to build the two images.

It creates one resource group, with a cluster of two nodes, a container registry and a Log Analytics workspace, and Azure
adds a second group for the nodes. The names, the addresses and the keys are in `state/`. Keep that folder until the
teardown has finished, and never share it.

## Check the status

`./status.sh` shows whether the cluster is running, the shop's pods, how many are in the fleet, the address for Postman, the
`logctl` command, the link to the logs, and the rough cost so far.

## Pause and resume

```sh
./pause.sh     # stops the cluster's nodes: about 2 minutes
./resume.sh    # starts them, and waits for the pods to join again: about 5 minutes
```

While paused, the shop and the hub are both off. The hub keeps its fleets' settings on its disk. The disks, the registry
and the IP addresses still cost about $1 a day.

## Use logctl on the hub

There is no VM to SSH into: the hub is a pod, and `logctl` runs in it. `./logctl.sh` does that for you:

```sh
./logctl.sh list fleets
./logctl.sh --fleet shop status
./logctl.sh --fleet shop set logger org.logaperture.demo.Checkout DEBUG for 10m --reason "testing, <your name>"
./logctl.sh --fleet shop add rule trim com.example.shop.inventory.StockSync --throwable java.net.ConnectException for 10m
./logctl.sh --fleet shop list rules
./logctl.sh --fleet shop top
./logctl.sh --fleet shop reset loggers
./logctl.sh --fleet shop reset rules
```

- `./logctl.sh` alone opens a shell in the hub's pod: the closest thing to SSH.
- `./status.sh` shows the full `kubectl` command, to use from another terminal.
- The audit always names `logaperture-hub` as the operator here, so put your name in `--reason`.
- `./kubectl.sh` is `kubectl` for this cluster. Your own kubeconfig isn't changed.
- The hub's own log: `./kubectl.sh -n logaperture-hub logs logaperture-hub-0 -f`.

### More to try on Kubernetes

- **Replace the pods:** `./kubectl.sh -n shop rollout restart deployment/shop`. The new pods take the fleet's settings as
  they join. A change's results can show the old ones as disconnected for up to an hour.
- **Add pods:** `./kubectl.sh -n shop scale deployment/shop --replicas 5`. They join with the same settings.
- **Lose the hub:** `./kubectl.sh -n logaperture-hub delete pod logaperture-hub-0`. It comes back on its disk, and the shop
  keeps its settings meanwhile.

## Import and use the Postman collection

1. In the Postman desktop app, choose **Import** and pick `../shop.postman_collection.json`.
2. Open the collection's **Variables** and paste the address that `./status.sh` shows under **Postman** into `baseUrl`.
   Save. Do this again whenever you set up a new environment.
3. Send **Which instance am I on?** a few times. The instance's name changes.

| Folder | What it does |
|---|---|
| Log a line | Logs one line at a level you choose, through SLF4J, `java.util.logging` or Log4j's API, with or without an exception |
| Timer | Logs a line at every level, every 2 seconds |
| Shop demo | Runs a small shop that takes orders; a payment outage with long stack traces; a flood; a retry storm |

- Change the logger, level or message in a request's **Params** tab.
- Requests with `all=true` run on all three instances. The answer is a 200 with the pods that ran it.
- A status request shows one instance, so send it a few times.
- Stop the flood and the retry storm when you've finished, with **STOP EVERYTHING on all**. The timer has its own stop.

**If you get a 403, or no answer,** the request probably came from another IP address. Only the computer that ran
`setup.sh` is let in. Postman in a browser sends requests from Postman's servers, and a VPN changes your
address, sometimes for every connection: turn it off while you use the environment. When
your own address has changed, `./status.sh` says so, and `./resume.sh` lets the new one in.

Each pod places the same orders, because they come from a fixed seed. They aren't duplicated log lines.

## View the logs

**All instances together**, 1 to 3 minutes behind: open the link that `./status.sh` shows under **Logs**. Close the welcome
window, choose **Queries**, find the category **Shop**, and run one:

| Query | Shows |
|---|---|
| 0. shop_logs | What the others are built on |
| 1. Combined log | Every line, from every instance |
| 2. One instance | One instance's lines: put its name in the query |
| 3. Lines per minute | A chart, by level |
| 4. Noisiest loggers | Lines and size, by logger and instance |
| 5. DEBUG and TRACE | Whether a fleet change reached every instance |
| 6. What LogAperture said | Its own messages and audit lines |
| 7. Data taken in | Megabytes a day |
| 8. The hub | The hub's own log |
| 9. Kubernetes events | Restarts and failed probes |

To write your own, switch to **KQL mode** and start from `shop_logs`:

```
shop_logs | where TimeGenerated > ago(15m) and Logger startswith "com.example.shop" and LogLevel == "WARN"
```

A stack trace is part of its line's row: `logs-config.yaml` has Azure join them.

**As they are written:**

```sh
./kubectl.sh -n shop logs -l app.kubernetes.io/name=shop -f --prefix
```

At most 0.5 GB a day is taken in, so a forgotten flood can't cost much. Once that's used up, the rest of the day's lines
are missing from the combined log.

## Install another version

Set `LOGAPERTURE_VERSION` in `../settings.env` and run `./update.sh`, or run `./update.sh --from-source` after changing
code. The fleet's settings stay.

## Tear down

```sh
./teardown.sh
```

It asks, deletes the resource group with everything in it, the hub's disk and the logs included, and then the local keys.
It says the environment is gone only when Azure confirms it. Until then, assume that it still costs money, and run it again
if it failed or you stopped it.

## Good to know

- The shop's address is plain HTTP, not HTTPS.
