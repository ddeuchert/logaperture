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

# Every 5 minutes, one CSV line about the shop's JVM (which runs the agent) into /home/burnin, which every
# instance shares. Starts the shop's demo traffic, a light mixed-level load, each time a new JVM appears.
# demo is 1 once this JVM has been asked to start it.
inst=$1 dir=${BURNIN_DIR:-/home/burnin} every=${BURNIN_EVERY:-300}
csv=$dir/instance-$inst.csv
shared=${SHOP_SHARED:-/home/shop-commands} started=
jstat=$(dirname "$(readlink -f "$(command -v java)")")/jstat
shop_pid() {
  for p in /proc/[0-9]*; do
    # The JVM itself: its program is java, and quarkus-run.jar is one of its arguments.
    tr '\0' '\n' < "$p/cmdline" 2> /dev/null | awk 'NR == 1 && $0 !~ /(^|\/)java$/ {exit 1} /quarkus-run\.jar$/ {found = 1} END {exit !found}' \
      && { echo "${p#/proc/}"; return; }
  done
}
[ -s "$csv" ] || echo "time,instance,pid,uptime_s,threads,fds,rss_kb,cpu_ticks,young_gcs,full_gcs,eden_used_kb,old_used_kb,meta_used_kb,demo,classes_loaded,classes_unloaded" > "$csv"
while :; do
  pid=$(shop_pid)
  if [ -n "$pid" ]; then
    up=$(( $(cut -d. -f1 /proc/uptime) - $(awk '{print int($22 / 100)}' "/proc/$pid/stat") ))
    # A new JVM, up for a minute (so it watches the shared folder): start the demo traffic through the shop's shared
    # commands, which every instance runs (examples/azure/shop, Everywhere.java). One already running ignores it.
    if [ "$pid" != "$started" ] && [ "$up" -ge 60 ]; then
      name=$(date +%s)000-$(cat /proc/sys/kernel/random/uuid)
      printf 'demo start' > "$shared/$name.tmp" && mv "$shared/$name.tmp" "$shared/$name.cmd" \
        && started=$pid && echo "$(date -u +%FT%TZ) asked every instance to start the demo traffic (new JVM $pid)"
    fi
    demo=$([ "$pid" = "$started" ] && echo 1 || echo 0)
    threads=$(ls "/proc/$pid/task" | wc -l)
    fds=$(ls "/proc/$pid/fd" | wc -l)
    rss=$(awk '/^VmRSS:/ {print $2}' "/proc/$pid/status")
    cpu=$(awk '{print $14 + $15}' "/proc/$pid/stat")
    # jstat -gc: S0C S1C S0U S1U EC EU OC OU MC MU CCSC CCSU YGC YGCT FGC FGCT ...
    gc=$("$jstat" -gc "$pid" 2> /dev/null | awk 'NR == 2 {printf "%d,%d,%d,%d,%d", $13, $15, $6, $8, $10}')
    # jstat -class: Loaded Bytes Unloaded Bytes Time. Classes still loading hours in point at what grows metaspace.
    cls=$("$jstat" -class "$pid" 2> /dev/null | awk 'NR == 2 {printf "%d,%d", $1, $3}')
    echo "$(date -u +%FT%TZ),$inst,$pid,$up,$threads,$fds,$rss,$cpu,${gc:-,,,,},$demo,${cls:-,}" >> "$csv"
  fi
  sleep "$every"
done
