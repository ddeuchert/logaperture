# LogAperture Hub examples

Starting points for running LogAperture Hub, the service that manages fleets of instances.
They are examples, not a supported installer: adapt the paths, names and sizes to your own setup,
with whatever tools you deploy with. The guide explains each setting:
<https://logaperture.org/fleets/set-up-a-hub/> and <https://logaperture.org/fleets/set-up-a-hub-on-aks/>.

| Folder | What |
|---|---|
| `systemd/` | A unit for a Linux host: restarts the hub on failure, never after exit 2. |
| `container/` | A Dockerfile that builds an image from the unpacked release. LogAperture publishes no image. |
| `aks/hub/` | The hub on AKS: its namespace, a retained Azure Disk, the config, a StatefulSet with one replica, an internal load balancer, and a Role for its operators. `kubectl apply -k`. |
| `aks/example-node/` | A managed service's Deployment, joining fleet `orders`. |
| `kind/` | The AKS example on a local `kind` cluster, as LogAperture checks it. |
