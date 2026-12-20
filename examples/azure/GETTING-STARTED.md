# Getting started: try LogAperture Hub on Azure

These scripts create a working LogAperture Hub in **your own Azure subscription**, managing a sample shop that runs on
three load-balanced instances. You raise the shop's logging with one command and watch all three instances follow, in one
combined log. When you've finished, one command deletes everything.

It is for trying and testing, not a production setup.

## Choose an environment

| | [App Service](app-service/HOW-TO.md) | [AKS](aks/HOW-TO.md) |
|---|---|---|
| The hub runs | on a Linux VM | in a Kubernetes pod |
| You run `logctl` | on the VM, over SSH | through `kubectl exec` |
| The shop runs on | three App Service instances | three pods |
| Rough cost while running | $4 a day | $6 a day |
| Rough cost while paused | $1.50 a day | $1 a day |

Not sure? Take App Service: it needs fewer tools. You can also run both at once.

**It costs money from the moment it's created until you tear it down.** The costs are estimates from list prices in
December 2026, without tax. `setup.sh` shows them and asks before it creates anything. Check your real costs in the Azure
portal, under **Cost analysis**.

## Before you start

You need an Azure subscription in which you may create resources, and a Linux computer with:

- the [Azure CLI](https://learn.microsoft.com/cli/azure/install-azure-cli)
- a JDK, 17 or later
- `git`, `curl`, `jq`, `unzip`, OpenSSL and an SSH client
- for AKS, also Docker and `kubectl`. The images are built for the cluster's nodes, x86-64 unless `AKS_VM_SIZE` is an
  Arm size. On an Arm computer, Docker then has to build x86-64 images: Docker Desktop can, and on Linux
  `docker run --privileged --rm tonistiigi/binfmt --install amd64` lets it. Or choose an Arm size, such as
  `Standard_D2ps_v5`
- the [Postman](https://www.postman.com/downloads/) desktop app, or `curl`, to use the shop

Turn off a VPN while you use the environment: only your own IP address is let in, and a VPN can change it for every
connection.

macOS, and Windows with WSL, haven't been tested yet.

## The steps

### 1. Get the files and sign in

```sh
git clone https://github.com/ddeuchert/logaperture.git
cd logaperture/examples/azure
az login
cp settings.example.env settings.env
```

Open `settings.env` to change the Azure region or the LogAperture version. The defaults work for most people.

### 2. Set up

```sh
cd app-service        # or: cd aks
./setup.sh
```

It shows what it will create and the cost, and asks. Type `yes`. It takes about 15 minutes, and ends with the addresses
you need. If it stops partway, run it again: it carries on from the step that failed.

> **Until 1.1.0-alpha.2 is released**, run `./setup.sh --from-source` instead. It builds LogAperture from the files you
> cloned, because no earlier release has the hub.

### 3. See what you have

```sh
./status.sh
```

It shows what is running, the shop's address for Postman, how to reach `logctl`, a link to the logs, and the cost so far.
Run it whenever you need one of those.

### 4. Connect Postman

1. Choose **Import**, and pick `shop.postman_collection.json` from `examples/azure`.
2. Open the collection's **Variables**, paste the address that `status.sh` shows into `baseUrl`, and save.
3. Send **Which instance am I on?** a few times. The instance's name changes.

### 5. Change the logging of all three instances

1. In Postman, send **DEBUG, all instances** (under **Log a line**). The shop logs a DEBUG line on every instance, but
   you won't see it: the logger is at `INFO`.
2. Raise the logger for the whole fleet.

   App Service: run `./ssh.sh`, then on the VM:

   ```sh
   sudo -u logaperture-hub logctl --fleet shop set logger org.logaperture.demo.Checkout DEBUG for 10m
   ```

   AKS:

   ```sh
   ./logctl.sh --fleet shop set logger org.logaperture.demo.Checkout DEBUG for 10m
   ```

   You should see three instances, each `applied`.
   The shop's console only lets `INFO` and up through, so LogAperture opens it as well, for as long as your change lasts.
   To see that, run the same command with `list handlers` in place of `set logger …`.
3. Send **DEBUG, all instances** again.
4. Open the **Logs** link from `status.sh`, choose **Queries**, then **Shop**, and run **5. DEBUG and TRACE**. After 1 to 3
   minutes, or about 5 just after setup, it shows a line from each of the three instances. Ten minutes after the change, the logger goes back by itself.

   Nothing there? Just after setup, Azure can take a few minutes to start collecting, and lines logged before that never
   arrive. Send the request again.

### 6. Stop, or finish

```sh
./pause.sh        # stops most of the cost; ./resume.sh carries on
./teardown.sh     # deletes everything, after asking
```

## More

- [How to use the App Service environment](app-service/HOW-TO.md)
- [How to use the AKS environment](aks/HOW-TO.md)
- [How it connects](https://logaperture.org/dev/concepts/architecture/), in the user guide: diagrams of how you reach the
  hub, how the instances connect to it and check its key, and why nothing can connect to an instance
- [Manage a fleet](https://logaperture.org/dev/fleets/), in the user guide: how the hub works, and how to set one up for
  your own services

**Keep the `state/` folder private, and keep it until the teardown has finished.** It's in the environment's folder, git
ignores it, and it holds the keys and names of what you created.
