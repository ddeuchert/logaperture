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

# The control app's own startup command (issue #520): the sample shop exactly as the burn-in's app runs it,
# on the same App Service plan, but with no agent. Its metaspace is what the shop and Quarkus use alone.
set -eu
cd "$(dirname "$0")"
SHOP_NODE="${COMPUTERNAME:-$(printf '%.8s' "${WEBSITE_INSTANCE_ID:-local}")}"; export SHOP_NODE
export SHOP_SHARED="${SHOP_SHARED:-/home/shop-commands}"
exec java "-Dquarkus.http.port=${PORT:-80}" -jar quarkus-run.jar
