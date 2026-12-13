# Test environments on Azure

Status: signed off 2026-12-13, decisions T1 to T9 below, every recommendation taken. Release `1.1.0`.

Parent specs: [`hub.md`](hub.md) (what a hub's host needs), [`user-documentation.md`](user-documentation.md) (the guide).
Tracking issue: [#484](https://github.com/ddeuchert/logaperture/issues/484).

## Functional summary

After this feature, the user will be able to:

- Create a working LogAperture Hub with a sample application on three load-balanced instances, in their own Azure
  subscription, with one command: `./setup.sh`. There are two to choose from: App Service, and AKS.
- See the rough cost before anything is created, and at any time with `./status.sh`.
- Change the logging of all three instances with `logctl --fleet shop …`, and see the effect in one combined log.
- Make the application log on demand from a Postman collection: any level, stack traces, a flood, a retry storm.
- Stop most of the cost with `./pause.sh`, carry on with `./resume.sh`, and delete everything with `./teardown.sh`.

Guide pages this changes: `fleets/index.md` (a link: try it on Azure first), and the changelog.

## Scope

Two environments, each in one Azure resource group (AKS adds a second one for its nodes):

| | App Service | AKS |
|---|---|---|
| Hub | On a Linux VM, as [Set up a hub](../../guide/fleets/set-up-a-hub.md) says | A pod, from the release's `examples/hub/aks/hub` |
| `logctl` | On the VM, over SSH | In the hub's pod, through `kubectl exec` |
| Sample shop | Three instances of one app, with the agent | Three pods, with the agent |
| Combined logs | A Log Analytics workspace | A Log Analytics workspace, through Container Insights |
| Rough list price, running | $4 a day | $6 a day |
| Rough list price, paused | $1.50 a day | $1 a day |

Not part of this feature:

- A production setup. The guide's Fleets pages are that; these environments follow them, and say where they don't.
- How-to pages for Terraform and other deployment tools ([#442](https://github.com/ddeuchert/logaperture/issues/442)).
- The Quarkus extension, WildFly, an App Service Environment, and other clouds.
- The maintainer's own checks of the hub on Azure (disk failures, node loss). They stay out of the repository.

## The steps a user follows

Once:

1. Clone the repository, sign in with `az login`, and copy `settings.example.env` to `settings.env`, changing the region
   if needed.
2. In `examples/azure/app-service` or `examples/azure/aks`, run `./setup.sh`. It checks the tools, shows what it will
   create and the rough cost, asks, and then does everything: about 15 minutes. It ends with what `./status.sh` prints.
3. Import `examples/azure/shop.postman_collection.json` into Postman, and paste the address from `./status.sh` into its
   `baseUrl` variable.

Then, as often as they like:

4. Send a DEBUG line from Postman, raise the logger with `logctl --fleet shop set logger …`, send it again, and see it
   from all three instances in Log Analytics.
5. `./pause.sh` when they stop for the day, `./resume.sh` to carry on.

At the end:

6. `./teardown.sh`.

## Layout

```
examples/azure/
  GETTING-STARTED.md          prerequisites, cost, which environment, the steps above, a first test
  settings.example.env        region, machine sizes, LogAperture version
  shop.postman_collection.json
  shop/                       the sample application (Quarkus)
  shared/                     functions, prices and log queries both environments use
  app-service/
    HOW-TO.md
    setup.sh  status.sh  pause.sh  resume.sh  teardown.sh  update.sh  ssh.sh
  aks/
    HOW-TO.md
    setup.sh  status.sh  pause.sh  resume.sh  teardown.sh  update.sh  logctl.sh  kubectl.sh
```

| Command | Does |
|---|---|
| `setup.sh` | Gets LogAperture, builds the shop, creates everything in Azure, installs, and waits until exactly three instances are in the fleet. Run again after a failure, it carries on from the step that failed. |
| `status.sh` | What is running, the fleet, the address for Postman, how to reach `logctl` (for App Service the SSH host, port, user, key file and full command), the link to the logs, the rough cost. Warns when the caller's IP address has changed. |
| `pause.sh` | Stops what can be stopped: the hub's VM, or the cluster's nodes. Says what still costs money. |
| `resume.sh` | Starts it again, lets the caller's current IP address in, and waits for the fleet. |
| `teardown.sh` | Asks, deletes the resource group, and says it's gone only when Azure confirms it. Deletes only a group that this copy created, checked by a tag. |
| `update.sh` | Installs another LogAperture version, or a changed shop, on an environment that exists. |

Each HOW-TO covers: set up, check the status, pause and resume, use `logctl` on the hub, import and use the Postman
collection, view the logs (combined, and live), and tear down.

## The sample shop

A Quarkus application with the WildFly sample's `/log`, `/timer` and `/demo` endpoints, over the same worker classes
(`logaperture-sample-war`), which its build compiles from there, so there is one source. Each answer and each log line names its
instance. `all=true` runs a request on every instance.

## Safety and privacy

- **Nothing about a person or a subscription is in the repository.** Names get a random ending, and everything made or
  learned at set-up (resource names, addresses, the subscription id, keys, the join token) goes in a `state/` folder that
  git ignores, as it does `settings.env`. The committed Postman collection has a placeholder for `baseUrl`.
- **A check fails the build** (`.github/scripts/check-azure-examples.sh`, in CI) when a committed file under `examples/azure` contains a private key, a subscription id, a
  public IP address, or the host name of a real environment.
- **Only the caller's IP address** reaches the shop and the hub's VM. The hub itself isn't public.
- **Cost:** nothing is created before the user confirms the estimate. Log Analytics takes in at most 0.5 GB a day.

## Decisions

| # | Question | Decision |
|---|---|---|
| T1 | Where does it live? | `examples/azure/`, in this repository. Only `examples/hub` goes in the release zip, so this stays out of it. `dev/` is for contributors, and these are for users. |
| T2 | Which LogAperture does it install? | A published release, named in `settings.env` and downloaded by `setup.sh`. `./setup.sh --from-source` builds the checkout instead, for contributors and until alpha.2 is out: alpha.1 has no hub. |
| T3 | How many commands? | One for each job, the same names in both environments (the table above). `setup.sh` joins today's build, create and deploy steps. |
| T4 | One application for both? | Yes: one shop, one Postman collection, the same saved queries where the log tables allow it. |
| T5 | How are the images for AKS built? | With Docker on the user's computer, as tested. Building them in Azure would drop that prerequisite, but isn't allowed on every subscription. |
| T6 | Which computers does it run on? | Linux with Bash, which is tested. The page says that macOS and Windows with WSL aren't tested yet. |
| T7 | How is it tested? | In CI: script syntax, the manifests, the shop's build, and the privacy test. On Azure, by hand, before each minor release: set up, first test, pause, resume, tear down, in both. |
| T8 | Does the guide describe it? | With one short section in `fleets/index.md` that links to `GETTING-STARTED.md`. The steps live beside the scripts, so they change together. |
| T9 | When does it ship? | On `develop` for 1.1.0. Announced with alpha.2, the first release that T2's default works with. |

## Plan

1. Agree this spec.
2. Implement it on `feature/484-azure-test-environments`, from the two environments that already work, and check both on
   Azure with the new commands.
3. Commit and push the branch. The maintainer tests from that commit, following `GETTING-STARTED.md` as a new user would.
4. Fix what that finds, then open the PR.
