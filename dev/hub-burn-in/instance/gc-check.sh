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

# Run on one App Service instance by burnin.sh gc-check <label>, through an SSH tunnel: the shop's JVM's
# heap before and after a full GC, its metaspace and class loaders, and its live-object histogram, into
# /home/burnin as gc-check-<host>-<label>.log and histogram-<host>-<label>.txt. With label start and end,
# the two tell old-generation garbage from a leak, and show which classes metaspace grew by (#520). The
# JVM's class-load log, if it writes one to /tmp, is copied beside them.
label=${1:-end}
for p in /proc/[0-9]*; do
  tr '\0' '\n' < "$p/cmdline" 2> /dev/null | awk 'NR == 1 && $0 !~ /(^|\/)java$/ {exit 1} /quarkus-run\.jar$/ {f = 1} END {exit !f}' \
    && pid=${p#/proc/} && break
done
[ -n "${pid:-}" ] || { echo "no shop JVM here" >&2; exit 1; }
bin=$(dirname "$(readlink -f "$(command -v java)")")
mkdir -p /home/burnin
out=/home/burnin/gc-check-$(hostname)-$label.log
# The JVM's working folder is on /home, an Azure Files share, so it can't start its attach listener the
# usual way (#468). A trigger file in /tmp and SIGQUIT start it, as logctl's SharedStorageAttach does.
if [ ! -S "/tmp/.java_pid$pid" ]; then
  touch "/tmp/.attach_pid$pid"; kill -QUIT "$pid"
  for k in 1 2 3 4 5 6 7 8 9 10; do [ -S "/tmp/.java_pid$pid" ] && break; sleep 1; done
  rm -f "/tmp/.attach_pid$pid"
fi
{
  echo "host $(hostname) pid $pid label $label at $(date -u +%FT%TZ)"
  echo "--- jstat -gc before"; "$bin/jstat" -gc "$pid"
  echo "--- jstat -class"; "$bin/jstat" -class "$pid"
  echo "--- VM.metaspace"; "$bin/jcmd" "$pid" VM.metaspace show-loaders | head -80
  echo "--- VM.classloader_stats"; "$bin/jcmd" "$pid" VM.classloader_stats
  "$bin/jcmd" "$pid" GC.class_histogram > "/home/burnin/histogram-$(hostname)-$label.txt" # runs a full GC first
  echo "--- jstat -gc after"; "$bin/jstat" -gc "$pid"
} > "$out" 2>&1
for f in /tmp/classload-"$pid".log*; do [ -f "$f" ] && cp "$f" "/home/burnin/$(hostname)-$label-$(basename "$f")"; done
# Old generation used (OU), before and after, in KB, and classes loaded.
awk '/^--- jstat -gc/ {w = $4} w && $8 ~ /^[0-9.]+$/ {print w, "old gen used KB:", $8; w = ""}
     /^--- jstat -class/ {c = 1; next} c && $1 ~ /^[0-9]+$/ {print "classes loaded:", $1, "unloaded:", $3; c = 0}' "$out"
