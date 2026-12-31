# Deploy to Azure App Service

On Linux App Service with the built-in Java stack, LogAperture goes in two places:

- **The agent with the application.** It travels in the package you already deploy, so each
  deployment brings its own copy and a restart picks it up.
- **`logctl` where `logctl --target` looks for it**
  ([Run a command on several instances](../how-to/several-instances.md#azure-app-service)): in
  `/home/logaperture`, once per app, or on an Azure Files share mounted at `/mnt/logaperture`, once for
  many apps. `/home` is shared by every instance of an app and kept across deployments, and a share is
  shared by every app that mounts it, so one copy serves them all.

`logctl` works with any agent of the same major version, so the two are upgraded apart: the agent with
the application's next deployment, `logctl` when you run the install again. The files are in
[`examples/deploy/app-service/`](https://github.com/ddeuchert/logaperture/tree/develop/examples/deploy/app-service).

## 1. Deploy the agent with the application

Put `logaperture-agent.jar` from the [release](index.md#getting-the-release-in-a-script) into the zip
you deploy, next to the application's jar:

```
app.zip
├── app.jar
└── logaperture-agent.jar
```

and name it in the app's startup command:

```sh
az webapp config set -g orders-rg -n orders \
    --startup-file "java -javaagent:/home/site/wwwroot/logaperture-agent.jar \
        -Dlogaperture.home=/home/.logaperture -jar /home/site/wwwroot/app.jar"
az webapp deploy -g orders-rg -n orders --src-path app.zip --type zip
```

A deployment replaces `/home/site/wwwroot`, so the agent is always the one deployed with the
application. `-Dlogaperture.home` keeps LogAperture's state under `/home`, which App Service
keeps: the JVM runs as `root`, and `/root` is lost at every restart, `sticky` changes with it
([why](../reference/agent-options.md)). Don't put it in `JAVA_TOOL_OPTIONS`: App Service's SSH console starts JVMs too
([why](../fleets/managed-instances.md#give-the-agent-to-the-application-only)). For a
[managed instance](../fleets/managed-instances.md), the agent argument also takes the hub's address
and pins, and `--hub-token-env` with the app setting that holds the join token.

## 2. Put `logctl` in `/home/logaperture`

`install-logctl.sh` downloads the release, checks its SHA-256, and pushes `logctl` to
`/home/logaperture` through the app's deployment site (Kudu). It doesn't restart the app.

```sh
LOGAPERTURE_VERSION={{ logaperture.version }} LOGAPERTURE_SHA256=<sha256> \
    ./install-logctl.sh orders-rg orders
```

```
/tmp/tmp.cwgiQZZkFV/logaperture.zip: OK
logctl {{ logaperture.version }} is at /home/logaperture/bin/logctl on orders.
```

It needs `az`, signed in with rights to deploy to the app, as you already use for the application.
Add a slot's name as a third argument to install into a deployment slot. The step that does the work
is one `az` command; the rest prepares the zip it sends:

```sh
--8<-- "examples/deploy/app-service/install-logctl.sh:deploy"
```

`--clean true` empties `/home/logaperture` first, so an upgrade leaves no files of the old version
behind.

### From a pipeline

Run the same script from the pipeline you deploy with. Each example runs by hand, when you add an app or
upgrade LogAperture, and keeps the version and its SHA-256 in one place.

=== "GitHub Actions"

    The workflow signs in with OpenID Connect, so no secret is stored: only the ids of an Entra app
    registration or managed identity with a federated credential for the repository, as repository
    variables.

    ```yaml
    --8<-- "examples/deploy/app-service/github-actions.yml:body"
    ```

=== "Azure DevOps"

    The pipeline signs in through an Azure Resource Manager service connection.

    ```yaml
    --8<-- "examples/deploy/app-service/azure-pipelines.yml:body"
    ```

The identity needs the **Website Contributor** role on the app, or one that includes it.

### Once for many apps: an Azure Files share, with Terraform

When Terraform manages your apps, one storage account with a file share can hold `logctl` for all of
them. Terraform makes the share:

```hcl
--8<-- "examples/deploy/app-service/terraform/main.tf:share"
```

and each app mounts it at `/mnt/logaperture`, with this block in its `azurerm_linux_web_app`:

```hcl
--8<-- "examples/deploy/app-service/terraform/main.tf:mount"
```

Adding the mount restarts the app once. The example
[`main.tf`](https://github.com/ddeuchert/logaperture/blob/develop/examples/deploy/app-service/terraform/main.tf)
has both, with an app standing in for yours. Its `service_plan_id` must be spelled with
`serverFarms`, as the provider wants it; `az appservice plan show` prints `serverfarms`.

Terraform handles uploading files badly, so `fill-share.sh` puts `logctl` on the share after
`terraform apply`, from the same release download and check as `install-logctl.sh`:

```sh
LOGAPERTURE_VERSION={{ logaperture.version }} LOGAPERTURE_SHA256=<sha256> \
    ./fill-share.sh <storage-account>
```

```
/tmp/tmp.MaXJ1kSWsz/logaperture.zip: OK
logctl {{ logaperture.version }} is on share logaperture of logaperturetools, at /mnt/logaperture/bin/logctl in each app.
```

The upload itself is one `az` command:

```sh
--8<-- "examples/deploy/app-service/fill-share.sh:upload"
```

Run it again to upgrade: every app sees the new files at once, with no restart.

Two things to know about the share:

- **The mount uses the storage account's key**, and Terraform keeps that key in its state. Keep the
  state where only the people who deploy can read it, as for any other secret in it.
- **Every app that mounts the share can write to it**, since App Service mounts Azure Files read-write.
  Give the share to `logctl` alone, and mount it only into apps you trust with every other app's
  `logctl`.

## 3. Check it

```sh
logctl status --target appservice:orders-rg/orders
```

```
=== 0646918ae03050dd0b9ed42db27755d4afa6b1a1872f51de8292a644b3381cd5 ===
Instance: lw1sdlwk0003YX (Azure App Service, id 0646918ae03050dd0b9ed42db27755d4afa6b1a1872f51de8292a644b3381cd5)

Storm detection: disabled

No active overrides.

=== 59ed24a751a8dba3cf959441dad07d639780fe42583f0d1502d1e74f4e3dca08 ===
Instance: lw0sdlwk00044I (Azure App Service, id 59ed24a751a8dba3cf959441dad07d639780fe42583f0d1502d1e74f4e3dca08)

Storm detection: disabled

No active overrides.

=== b9972c7b5014a11146e04035fe1b8e55b22384befd7977a509e8dc0bac9e644f ===
Instance: lw1sdlwk0004E6 (Azure App Service, id b9972c7b5014a11146e04035fe1b8e55b22384befd7977a509e8dc0bac9e644f)

Storm detection: disabled

No active overrides.

3 of 3 instances done.
```

A managed instance refuses a direct `logctl`, `status` included: read it with `logctl --fleet` on the
hub's host instead.

## Custom containers

A custom container gets a shared `/home` only with the app setting
`WEBSITES_ENABLE_APP_SERVICE_STORAGE=true`. Without it, build the agent and `logctl` into the image as
on [Kubernetes](kubernetes.md#in-the-applications-image), and name `logctl` with `--remote-logctl`
if it isn't at one of the usual paths.
