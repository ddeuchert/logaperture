# Set up a hub

This page sets up LogAperture Hub on a Linux host; to run it on Azure Kubernetes Service instead, see
[Set up a hub on AKS](set-up-a-hub-on-aks.md). The hub is one Java program. It needs:

- **Java 17 or later**, a JDK rather than a JRE, since `logctl` runs on the same host.
- **An account of its own**, here `logaperture-hub`. Everything you do to the hub, you do as that
  account (`sudo -u logaperture-hub logctl hub …`).
- **A disk for its storage**, mounted on the host, holding a folder for the hub: not the mount point
  itself. If the disk isn't mounted, the folder is missing and the hub waits for it, rather than
  starting on an empty folder in its place.
- **A port** the instances can reach. The examples use `8443`.

This is how the pieces connect, here with App Service instances in the same virtual network. Nothing
connects to the instances; you reach the hub by SSH to its host, and the instances check its key before
they send anything ([How it connects](../concepts/architecture.md)):

--8<-- "guide/diagrams/hub-app-service.md"

How you install the files, create the account and keep the program running is up to your own
tools. The steps below say what the hub needs from them.

## 1. Unpack the release

Unpack the [release zip](../get-started/download.md) into, for example, `/opt/logaperture`.
`bin/logaperture-hub` starts the hub; `bin/logctl` is the same `logctl` as anywhere else. Like
`logctl`, `bin/logaperture-hub` uses `JAVA_HOME` when it is set, and passes `JAVA_OPTS` to the JVM.

## 2. Make the hub's key

The instances check the hub by its public key, which they **pin**: they trust exactly that key, with
no certificate authority or host name involved. Make a key pair in a PKCS#12 keystore, with a
password in a file next to it. Only the hub's account should be able to read either:

```sh
cd /etc/logaperture-hub
head -c 32 /dev/urandom | base64 | tr -d '=+/' > hub.p12.password
keytool -genkeypair -alias hub -keyalg EC -groupname secp256r1 -dname CN=prod-hub -validity 3650 \
    -storetype PKCS12 -keystore hub.p12 -storepass:file hub.p12.password
```

```
Generating 256 bit EC (secp256r1) key pair and self-signed certificate (SHA384withECDSA) with a validity of 3,650 days
	for: CN=prod-hub
```

The certificate's name and dates don't matter to the instances; only the key does.

**Make a spare key now**, the same way, into `hub-spare.p12`, and keep it apart from the hub, with your
other secrets. Give the instances its pin from the start, beside the hub's own. If the hub's key is
ever lost or exposed, you put the spare in its place and restart the hub, and every instance still
connects, with no change to them. The pin of a key is the SHA-256 of its public key:

```sh
keytool -exportcert -alias hub -keystore hub-spare.p12 -storepass:file hub-spare.p12.password -rfc \
    | openssl x509 -pubkey -noout | openssl pkey -pubin -outform DER \
    | openssl dgst -sha256 -binary | base64
```

The pin is what this prints, with `sha256/` before it.

## 3. Make the join token

An instance shows the hub a **join token** to be let in. One token serves every fleet of the hub. Put
it in a file, one line, at least 16 characters and no spaces:

```sh
head -c 32 /dev/urandom | base64 | tr -d '=+/' > /etc/logaperture-hub/join-tokens
```

The same token goes to every instance, as a file or an environment variable
([Start managed instances](managed-instances.md)). The hub reads its file again every few seconds.
To change the token, add the new one as a second line, give it to the instances, then remove the
old line: the hub then closes the connections that used it.

## 4. Write the config file

`/etc/logaperture-hub/hub.conf`:

```properties
name=prod-hub
listen=0.0.0.0:8443
tls.keystore=hub.p12
tls.keystore.password-file=hub.p12.password
storage=/var/lib/logaperture-hub/disk/state
tokens.file=join-tokens
```

Relative paths are read from the config file's own folder. `storage` is a folder **on** the disk
mounted at `/var/lib/logaperture-hub/disk`; create it, owned by the hub's account, and leave it
empty. `name` is how `logctl` tells hubs apart, and how instances and backups name this one.

The rest are optional:

| Setting | Default | |
|---|---|---|
| `poll.hold` | `25s` | How long the hub holds an instance's request open when there is nothing new. |
| `nodes.drop-after` | `90s` | How long an instance may go unheard before the hub counts it as disconnected. |
| `limits.fleets` | `100` | The most fleets. |
| `limits.nodes-per-fleet` | `1000` | The most instances connected to one fleet. |
| `limits.nodes` | `5000` | The most instances connected in all. |
| `storage.check.every` | `5s` | How often the hub checks it can still write its storage. |
| `storage.check.limit` | `15s` | How long a check may take before the hub stops, to be restarted. |
| `maintenance.recheck.every` | `5s` | How often a hub in maintenance looks at its storage again. |

An unknown setting stops the hub at start, naming it, so a misspelled one is never silently ignored.

## 5. Start the hub

Run it as the hub's account, in the foreground; it logs to standard output:

```sh
/opt/logaperture/bin/logaperture-hub --config /etc/logaperture-hub/hub.conf
```

```
2026-12-06T05:44:46.610727614Z logaperture-hub: hub 'prod-hub' 1.1.0-alpha.2-SNAPSHOT listening on 0.0.0.0:8443; key pin sha256/ZGQGxOfEJYQX9tmBXPnjLZWihRy17XIHgiDORq4h69I=
```

Keep it running with your service manager, restarting it when it exits. It exits by itself when it
can no longer trust its storage (a disk that stops answering, another hub using the same folder), so
that a restart finds the storage afresh. Whatever runs it should:

- **Restart it after exit 3**, which means it stopped to be restarted, and after a crash.
- **Not restart it after exit 2**, which means it must not run as it is: a mistake in the config file,
  or its storage in use by another hub. Restarting won't help; the reason is in its log.
- **Leave `/tmp` shared** with the hub's account's other processes, since `logctl` attaches through it.
  Don't give the hub a private `/tmp`.
- **Allow it enough open files**: every connected instance holds a connection open.
- **Not wait for the storage disk** before starting it: without the disk, the hub starts in
  maintenance, and serves by itself once the disk is back.

For `systemd`, the release has an example unit,
`examples/hub/systemd/logaperture-hub.service`, written for the paths on this page:

```sh
cp /opt/logaperture/examples/hub/systemd/logaperture-hub.service /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now logaperture-hub
journalctl -u logaperture-hub
```

It runs the hub as `logaperture-hub`, restarts it on failure but not after exit 2, and allows 65536
open files. `/usr`, `/boot` and `/etc` are read-only to it, and the home folders (`/home`, `/root`)
are hidden from it: keep the hub's Java, its keystore and its storage outside them.

## 6. Set up its storage, once

A new hub starts in **maintenance**: it doesn't answer instances until its storage is set up.

```sh
sudo -u logaperture-hub logctl hub status
```

```
Hub prod-hub 1.1.0-alpha.2-SNAPSHOT: maintenance, not answering nodes
Started 2026-12-05 23:44, listening on 0.0.0.0:8443
Key pin: sha256/ZGQGxOfEJYQX9tmBXPnjLZWihRy17XIHgiDORq4h69I=
Storage: /var/lib/logaperture-hub/disk/state on /dev/sdb2 (ext4), 528.6 GB free

Why it isn't serving:
  The storage folder /var/lib/logaperture-hub/disk/state is
  not set up.
    Check that the right disk is mounted, then run: logctl hub setup

No fleets yet.
```

`setup` shows the disk before it does anything. Check that it is the disk you meant:

```
Set up empty storage in /var/lib/logaperture-hub/disk/state
  on /dev/sdb2 (ext4), 528.6 GB free

Setting up gives this hub empty storage. A node that joins a fleet then removes
the settings it holds for that fleet. If this folder should already hold the
hub's state, the right disk is probably not mounted: check the device and file
system before going on.

Set up this storage? [y/N]
> y

Storage set up. The hub answers nodes once you run: logctl hub serve
```

Then let it answer the instances:

```sh
sudo -u logaperture-hub logctl hub serve
```

```
Hub prod-hub is serving 0 fleets.
```

`setup` is refused once the storage is set up, or when the folder isn't empty, and never creates the
folder. A hub that restarts on its own storage serves at once, with no `serve`.

## Next

[Start managed instances](managed-instances.md) with the hub's address, its pins and the join token.
Then [back up](backup-and-restore.md) the hub's settings on a schedule.
