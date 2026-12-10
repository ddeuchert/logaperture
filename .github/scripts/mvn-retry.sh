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

# Runs ./mvnw with the given arguments, and runs it again, up to twice, when it failed only because Maven
# Central refused or dropped a download. A matrix that starts many jobs at once gets "429 Too Many Requests"
# from Central; every Log4j 2 nightly failure from 2026-11-20 to 2026-12-09 was that, never a test. Any other
# failure, a failing test included, fails at once.
#
#   mvn-retry.sh -B --no-transfer-progress verify ...

set -uo pipefail

# What Maven prints when Central refused a download, or when it remembers that it did (a refusal is cached in
# the local repository, so the next run doesn't even ask: the *.lastUpdated files are removed before a retry).
refused='status code: (429|5[0-9][0-9])|Could not transfer artifact .* from/to central|failed to transfer from https://repo\.maven\.apache\.org'

log=$(mktemp)
attempts=3
for attempt in $(seq "$attempts"); do
  ./mvnw "$@" 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  if [ "$status" -eq 0 ]; then
    exit 0
  fi
  if ! grep -q -E "$refused" "$log"; then
    exit "$status"
  fi
  if [ "$attempt" -eq "$attempts" ]; then
    break
  fi
  wait=$((attempt * 30))
  echo "::warning::Maven Central refused a download (attempt $attempt of $attempts); trying again in $wait s"
  find "$HOME/.m2/repository" -name '*.lastUpdated' -delete 2>/dev/null || true
  sleep "$wait"
done
echo "::error::Maven Central refused a download on all $attempts attempts"
exit "$status"
