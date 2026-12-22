<!--
Copyright 2026 David Deuchert

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->
# Deployment examples

Files for putting LogAperture on the instances of a clustered application with the tools teams
already deploy with. The guide's Deploy section includes them and explains each step:
<https://logaperture.org/deploy/>. They are examples to copy and adapt, not a supported installer.

| Folder | What |
|---|---|
| `kubernetes/in-image/` | A Dockerfile stage that adds the agent and `logctl` to the application's image, and a Deployment with the agent on its command. |
| `kubernetes/init-container/` | An image of LogAperture alone, and a Kustomize patch whose init container copies it into a volume the application's container mounts. |

`.github/scripts/check-deploy-examples.sh` checks them in CI.
