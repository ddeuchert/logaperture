#!/bin/sh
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

# The burn-in's startup command on each App Service instance (issue #518): starts the sampler beside the
# shop, then runs the shop's own startup.sh as before. burnin.sh deploy sets it; burnin.sh stop puts the
# shop's own command back.
dir=/home/burnin
mkdir -p "$dir"
inst=$(printf '%.8s' "${WEBSITE_INSTANCE_ID:-local}")
nohup sh "$dir/sampler.sh" "$inst" >> "$dir/sampler-$inst.log" 2>&1 &
exec sh /home/site/wwwroot/startup.sh
