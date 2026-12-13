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

# What is running, how to reach it (Postman, SSH, logs), and the rough cost. Changes nothing.
. "$(dirname "$0")/env.sh"
load
p=$(power) || p=
cat <<EOF

App Service test environment$([ "${READY:-0}" = 1 ] || echo ": NOT FINISHED, run ./setup.sh again")
  Resource group   $RG ($LOCATION)
  Hub VM           ${p:-unknown}$([ "$p" = deallocated ] && echo " (paused: ./resume.sh starts it)")
$([ "$p" = running ] && logctl_hub list fleets 2> /dev/null | sed 's/^/  /')

Postman: set the collection's baseUrl variable to
  ${URL:-(not created yet)}

SSH to the hub's VM: ./ssh.sh, or with your own client
  Host      ${VM_IP:-(not created yet)}
  Port      22
  User      azureuser
  Key file  $state/ssh_key
  ssh -i $state/ssh_key -o UserKnownHostsFile=$state/known_hosts azureuser@${VM_IP:-}
Then, on the VM:
  sudo -u logaperture-hub logctl --fleet $FLEET status

Logs: workspace $LOGS, then Logs > Queries > Shop
  $(logs_link)

$(ip_warning)
$(estimate)
EOF
