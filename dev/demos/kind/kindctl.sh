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

# The fleet demos' Kubernetes cluster (doc/specs/demo-recordings.md stories 9-11, F1, F10): a local kind cluster
# with LogAperture Hub (examples/hub/kind, from this build's release zip) and the demo shop twice, as a fleet the hub
# manages (namespace fleet-demo) and without a hub, for --target (namespace shop). Kept between recordings.
#
#   kindctl.sh up       create or update it (about two minutes the first time); needs ./mvnw install first
#   kindctl.sh status   what is running
#   kindctl.sh down     delete the cluster and its keys
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../../.." && pwd)
CLUSTER=logaperture-demos
state=$here/state

say() { printf '%s %s\n' "$(date +%H:%M:%S)" "$*"; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
kc() { kubectl --context "kind-$CLUSTER" --request-timeout=60s "$@"; }
hub() { kc -n logaperture-hub "$@"; }
logctl_hub() { hub exec logaperture-hub-0 -c hub -- logctl "$@"; }

keys() {
  [ -f "$state/pins" ] && return 0
  say "Making the hub's keys and a join token"
  mkdir -p "$state"; chmod 700 "$state"
  head -c 32 /dev/urandom | base64 | tr -d '=+/' > "$state/join-tokens"
  local k pin pins=""
  for k in hub hub-spare; do
    head -c 32 /dev/urandom | base64 | tr -d '=+/' > "$state/$k.p12.password"
    keytool -genkeypair -alias hub -keyalg EC -groupname secp256r1 -dname CN=demo-hub -validity 3650 -storetype PKCS12 \
      -keystore "$state/$k.p12" -storepass:file "$state/$k.p12.password" > /dev/null 2>&1 || die "keytool couldn't make $k.p12"
    pin=$(keytool -exportcert -alias hub -keystore "$state/$k.p12" -storepass:file "$state/$k.p12.password" -rfc 2> /dev/null \
      | openssl x509 -pubkey -noout | openssl pkey -pubin -outform DER | openssl dgst -sha256 -binary | base64)
    [ ${#pin} = 44 ] || die "couldn't work out the pin of $k.p12"
    pins+="$pin "
  done
  echo "$pins" > "$state/pins"
}

images() {
  local zip b release
  zip=$(ls "$root"/logaperture-dist/target/logaperture-*.zip 2> /dev/null | head -1)
  [ -n "$zip" ] || die "no release zip: run ./mvnw install -DskipTests first"
  [ -d "$root/logaperture-sample-war/target/classes/org/logaperture/sample" ] || die "the sample isn't built: run ./mvnw install -DskipTests first"
  b=$state/build; rm -rf "$b"; mkdir -p "$b/shop/lib" "$b/shop/classes"
  unzip -q "$zip" -d "$b/release"; release=$(echo "$b"/release/*)
  say "Building the hub's image from $(basename "$zip")"
  docker build -q -t logaperture-hub:dev -f "$release/examples/hub/container/Dockerfile" "$release" > /dev/null
  say "Building the demo shop's image"
  cp -r "$root/logaperture-sample-war/target/classes/." "$b/shop/classes/"
  cp "$root/logaperture-agent/target/logaperture-agent.jar" "$root/logaperture-cli/target/logaperture-cli.jar" "$b/shop/"
  cp "$here/shop/Dockerfile" "$here/shop/logctl" "$here/shop/logging.properties" "$b/shop/"
  local v; v=$(sed -n 's|.*<slf4j.version>\(.*\)</slf4j.version>.*|\1|p' "$root/pom.xml")
  for a in slf4j-api slf4j-jdk14; do
    "$root/mvnw" -q -f "$root/pom.xml" -N dependency:copy -Dartifact=org.slf4j:$a:$v -DoutputDirectory="$b/shop/lib" \
      || die "couldn't get org.slf4j:$a:$v"
  done
  docker build -q -t logaperture-demo-shop:dev "$b/shop" > /dev/null
  say "Loading both into the cluster"
  kind load docker-image logaperture-hub:dev logaperture-demo-shop:dev --name "$CLUSTER" > /dev/null
}

install_hub() {
  say "Installing the hub"
  kc create namespace logaperture-hub --dry-run=client -o yaml | kc apply -f - > /dev/null
  hub create secret generic logaperture-hub-keys --from-file=hub.p12="$state/hub.p12" \
    --from-file=hub.p12.password="$state/hub.p12.password" --from-file=join-tokens="$state/join-tokens" \
    --dry-run=client -o yaml | kc apply -f - > /dev/null
  kc apply -k "$root/examples/hub/kind" > /dev/null
  hub rollout restart statefulset/logaperture-hub > /dev/null # takes a rebuilt image
  local i out
  for i in $(seq 60); do logctl_hub hub status > /dev/null 2>&1 && break; sleep 3; done
  hub exec logaperture-hub-0 -c hub -- mkdir -p /var/lib/logaperture-hub/disk/state
  out=$(logctl_hub hub setup --yes 2>&1) || case $out in *"already set up"*|*"it is serving"*) ;; *) die "hub setup: $out" ;; esac
  out=$(logctl_hub hub serve 2>&1) || case $out in *"already serving"*) ;; *) die "hub serve: $out" ;; esac
  hub rollout status statefulset/logaperture-hub --timeout=300s > /dev/null || die "the hub didn't start"
}

shop() { # <namespace> <agent argument> <replicas>
  sed "s|@NS@|$1|g; s|@AGENT@|$2|; s|@REPLICAS@|$3|" "$here/shop/shop.yaml" | kc apply -f - > /dev/null
}

install_shops() {
  local pins hubarg p
  read -r -a pins < "$state/pins"
  hubarg="=--hub=https://logaperture-hub.logaperture-hub.svc:8443/?fleet=shop"
  for p in "${pins[@]}"; do hubarg+=",--hub-pin=sha256/$p"; done
  hubarg+=",--hub-token-file=/run/secrets/logaperture/join-token"
  say "Installing the shop: managed by the hub in fleet-demo, and without a hub in shop"
  kc create namespace fleet-demo --dry-run=client -o yaml | kc apply -f - > /dev/null
  kc -n fleet-demo create secret generic logaperture-join --from-file=join-token="$state/join-tokens" \
    --dry-run=client -o yaml | kc apply -f - > /dev/null
  shop fleet-demo "$hubarg" 3
  shop shop "" 0
  kc -n fleet-demo rollout restart statefulset/shop > /dev/null
  kc -n fleet-demo rollout status statefulset/shop --timeout=300s > /dev/null || die "the shop's pods didn't start"
  local i n=0
  for i in $(seq 40); do
    n=$(logctl_hub --json list fleets 2> /dev/null | jq -r '[.fleets[] | select(.name == "shop") | .nodes] | add // 0' 2> /dev/null || echo 0)
    [ "${n:-0}" -ge 3 ] && break; sleep 3
  done
  [ "${n:-0}" -ge 3 ] || die "only ${n:-0} of 3 instances joined fleet shop"
}

up() {
  local t; for t in kind kubectl docker keytool openssl unzip jq; do command -v $t > /dev/null || die "$t isn't installed"; done
  if ! kind get clusters 2> /dev/null | grep -qx "$CLUSTER"; then
    say "Creating the kind cluster $CLUSTER"; kind create cluster --name "$CLUSTER" --config "$here/cluster.yaml" > /dev/null
  fi
  keys; images; install_hub; install_shops
  say "Ready: fleet shop has 3 instances (namespace fleet-demo); namespace shop has the unmanaged shop, scaled to 0"
}

status() {
  kind get clusters 2> /dev/null | grep -qx "$CLUSTER" || { echo "no cluster $CLUSTER: run $0 up"; return 0; }
  kc get pods -A -l 'app.kubernetes.io/name in (shop,logaperture-hub)' 2> /dev/null || true
  logctl_hub list fleets 2> /dev/null || true
}

down() {
  kind delete cluster --name "$CLUSTER" > /dev/null 2>&1 || true
  rm -rf "$state"; say "Deleted the cluster $CLUSTER and its keys"
}

case "${1:-}" in
  up) up ;; status) status ;; down) down ;;
  *) echo "usage: $0 up | status | down" >&2; exit 2 ;;
esac
