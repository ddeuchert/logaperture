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

# Records the demo stories against the dev WildFly (doc/specs/demo-recordings.md):
#
#   dev/demos/record.sh all                  every story, into guide/assets/demos/<story>.cast
#   dev/demos/record.sh why-no-trace         one story
#   dev/demos/record.sh --rehearse STORY     play it in this terminal, a key per step; no file
#
# Needs: the dev WildFly up with the sample deployed (dev/wildfly/wildflyctl.py up, deploy),
# tmux, asciinema 3, perl, curl. A story that fails a check writes no .cast.

set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
out_dir=$root/guide/assets/demos
stories=(why-no-trace debug-for-a-while flood trim storm doctor export attach)
kind_stories=(fleet-every-instance fleet-new-instance target)   # DEMO_SERVER=kind: dev/demos/kind/kindctl.sh up
kind_cluster=logaperture-demos

cols=120
rows=32
console_rows=12
container=${DEMO_CONTAINER:-logaperture-wildfly}
demo_url=http://localhost:8080/logaperture-sample-war/demo
socket=logaperture-demo

die() {
    printf 'record.sh: %s\n' "$*" >&2
    exit 1
}

logctl_hidden() {
    docker exec "$container" java -jar /opt/logctl.jar "$@" >/dev/null
}

# Every story starts from the server's own configuration with the shop running, and ends
# the same way, whatever an earlier run left behind.
reset_server() {
    curl -fsS -X POST "$demo_url/stop" >/dev/null
    logctl_hidden reset loggers --include-sticky
    logctl_hidden reset handlers --include-sticky
    logctl_hidden reset rules --include-sticky
    logctl_hidden disable storms
}

# Stories 9-11 (DEMO_SERVER=kind, F10): the kind cluster stays up between recordings. A story in fleet-demo starts
# from the fleet's own configuration with three instances joined; one in shop starts with three fresh, unmanaged
# pods. The other namespace's shop is scaled to 0, so only one shop logs. kk uses the recording's own kubeconfig.
kk() { KUBECONFIG=$work/kubeconfig kubectl --request-timeout=60s "$@"; }
hub_logctl() { kk -n logaperture-hub exec logaperture-hub-0 -c hub -- logctl "$@"; }
fleet_nodes() { hub_logctl --json list fleets 2>/dev/null | jq -r '[.fleets[] | select(.name == "shop") | .nodes] | add // 0' 2>/dev/null || echo 0; }
reset_fleet() {
    local what
    for what in loggers handlers rules; do
        hub_logctl --fleet shop reset "$what" --include-sticky --yes >/dev/null
    done
}
reset_kind() {
    local ns=$1 other=fleet-demo i
    [[ $ns == fleet-demo ]] && other=shop
    kk -n "$other" scale statefulset shop --replicas=0 >/dev/null
    if [[ $ns == fleet-demo ]]; then
        local had
        had=$(kk -n fleet-demo get statefulset shop -o jsonpath='{.spec.replicas}')
        reset_fleet
        kk -n fleet-demo scale statefulset shop --replicas=3 >/dev/null
        kk -n fleet-demo rollout status statefulset/shop --timeout=180s >/dev/null || die "the fleet's shop didn't start"
        if ((had > 3)); then
            # Story 10's fourth instance: the hub lists a departed instance for an hour (doc/specs/hub.md), so every
            # change's table would show it disconnected. A restarted hub starts without it; the instances reconnect.
            local out
            kk -n fleet-demo wait --for=delete pod/shop-3 --timeout=60s >/dev/null 2>&1 || true
            kk -n logaperture-hub rollout restart statefulset/logaperture-hub >/dev/null
            sleep 5
            for i in $(seq 60); do hub_logctl hub status >/dev/null 2>&1 && break; sleep 3; done
            out=$(hub_logctl hub serve 2>&1) || [[ $out == *"already serving"* ]] || die "the hub didn't serve again: $out"
            kk -n logaperture-hub rollout status statefulset/logaperture-hub --timeout=180s >/dev/null || die "the hub didn't restart"
        fi
        # Wait for exactly three connected instances.
        for i in $(seq 60); do [[ $(fleet_nodes) == 3 ]] && break; sleep 2; done
        [[ $(fleet_nodes) == 3 ]] || die "fleet shop hasn't exactly 3 instances (has $(fleet_nodes))"
    else
        kk -n shop scale statefulset shop --replicas=0 >/dev/null
        kk -n shop wait --for=delete pod -l app.kubernetes.io/name=shop --timeout=60s >/dev/null 2>&1 || true
        kk -n shop scale statefulset shop --replicas=3 >/dev/null
        kk -n shop rollout status statefulset/shop --timeout=180s >/dev/null || die "the unmanaged shop didn't start"
    fi
}
after_kind() {
    if [[ $1 == fleet-demo ]]; then reset_fleet; else kk -n shop scale statefulset shop --replicas=0 >/dev/null; fi
}

record_story() {
    local story=$1 mode=$2 work status title
    [[ -f $here/$story.sh ]] || die "no story '$story' (have: ${stories[*]} ${kind_stories[*]})"
    title=$(grep -m1 '^DEMO_TITLE=' "$here/$story.sh" | cut -d'"' -f2)
    # A story may ask for a shorter console, and so a taller logctl pane (story 7 does:
    # doc/specs/demo-recordings.md V2); the rest keep console_rows.
    local story_console_rows
    # sed, not grep: a story with no such line is the normal case, and under `set -e` a failing grep ends
    # the script. Only the digits are kept, so a trailing comment on the line can't reach the arithmetic.
    story_console_rows=$(sed -n 's/^DEMO_CONSOLE_ROWS=\([0-9][0-9]*\).*/\1/p' "$here/$story.sh" | head -n 1)
    story_console_rows=${story_console_rows:-$console_rows}
    # A story may run against the agent-less server (`DEMO_SERVER=plain`, story 8): an attach lasts
    # until the JVM stops, so it is replaced fresh for the recording and removed afterwards, and the
    # dev WildFly is left alone. container and demo_url are locals, so every helper sees them.
    local server container=$container demo_url=$demo_url kube_ns=""
    server=$(sed -n 's/^DEMO_SERVER=\([a-z][a-z]*\).*/\1/p' "$here/$story.sh" | head -n 1)
    work=$(mktemp -d)
    mkdir -p "$work/home"
    if [[ $server == plain ]]; then
        container=logaperture-wildfly-plain
        demo_url=http://localhost:8081/logaperture-sample-war/demo
        # Removed on any exit, not only success: a failed check or Ctrl-C must not leave it on :8081.
        trap 'python3 "$root/dev/wildfly/wildflyctl.py" plain-down >&2 || true' EXIT
        python3 "$root/dev/wildfly/wildflyctl.py" plain-up >&2
    elif [[ $server == kind ]]; then
        kube_ns=$(sed -n 's/^DEMO_KUBE_NS=\([a-z][a-z-]*\).*/\1/p' "$here/$story.sh" | head -n 1)
        [[ $kube_ns == fleet-demo || $kube_ns == shop ]] || die "$story: DEMO_KUBE_NS must be fleet-demo or shop"
        kind get clusters 2>/dev/null | grep -qx "$kind_cluster" || die "no kind cluster $kind_cluster: run dev/demos/kind/kindctl.sh up"
        # The recording's own kubeconfig, in the story's namespace: the screen's kubectl needs no -n, and the
        # user's own current context is never used or changed.
        kind get kubeconfig --name "$kind_cluster" >"$work/kubeconfig"
        kk config set-context --current --namespace="$kube_ns" >/dev/null
    elif [[ -n $server ]]; then
        die "$story: unknown DEMO_SERVER '$server'"
    fi
    if [[ $server == kind ]]; then
        reset_kind "$kube_ns"
    else
        # The sample app must answer on the server this story uses (the dev WildFly's, or the plain one's).
        # Before the shop starts, so a story that doesn't use the dev WildFly doesn't need it.
        curl -fsS "$demo_url/status" >/dev/null ||
            die "the sample app isn't answering at $demo_url; run dev/wildfly/wildflyctl.py up and deploy (plain-up for the agent-less server)"
        [[ $server == plain ]] || reset_server
        curl -fsS -X POST "$demo_url/start" >/dev/null
    fi
    sleep 3   # a few shop lines, so the console pane doesn't open empty
    (
        export DEMO_URL=$demo_url
        # shellcheck disable=SC1090
        source "$here/$story.sh"
        if declare -F before_recording >/dev/null; then
            before_recording
        fi
    )

    # A clean environment: no host name, user name or local path reaches the recording. The
    # XDG data and config dirs stay the user's, since rootless podman (behind a `docker` shim)
    # finds its containers there, not through a daemon; they're only read, never printed.
    local -a clean_env=(env -i "HOME=$work/home" "PATH=$PATH" "TERM=xterm-256color"
        "LANG=C.UTF-8" "SHELL=/bin/bash" "XDG_RUNTIME_DIR=${XDG_RUNTIME_DIR:-}"
        "XDG_DATA_HOME=${XDG_DATA_HOME:-$HOME/.local/share}"
        "XDG_CONFIG_HOME=${XDG_CONFIG_HOME:-$HOME/.config}"
        "DEMO_CONTAINER=$container" "DEMO_INTERACTIVE=$([[ $mode == rehearse ]] && echo 1 || echo 0)")
    [[ $server != kind ]] || clean_env+=("KUBECONFIG=$work/kubeconfig" "DEMO_KUBE_NS=$kube_ns"
        "DEMO_CLI_JAR=$root/logaperture-cli/target/logaperture-cli.jar")
    [[ -n ${DOCKER_HOST:-} ]] && clean_env+=("DOCKER_HOST=$DOCKER_HOST")

    tmux -L "$socket" kill-server 2>/dev/null || true
    local console_pane story_pane
    console_pane=$("${clean_env[@]}" tmux -L "$socket" -f "$here/tmux.conf" \
        new-session -d -P -F '#{pane_id}' -s demo -x "$cols" -y "$rows" "$here/console.sh")
    tmux -L "$socket" select-pane -t "$console_pane" -T "$([[ $server == kind ]] && echo "every instance's log" || echo "server console")"
    story_pane=$(tmux -L "$socket" split-window -v -P -F '#{pane_id}' \
        -l $((rows - story_console_rows - 1)) -t "$console_pane" \
        "DEMO_LOG_PANE=$console_pane $here/run-story.sh $story $work/status")
    tmux -L "$socket" select-pane -t "$story_pane" -T "logctl"

    if [[ $mode == rehearse ]]; then
        tmux -L "$socket" attach -t demo
    else
        "${clean_env[@]}" asciinema rec --headless --quiet --overwrite \
            --output-format asciicast-v2 --window-size "${cols}x${rows}" --idle-time-limit 1 \
            --title="$title" --command="tmux -L $socket attach -t demo" "$work/$story.cast"
    fi

    status=$(cat "$work/status" 2>/dev/null || echo "no status")
    if [[ $server == plain ]]; then
        python3 "$root/dev/wildfly/wildflyctl.py" plain-down >&2
        trap - EXIT
    elif [[ $server == kind ]]; then
        after_kind "$kube_ns"
    else
        reset_server
    fi
    if [[ $status != 0 ]]; then
        cat "$work/status.err" >&2 2>/dev/null || true
        die "$story failed ($status); nothing written. Rehearse it: dev/demos/record.sh --rehearse $story"
    fi
    if [[ $mode == record ]]; then
        mkdir -p "$out_dir"
        # End on the story's last screen: drop tmux restoring the terminal ("[exited]"), which
        # arrives in one burst, split over several events, just before the exit event.
        perl -e '
            my @events = <STDIN>;
            my ($end) = map { /^\[([0-9.]+), "x"/ ? $1 : () } @events;
            for (@events) {
                my ($t) = /^\[([0-9.]+),/;
                print unless defined $t && defined $end && $t >= $end - 0.05;
            }
        ' <"$work/$story.cast" >"$out_dir/$story.cast"
        printf 'recorded %s\n' "${out_dir#"$root"/}/$story.cast"
    fi
    rm -rf "$work"
}

mode=record
if [[ ${1:-} == --rehearse ]]; then
    mode=rehearse
    shift
fi
[[ $# -gt 0 ]] || die "usage: record.sh [--rehearse] all | STORY..."
for tool in tmux asciinema perl curl docker; do
    command -v "$tool" >/dev/null || die "$tool is not installed"
done
# podman's docker shim prints a notice on every call, which would land in both panes.
if docker version 2>&1 | grep -q 'Emulate Docker CLI'; then
    die "podman's docker shim prints a notice that would be recorded; quiet it: sudo touch /etc/containers/nodocker"
fi

if [[ $1 == all ]]; then
    set -- "${stories[@]}"
    if command -v kind >/dev/null && command -v kubectl >/dev/null && command -v jq >/dev/null; then
        set -- "$@" "${kind_stories[@]}"
    else
        printf 'record.sh: skipping %s: they need kind, kubectl and jq (dev/demos/kind/kindctl.sh up)\n' "${kind_stories[*]}" >&2
    fi
fi
for story in "$@"; do
    record_story "$story" "$mode"
done
