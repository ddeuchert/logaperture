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

# logctl on the hub: ./logctl.sh --fleet shop status. Without arguments, a shell in the hub's pod.
. "$(dirname "$0")/env.sh"
load
t=-i; [ ! -t 0 ] || t=-it
if [ $# = 0 ]; then set -- bash; else set -- logctl "$@"; fi
exec kubectl --kubeconfig "$state/kubeconfig" -n logaperture-hub exec $t logaperture-hub-0 -c hub -- "$@"
