# Deploy with your tools

The [Install](../get-started/install-plain-jvm.md) pages put LogAperture on one server by hand. A
clustered application has many instances, built and started by a pipeline, Terraform or a Kubernetes
manifest. The pages in this section show how to do the same there, step by step, with files you can
copy. Each one has been run as shown.

| Platform | How | Page |
|---|---|---|
| Kubernetes | In the application's image | [Kubernetes](kubernetes.md#in-the-applications-image) |
| Kubernetes | From an init container, without changing the image | [Kubernetes](kubernetes.md#from-an-init-container) |
| Azure App Service | The agent in the application's package, `logctl` from a script or pipeline (GitHub Actions, Azure DevOps) | [Azure App Service](app-service.md) |
| Azure App Service | `logctl` on an Azure Files share for many apps, with Terraform | [Azure App Service](app-service.md#once-for-many-apps-an-azure-files-share-with-terraform) |
| LogAperture Hub | On an Azure VM, with Terraform and Key Vault | [A hub, with Terraform](hub.md#on-an-azure-vm) |
| LogAperture Hub | On AKS, with its keys from Key Vault through the Secrets Store CSI driver | [A hub, with Terraform](hub.md#on-aks) |

The files are in [`examples/deploy/`](https://github.com/ddeuchert/logaperture/tree/develop/examples/deploy)
in LogAperture's repository.

## What an instance needs

- **The agent**, `logaperture-agent.jar`, where the application's `-javaagent` points. Put it on the
  application's own start command, not in `JAVA_TOOL_OPTIONS`, which every JVM in the container or
  host reads ([why](../fleets/managed-instances.md#give-the-agent-to-the-application-only)).
- **`logctl`**, only if you use [`--target`](../how-to/several-instances.md) or open a shell on the
  instance. `--target` looks for it on the container's `PATH` on Kubernetes, and at
  `/home/logaperture/bin/logctl` or `/mnt/logaperture/bin/logctl` on App Service; `--remote-logctl`
  names another place. `logctl` needs a JDK, not just a JRE.
- **For a managed instance**, the hub's address, its pins and the join token, as on
  [Start managed instances](../fleets/managed-instances.md).

`logctl` works with any agent of the same major version, so the two can be upgraded apart. Keeping
them in one image or package keeps them at one version.

## Getting the release in a script

The release zip is on Maven Central, as `org.logaperture:logaperture`, type `zip`:

```
https://repo1.maven.org/maven2/org/logaperture/logaperture/<version>/logaperture-<version>.zip
```

A Maven repository manager that mirrors Central (Artifactory, Nexus) serves it at the same path under
its own address. The [GitHub release]({{ logaperture.release_url }}) has the same zip.

Check what you download. The examples take the zip's SHA-256 as a parameter: copy it from
`logaperture-<version>.zip.sha256`, next to the zip on the GitHub release, once for each version you
deploy, rather than downloading the checksum from the same place as the zip each time.

The zip holds one folder, `logaperture-<version>/`. An instance needs two of its files, and a third for
`logctl`:

```
logaperture-<version>/bin/logctl
logaperture-<version>/lib/logaperture-agent.jar
logaperture-<version>/lib/logaperture-cli.jar
```
