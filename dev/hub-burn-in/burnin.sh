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

# The hub burn-in (issue #518): 48 hours of light load and slow operator changes on the App Service test
# environment of examples/azure/app-service, with the hub and every instance sampled every 5 minutes.
#
#   burnin.sh deploy    install the samplers and the driver, and start the clock (environment resumed first)
#   burnin.sh status    how long it has run, and the latest samples
#   burnin.sh gc-check  force a full GC on each instance: old-gen growth that drops back is garbage, not a leak
#   burnin.sh collect   copy everything recorded so far into results/<start time>/
#   burnin.sh stop      stop the driver and samplers, and put the shop's own startup command back
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
. "$here/../../examples/azure/app-service/env.sh"
ready
burnin=$here/state; mkdir -p "$burnin"

push_home() { # <file>...: into /home/burnin on the app, which every instance shares
  local f; for f in "$@"; do
    azc webapp deploy -g "$RG" -n "$APP" --src-path "$f" --type static --target-path "/home/burnin/$(basename "$f")" \
      --restart false --track-status false -o none
  done
}
vfs() { # <path under /home>: prints the file, through the app's deployment site
  curl -fsS -H "Authorization: Bearer $(az account get-access-token --resource https://management.azure.com --query accessToken -o tsv)" \
    "https://$APP.scm.azurewebsites.net/api/vfs/$1"
}

deploy() {
  follow_ip; start_vm
  say "Installing the driver and the sampler on the hub's VM"
  to_vm /tmp/ "$here"/hub/*.sh "$here"/hub/*.service "$here"/hub/*.timer
  vm "sudo install -d /opt/burnin /var/lib/burnin && sudo install -m 0755 /tmp/sample.sh /tmp/drive.sh /opt/burnin/ \
      && sudo install -m 0644 /tmp/burnin-*.service /tmp/burnin-*.timer /etc/systemd/system/ && sudo systemctl daemon-reload"
  say "Installing the sampler on the instances, and restarting them with it"
  push_home "$here"/instance/sampler.sh "$here"/instance/startup.sh
  azc webapp config set -g "$RG" -n "$APP" --startup-file "sh /home/burnin/startup.sh" -o none
  local n=0 i; for i in $(seq 60); do
    n=$(logctl_hub --json list fleets 2> /dev/null | python3 -c 'import json,sys; print(sum(f["nodes"] for f in json.load(sys.stdin)["fleets"] if f["name"] == "shop"))' 2> /dev/null || echo 0)
    [ "${n:-0}" -ge 3 ] && break; sleep 15
  done
  [ "${n:-0}" -ge 3 ] || die "only ${n:-0} of 3 instances joined fleet shop after the restart"
  vm "sudo systemctl enable --now burnin-sample.timer burnin-drive.timer && sudo systemctl start burnin-sample.service burnin-drive.service"
  [ -f "$burnin/started" ] || date -u +%FT%TZ > "$burnin/started"
  say "Burn-in running since $(cat "$burnin/started"). It ends 48 hours later: run ./burnin.sh collect, then ./burnin.sh stop."
}

status() {
  [ -f "$burnin/started" ] || die "not started: run ./burnin.sh deploy"
  local s; s=$(( $(date +%s) - $(date -d "$(cat "$burnin/started")" +%s) ))
  say "Running for $((s / 3600))h $((s % 3600 / 60))m, since $(cat "$burnin/started")"
  vm "tail -n 2 /var/lib/burnin/hub.csv; grep -c 'rc=0' /var/lib/burnin/commands.log; grep -v 'rc=0' /var/lib/burnin/commands.log | grep 'rc=' | tail -n 5" || true
  vfs burnin/ | python3 -c 'import json,sys; [print(f["name"], f["size"]) for f in json.load(sys.stdin)]' || true
}

gc_check() { # needs sshpass: App Service's SSH has a fixed password, Docker!, behind a tunnel only Azure can open
  need sshpass
  local i p=9300 tp
  for i in $(azc webapp list-instances -g "$RG" -n "$APP" --query "[].name" -o tsv); do
    p=$((p + 1))
    azc webapp create-remote-connection -g "$RG" -n "$APP" --instance "$i" -p $p > "$burnin/tunnel.log" 2>&1 & tp=$!
    local k; for k in $(seq 30); do (exec 3<> /dev/tcp/127.0.0.1/$p) 2> /dev/null && break; sleep 2; done; sleep 3
    say "Instance ${i:0:8}"
    sshpass -p 'Docker!' ssh -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR -p $p root@127.0.0.1 sh -s \
      < "$here/instance/gc-check.sh" || say "  couldn't run the check there"
    kill $tp 2> /dev/null; wait $tp 2> /dev/null || true
  done
}

collect() {
  [ -f "$burnin/started" ] || die "not started"
  local out; out=$here/results/$(tr -d ':' < "$burnin/started"); mkdir -p "$out"
  vm "sudo tar -C /var/lib/burnin -czf /tmp/burnin-hub.tgz . && sudo journalctl -u logaperture-hub --since '$(cat "$burnin/started")' --no-pager -o short-iso | gzip > /tmp/hub-journal.gz"
  scp -q "${ssh_options[@]}" "azureuser@$VM_IP:/tmp/burnin-hub.tgz" "azureuser@$VM_IP:/tmp/hub-journal.gz" "$out/"
  tar -C "$out" -xzf "$out/burnin-hub.tgz" && rm "$out/burnin-hub.tgz"
  local f; for f in $(vfs burnin/ | python3 -c 'import json,sys; [print(f["name"]) for f in json.load(sys.stdin) if f["name"].endswith((".csv", ".log"))]'); do
    vfs "burnin/$f" > "$out/$f"
  done
  say "Collected into $out"
}

stop() {
  vm "sudo systemctl disable --now burnin-sample.timer burnin-drive.timer" || true
  azc webapp config set -g "$RG" -n "$APP" --startup-file "sh /home/site/wwwroot/startup.sh" -o none
  say "Stopped. The instances restart with the shop's own startup command; /home/burnin and /var/lib/burnin are kept."
}

case "${1:-}" in
  deploy|status|collect|stop) "$1" ;;
  gc-check) gc_check ;;
  *) echo "usage: $0 deploy | status | gc-check | collect | stop" >&2; exit 2 ;;
esac
