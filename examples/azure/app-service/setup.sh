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
# Creates the App Service test environment in your Azure subscription, after showing the cost and asking. If it stops
# partway, run it again: it carries on from the step that failed. IT COSTS MONEY until ./teardown.sh.
. "$(dirname "$0")/env.sh"
options "$@"
need az curl jq unzip java keytool jar ssh scp ssh-keygen openssl git tar awk sha256sum
begin app-service "a Linux VM for the hub, three App Service instances (B1), a Log Analytics workspace"
trap 'stopped_early $?' EXIT
[ -n "${APP:-}" ] || save APP "logaperture-shop-$ID"

plan() { azc appservice plan create -g "$RG" -n plan -l "$LOCATION" --is-linux --sku B1 --number-of-workers $COUNT -o none; }
network() {
  azc network nsg create -g "$RG" -n hub-nsg -l "$LOCATION" -o none
  rule() { azc network nsg rule create -g "$RG" --nsg-name hub-nsg -n "$1" --priority "$2" --direction Inbound --access "$3" --protocol "$4" --source-address-prefixes "$5" --destination-port-ranges "$6" -o none; }
  rule ssh 100 Allow Tcp "$OP_IP/32" 22
  rule hub-from-shop 110 Allow Tcp 10.60.0.0/24 $HUB_PORT
  rule deny-other-vnet 200 Deny '*' VirtualNetwork '*'
  azc network vnet create -g "$RG" -n vnet -l "$LOCATION" --address-prefixes 10.60.0.0/16 -o none
  azc network vnet subnet create -g "$RG" --vnet-name vnet -n hub --address-prefixes 10.60.2.0/27 --network-security-group hub-nsg -o none
  azc network vnet subnet create -g "$RG" --vnet-name vnet -n shop --address-prefixes 10.60.0.0/24 --delegations Microsoft.Web/serverFarms -o none
}
hub_vm() {
  [ -f "$state/ssh_key" ] || ssh-keygen -q -t ed25519 -N '' -C logaperture-test -f "$state/ssh_key"
  azc vm create -g "$RG" -n hub-vm -l "$LOCATION" --image Ubuntu2404 --size "$VM_SIZE" --admin-username azureuser --ssh-key-values "$state/ssh_key.pub" \
    --vnet-name vnet --subnet hub --nsg "" --private-ip-address $HUB_IP --public-ip-sku Standard --storage-sku StandardSSD_LRS --data-disk-sizes-gb 4 -o none
  now_on
  save VM_IP "$(azc vm show -d -g "$RG" -n hub-vm --query publicIps -o tsv)"; [ -n "$VM_IP" ] || die "the VM has no public IP address"
}
prepare_vm() {
  wait_ssh; to_vm /tmp/prepare.sh "$env/vm/prepare.sh"; vm 'sudo bash /tmp/prepare.sh && rm -f /tmp/prepare.sh'
}
app() {
  azc webapp show -g "$RG" -n "$APP" -o none 2> /dev/null \
    || azc webapp create -g "$RG" -p plan -n "$APP" --runtime JAVA:21-java21 --startup-file 'sh /home/site/wwwroot/startup.sh' --https-only true --basic-auth Disabled -o none
  let_in "$OP_IP"
  azc webapp vnet-integration add -g "$RG" -n "$APP" --vnet vnet --subnet shop -o none
  azc webapp config set -g "$RG" -n "$APP" --always-on true --ftps-state Disabled -o none
  azc webapp log config -g "$RG" -n "$APP" --docker-container-logging filesystem -o none # for Log stream
  azc webapp update -g "$RG" -n "$APP" --client-affinity-enabled false -o none # or a browser would stay on one instance
  # Through a private file, so the token is never on a command line.
  jq -n --rawfile t "$state/join-tokens" --arg u "https://$HUB_IP:$HUB_PORT/?fleet=$FLEET" --arg p "sha256/$PIN" --arg s "sha256/$SPARE_PIN" \
    '{SHOP_HUB_URL:$u, SHOP_HUB_PIN:$p, SHOP_HUB_SPARE_PIN:$s, SHOP_JOIN_TOKEN:($t|rtrimstr("\n"))} | to_entries | map({name:.key, value:.value, slotSetting:false})' > "$state/settings.json"
  azc webapp config appsettings set -g "$RG" -n "$APP" --settings "@$state/settings.json" -o none; rm -f "$state/settings.json"
  save URL "https://$(azc webapp show -g "$RG" -n "$APP" --query defaultHostName -o tsv)"
}
logs() {
  workspace
  azc monitor diagnostic-settings create -n to-log-analytics --resource "$(azc webapp show -g "$RG" -n "$APP" --query id -o tsv)" --workspace "$(workspace_id)" \
    --logs '[{"category":"AppServiceConsoleLogs","enabled":true},{"category":"AppServicePlatformLogs","enabled":true},{"category":"AppServiceHTTPLogs","enabled":true}]' -o none
}
providers() { register Microsoft.Compute Microsoft.Network Microsoft.Web Microsoft.OperationalInsights Microsoft.Insights; }

get_logaperture; build_shop
step keys "Making the hub's key, a spare and a join token"
step providers "Registering Azure resource providers (free)"
step group "Creating resource group $RG"
# First, since Azure sometimes refuses it for hours after many plans were created: nothing else costs money by then.
step plan "Creating the App Service plan: $COUNT instances"
step network "Creating the network"
# Before the VM: App Service starts sending logs only some minutes after it is told to.
step app "Creating the app"
step logs "Creating the log workspace"
step queries "Saving the log queries"
step hub_vm "Creating the hub's VM"
step prepare_vm "Preparing the VM: a JDK and the hub's storage disk"
follow_ip; start_vm
install_hub; install_shop
save READY 1; trap - EXIT
say "Set up."
"$env/status.sh"
