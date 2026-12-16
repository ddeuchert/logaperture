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

# The AKS environment: the hub and the shop's three pods on a two-node cluster. Read by the scripts here.
env=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
. "$env/../shared/common.sh"
NODES=2
PRICE_FIXED=0.04   # the registry, the load balancers' IP addresses and the disks
PRICE_ON=0.192     # the two nodes' compute (D2s_v4)

kc() { kubectl --kubeconfig "$state/kubeconfig" --request-timeout=60s "$@"; }
hub() { kc -n logaperture-hub "$@"; }
logctl_hub() { hub exec logaperture-hub-0 -c hub -- logctl "$@"; }
power() { azc aks show -g "$RG" -n cluster --query powerState.code -o tsv 2> "$state/last-error"; }
start_cluster() {
  local p; p=$(power) || die "couldn't read the cluster's state: $(tail -1 "$state/last-error")"
  if [ "$p" != Running ]; then say "Starting the cluster (a few minutes)"; azc aks start -g "$RG" -n cluster -o none; fi
  now_on
}
follow_ip() {
  local ip; ip=$(operator_ip) || die "stopped before letting any address in"
  [ "$ip" != "$OP_IP" ] || return 0
  say "Your IP address changed from $OP_IP to $ip. Letting only the new one in"
  if [ -n "${URL:-}" ]; then kc -n shop patch service shop --type merge -p "{\"spec\":{\"loadBalancerSourceRanges\":[\"$ip/32\"]}}" > /dev/null; fi
  save OP_IP "$ip"
}

secret() { kc -n "$1" create secret generic "$2" "${@:3}" --dry-run=client -o yaml | kc apply -f - > /dev/null; }
node_platform() { # Azure's Arm sizes have a p after the vCPU count: D2ps_v5, D2pls_v5, B2pls_v2
  if [[ "$AKS_VM_SIZE" =~ ^Standard_[A-Za-z]+[0-9]+p ]]; then echo linux/arm64; else echo linux/amd64; fi
}
image() { # <name> <context folder> <Dockerfile>
  say "Building and pushing the image $1"
  { docker build -q --platform "$(node_platform)" -t "$REGISTRY/$1:$TAG" -f "$3" "$2" && docker push -q "$REGISTRY/$1:$TAG"; } > "$state/image.log" 2>&1 \
    || { tail -20 "$state/image.log"; die "couldn't build or push $1"; }
}
images() {
  TAG=$VERSION-$(date +%Y%m%d%H%M%S) REGISTRY=$ACR.azurecr.io b=$state/build
  rm -rf "$b"; mkdir -p "$b/shop" "$b/k8s-hub" "$b/k8s-shop"
  unzip -q "$dist/logaperture.zip" -d "$b/release"; release=$(echo "$b"/release/*)
  azc acr login -n "$ACR" > /dev/null || die "couldn't sign Docker in to the registry. Is Docker running?"
  image logaperture-hub "$release" "$release/examples/hub/container/Dockerfile"
  cp -r "$dist/shop/." "$b/shop/"; image shop "$b/shop" "$env/shop/Dockerfile"
}
# As guide/fleets/set-up-a-hub-on-aks.md says, from the release's own manifests.
install_hub() {
  say "Installing the hub"
  kc apply -f "$release/examples/hub/aks/hub/namespace.yaml" > /dev/null
  secret logaperture-hub logaperture-hub-keys --from-file=hub.p12="$state/hub.p12" --from-file=hub.p12.password="$state/hub.p12.password" --from-file=join-tokens="$state/join-tokens"
  cat > "$b/k8s-hub/kustomization.yaml" <<EOF
apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
resources: [../release/$(basename "$release")/examples/hub/aks/hub]
images: [{name: example.azurecr.io/logaperture-hub, newName: $REGISTRY/logaperture-hub, newTag: "$TAG"}]
EOF
  kc apply -k "$b/k8s-hub" > /dev/null
  if [ "${HUB_SET_UP:-0}" != 1 ]; then
    local i; for i in $(seq 60); do logctl_hub hub status > /dev/null 2>&1 && break; sleep 5; done
    hub exec logaperture-hub-0 -c hub -- mkdir -p /var/lib/logaperture-hub/disk/state
    set_up_hub
  fi
  hub rollout status statefulset/logaperture-hub --timeout=300s > /dev/null || die "the hub didn't start: $(logctl_hub hub status 2>&1 | tail -5)"
}
install_shop() {
  say "Installing the shop"
  kc create namespace shop --dry-run=client -o yaml | kc apply -f - > /dev/null
  secret shop logaperture-join --from-file=join-token="$state/join-tokens"
  cp "$env/shop/kustomization.yaml" "$b/k8s-shop/"
  sed "s|@IMAGE@|$REGISTRY/shop:$TAG|; s|@PIN@|$PIN|; s|@SPARE_PIN@|$SPARE_PIN|; s|@DNS@|logaperture-shop-$ID|; s|@IP@|$OP_IP|" "$env/shop/shop.yaml" > "$b/k8s-shop/shop.yaml"
  kc apply -k "$b/k8s-shop" > /dev/null
  kc -n shop rollout status deployment/shop --timeout=300s > /dev/null || die "the shop's pods didn't start. See ./kubectl.sh -n shop get pods"
  [ -n "${URL:-}" ] || save URL "http://logaperture-shop-$ID.$LOCATION.cloudapp.azure.com"
  wait_fleet
  local i; for i in $(seq 30); do curl -fs -o /dev/null -m 5 "$URL/" && return 0; sleep 10; done
  say "The shop's address doesn't answer yet. A new name can take a few more minutes: try $URL/"
}
queries() {
  # The same columns as the App Service environment's shop_logs. Here a stack trace is part of its line's row.
  query shop_logs "0. shop_logs (function the others use)" 'ContainerLogV2
| where PodNamespace == "shop"
| extend Line = tostring(LogMessage)
| extend P = extract_all(@"(?s)^\d{4}-\d\d-\d\d [0-9:,]+ (\S+) +([A-Z]+) +\[([^\]]+)\] \([^)]*\) (.*)$", Line)[0]
| project TimeGenerated, Instance = PodName, LogLevel = tostring(P[1]), Logger = tostring(P[2]), Message = iff(isnull(P), Line, tostring(P[3])), Line, Host = Computer' --func-alias shop_logs
  shared_queries
  query hub_log "8. The hub: its own log" 'ContainerLogV2
| where PodNamespace == "logaperture-hub" and TimeGenerated > ago(24h)
| project TimeGenerated, PodName, Line = tostring(LogMessage)
| order by TimeGenerated asc'
  query kube_events "9. Kubernetes events: restarts, failed probes" 'KubeEvents
| where TimeGenerated > ago(24h) and Namespace in ("shop", "logaperture-hub")
| project TimeGenerated, Namespace, Name, Reason, Message
| order by TimeGenerated desc'
}
