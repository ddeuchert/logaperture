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

# Run every 15 minutes on the hub's VM by burnin-drive.timer: what an operator might do, at a slow pace,
# against fleet shop. Every command and its exit code goes to /var/lib/burnin/commands.log; every read's
# JSON to reads.jsonl.
set -uo pipefail
dir=/var/lib/burnin; mkdir -p "$dir"
fleet=${BURNIN_FLEET:-shop}
log() { echo "$(date -u +%FT%TZ) $*" >> "$dir/commands.log"; }
run() { # <logctl arguments>: a change
  local out rc; out=$(sudo -u logaperture-hub logctl --fleet "$fleet" "$@" --yes 2>&1); rc=$?
  log "rc=$rc logctl --fleet $fleet $*"; [ $rc = 0 ] || log "  ${out//$'\n'/ | }"
}
read_json() { # <name> <logctl arguments>: a read
  local out rc; out=$(sudo -u logaperture-hub logctl --fleet "$fleet" --json "${@:2}" 2>&1); rc=$?
  log "rc=$rc logctl --fleet $fleet --json ${*:2}"
  python3 -c 'import json,sys; print(json.dumps({"time": sys.argv[1], "read": sys.argv[2], "rc": int(sys.argv[3]), "out": sys.argv[4]}))' \
    "$(date -u +%FT%TZ)" "$1" "$rc" "$out" >> "$dir/reads.jsonl"
}
hour=$((10#$(date -u +%H))) minute=$((10#$(date -u +%M)))

# Once, the first time: a sticky change that must hold for the whole run.
if [ ! -e "$dir/sticky-set" ]; then
  run set logger com.example.shop.inventory.StockSync WARN sticky --reason "burn-in: sticky for the whole run"
  touch "$dir/sticky-set"
fi
# Hourly: a timed change that must expire by itself.
if [ $minute -lt 15 ]; then
  run set logger com.example.shop.payment.PaymentGateway DEBUG for 20m --reason "burn-in: hourly, expires"
fi
# Every 6 hours: a drop rule and a trim rule, each for an hour.
if [ $minute -lt 15 ] && [ $((hour % 6)) = 0 ]; then
  run add rule drop com.example.shop.checkout.CheckoutService --message-contains "placed" --below WARN for 1h --reason "burn-in: 6-hourly rule, expires"
  run add rule trim com.example.shop.payment.RetryQueue --frames 3 for 1h --reason "burn-in: 6-hourly rule, expires"
fi
# Every time: the reads an operator would do.
read_json status status
read_json loggers list loggers com.example.shop
read_json rules list rules
read_json top top --limit 5
