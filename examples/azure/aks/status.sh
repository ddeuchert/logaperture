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

# What is running, how to reach it (Postman, logctl, logs), and the rough cost. Changes nothing.
. "$(dirname "$0")/env.sh"
load
p=$(power) || p=unknown
cat <<EOF

AKS test environment$([ "${READY:-0}" = 1 ] || echo ": NOT FINISHED, run ./setup.sh again")
  Resource group   $RG ($LOCATION)
  Cluster          $p$([ "$p" = Stopped ] && echo " (paused: ./resume.sh starts it)")
$([ "$p" = Running ] && { echo; kc -n shop get pods; echo; logctl_hub list fleets; } 2> /dev/null | sed 's/^/  /')

Postman: set the collection's baseUrl variable to
  ${URL:-(not created yet)}

logctl on the hub (it runs in a pod, so there is no VM to SSH into): ./logctl.sh --fleet $FLEET status, or
  kubectl --kubeconfig $state/kubeconfig -n logaperture-hub exec logaperture-hub-0 -- logctl --fleet $FLEET status
A shell in the hub's pod: ./logctl.sh

Logs: workspace $LOGS, then Logs > Queries > Shop
  $(logs_link)

$(ip_warning)
$(estimate)
EOF
