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

# App Service's startup command. The agent goes on the application's own command, not in JAVA_TOOL_OPTIONS, and reads the
# join token from the app setting (guide: Start managed instances). Each instance's name on the hub is COMPUTERNAME, the host name.
set -eu
cd "$(dirname "$0")"
SHOP_NODE="${COMPUTERNAME:-$(printf '%.8s' "${WEBSITE_INSTANCE_ID:-local}")}"; export SHOP_NODE
export SHOP_SHARED="${SHOP_SHARED:-/home/shop-commands}"
agent="--hub=$SHOP_HUB_URL,--hub-pin=$SHOP_HUB_PIN,--hub-pin=$SHOP_HUB_SPARE_PIN,--hub-token-env=SHOP_JOIN_TOKEN"
exec java "-javaagent:logaperture-agent.jar=$agent" "-Dquarkus.http.port=${PORT:-80}" -jar quarkus-run.jar
