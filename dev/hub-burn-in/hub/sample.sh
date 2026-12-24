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

# Run every 5 minutes on the hub's VM by burnin-sample.timer: the hub's JVM into hub.csv, and the hub's
# and the fleet's own view into JSON lines, under /var/lib/burnin.
set -uo pipefail
dir=/var/lib/burnin; mkdir -p "$dir"
now=$(date -u +%FT%TZ)
hubctl() { sudo -u logaperture-hub logctl "$@"; }
pid=$(systemctl show -p MainPID --value logaperture-hub)
csv=$dir/hub.csv
[ -s "$csv" ] || echo "time,pid,uptime_s,threads,fds,rss_kb,cpu_ticks,young_gcs,full_gcs,eden_used_kb,old_used_kb,meta_used_kb,storage_bytes,storage_files,nodes" > "$csv"
if [ "$pid" != 0 ] && [ -d "/proc/$pid" ]; then
  threads=$(ls "/proc/$pid/task" | wc -l)
  fds=$(ls "/proc/$pid/fd" | wc -l)
  rss=$(awk '/^VmRSS:/ {print $2}' "/proc/$pid/status")
  cpu=$(awk '{print $14 + $15}' "/proc/$pid/stat")
  up=$(( $(cut -d. -f1 /proc/uptime) - $(awk '{print int($22 / 100)}' "/proc/$pid/stat") ))
  gc=$(sudo -u logaperture-hub jstat -gc "$pid" 2> /dev/null | awk 'NR == 2 {printf "%d,%d,%d,%d,%d", $13, $15, $6, $8, $10}')
else
  threads= fds= rss= cpu= up= gc=,,,,
fi
state=/var/lib/logaperture-hub/disk/state
bytes=$(du -sb "$state" 2> /dev/null | cut -f1)
files=$(find "$state" -type f 2> /dev/null | wc -l)
nodes=$(hubctl --json list fleets 2> /dev/null | python3 -c 'import json,sys; print(sum(f.get("nodes", 0) for f in json.load(sys.stdin).get("fleets", [])))' 2> /dev/null)
echo "$now,$pid,$up,$threads,$fds,$rss,$cpu,${gc:-,,,,},$bytes,$files,$nodes" >> "$csv"
status=$(hubctl --json hub status 2> /dev/null)
python3 -c 'import json,sys; print(json.dumps({"time": sys.argv[1], "hub": sys.argv[2]}))' "$now" "$status" >> "$dir/hub-status.jsonl"
