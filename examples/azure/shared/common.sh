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

# What both environments' scripts share. Not run on its own: each environment's env.sh reads it.
set -euo pipefail
umask 077
azure=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
repo=$(cd "$azure/../.." && pwd)
. "$azure/settings.example.env"
if [ -f "$azure/settings.env" ]; then . "$azure/settings.env"; fi
state=$env/state dist=$env/state/dist
FLEET=shop COUNT=3

say() { printf '%s %s\n' "$(date +%H:%M:%S)" "$*"; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
need() { local t; for t in "$@"; do command -v "$t" > /dev/null || die "$t isn't installed. See 'Before you start' in GETTING-STARTED.md"; done; }
confirm() { [ "${YES:-0}" = 1 ] && return 0; local a; read -r -p "$1 Type yes to continue: " a && [ "$a" = yes ] || die "stopped; nothing more was done"; }
save() { printf '%s=%q\n' "$1" "$2" >> "$state/env"; printf -v "$1" '%s' "$2"; }
load() {
  [ -f "$state/env" ] || die "nothing is set up here. Run ./setup.sh"
  chmod -R go= "$state" # a state folder copied from another computer may have lost this, and ssh refuses such a key
  . "$state/env"
}
ready() { load; [ "${READY:-0}" = 1 ] || die "setup.sh didn't finish. Run it again to carry on, or ./teardown.sh"; }
# Runs a step once: a step that finished is skipped when setup.sh is run again.
step() { local k="DONE_$1"; [ "${!k:-0}" = 1 ] && return 0; say "$2"; "$1"; save "$k" 1; }
azc() { az "$@" --subscription "$SUB" --only-show-errors; }

set_up_hub() { # sets up new storage and serves; a rerun after either one succeeded carries on (each env has logctl_hub)
  local out
  out=$(logctl_hub hub setup --yes 2>&1) || case $out in
    *"already set up"*|*"it is serving"*) ;;
    *) printf '%s\n' "$out" >&2; die "couldn't set up the hub's storage" ;;
  esac
  [ -z "$out" ] || printf '%s\n' "$out"
  out=$(logctl_hub hub serve 2>&1) || case $out in
    *"already serving"*) ;;
    *) printf '%s\n' "$out" >&2; die "the hub didn't start serving" ;;
  esac
  [ -z "$out" ] || printf '%s\n' "$out"
  save HUB_SET_UP 1
}

operator_ip() {
  local ip=${OPERATOR_IP:-} i again
  if [ -z "$ip" ]; then
    ip=$(curl -fsS4 -m 10 https://api.ipify.org) || { echo "Couldn't find your public IP address. Set OPERATOR_IP in settings.env" >&2; return 1; }
    for i in 1 2 3 4; do
      again=$(curl -fsS4 -m 10 https://api.ipify.org) || again=$ip
      [ "$again" = "$ip" ] || { echo "Your public IP address keeps changing ($ip, then $again), so Azure can't let in only yours. Is a VPN on? Turn it off and try again" >&2; return 1; }
    done
  fi
  [[ "$ip" =~ ^[0-9]{1,3}(\.[0-9]{1,3}){3}$ ]] || { echo "'$ip' isn't an IPv4 address. Set OPERATOR_IP in settings.env" >&2; return 1; }
  echo "$ip"
}
# Says so when the caller's address is no longer the one let in.
ip_warning() {
  local now; now=$(operator_ip 2>&1) || { printf '%s.\n\n' "$now"; return 0; }
  [ "$now" = "$OP_IP" ] || printf 'YOUR IP ADDRESS CHANGED from %s to %s, so you are refused. Run ./resume.sh.\n\n' "$OP_IP" "$now"
}

# Costs, from list prices: PRICE_FIXED an hour while the environment exists, PRICE_ON more while it isn't paused.
estimate() {
  awk -v s="$CREATED" -v n="$(date +%s)" -v on="${ON_SECONDS:-0}" -v since="${ON_SINCE:-}" -v f="$PRICE_FIXED" -v p="$PRICE_ON" 'BEGIN {
    total=(n-s)/3600*f + (on + (since != "" ? n-since : 0))/3600*p; rate=f + (since != "" ? p : 0)
    printf "Rough cost at list prices: $%.2f so far. Now about $%.2f an hour, $%.2f a day.", total, rate, rate*24 }'
}
per_day() { awk -v a="$1" -v b="${2:-0}" 'BEGIN { printf "$%.2f", (a+b)*24 }'; }
now_on() { [ -n "${ON_SINCE:-}" ] || save ON_SINCE "$(date +%s)"; }
now_off() { [ -z "${ON_SINCE:-}" ] || save ON_SECONDS $(( ${ON_SECONDS:-0} + $(date +%s) - ON_SINCE )); save ON_SINCE ""; }

options() { # the options of setup.sh and update.sh
  FROM_SOURCE=0; local a
  for a in "$@"; do case "$a" in --yes) YES=1 ;; --from-source) FROM_SOURCE=1 ;; *) die "unknown option $a. The options are --from-source and --yes" ;; esac; done
}
# Starts or carries on with setup.sh: asks, and records what teardown.sh needs before anything is created.
begin() { # <name for the resource group> <what it creates>
  if [ -e "$state/env" ]; then
    load; [ "${READY:-0}" != 1 ] || die "it's already set up. Use ./status.sh, or ./update.sh to install something newer"
    say "Carrying on with $RG, which an earlier setup.sh didn't finish"
    return
  fi
  local account ip id
  account=$(az account show -o json --only-show-errors) || die "sign in with 'az login' first"
  ip=$(operator_ip) || die "nothing was changed"
  cat <<EOF

Subscription:  $(jq -r .name <<< "$account")
Region:        $LOCATION
Creates:       $2
Who gets in:   only your IP address, $ip
Rough cost:    $(per_day "$PRICE_FIXED" "$PRICE_ON") a day, $(per_day "$PRICE_FIXED") while paused, at list prices, until ./teardown.sh

EOF
  confirm "Create this?"
  mkdir -p "$state"; id=$(openssl rand -hex 4)
  printf '%s=%q\n' SUB "$(jq -r .id <<< "$account")" KIT_ID "$(openssl rand -hex 16)" ID "$id" RG "logaperture-$1-$id" \
    LOCATION "$LOCATION" OP_IP "$ip" CREATED "$(date +%s)" LOGS "logaperture-logs-$id" > "$state/env.new"
  mv "$state/env.new" "$state/env"; load
}
stopped_early() { # nothing exists in Azure before the resource group does
  [ "$1" = 0 ] || [ "${DONE_group:-0}" != 1 ] || printf '\nsetup.sh STOPPED EARLY. WHAT IT CREATED STILL COSTS MONEY.\nRun it again to carry on, or ./teardown.sh to delete it.\n\n' >&2
}

# The release zip, downloaded or built from this checkout, into state/dist.
get_logaperture() {
  mkdir -p "$dist"; rm -f "$dist"/logaperture*
  if [ "$FROM_SOURCE" = 1 ]; then
    say "Building LogAperture from this checkout (a few minutes the first time)"
    local tmp; tmp=$(mktemp -d)
    # A copy, uncommitted changes included, so the checkout's own build output isn't touched.
    git -C "$repo" ls-files -z -co --exclude-standard | tar -C "$repo" --null --ignore-failed-read -T - -c 2> /dev/null | tar -C "$tmp" -x
    (cd "$tmp" && sh ./mvnw -q -B package -DskipTests -pl logaperture-dist -am) || { rm -rf "$tmp"; die "the build failed"; }
    cp "$tmp"/logaperture-dist/target/logaperture-*.zip "$dist/logaperture.zip"; rm -rf "$tmp"
  else
    say "Downloading LogAperture $LOGAPERTURE_VERSION"
    local name=logaperture-$LOGAPERTURE_VERSION.zip
    local url=https://github.com/ddeuchert/logaperture/releases/download/v$LOGAPERTURE_VERSION/$name
    curl -fsSL -o "$dist/$name" "$url" && curl -fsSL -o "$dist/$name.sha256" "$url.sha256" \
      || die "couldn't download release $LOGAPERTURE_VERSION. Set LOGAPERTURE_VERSION in settings.env, or use --from-source"
    (cd "$dist" && sha256sum --quiet -c "$name.sha256") || die "$name doesn't match its checksum"
    mv "$dist/$name" "$dist/logaperture.zip"
  fi
  unzip -l "$dist/logaperture.zip" | grep -q 'bin/logaperture-hub$' || die "that release has no LogAperture Hub. Use 1.1.0-alpha.2 or later, or --from-source"
  VERSION=$(unzip -Z1 "$dist/logaperture.zip" | sed -n '1s|^logaperture-\([^/]*\)/.*|\1|p')
}
# The sample shop, and the agent a user downloads, into state/dist/shop.
build_shop() {
  say "Building the sample shop"
  sh "$repo/mvnw" -q -B -f "$azure/shop/pom.xml" -Dshop.target="$state/shop-target" clean package || die "the shop's build failed"
  rm -rf "$dist/shop"; cp -r "$state/shop-target/quarkus-app" "$dist/shop"
  unzip -q -j -o "$dist/logaperture.zip" '*/lib/logaperture-agent.jar' -d "$dist/shop"
}

# The hub's key, a spare and a join token, as guide/fleets/set-up-a-hub.md makes them.
keys() {
  rm -f "$state"/hub*.p12*
  head -c 32 /dev/urandom | base64 | tr -d '=+/' > "$state/join-tokens"
  local k pin; for k in hub hub-spare; do
    head -c 32 /dev/urandom | base64 | tr -d '=+/' > "$state/$k.p12.password"
    keytool -genkeypair -alias hub -keyalg EC -groupname secp256r1 -dname CN=test-hub -validity 365 -storetype PKCS12 \
      -keystore "$state/$k.p12" -storepass:file "$state/$k.p12.password" > /dev/null 2>&1 || die "keytool couldn't make $k.p12"
    pin=$(keytool -exportcert -alias hub -keystore "$state/$k.p12" -storepass:file "$state/$k.p12.password" -rfc 2> /dev/null \
      | openssl x509 -pubkey -noout | openssl pkey -pubin -outform DER | openssl dgst -sha256 -binary | base64)
    [ ${#pin} = 44 ] || die "couldn't work out the pin of $k.p12"
    if [ $k = hub ]; then save PIN "$pin"; else save SPARE_PIN "$pin"; fi
  done
}
register() { # <resource provider>...: free, and left registered
  local ns; for ns in "$@"; do
    [ "$(azc provider show --namespace "$ns" --query registrationState -o tsv)" = Registered ] || azc provider register --namespace "$ns" --wait -o none
  done
}
group() { azc group create -n "$RG" -l "$LOCATION" --tags "logaperture-test=$KIT_ID" -o none; }
# At most 0.5 GB a day, so a flood left running can't cost much: the first 5 GB a month are free.
workspace() { azc monitor log-analytics workspace create -g "$RG" -n "$LOGS" -l "$LOCATION" --retention-time 30 --quota 0.5 -o none; }
workspace_id() { azc monitor log-analytics workspace show -g "$RG" -n "$LOGS" --query id -o tsv; }
logs_link() { echo "https://portal.azure.com/#resource/subscriptions/$SUB/resourceGroups/$RG/providers/Microsoft.OperationalInsights/workspaces/$LOGS/logs"; }

# logctl answers for the fleet: each environment defines logctl_hub, which runs logctl on the hub.
joined() { logctl_hub --json list fleets 2> /dev/null | jq -r --arg f $FLEET '[.fleets[] | select(.name == $f) | .nodes] | add // 0' 2> /dev/null || echo 0; }
wait_fleet() { # [seconds]: how long exactly COUNT must have been connected, so that replaced instances are gone
  local settle=${1:-0} i n=0 since=0
  say "Waiting for the $COUNT instances to join fleet $FLEET$([ "$settle" = 0 ] || echo ", and for any they replace to leave (3 to 5 minutes)")"
  for i in $(seq 90); do
    n=$(joined); n=${n:-0}
    if [ "$settle" = 0 ]; then [ "$n" -lt $COUNT ] || return 0
    elif [ "$n" != $COUNT ]; then since=0
    elif [ "$since" = 0 ]; then since=$(date +%s)
    elif [ $(( $(date +%s) - since )) -ge "$settle" ]; then return 0; fi
    [ -z "${URL:-}" ] || curl -s -o /dev/null -m 10 "$URL/" || true
    sleep 10
  done
  [ "$n" -ge $COUNT ] || die "only $n of $COUNT have joined after 15 minutes. See ./status.sh"
  say "The fleet still counts $n instances, not $COUNT. App Service may be replacing some: see ./status.sh in a few minutes"
}

# Deletes the resource group, and says it's gone only when Azure confirms it.
teardown() {
  loud() { printf '\n*** %s\n*** ASSUME THAT %s STILL COSTS MONEY. Run ./teardown.sh again, or delete it in the Azure portal.\n\n' "$1" "$RG" >&2; exit 1; }
  exists() { azc group exists -n "$RG" 2> "$state/last-error"; }
  local e tag i; e=$(exists) || loud "Couldn't ask Azure: $(tail -1 "$state/last-error")"
  if [ "$e" = true ]; then
    # Only ever the group that this copy created.
    tag=$(azc group show -n "$RG" --query 'tags."logaperture-test"' -o tsv 2> "$state/last-error") || loud "Couldn't read its tag"
    [ -n "$KIT_ID" ] && [ "$tag" = "$KIT_ID" ] || loud "Its tag isn't this environment's, so it was NOT deleted"
    echo "This deletes $RG and everything in it, the logs included. $(estimate)"
    confirm "Delete it?"
    say "Deleting. This takes several minutes"
    azc group delete -n "$RG" --yes -o none 2> "$state/last-error" || loud "Azure didn't delete it: $(tail -1 "$state/last-error")"
    for i in $(seq 40); do e=$(exists) || e=unknown; [ "$e" = false ] && break; sleep 15; done
    [ "$e" = false ] || loud "It still exists"
  fi
  local final; final=$(estimate); rm -rf "$state"
  say "$RG is gone, and so are its keys. ${final%% Now*}"
}

# The saved queries both environments share. shop_logs, which they read, is each environment's own: the tables differ.
query() { azc monitor log-analytics workspace saved-search create -g "$RG" --workspace-name "$LOGS" -n "$1" --category Shop --display-name "$2" -q "$3" "${@:4}" -o none; }
shared_queries() {
  query shop_all "1. Combined log, all instances" 'shop_logs
| where TimeGenerated > ago(30m)
| project TimeGenerated, Instance, LogLevel, Logger, Message
| order by TimeGenerated asc'
  query shop_one "2. One instance (put its name in)" 'shop_logs
| where TimeGenerated > ago(30m) and Instance contains "instance-name"
| project TimeGenerated, LogLevel, Logger, Message
| order by TimeGenerated asc'
  query shop_levels "3. Lines per minute, by level (chart)" 'shop_logs
| where TimeGenerated > ago(1h) and isnotempty(LogLevel)
| summarize Lines = count() by bin(TimeGenerated, 1m), LogLevel
| render timechart'
  query shop_noisy "4. Noisiest loggers, by instance" 'shop_logs
| where TimeGenerated > ago(1h) and isnotempty(Logger)
| summarize Lines = count(), KB = round(sum(strlen(Line)) / 1024.0, 1) by Logger, LogLevel, Instance
| order by KB desc'
  query shop_debug "5. DEBUG and TRACE: did a fleet change reach every instance?" 'shop_logs
| where TimeGenerated > ago(1h) and LogLevel in ("DEBUG", "TRACE")
| summarize Lines = count(), First = min(TimeGenerated), Last = max(TimeGenerated) by Logger, LogLevel, Instance
| order by Logger asc, Instance asc'
  query shop_audit "6. What LogAperture said and changed" 'shop_logs
| where TimeGenerated > ago(4h) and Line startswith "[logaperture"
| project TimeGenerated, Instance, Line
| order by TimeGenerated asc'
  query shop_data "7. Data taken in, by day and table" 'Usage
| where TimeGenerated > ago(31d)
| summarize MB = round(sum(Quantity), 1) by bin(TimeGenerated, 1d), DataType
| order by TimeGenerated desc'
}
