# Deployment how-tos: installing LogAperture with the tools teams already use

Status: **draft, in review.** Decisions D1 to D10 below are open. Release `1.1.0`.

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

Guide pages this changes: a new **Deploy** section (`deploy/index.md`, `deploy/app-service.md`,
`deploy/kubernetes.md`), links to it from `how-to/several-instances.md` and
`fleets/managed-instances.md`, and the changelog.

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
- The files the pages show, kept in `examples/deploy/` and checked in CI (D5).

Out:

- Ansible and plain Linux servers (D8). Installing on a server is already the
  [Install](../../guide/get-started/install-plain-jvm.md) pages; a role adds little.
- A Helm chart or Terraform module published as a product (D9).
- Installing the hub itself: [`fleets/set-up-a-hub.md`](../../guide/fleets/set-up-a-hub.md) and
  [`set-up-a-hub-on-aks.md`](../../guide/fleets/set-up-a-hub-on-aks.md) already cover it.
- Any code change. `--remote-logctl`, the known paths and the agent options stay as they are.

## The pages

### `deploy/index.md`: what an instance needs

A short page every tool page links back to:

- **The agent jar**, where the application's `-javaagent` points, at the same major version as the
  `logctl` that talks to it ([versioning](../logaperture-spec.md), §11.1).
- **`logctl` and a JDK**, only if you use `--target` (or run `logctl` in a shell on the instance).
  The known paths: `/home/logaperture/bin/logctl`, `/mnt/logaperture/bin/logctl`, or `logctl` on the
  container's `PATH`.
- **For a managed instance**, the join token as a file and the hub options, linking to
  [Start managed instances](../../guide/fleets/managed-instances.md).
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
5. Checking it: `logctl status --target appservice:<rg>/<app>`.

### `deploy/kubernetes.md`

1. **In the image:** `COPY` (or a multi-stage `ADD` of the release) into `/opt/logaperture`, `logctl`
   on `PATH`, the `-javaagent` in `JAVA_TOOL_OPTIONS` or the command line. Keeps agent and `logctl` at
   one version, and is the recommendation.
2. **From an init container**, when the image can't change: an init container that unpacks the release
   into an `emptyDir` mounted into the application container, plus `JAVA_TOOL_OPTIONS`. Shown as plain
   YAML and as a Kustomize patch.
3. Checking it: `logctl status --target k8s:<ns>/deploy/<name>`.

## Decisions

| # | Question | Options | Recommendation |
|---|---|---|---|
| D1 | Which tools for 1.1.0 | (a) App Service via Terraform and pipelines, Kubernetes via image and init container. (b) (a) plus Ansible. (c) Kubernetes only, App Service later. | **(a).** These are the platforms `--target` and the hub support today, and the tools the issue names for them. Ansible fits servers, which the Install pages cover (D8). |
| D2 | Where the pages go | (a) A new top-level **Deploy** section after Get started. (b) Under How-to. (c) Under Manage a fleet. | **(a).** They serve `--target` and the hub alike, and a platform team looks for "deploy", not a task name. How-to is already 13 pages. |
| D3 | One page per tool or per platform | (a) Per platform, tools as sections or content tabs. (b) Per tool (Terraform, GitHub Actions, …). | **(a).** What an instance needs differs by platform, not by tool; per tool would repeat the App Service facts on three pages. |
| D4 | What the pages install | (a) The agent and `logctl`. (b) `logctl` only (the issue's wording). | **(a).** A team setting up an app needs both, and placing them is related (D7). Hub options stay on Start managed instances, linked. |
| D5 | How the snippets stay right | (a) Real files in `examples/deploy/`, included into the pages with `--8<--`, checked in CI (`terraform fmt -check` + `validate`, `kubeconform` on the manifests, `actionlint` on the workflow), and each run once on Azure and kind before merge. (b) Snippets only in the Markdown, run once by hand. | **(a).** The guide's rule is that examples come from a real run; CI keeps them parsing after provider and API changes. The Azure run reuses the paused test environments (no new resources beyond a storage account). |
| D6 | Where a script downloads the release | (a) Maven Central (`org.logaperture:logaperture`, zip), with its `.sha1`/`.asc`. (b) The GitHub release asset. (c) Both, Central first. | **(c).** Central is immutable and is what corporate mirrors (Artifactory, Nexus) proxy; GitHub is simpler for a quick try. Each example takes a version variable and checks a SHA-256. |
| D7 | Where the agent lives on App Service, and how upgrades work | (a) Agent in the app's package; `logctl` in the shared place, upgraded independently (any same-major pair works). (b) Both from `/home/logaperture`; upgrade unpacks over it. (c) Versioned directories under `/home/logaperture/<version>`. | **(a).** The agent then moves with the application's own deploys, and replacing a jar under running JVMs (b) can crash them. `logctl` is safe to replace: unpack to a temporary directory, then rename. (c) breaks the known path or needs symlinks, which `/home`'s SMB share doesn't give reliably. |
| D8 | Ansible and plain servers | (a) Out of 1.1.0, a follow-up issue on `1.x`. (b) In. | **(a).** No `--target` platform uses it yet; file it so it isn't lost. |
| D9 | Publish a Helm chart or Terraform module | (a) No, examples only. (b) Yes. | **(a).** A published module is a product with its own versioning and support; examples to copy answer the issue. |
| D10 | Kudu push method in pipelines | (a) `az webapp deploy --type zip --target-path /home/logaperture` (b) The Kudu `api/zip` endpoint with `curl` and an Entra token. | **(a), with (b) noted** for runners without `az`. `az` is in both hosted runners and handles auth; `--basic-auth Disabled` apps (as in our examples) rule out publishing-profile credentials. To verify: that `--target-path` outside `wwwroot` works for type zip; if not, (b). |

## Testing

- CI: a job in the docs workflow (or `check-azure-examples.sh`) runs the static checks in D5 on
  `examples/deploy/`.
- By hand before merge: each App Service path applied to the paused App Service test environment
  (`examples/azure/app-service`), each Kubernetes path on kind and once on the AKS test environment;
  `logctl status --target` output on the pages is captured from those runs.
- The docs build (`mkdocs build --strict`) for the new section and links.

## Slices

One PR: the three pages, `examples/deploy/`, the CI check, the links and the changelog.
