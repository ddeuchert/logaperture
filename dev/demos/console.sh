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

# The top pane: the server's console (DEMO_CONTAINER: the dev WildFly, or the agent-less one for a
# story with DEMO_SERVER=plain) from now on, as the CONSOLE handler writes it.
# A line wider than the pane is cut with "…" rather than wrapped, so each record stays one
# row. WildFly's colour codes only ever lead a line, so the cut counts what follows them. Each
# line's newline is written before the next line rather than after it, so the cursor never
# takes the pane's last row.

# With DEMO_KUBE_NS (a story with DEMO_SERVER=kind, stories 9-11: doc/specs/demo-recordings.md F3), it is every
# shop pod's log in that namespace, merged: each line already starts with its instance's name. A pod that appears
# later (a fourth instance, a restarted one) is followed from its first line; the ones running at the start, from
# now on. kubectl reads the recording's own kubeconfig (KUBECONFIG, set by record.sh).

set -u
container=${DEMO_CONTAINER:-logaperture-wildfly}
width=$(tput cols)

follow_pods() {
    local ns=$1 seen=" " first=1 name uid phase tail
    while :; do
        while read -r name uid phase; do
            [[ $phase == Running && $seen != *" $uid "* ]] || continue
            seen+="$uid "
            tail=-1; [[ $first == 1 ]] && tail=0
            kubectl -n "$ns" logs --follow --tail "$tail" "$name" 2>/dev/null &
        done < <(kubectl -n "$ns" get pods -l app.kubernetes.io/name=shop \
            -o jsonpath='{range .items[*]}{.metadata.name} {.metadata.uid} {.status.phase}{"\n"}{end}' 2>/dev/null)
        first=0
        sleep 1
    done
}

if [[ -n ${DEMO_KUBE_NS:-} ]]; then
    follow_pods "$DEMO_KUBE_NS"
else
    docker logs --follow --tail 0 "$container"
fi 2>&1 |
    perl -CS -ne '
        BEGIN { $| = 1; $w = shift @ARGV }
        chomp;
        s/\r$//;
        s/\t/    /g;
        my ($codes, $text) = /^((?:\e\[[0-9;]*m)*)(.*)$/;
        $text = substr($text, 0, $w - 1) . "\x{2026}" if length($text) > $w;
        print STDOUT ($. == 1 ? "" : "\n"), "$codes$text\e[0m";
    ' "$width"
