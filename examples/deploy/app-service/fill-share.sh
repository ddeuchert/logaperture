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

# Puts logctl on the Azure Files share that terraform/ mounts into each app at /mnt/logaperture
# (https://logaperture.org/deploy/app-service/). Run it once after terraform apply, and again to
# upgrade; the apps see the new files at once, with no restart.
#
#   LOGAPERTURE_VERSION=<version> LOGAPERTURE_SHA256=<sha256> ./fill-share.sh <storage-account> [<share>]
#
# Needs az, signed in with rights to the storage account's keys, and curl, unzip and sha256sum.
# LOGAPERTURE_URL takes the zip from elsewhere: a mirror of Maven Central, or the GitHub release.
set -euo pipefail
[ $# -ge 1 ] || { echo "usage: $0 <storage-account> [<share>]" >&2; exit 2; }
account=$1 share=${2:-logaperture}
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

# --8<-- [start:upload]
key=$(az storage account keys list -n "$account" --query '[0].value' -o tsv)
az storage file upload-batch --account-name "$account" --account-key "$key" \
    --destination "$share" --source "$work/logctl" --no-progress -o none
# --8<-- [end:upload]
echo "logctl $LOGAPERTURE_VERSION is on share $share of $account, at /mnt/logaperture/bin/logctl in each app."
