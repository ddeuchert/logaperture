# Deploy a hub with Terraform

[Set up a hub](../fleets/set-up-a-hub.md) installs LogAperture Hub on a Linux host by hand, and
[Set up a hub on AKS](../fleets/set-up-a-hub-on-aks.md) on Kubernetes. This page does the same with
Terraform, with the hub's keys and join token in Azure Key Vault:

- **[On an Azure VM](#on-an-azure-vm):** a VM with a disk of its own for the hub's storage, and a
  cloud-init script that runs the setup steps on the VM's first boot. The files are in
  [`examples/deploy/hub/azure-vm/`](https://github.com/ddeuchert/logaperture/tree/develop/examples/deploy/hub/azure-vm).
- **[On AKS](#on-aks):** the example manifests, with the keys read from Key Vault by the Secrets Store
  CSI driver instead of a Kubernetes secret. The files are in
  [`examples/deploy/hub/aks/`](https://github.com/ddeuchert/logaperture/tree/develop/examples/deploy/hub/aks).

## On an Azure VM

Nothing secret passes through Terraform's state: the keys are made inside Key Vault, and the join
token is written to it as a write-only value. The VM reads the key and the token with its own
identity.

The example makes the whole VM, so it runs as it is. If your team has its own module for VMs, take
from it only what the hub needs: the identity and its two role assignments, the storage disk at
LUN 0, port 8443 open to the instances, and `cloud-init.sh` as the VM's custom data.

### 1. The keys and the join token, in Key Vault

```hcl
--8<-- "examples/deploy/hub/azure-vm/main.tf:vault"
```

- **The hub's key and its spare** are certificates that Key Vault makes and keeps: an EC P-256 key,
  self-signed, valid for ten years. They aren't renewed by themselves, because a new key has a new
  pin, and every instance has to know a pin before the hub uses its key
  ([changing the key](../fleets/set-up-a-hub.md#2-make-the-hubs-key)).
- **The join token** is made by Terraform and written once. Raising `join_token_version` and applying
  writes a new one to Key Vault; the VM takes it when the cloud-init script runs again (step 5), and
  an instance that connects with the old token is refused from then on. To change it without that gap, follow
  [the token's own steps](../fleets/set-up-a-hub.md#3-make-the-join-token) on the VM instead.
- **Purge protection** keeps a deleted vault, and its keys, for 90 days. Turn it off only for a test
  you mean to delete.

### 2. The VM's identity

The VM reads the hub's key and the join token, and nothing else. The spare stays out of its reach.

```hcl
--8<-- "examples/deploy/hub/azure-vm/main.tf:identity"
```

The role is on the key's **secret**, not its certificate: Key Vault gives a certificate's private key
out only as the secret of the same name.

### 3. The network

The VM has no public address. Port 8443 is open to the instances' address range only, such as the
App Service apps' integration subnet:

```hcl
--8<-- "examples/deploy/hub/azure-vm/main.tf:network"
```

### 4. The VM and its storage disk

```hcl
--8<-- "examples/deploy/hub/azure-vm/main.tf:vm"
```

The storage disk is a resource of its own, kept if the VM is replaced, and Terraform refuses to
destroy it (`prevent_destroy`). The size is a variable, since not every size is available in every
region.

### 5. What cloud-init does

`cloud-init.sh` runs on the first boot, as root, and follows Set up a hub step by step:

1. Installs a JDK, makes the `logaperture-hub` account, downloads the release and checks its SHA-256.
2. Reads the hub's key and the join token from Key Vault with the VM's identity, waiting while a new
   role assignment takes effect. Key Vault gives the key as a PKCS#12 file with an empty password,
   which the hub takes as it is.
3. Formats the storage disk, only when it is blank, labels it, and mounts it by its label:

    ```sh
    --8<-- "examples/deploy/hub/azure-vm/cloud-init.sh:disk"
    ```

4. Writes the config file and starts the hub with the release's systemd unit.
5. Sets up the storage, only in a folder it made itself on that disk:

    ```sh
    --8<-- "examples/deploy/hub/azure-vm/cloud-init.sh:setup"
    ```

`logctl hub setup` asks before it sets up storage, because empty storage on the wrong disk makes every
instance drop its fleet's settings. The script answers `--yes` only when it has just made the folder,
on a disk it formatted or one it labelled before. Anything else is left for a person: a disk with
something else on it stops the script, and storage that already holds a hub's state is served as it is.
So the script can run again, as root, from `/var/lib/cloud/instance/user-data.txt`: it restarts the
hub, which serves its existing storage.

Its output is in `/var/log/cloud-init-output.log`. It ends with the hub's status:

```
Hub tf-hub {{ logaperture.version }}: serving
Started 2026-12-22 00:51, listening on 0.0.0.0:8443
Key pin: sha256/sQPmxWmdMSXU+tu7d/REou8MB3cyGBqjvQpRAaNambI=
Storage: /var/lib/logaperture-hub/disk/state on /dev/sdb (ext4), 14.8 GB free

No fleets yet.
```

### 6. Apply it

```sh
terraform apply -var-file=prod.tfvars
```

with the variables `main.tf` names: the resource group and region, a name for the vault, the subnet
for the VM and the instances' address range, the release's version and SHA-256, and an SSH key. The VM
has no public address, so read its log with `az vm run-command` or from a machine in its network:

```sh
az vm run-command invoke -g hub-rg -n prod-hub --command-id RunShellScript \
    --scripts "tail -20 /var/log/cloud-init-output.log"
```

### 7. Give the instances the address, the pins and the token

`terraform output hub_address` is the hub's address. The pins come from the certificates Terraform
outputs, which are public:

```sh
for c in hub_certificate hub_spare_certificate; do
  terraform output -raw $c | base64 -d | openssl x509 -inform DER -pubkey -noout \
    | openssl pkey -pubin -outform DER | openssl dgst -sha256 -binary | base64
done
```

The first is the key pin the hub prints; put `sha256/` before each. Then start the instances as on
[Start managed instances](../fleets/managed-instances.md). On App Service, the join token can stay in
Key Vault: give the app an identity with **Key Vault Secrets User** on the `join-tokens` secret, and
make the app setting that `--hub-token-env` names a Key Vault reference:

```
SHOP_JOIN_TOKEN=@Microsoft.KeyVault(VaultName=<vault>;SecretName=join-tokens)
```

Check that they joined, on the hub's VM:

```sh
sudo -u logaperture-hub logctl list fleets
```

```
FLEET  REVISION  SETTINGS  NODES  STATE
shop   0         0         3      available
```

## On AKS

The hub runs from the manifests in the release's `examples/hub/aks/hub`, as on
[Set up a hub on AKS](../fleets/set-up-a-hub-on-aks.md). One thing changes: the key and the join token
come from Key Vault, read by the
[Secrets Store CSI driver](https://learn.microsoft.com/azure/aks/csi-secrets-store-driver), so you
don't make the secret `logaperture-hub-keys`. The cluster needs its OIDC issuer and the driver's
add-on, with secret rotation:

```sh
az aks update -g aks-rg -n prod-aks --enable-oidc-issuer
az aks enable-addons -g aks-rg -n prod-aks --addons azure-keyvault-secrets-provider --enable-secret-rotation
```

### 1. The keys, the token and the hub's identity

`terraform/main.tf` makes the vault, the two keys and the join token as for a VM, and an identity that
the hub's pod uses through workload identity. Its service account, `logaperture-hub`, is trusted
through the cluster's OIDC issuer, and the identity can read the hub's key and the join token only:

```hcl
--8<-- "examples/deploy/hub/aks/terraform/main.tf:identity"
```

`oidc_issuer_url` is what `az aks show --query oidcIssuerProfile.issuerUrl` prints.

### 2. Point the manifests at Key Vault

Put Terraform's outputs `client_id`, `tenant_id` and `key_vault_name` into `serviceaccount.yaml` and
`secretproviderclass.yaml`, where they are marked. The SecretProviderClass says what the driver reads
and what file each becomes in `/etc/logaperture-hub/secrets`:

```yaml
--8<-- "examples/deploy/hub/aks/secretproviderclass.yaml:body"
```

and a patch mounts it in place of the secret, with the empty keystore password in the config map:

```yaml
--8<-- "examples/deploy/hub/aks/keys-from-key-vault.yaml:body"
```

The driver also writes the key and certificate as PEM files beside `hub.p12`, `hub.p12.key` and
`hub.p12.crt`; the hub doesn't use them. With rotation on, a new join token in Key Vault reaches the
file within the add-on's poll interval, two minutes by default, and the hub takes it without a
restart.

### 3. Apply it

`kustomization.yaml` adds all of it to the example manifests and names your image:

```yaml
--8<-- "examples/deploy/hub/aks/kustomization.yaml:body"
```

```sh
kubectl apply -k examples/deploy/hub/aks
```

Run it from your pipeline as any other `kubectl apply`. Then set up the hub's storage once, as on
[Set up a hub on AKS](../fleets/set-up-a-hub-on-aks.md#4-set-up-its-storage-once), and work out the pins from Terraform's
outputs [as for a VM](#7-give-the-instances-the-address-the-pins-and-the-token). The hub prints its
own pin when it starts:

```
logaperture-hub: hub 'prod-hub' {{ logaperture.version }} listening on 0.0.0.0:8443; key pin sha256/4Y4YTPZ2jxtTV6TTQCt7bkLz0IW4MwS2pxAGLzAk7/8=
```
