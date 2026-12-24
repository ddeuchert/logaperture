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

# Run on one App Service instance by burnin.sh gc-check, through an SSH tunnel: the shop's JVM's heap
# before and after a full GC, and its live-object histogram, into /home/burnin/gc-check-<host>.log. Tells
# old-generation growth that is only uncollected garbage from a leak.
for p in /proc/[0-9]*; do
  tr '\0' '\n' < "$p/cmdline" 2> /dev/null | awk 'NR == 1 && $0 !~ /(^|\/)java$/ {exit 1} /quarkus-run\.jar$/ {f = 1} END {exit !f}' \
    && pid=${p#/proc/} && break
done
[ -n "${pid:-}" ] || { echo "no shop JVM here" >&2; exit 1; }
bin=$(dirname "$(readlink -f "$(command -v java)")")
out=/home/burnin/gc-check-$(hostname).log
# The JVM's working folder is on /home, an Azure Files share, so it can't start its attach listener the
# usual way (#468). A trigger file in /tmp and SIGQUIT start it, as logctl's SharedStorageAttach does.
if [ ! -S "/tmp/.java_pid$pid" ]; then
  touch "/tmp/.attach_pid$pid"; kill -QUIT "$pid"
  for k in 1 2 3 4 5 6 7 8 9 10; do [ -S "/tmp/.java_pid$pid" ] && break; sleep 1; done
  rm -f "/tmp/.attach_pid$pid"
fi
{
  echo "host $(hostname) pid $pid at $(date -u +%FT%TZ)"
  echo "--- jstat -gc before"; "$bin/jstat" -gc "$pid"
  echo "--- live-object histogram (runs a full GC first)"; "$bin/jcmd" "$pid" GC.class_histogram | head -40
  echo "--- jstat -gc after"; "$bin/jstat" -gc "$pid"
} > "$out" 2>&1
# Old generation used (OU), before and after, in KB.
awk '/^--- jstat -gc/ {w = $4} w && $8 ~ /^[0-9.]+$/ {print w, "old gen used KB:", $8; w = ""}' "$out"
