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

# Checks examples/azure without Azure (doc/specs/azure-test-environments.md T7): the scripts' syntax, the shop's manifests,
# and that no committed file holds a key or anything of a real environment or subscription. ci.yml also builds the shop.
set -euo pipefail
cd "$(dirname "$0")/../.."
failed=0
bad() { echo "FAIL  $1"; failed=1; }

# Committed files, and new ones that git would commit.
mapfile -t files < <(git ls-files -co --exclude-standard examples/azure)
[ ${#files[@]} -gt 0 ] || { echo "no files under examples/azure" >&2; exit 1; }

for f in "${files[@]}"; do
  case "$f" in
    *.sh) bash -n "$f" || bad "$f has a syntax error" ;;
    */state/*|*/settings.env|*.p12|*.password|*/join-tokens|*/kubeconfig) bad "$f must never be committed" ;;
  esac
done

none() { # <what> <extended regular expression> [allowed: an anchored pattern each match is tested against on its own]
  local hit found=""
  while IFS= read -r hit; do # file:line:match
    if [ -n "${3:-}" ] && [[ "${hit#*:*:}" =~ $3 ]]; then continue; fi
    found+="$hit"$'\n'
  done < <(grep -onHE -- "$2" "${files[@]}" || true)
  [ -z "$found" ] || { bad "$1 in a committed file:"; cut -c1-160 <<< "${found%$'\n'}"; }
}
none "a private key" 'BEGIN [A-Z ]*PRIVATE KEY'
none "a subscription id, or another UUID," '\b[0-9a-fA-F]{8}-([0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}\b'
none "a public IP address" '\b([0-9]{1,3}\.){3}[0-9]{1,3}\b' '^(10|127)\.[0-9.]+$|^0\.0\.0\.0$'
none "a real environment's host name" '\b[a-z0-9-]+\.(([a-z0-9]+\.)?cloudapp\.azure\.com|azurewebsites\.net|azurecr\.io)' '^example\.azurecr\.io$'
none "a real environment's name" '\blogaperture-(app-service|aks|shop|logs)-[0-9a-f]{8}\b|\blogaperturetest[0-9a-f]{8}\b'

if command -v kubectl > /dev/null; then
  kubectl kustomize examples/azure/aks/shop > /dev/null || bad "the shop's manifests don't build"
else
  echo "SKIP  the shop's manifests: kubectl isn't installed"
fi
[ $failed = 0 ] && echo "PASS  ${#files[@]} files under examples/azure"
exit $failed
