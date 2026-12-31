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

# The App Service environment: the hub on a Linux VM, the shop on three App Service instances. Read by the scripts here.
env=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
. "$env/../shared/common.sh"
HUB_IP=10.60.2.10 HUB_PORT=8443   # the VM's private address, which the shop's instances connect to
PRICE_FIXED=0.061                 # three B1 instances, the VM's disks and IP address
PRICE_ON=0.10                     # the VM's compute (D2s_v4)

ssh_options=(-i "$state/ssh_key" -o UserKnownHostsFile="$state/known_hosts" -o StrictHostKeyChecking=accept-new -o ConnectTimeout=10 -o ServerAliveInterval=30)
vm() { ssh -n "${ssh_options[@]}" -o BatchMode=yes "azureuser@$VM_IP" "$@"; }
to_vm() { scp -q "${ssh_options[@]}" -o BatchMode=yes "${@:2}" "azureuser@$VM_IP:$1"; }
logctl_hub() { vm "sudo -u logaperture-hub logctl $(printf '%q ' "$@")"; }
power() { azc vm get-instance-view -g "$RG" -n hub-vm --query "instanceView.statuses[?starts_with(code,'PowerState/')].code | [0]" -o tsv 2> "$state/last-error" | sed 's|^PowerState/||'; }
wait_ssh() {
  local i; for i in $(seq 30); do vm true 2> "$state/last-error" && return 0; sleep 10; done
  die "couldn't reach the VM with SSH: $(tail -1 "$state/last-error")"
}
start_vm() {
  local p; p=$(power) && [ -n "$p" ] || die "couldn't read the VM's state: $(tail -1 "$state/last-error")"
  if [ "$p" != running ]; then say "Starting the hub's VM"; azc vm start -g "$RG" -n hub-vm -o none; fi
  now_on; wait_ssh
}
has_rule() { # <address> <scm-site true|false>: whether the address's access rule is there. A rerun may find it already
  local list=ipSecurityRestrictions; [ "$2" = false ] || list=scmIpSecurityRestrictions
  [ -n "$(azc webapp config access-restriction show -g "$RG" -n "$APP" --query "$list[?name=='ip-${1//./-}'].name" -o tsv)" ]
}
let_in() { # <address>: may reach the shop and its deployment site
  local scm; for scm in false true; do
    has_rule "$1" $scm \
      || azc webapp config access-restriction add -g "$RG" -n "$APP" --rule-name "ip-${1//./-}" --action Allow --ip-address "$1/32" --priority 100 --scm-site $scm -o none
  done
}
follow_ip() {
  local ip scm; ip=$(operator_ip) || die "stopped before letting any address in"
  [ "$ip" != "$OP_IP" ] || return 0
  say "Your IP address changed from $OP_IP to $ip. Letting only the new one in"
  azc network nsg rule update -g "$RG" --nsg-name hub-nsg -n ssh --source-address-prefixes "$ip/32" -o none
  let_in "$ip"
  for scm in false true; do
    ! has_rule "$OP_IP" $scm \
      || azc webapp config access-restriction remove -g "$RG" -n "$APP" --rule-name "ip-${OP_IP//./-}" --scm-site $scm -o none
  done
  save OP_IP "$ip"
}

install_hub() {
  say "Installing the hub and logctl on the VM"
  vm 'rm -rf /tmp/hub-install && mkdir -m 700 /tmp/hub-install'
  to_vm /tmp/hub-install/ "$dist/logaperture.zip" "$env/vm/install.sh" "$state/hub.p12" "$state/hub.p12.password" "$state/join-tokens"
  vm 'sudo bash /tmp/hub-install/install.sh'
  [ "${HUB_SET_UP:-0}" = 1 ] || set_up_hub
}
install_shop() {
  say "Deploying the shop"
  cp "$env/startup.sh" "$dist/shop/"; rm -f "$dist/shop.zip"
  jar --create --no-manifest --file "$dist/shop.zip" -C "$dist/shop" .
  local try; for try in 1 2 3; do # a new app's deployment site can take a while to be ready
    azc webapp deploy -g "$RG" -n "$APP" --src-path "$dist/shop.zip" --type zip --restart true --track-status false -o none && break
    [ "$try" != 3 ] || die "couldn't deploy the shop"
    say "That didn't work. Trying again in a minute"; sleep 60
  done
  # App Service doesn't let the instances it replaces say goodbye, so the fleet counts them for another 90 seconds.
  wait_fleet 120
}
queries() {
  # App Service sets a console line's level from its stream: "Informational" for stdout, "Error" for stderr, one row a
  # line. So the level, logger and instance come from the line. A stack trace's lines have only Azure's Host, so theirs
  # comes from the other lines of the same Host.
  query shop_logs "0. shop_logs (function the others use)" 'let lines = AppServiceConsoleLogs
| extend P = extract_all(@"^\d{4}-\d\d-\d\d [0-9:,]+ (\S+) +([A-Z]+) +\[([^\]]+)\] \([^)]*\) (.*)$", ResultDescription)[0]
| extend Node = tostring(P[0]), LogLevel = tostring(P[1]), Logger = tostring(P[2]), Message = tostring(P[3]);
let hosts = lines | where isnotempty(Node) | summarize arg_max(TimeGenerated, Node) by Host | project Host, Instance = Node;
lines | lookup kind=leftouter hosts on Host
| project TimeGenerated, Instance, LogLevel, Logger, Message = iff(isempty(Node), ResultDescription, Message), Line = ResultDescription, Host' --func-alias shop_logs
  shared_queries
  query shop_http "8. Requests per instance (load balancing)" 'AppServiceHTTPLogs
| where TimeGenerated > ago(1h) and UserAgent != "AlwaysOn"
| summarize Requests = count() by ComputerName, ScStatus
| order by ComputerName asc'
}
