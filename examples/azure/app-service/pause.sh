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

# Stops the hub's VM, so its compute costs nothing. The shop keeps running with the settings it has. Deletes nothing.
. "$(dirname "$0")/env.sh"
load
say "Stopping the hub's VM"
azc vm deallocate -g "$RG" -n hub-vm -o none || die "Azure didn't stop it. IT MAY STILL COST MONEY: run ./pause.sh again"
p=$(power) || p=
[ "$p" = deallocated ] || die "the VM is '$p', not deallocated. IT MAY STILL COST MONEY: run ./pause.sh again"
now_off
say "Paused. The App Service instances can't be paused, so they, the VM's disks and its IP address still cost money."
say "$(estimate)"
