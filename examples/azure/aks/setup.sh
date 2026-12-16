#!/bin/bash
# Copyright 2026 David Deuchert
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# Usage: ./setup.sh [--from-source] [--yes]
# Creates the AKS test environment in your Azure subscription, after showing the cost and asking. If it stops partway, run
# it again: it carries on from the step that failed. IT COSTS MONEY until ./teardown.sh.
. "$(dirname "$0")/env.sh"
options "$@"
need az curl jq unzip java keytool openssl git tar awk sha256sum kubectl docker
docker info > /dev/null 2>&1 || die "Docker isn't running, or you may not use it"
begin aks "an AKS cluster with $NODES nodes ($AKS_VM_SIZE), a container registry, a Log Analytics workspace"
trap 'stopped_early $?' EXIT
[ -n "${ACR:-}" ] || save ACR "logaperturetest$ID"

providers() { register Microsoft.ContainerService Microsoft.ContainerRegistry Microsoft.OperationalInsights Microsoft.OperationsManagement Microsoft.Insights; }
registry() { azc acr create -g "$RG" -n "$ACR" --sku Basic -o none; }
cluster() {
  # Only these two namespaces' logs, with pod lists and events: no performance counters.
  echo '{"interval":"5m","namespaceFilteringMode":"Include","namespaces":["shop","logaperture-hub"],"enableContainerLogV2":true,"streams":["Microsoft-ContainerLogV2","Microsoft-KubeEvents","Microsoft-KubePodInventory"]}' > "$state/collect.json"
  azc aks create -g "$RG" -n cluster -l "$LOCATION" --tier free --node-count $NODES --node-vm-size "$AKS_VM_SIZE" \
    --node-osdisk-type Managed --node-osdisk-size 32 --network-plugin azure --network-plugin-mode overlay --attach-acr "$ACR" --no-ssh-key \
    --enable-addons monitoring --workspace-resource-id "$(workspace_id)" --data-collection-settings "$state/collect.json" -o none
  now_on
}
access() {
  azc aks get-credentials -g "$RG" -n cluster --file "$state/kubeconfig" --overwrite-existing > /dev/null
  kc apply -f "$env/logs-config.yaml" > /dev/null
}

get_logaperture; build_shop
step keys "Making the hub's key, a spare and a join token"
step providers "Registering Azure resource providers (free)"
step group "Creating resource group $RG"
step registry "Creating the container registry"
step workspace "Creating the log workspace"
step cluster "Creating the cluster (5 to 10 minutes)"
step access "Getting access to the cluster"
step queries "Saving the log queries"
start_cluster; follow_ip
images; install_hub; install_shop
save READY 1; trap - EXIT
say "Set up."
"$env/status.sh"
