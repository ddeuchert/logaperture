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

# Stops the cluster's nodes, so they cost nothing. The shop and the hub are off until ./resume.sh. Deletes nothing.
. "$(dirname "$0")/env.sh"
load
say "Stopping the cluster (a few minutes)"
[ "$(power)" = Stopped ] || azc aks stop -g "$RG" -n cluster -o none || die "Azure didn't stop it. IT MAY STILL COST MONEY: run ./pause.sh again"
p=$(power) || p=
[ "$p" = Stopped ] || die "the cluster is '$p', not Stopped. IT MAY STILL COST MONEY: run ./pause.sh again"
now_off
say "Paused. The registry, the disks and the IP addresses still cost money."
say "$(estimate)"
