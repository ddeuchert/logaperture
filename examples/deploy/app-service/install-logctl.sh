#!/usr/bin/env bash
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

# Puts logctl at /home/logaperture/bin/logctl on an App Service app, where logctl --target
# appservice:<group>/<app> finds it on every instance (https://logaperture.org/deploy/app-service/).
# /home is shared by the app's instances and kept across deployments, so this runs once per app
# and again to upgrade; it doesn't restart the app.
#
#   LOGAPERTURE_VERSION=<version> LOGAPERTURE_SHA256=<sha256> ./install-logctl.sh <resource-group> <app> [<slot>]
#
# Needs az, signed in with rights to deploy to the app, and curl, unzip, zip and sha256sum.
# LOGAPERTURE_URL takes the zip from elsewhere: a mirror of Maven Central, or the GitHub release.
set -euo pipefail
[ $# -ge 2 ] || { echo "usage: $0 <resource-group> <app> [<slot>]" >&2; exit 2; }
group=$1 app=$2 slot=${3:-}
: "${LOGAPERTURE_VERSION:?set LOGAPERTURE_VERSION}" "${LOGAPERTURE_SHA256:?set LOGAPERTURE_SHA256}"
url=${LOGAPERTURE_URL:-https://repo1.maven.org/maven2/org/logaperture/logaperture/$LOGAPERTURE_VERSION/logaperture-$LOGAPERTURE_VERSION.zip}

work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
curl -fsSL -o "$work/logaperture.zip" "$url"
echo "$LOGAPERTURE_SHA256  $work/logaperture.zip" | sha256sum -c -
unzip -q "$work/logaperture.zip" -d "$work"

# Only what logctl needs: its launcher and jar.
mkdir -p "$work/logctl/bin" "$work/logctl/lib"
cp "$work/logaperture-$LOGAPERTURE_VERSION/bin/logctl" "$work/logctl/bin/"
cp "$work/logaperture-$LOGAPERTURE_VERSION/lib/logaperture-cli.jar" "$work/logctl/lib/"
(cd "$work/logctl" && zip -qr "$work/logctl.zip" bin lib)

# --8<-- [start:deploy]
az webapp deploy -g "$group" -n "$app" ${slot:+--slot "$slot"} --src-path "$work/logctl.zip" \
    --type zip --target-path /home/logaperture --clean true --restart false --track-status false -o none
# --8<-- [end:deploy]
echo "logctl $LOGAPERTURE_VERSION is at /home/logaperture/bin/logctl on $app${slot:+ ($slot)}."
