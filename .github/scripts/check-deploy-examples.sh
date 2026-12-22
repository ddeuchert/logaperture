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

# Checks examples/deploy without a cloud or a cluster (doc/specs/deployment-how-tos.md, D5): every file has its
# copyright header, the Dockerfiles take the release's version and checksum, and the Kubernetes examples build with
# kustomize (and pass kubeconform, where it is installed), and the Terraform is formatted and validates. The guide includes these files, so a change here shows there.
set -euo pipefail
cd "$(dirname "$0")/../.."
failed=0
bad() { echo "FAIL  $1"; failed=1; }

mapfile -t files < <(git ls-files -co --exclude-standard examples/deploy)
[ ${#files[@]} -gt 0 ] || { echo "no files under examples/deploy" >&2; exit 1; }

for f in "${files[@]}"; do
  case "$f" in */.gitignore) ;; *) grep -q 'Copyright [0-9]\{4\} David Deuchert' "$f" || bad "$f has no copyright header" ;; esac
  case "$f" in
    *.sh) bash -n "$f" || bad "$f has a syntax error" ;;
    */Dockerfile)
      grep -q 'sha256sum -c' "$f" || bad "$f doesn't check the zip's SHA-256"
      grep -q '^ARG LOGAPERTURE_VERSION$' "$f" || bad "$f doesn't take LOGAPERTURE_VERSION" ;;
  esac
done

if command -v kubectl > /dev/null; then
  for k in $(git ls-files -co --exclude-standard 'examples/deploy/*kustomization.yaml'); do
    d=$(dirname "$k")
    out=$(kubectl kustomize "$d") || { bad "$d doesn't build"; continue; }
    if command -v kubeconform > /dev/null; then
      # Kubernetes' own schemas, and the CRDs catalog for the SecretProviderClass of the hub on AKS.
      kubeconform -strict -summary -schema-location default \
          -schema-location 'https://raw.githubusercontent.com/datreeio/CRDs-catalog/main/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json' \
          - <<< "$out" || bad "$d fails kubeconform"
    fi
  done
  command -v kubeconform > /dev/null || echo "SKIP  kubeconform: it isn't installed"
else
  echo "SKIP  the Kubernetes examples: kubectl isn't installed"
fi
if command -v terraform > /dev/null; then
  for d in $(git ls-files -co --exclude-standard 'examples/deploy/*.tf' | xargs -r -n1 dirname | sort -u); do
    terraform fmt -check -diff "$d" > /dev/null || bad "$d isn't formatted: run terraform fmt"
    data=$(mktemp -d)
    { TF_DATA_DIR=$data terraform -chdir="$d" init -backend=false -input=false > /dev/null \
        && TF_DATA_DIR=$data terraform -chdir="$d" validate -no-color > /dev/null; } || bad "$d doesn't validate"
    rm -rf "$data" "$d/.terraform.lock.hcl"
  done
else
  echo "SKIP  the Terraform examples: terraform isn't installed"
fi
[ $failed = 0 ] && echo "PASS  ${#files[@]} files under examples/deploy"
exit $failed
