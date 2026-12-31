# How to use the App Service environment

LogAperture Hub on a Linux VM, managing a sample shop on three load-balanced Azure App Service instances, with their
combined logs in Azure Log Analytics.

New here? Follow [Getting started](../GETTING-STARTED.md) first: it has the prerequisites and a first test.

| To | Run |
|---|---|
| Set up | `./setup.sh` |
| Check the status, addresses and cost | `./status.sh` |
| Pause, and carry on later | `./pause.sh`, `./resume.sh` |
| Use `logctl` on the hub | `./ssh.sh` |
| Install another version | `./update.sh` |
| Delete everything | `./teardown.sh` |

## Set up

```sh
./setup.sh                  # installs the release named in ../settings.env
./setup.sh --from-source    # builds this checkout instead
```

It shows the cost and asks before it creates anything, then takes about 15 minutes. If it stops partway, run it again: it
carries on from the step that failed. Azure sometimes refuses to create an App Service plan for a few hours, when a
subscription has created several. Nothing else costs money at that point, so you can try again later.

It creates one resource group, with a VM, a network, an App Service plan with three instances and one app, and a Log
Analytics workspace. Its name, the addresses and the keys are in `state/`. Keep that folder until the teardown has
finished, and never share it.

## Check the status

`./status.sh` shows whether the hub's VM is running, how many instances are in the fleet, the address for Postman, the SSH
details, the link to the logs, and the rough cost so far.

## Pause and resume

```sh
./pause.sh     # stops the hub's VM
./resume.sh    # starts it, and waits for the instances to connect again: about 2 minutes
```

While paused, the shop keeps running and logging with the settings it has, but you can't change them. App Service itself
can't be paused, so it still costs about $1.50 a day. Don't shut the VM down from inside it: that doesn't stop its cost.

## Use logctl on the hub

`./ssh.sh` connects to the hub's VM. For another SSH client, `./status.sh` shows the host, port, user, key file and the
full `ssh` command. On the VM, run `logctl` as the hub's account:

```sh
sudo -u logaperture-hub logctl list fleets
sudo -u logaperture-hub logctl --fleet shop status
sudo -u logaperture-hub logctl --fleet shop set logger org.logaperture.demo.Checkout DEBUG for 10m --reason "testing"
sudo -u logaperture-hub logctl --fleet shop add rule trim com.example.shop.inventory.StockSync --throwable java.net.ConnectException for 10m
sudo -u logaperture-hub logctl --fleet shop list rules
sudo -u logaperture-hub logctl --fleet shop top
sudo -u logaperture-hub logctl --fleet shop reset loggers
sudo -u logaperture-hub logctl --fleet shop reset rules
```

- To run one command without logging in: `./ssh.sh sudo -u logaperture-hub logctl --fleet shop status`.
- An instance's name is its host name, such as `lw0sdlwk00044I`: the same on the hub, in the shop's answers and logs, and in
  Log Analytics' `Host` column. `status` also shows the long instance id that `az` takes.
- The hub's own log: `sudo journalctl -u logaperture-hub -f`.
- For about 90 seconds after the app restarts, `list fleets` also counts the instances that were replaced: App Service
  doesn't let them say goodbye. A change's results can show them as disconnected for up to an hour.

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
- Requests with `all=true` run on all three instances. The answer is a 202: each instance runs it within a few
  seconds.
- A status request shows one instance, so send it a few times.
- Stop the flood and the retry storm when you've finished, with **STOP EVERYTHING on all**. The timer has its own stop.

**If you get a 403, or no answer,** the request probably came from another IP address. Only the computer that ran
`setup.sh` is let in. Postman in a browser sends requests from Postman's servers, and a VPN changes your
address, sometimes for every connection: turn it off while you use the environment. When
your own address has changed, `./status.sh` says so, and `./resume.sh` lets the new one in.

Each instance places the same orders, because they come from a fixed seed. They aren't duplicated log lines.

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
| 8. Requests per instance | How the load balancer spread the requests |

To write your own, switch to **KQL mode** and start from `shop_logs`:

```
shop_logs | where TimeGenerated > ago(15m) and Logger startswith "com.example.shop" and LogLevel == "WARN"
```

Each line of a stack trace is a row of its own, and Azure labels every row "Informational". `shop_logs` reads the real
level, logger and instance from the line.

**As they are written:**

```sh
. state/env; az webapp log tail -g "$RG" -n "$APP"
```

Or open **Log stream** on the app in the Azure portal.

Just after setup, Azure can take a few minutes to start collecting. Lines logged before that never arrive.

At most 0.5 GB a day is taken in, so a forgotten flood can't cost much. Once that's used up, the rest of the day's lines
are missing from the combined log.

## Install another version

Set `LOGAPERTURE_VERSION` in `../settings.env` and run `./update.sh`, or run `./update.sh --from-source` after changing
code. The fleet's settings stay.

## Tear down

```sh
./teardown.sh
```

It asks, deletes the resource group with everything in it, the logs included, and then the local keys. It says the
environment is gone only when Azure confirms it. Until then, assume that it still costs money, and run it again if it
failed or you stopped it.
