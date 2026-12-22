# Deployment how-tos: installing LogAperture with the tools teams already use

Status: **signed off 2026-12-21**, decisions D1 to D11 below, every recommendation taken. Release `1.1.0`.

Parent specs: [`user-documentation.md`](user-documentation.md) (the guide),
[`exec-fan-out.md`](exec-fan-out.md) (E5: `logctl` at a known path on every instance, however it gets
there), [`hub.md`](hub.md) (the agent options a managed instance starts with).
Tracking issue: [#442](https://github.com/ddeuchert/logaperture/issues/442).

## Functional summary

After this feature, the user will be able to:

- Follow a step-by-step page to put LogAperture on every instance of an Azure App Service app: once
  with Terraform, or from a GitHub Actions or Azure DevOps pipeline.
- Follow a step-by-step page to put LogAperture into a Kubernetes workload: in the application's
  image, or from an init container.
- Copy each step's file (a Terraform module, a pipeline step, a Dockerfile or manifest fragment) from
  the guide or from `examples/deploy/`, knowing it has been run as shown.
- Upgrade LogAperture on those instances the same way they installed it.
- Stand up a LogAperture Hub with Terraform: on an Azure VM with its own data disk, or on AKS from a
  Kustomize base, with its keys and join token kept in Azure Key Vault rather than in Terraform's state.

Guide pages this changes: a new **Deploy** section (`deploy/index.md`, `deploy/app-service.md`,
`deploy/kubernetes.md`, `deploy/hub.md`), links to it from `how-to/several-instances.md`,
`fleets/set-up-a-hub.md`, `fleets/set-up-a-hub-on-aks.md` and `fleets/managed-instances.md`, and the
changelog.

## Why

`--target` (#429) and the hub (#448) both say what an instance needs, without saying how to do it:
the agent jar where `-javaagent` points, and `logctl` at a known path. That was deliberate (E5): the
specs work with any deployment tool. But a team adopting LogAperture still has to turn "unpack the
release so that `bin/logctl` ends up at `/home/logaperture/bin/logctl`" into Terraform, a pipeline
step or a Dockerfile, and the App Service parts (Kudu, storage mounts, `/home` on a custom container)
are where people get stuck. Worked steps for the common tools take that away.

## Scope

In:

- What an instance needs, stated once (D4), and the upgrade story (D7).
- Azure App Service: Terraform (an Azure Files share mounted into each app), and a pipeline that
  unpacks the release into the app's `/home` through the Kudu API, shown for GitHub Actions and
  Azure DevOps.
- Kubernetes: the application's image, and an init container that fills an `emptyDir`.
- The hub (D4 (c)): Terraform for a VM, its data disk and network rule, with cloud-init installing the
  hub; the AKS manifests as a Kustomize base; the keys and join token in Key Vault (D11).
- The files the pages show, kept in `examples/deploy/` and checked in CI (D5).

Out:

- Ansible and plain Linux servers (D8). Installing on a server is already the
  [Install](../../guide/get-started/install-plain-jvm.md) pages; a role adds little.
- A Helm chart or Terraform module published as a product (D9).
- Changing how the hub is installed by hand: [`fleets/set-up-a-hub.md`](../../guide/fleets/set-up-a-hub.md)
  and [`set-up-a-hub-on-aks.md`](../../guide/fleets/set-up-a-hub-on-aks.md) stay the reference, and
  `deploy/hub.md` scripts their steps.
- Any code change. `--remote-logctl`, the known paths and the agent options stay as they are.

## The pages

### `deploy/index.md`: what an instance needs

A short page every tool page links back to:

- **The agent jar**, where the application's `-javaagent` points, at the same major version as the
  `logctl` that talks to it ([versioning](../logaperture-spec.md), §11.1).
- **`logctl` and a JDK**, only if you use `--target` (or run `logctl` in a shell on the instance).
  The known paths: `/home/logaperture/bin/logctl`, `/mnt/logaperture/bin/logctl`, or `logctl` on the
  container's `PATH`.
- **For a managed instance**, the hub options and the join token: on App Service as an app setting
  that is a Key Vault reference, read with `--hub-token-env`; on Kubernetes as a secret mounted as a
  file (D11). Details stay on [Start managed instances](../../guide/fleets/managed-instances.md).
- Where to get the release in a script (D6), with its checksum.
- A table: platform × tool → page and section.

### `deploy/app-service.md`

1. **Agent with the application** (D7): the agent jar goes into the app's package, next to the
   application, and the startup command or `JAVA_OPTS` app setting names it.
2. **`logctl` once per app, from a pipeline:** download the release, check its checksum, and push
   it to `/home/logaperture` through Kudu (`az webapp deploy --type zip --target-path …` or the
   Kudu `zip` API). GitHub Actions and Azure DevOps as content tabs, the `az` commands they share
   shown once.
3. **`logctl` once for many apps, with Terraform:** a storage account and Azure Files share, the
   `storage_account` block on `azurerm_linux_web_app` mounting it at `/mnt/logaperture`, and a step
   that fills the share (`az storage file upload-batch`), as Terraform itself handles uploads badly.
4. Custom containers: `WEBSITES_ENABLE_APP_SERVICE_STORAGE=true` for `/home`, or put both into the
   image as on Kubernetes.
5. Checking it: `logctl status --target appservice:<rg>/<app>`. A managed instance refuses any direct `logctl`, reads included (hub.md S6), so the page says to read it with `--fleet` instead.

Implemented 2026-12-21 (steps 1, 2, 4, 5): `examples/deploy/app-service/install-logctl.sh` (the `az` push, also
what the pipelines run), `github-actions.yml` (OpenID Connect sign-in) and `azure-pipelines.yml` (`AzureCLI@2`).
Run on Azure: the script and `--target` against a temporary unmanaged app on the test environment's plan. The
two pipeline files were checked as YAML only; neither was run in GitHub or Azure DevOps.

Step 3 implemented 2026-12-21: `examples/deploy/app-service/terraform/main.tf` (storage account, share, an app
with the `storage_account` mount) and `fill-share.sh` (`az storage file upload-batch` with the account key).
Applied on the test environment's plan; `--target` reached all three instances through `/mnt/logaperture`, and
a second fill (the upgrade) worked. Found: the provider wants `serverFarms` in the plan id where `az` prints
`serverfarms`. The mount needs the account key, which lands in Terraform's state; App Service mounts Azure
Files read-write. The page says both. CI runs `terraform fmt -check` and `validate`.

### `deploy/kubernetes.md`

1. **In the image:** a build stage downloads the release, checks its SHA-256 and keeps `bin/logctl`,
   the agent and the CLI jar; the application's image copies them to `/opt/logaperture` and puts
   `bin` on `PATH`. The agent goes on the container's `command`/`args`, never `JAVA_TOOL_OPTIONS`
   ([Give the agent to the application only](../../guide/fleets/managed-instances.md)). Keeps agent and
   `logctl` at one version, and is the recommendation.
2. **From an init container**, when the image can't change: a small image of LogAperture's own (BusyBox
   plus the same build stage), built once per version and pushed to the team's registry; the init
   container copies it into an `emptyDir` that the application's container mounts read-only at
   `/opt/logaperture`. The pods then need no network path to Maven Central when they start. A Kustomize
   patch adds the init container, the volume and the `kubectl.kubernetes.io/default-container`
   annotation (without it, `kubectl exec` notes which container it picked on every call); a JSON patch
   puts `-javaagent` first in the container's `args`. `logctl` isn't on `PATH` here, so `--target`
   takes `--remote-logctl /opt/logaperture/bin/logctl`.
3. Checking it: `logctl status --target k8s:<ns>/deploy/<name>`.

Changed during implementation (2026-12-21), from the first draft: the agent goes on the command, not
`JAVA_TOOL_OPTIONS`, as the guide already says for managed instances; the init container copies from
an image instead of downloading at every pod start; the default-container annotation was found on
kind.

### `deploy/hub.md`

1. **Keys and token first** (D11): the hub key and spare key generated inside Key Vault, the join token
   stored there once by the operator; the pins come out as Terraform outputs, as they are public.
2. **On an Azure VM:** only what the hub needs from the team's own VM module: a separate data disk, a
   managed identity that may read the three Key Vault entries, port 8443 open to the apps' subnet. Then
   cloud-init runs the steps of Set up a hub: unpack the release, create the account, mount the disk
   by its label, fetch the keys and token, write the config, install the systemd unit, start the hub.
3. **Storage setup without a person** (the check `hub setup` asks for): cloud-init runs
   `logctl hub setup --yes` only when the disk mounted is the one Terraform made (by its label) and the
   storage folder is new and empty. Anything else leaves the hub in maintenance for a person to look
   at; a rerun on set-up storage changes nothing.
4. **On AKS:** the manifests from Set up a hub on AKS as a Kustomize base, with the keys and token from
   Key Vault through the Secrets Store CSI driver, applied with `kubectl apply -k` from a pipeline.
5. Checking it: `logctl hub status` on the VM, and an instance from the other pages joining.

VM part implemented 2026-12-21 (`examples/deploy/hub/azure-vm/main.tf`, `cloud-init.sh`, `guide/deploy/hub.md`) and
run on the App Service test environment's network, then destroyed. Found while running it:
- **D11 holds.** Key Vault's EC P-256 certificate, read as its secret, is a PKCS#12 file with an empty password, and
  the hub loads it with an empty password file. The pins worked out from Terraform's `certificate_data_base64`
  outputs with `openssl` match the pin the hub prints; Terraform can't hash the key itself (`base64sha256` takes
  text), so the page gives the one-liner.
- **The join token** is an `ephemeral "random_password"` written as `value_wo`, so it is in neither plan nor state
  (Terraform 1.11+, azurerm 4.x).
- **The VM's role** must be on `<vault>/secrets/hub`, not the certificate: the private key is read as the secret.
- **`Standard_B2s` had no capacity** in westus3, so the size is a variable.
- The test kit's shop joined the new hub with its token as a Key Vault reference (`@Microsoft.KeyVault(...)`) in
  the app setting `--hub-token-env` names, through a system identity with Key Vault Secrets User on the secret; a
  rerun of the cloud-init script restarted the hub on its existing storage without `setup`.

AKS part implemented 2026-12-21 (`examples/deploy/hub/aks/`: `terraform/main.tf` for the vault, keys, token, a
user-assigned identity with a federated credential for the `logaperture-hub` service account; a Kustomize overlay on
`examples/hub/aks/hub` with a ServiceAccount, a SecretProviderClass and a patch that mounts the CSI volume in place
of the secret). Run on the AKS test cluster in its own namespace, with the add-on enabled for the run and disabled
after; two shop pods joined, then everything was removed. Found: the driver gives the key as PKCS#12 with
`objectFormat: pfx` and `objectEncoding: base64`, and also writes `hub.p12.key` and `hub.p12.crt` as PEM; the
keystore's empty password can't be a file in the CSI mount, so it comes from the config map; the cluster's workload
identity feature isn't needed, only its OIDC issuer, since the driver asks for the service account's token itself.
The token for the instances' own namespaces is out of scope: they keep the secret `logaperture-join` of Start
managed instances.

### Code review, 2026-12-21

Fixed: the App Service startup commands (guide and Terraform) set `-Dlogaperture.home=/home/.logaperture`, as
`agent-options.md` asks for App Service, or `sticky` changes are lost at restarts; both hub Terraform examples wait
90 s (`time_sleep`) after the deployer's Key Vault role before making keys and the token, since a new role can take
minutes to reach Key Vault; the Dockerfile's `app` snippet no longer starts with `FROM ${APP_IMAGE}`, so it pastes
under a user's own `FROM`; the pipeline examples pass their inputs to the shell as environment variables, not as
script text. Not changed: a hub whose disk mounts late after a reboot starts in maintenance and serves by itself once
the disk is there (the release's unit leaves out `RequiresMountsFor` on purpose). The `time_sleep` and the
`-Dlogaperture.home` change were checked offline (`terraform validate`), not re-run on Azure.

## Decisions

| # | Question | Options | Recommendation |
|---|---|---|---|
| D1 | Which tools for 1.1.0 | (a) App Service via Terraform and pipelines, Kubernetes via image and init container. (b) (a) plus Ansible. (c) Kubernetes only, App Service later. | **(a).** These are the platforms `--target` and the hub support today, and the tools the issue names for them. Ansible fits servers, which the Install pages cover (D8). **Agreed 2026-12-21.** |
| D2 | Where the pages go | (a) A new top-level **Deploy** section after Get started. (b) Under How-to. (c) Under Manage a fleet. | **(a).** They serve `--target` and the hub alike, and a platform team looks for "deploy", not a task name. How-to is already 13 pages. **Agreed 2026-12-21.** |
| D3 | One page per tool or per platform | (a) Per platform, tools as sections or content tabs. (b) Per tool (Terraform, GitHub Actions, …). | **(a).** What an instance needs differs by platform, not by tool; per tool would repeat the App Service facts on three pages. **Agreed 2026-12-21.** |
| D4 | What the pages install | (a) The agent and `logctl`. (b) `logctl` only (the issue's wording). (c) (a), plus the hub: Terraform for a VM with cloud-init, and a Kustomize base for AKS. | **(c).** The install is the six steps of Set up a hub and scripts cleanly; the provisioning is plain Azure, shown only as far as the hub needs. Managed instances need the token and pins anyway, so the secret handling (D11) is shared. Costs one more Azure run (a hub built from Terraform). **Agreed 2026-12-21.** |
| D5 | How the snippets stay right | (a) Real files in `examples/deploy/`, included into the pages with `--8<--`, checked in CI (`terraform fmt -check` + `validate`, `kubeconform` on the manifests, `actionlint` on the workflow), and each run once on Azure and kind before merge. (b) Snippets only in the Markdown, run once by hand. | **(a).** The guide's rule is that examples come from a real run; CI keeps them parsing after provider and API changes. The Azure run reuses the paused test environments (no new resources beyond a storage account). **Agreed 2026-12-21.** |
| D6 | Where a script downloads the release | (a) Maven Central (`org.logaperture:logaperture`, zip), with its `.sha1`/`.asc`. (b) The GitHub release asset. (c) Both, Central first. | **(c).** Central is immutable and is what corporate mirrors (Artifactory, Nexus) proxy; GitHub is simpler for a quick try. Each example takes a version variable and checks a SHA-256. **Agreed 2026-12-21.** |
| D7 | Where the agent lives on App Service, and how upgrades work | (a) Agent in the app's package; `logctl` in the shared place, upgraded independently (any same-major pair works). (b) Both from `/home/logaperture`; upgrade unpacks over it. (c) Versioned directories under `/home/logaperture/<version>`. | **(a).** The agent then moves with the application's own deploys, and replacing a jar under running JVMs (b) can crash them. `logctl` is safe to replace: unpack to a temporary directory, then rename. (c) breaks the known path or needs symlinks, which `/home`'s SMB share doesn't give reliably. **Agreed 2026-12-21.** |
| D8 | Ansible and plain servers | (a) Out of 1.1.0, a follow-up issue on `1.x`. (b) In. | **(a).** No `--target` platform uses it yet; file it so it isn't lost. Filed as [#516](https://github.com/ddeuchert/logaperture/issues/516). **Agreed 2026-12-21.** |
| D9 | Publish a Helm chart or Terraform module | (a) No, examples only. (b) Yes. | **(a).** A published module is a product with its own versioning and support; examples to copy answer the issue. **Agreed 2026-12-21.** |
| D10 | Kudu push method in pipelines | (a) `az webapp deploy --type zip --target-path /home/logaperture` (b) The Kudu `api/zip` endpoint with `curl` and an Entra token. | **(a), with (b) noted** for runners without `az`. `az` is in both hosted runners and handles auth; `--basic-auth Disabled` apps (as in our examples) rule out publishing-profile credentials. Verified 2026-12-21 on the App Service test environment: `--type zip --target-path /home/logaperture --clean true --restart false` unpacks there without restarting the app, `bin/logctl` stays executable, and a rerun replaces it; `--track-status false` is needed, or `az` waits for a site start that never comes. **Agreed 2026-12-21.** |
| D11 | Where the hub's keys and join token live | (a) Azure Key Vault: the keys generated in the vault, the token stored once by the operator (`az keyvault secret set`); the hub VM reads them with its managed identity, App Service instances through a Key Vault reference, AKS through the Secrets Store CSI driver. Terraform only names them. (b) Generated on the VM by cloud-init; the operator copies the pins and token out. (c) Generated by Terraform (`tls_private_key`, `random_password`). | **(a).** Nothing secret lands in Terraform's state (c puts the private keys and token there in plain text), and nothing is copied by hand (b). The pins are public and come out as outputs. To verify: that a Key Vault-generated EC P-256 certificate, downloaded as PKCS#12, is a keystore the hub accepts, and how its pin is computed from Terraform. **Agreed 2026-12-21.** |

## Testing

- CI: `.github/scripts/check-deploy-examples.sh`, in `ci.yml`'s `azure-examples` job, runs the static
  checks in D5 on `examples/deploy/`: copyright headers, the Dockerfiles' version and checksum
  arguments, `kubectl kustomize`, `kubeconform` (v0.8.0, checksum-pinned in `ci.yml`, with the CRDs catalog for
  the SecretProviderClass), and `terraform fmt -check` and `validate`.
- By hand before merge: each App Service path applied to the paused App Service test environment
  (`examples/azure/app-service`), each Kubernetes path on kind and once on the AKS test environment;
  the hub built from the Terraform on a new VM, with the test app's instances joining it, and the
  cloud-init rerun once to show it changes nothing on set-up storage;
  `logctl status --target` output on the pages is captured from those runs.
- The docs build (`mkdocs build --strict`) for the new section and links.

## Slices

One PR: the three pages, `examples/deploy/`, the CI check, the links and the changelog.
