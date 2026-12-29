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

# The hub burn-in (issues #518, #520): light load and slow operator changes on the App Service test
# environment of examples/azure/app-service, with the hub and every instance sampled every 5 minutes.
# Beside the shop, a control app runs the same shop with no agent on the same plan, so the agent's own
# share of any growth shows as the difference. Every shop JVM logs the classes it loads to /tmp.
#
#   burnin.sh deploy            install everything and start the clock; a new run if the last was collected
#   burnin.sh status            how long it has run, and the latest samples
#   burnin.sh gc-check [label]  on every instance of both apps: heap before and after a full GC, metaspace,
#                               class loaders and a class histogram, labelled start or end (default end)
#   burnin.sh collect           copy everything recorded so far into results/<start time>/
#   burnin.sh stop              stop the run: timers off, the shop's own command back, the control app stopped
#
# BURNIN_HOURS (default 48) is only what deploy prints; the run lasts until stop. BURNIN_CONTROL=0 leaves
# the control app out.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
. "$here/../../examples/azure/app-service/env.sh"
ready
burnin=$here/state; mkdir -p "$burnin"
CONTROL_APP=$APP-noagent
apps() { echo "$APP"; [ "${BURNIN_CONTROL:-1}" = 0 ] || echo "$CONTROL_APP"; }
# Every JVM the java launcher starts logs class loads and unloads to /tmp, which gc-check copies out.
CLASS_LOG='-Xlog:class+load=info,class+unload=info:file=/tmp/classload-%p.log:uptime,tags:filecount=3,filesize=20m'

push_home() { # <app> <file>...: into /home/burnin on the app, which all its instances share
  local app=$1 f; shift
  for f in "$@"; do
    azc webapp deploy -g "$RG" -n "$app" --src-path "$f" --type static --target-path "/home/burnin/$(basename "$f")" \
      --restart false --track-status false -o none
  done
}
token() { az account get-access-token --resource https://management.azure.com --query accessToken -o tsv; }
vfs() { # <app> <path under /home> [curl options]: the file, through the app's deployment site
  curl -fsS -H "Authorization: Bearer $(token)" "${@:3}" "https://$1.scm.azurewebsites.net/api/vfs/$2"
}
burnin_files() { # <app>: the names in its /home/burnin
  vfs "$1" burnin/ 2> /dev/null | python3 -c 'import json,sys; [print(f["name"]) for f in json.load(sys.stdin)]' 2> /dev/null || true
}
control_access() { # the control app's own access rule for this computer's address, as the kit keeps the shop's
  [ "${BURNIN_CONTROL:-1}" = 0 ] && return 0
  (APP=$CONTROL_APP; let_in "$OP_IP")
}

control_app() { # the shop without the agent, on the shop's plan: it adds no instances, so it costs nothing more
  if ! azc webapp show -g "$RG" -n "$CONTROL_APP" -o none 2> /dev/null; then
    say "Creating the control app $CONTROL_APP on the shop's plan"
    azc webapp create -g "$RG" -p plan -n "$CONTROL_APP" --runtime JAVA:21-java21 \
      --startup-file 'sh /home/site/wwwroot/startup.sh' --https-only true --basic-auth Disabled -o none
    azc webapp config set -g "$RG" -n "$CONTROL_APP" --always-on true --ftps-state Disabled -o none
  fi
  control_access
  say "Deploying the shop without the agent to the control app"
  local tmp; tmp=$(mktemp -d)
  cp -r "$dist/shop/." "$tmp/"; rm -f "$tmp/logaperture-agent.jar"; cp "$here/control/startup.sh" "$tmp/startup.sh"
  (cd "$tmp" && jar --create --no-manifest --file "$burnin/control.zip" .); rm -rf "$tmp"
  local k; for k in $(seq 60); do getent hosts "$CONTROL_APP.scm.azurewebsites.net" > /dev/null && break; sleep 10; done # a new app's name takes minutes
  azc webapp deploy -g "$RG" -n "$CONTROL_APP" --src-path "$burnin/control.zip" --type zip --restart false --track-status false -o none
}

new_run() { # the last run was collected (or never ran): clear what its samplers left, so files start empty
  local app f
  vm "if [ -d /var/lib/burnin ]; then sudo mv /var/lib/burnin /var/lib/burnin.\$(date -u +%Y%m%dT%H%M%SZ); fi"
  for app in $(apps); do
    for f in $(burnin_files "$app" | grep -E '\.(csv|log|txt)$' || true); do
      vfs "$app" "burnin/$f" -X DELETE -H 'If-Match: *' > /dev/null || say "  couldn't clear $app burnin/$f"
    done
  done
}

deploy() {
  follow_ip; start_vm
  if [ ! -f "$burnin/started" ]; then say "Starting a new run"; new_run; fi
  [ "${BURNIN_CONTROL:-1}" = 0 ] || control_app
  say "Installing the driver and the sampler on the hub's VM"
  to_vm /tmp/ "$here"/hub/*.sh "$here"/hub/*.service "$here"/hub/*.timer
  vm "sudo install -d /opt/burnin /var/lib/burnin && sudo install -m 0755 /tmp/sample.sh /tmp/drive.sh /opt/burnin/ \
      && sudo install -m 0644 /tmp/burnin-*.service /tmp/burnin-*.timer /etc/systemd/system/ && sudo systemctl daemon-reload"
  say "Installing the sampler on the instances, and restarting them with it and the class-load log"
  local app; for app in $(apps); do
    push_home "$app" "$here"/instance/sampler.sh "$here"/instance/startup.sh
    azc webapp config appsettings set -g "$RG" -n "$app" --settings "JDK_JAVA_OPTIONS=$CLASS_LOG" -o none
    azc webapp config set -g "$RG" -n "$app" --startup-file "sh /home/burnin/startup.sh" -o none
    azc webapp restart -g "$RG" -n "$app" -o none
  done
  local n=0 i; for i in $(seq 60); do
    n=$(logctl_hub --json list fleets 2> /dev/null | python3 -c 'import json,sys; print(sum(f["nodes"] for f in json.load(sys.stdin)["fleets"] if f["name"] == "shop"))' 2> /dev/null || echo 0)
    [ "${n:-0}" -ge 3 ] && break; sleep 15
  done
  [ "${n:-0}" -ge 3 ] || die "only ${n:-0} of 3 instances joined fleet shop after the restart"
  vm "sudo systemctl enable --now burnin-sample.timer burnin-drive.timer && sudo systemctl start burnin-sample.service burnin-drive.service"
  [ -f "$burnin/started" ] || date -u +%FT%TZ > "$burnin/started"
  say "Burn-in running since $(cat "$burnin/started"), for ${BURNIN_HOURS:-48} hours."
  say "After about an hour, once the JVMs have warmed up: ./burnin.sh gc-check start"
  say "At the end: ./burnin.sh gc-check end, ./burnin.sh collect, ./burnin.sh stop"
}

status() {
  [ -f "$burnin/started" ] || die "not started: run ./burnin.sh deploy"
  local s; s=$(( $(date +%s) - $(date -d "$(cat "$burnin/started")" +%s) ))
  say "Running for $((s / 3600))h $((s % 3600 / 60))m, since $(cat "$burnin/started")"
  vm "tail -n 2 /var/lib/burnin/hub.csv; grep -c 'rc=0' /var/lib/burnin/commands.log; grep -v 'rc=0' /var/lib/burnin/commands.log | grep 'rc=' | tail -n 5" || true
  follow_ip; control_access
  local app f; for app in $(apps); do
    say "$app"
    for f in $(burnin_files "$app" | grep '^instance-.*\.csv$' || true); do vfs "$app" "burnin/$f" | tail -n 1; done
  done
}

gc_check() { # <label>. Needs sshpass: App Service's SSH has a fixed password, Docker!, behind a tunnel only Azure opens
  need sshpass
  local label=${1:-end} app i p=9300 tp k failed=0
  case $label in *[!a-z0-9-]*|'') die "a label is letters, digits and -" ;; esac
  # The tunnel goes through each app's deployment site, which refuses (403) an address its rules don't let in
  follow_ip; control_access
  for app in $(apps); do
    for i in $(azc webapp list-instances -g "$RG" -n "$app" --query "[].name" -o tsv); do
      p=$((p + 1))
      azc webapp create-remote-connection -g "$RG" -n "$app" --instance "$i" -p $p > "$burnin/tunnel.log" 2>&1 & tp=$!
      for k in $(seq 30); do (exec 3<> /dev/tcp/127.0.0.1/$p) 2> /dev/null && break; sleep 2; done; sleep 3
      say "$app, instance ${i:0:8}"
      sshpass -p 'Docker!' ssh -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR -p $p root@127.0.0.1 \
        sh -s "$label" < "$here/instance/gc-check.sh" || { say "  couldn't run the check there"; failed=$((failed + 1)); }
      kill $tp 2> /dev/null; wait $tp 2> /dev/null || true
    done
  done
  # Fail, so that nothing chained after it (collect, stop) restarts the JVMs before the check is retried
  [ $failed = 0 ] || die "the check failed on $failed instance(s): see $burnin/tunnel.log, then run it again"
}

collect() {
  [ -f "$burnin/started" ] || die "not started"
  local out; out=$here/results/$(tr -d ':' < "$burnin/started"); mkdir -p "$out"
  vm "sudo tar -C /var/lib/burnin -czf /tmp/burnin-hub.tgz . && sudo journalctl -u logaperture-hub --since '$(cat "$burnin/started")' --no-pager -o short-iso | gzip > /tmp/hub-journal.gz"
  scp -q "${ssh_options[@]}" "azureuser@$VM_IP:/tmp/burnin-hub.tgz" "azureuser@$VM_IP:/tmp/hub-journal.gz" "$out/"
  tar -C "$out" -xzf "$out/burnin-hub.tgz" && rm "$out/burnin-hub.tgz"
  follow_ip; control_access
  local app f dir; for app in $(apps); do
    dir=$out/agent; [ "$app" = "$APP" ] || dir=$out/control
    mkdir -p "$dir"
    for f in $(burnin_files "$app" | grep -E '\.(csv|log|txt)$|classload' || true); do vfs "$app" "burnin/$f" > "$dir/$f"; done
  done
  say "Collected into $out"
}

stop() {
  vm "sudo systemctl disable --now burnin-sample.timer burnin-drive.timer" || true
  local app; for app in $(apps); do
    azc webapp config appsettings delete -g "$RG" -n "$app" --setting-names JDK_JAVA_OPTIONS -o none
    azc webapp config set -g "$RG" -n "$app" --startup-file "sh /home/site/wwwroot/startup.sh" -o none
  done
  [ "${BURNIN_CONTROL:-1}" = 0 ] || azc webapp stop -g "$RG" -n "$CONTROL_APP" -o none
  rm -f "$burnin/started"
  say "Stopped. The shop restarts with its own startup command, and the control app is stopped (teardown.sh deletes it)."
  say "/home/burnin and /var/lib/burnin are kept until the next deploy."
}

case "${1:-}" in
  deploy|status|collect|stop) "$1" ;;
  gc-check) gc_check "${2:-end}" ;;
  *) echo "usage: $0 deploy | status | gc-check [start|end] | collect | stop" >&2; exit 2 ;;
esac
