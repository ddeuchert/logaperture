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

# Usage: ./teardown.sh [--yes]
# Deletes the whole environment, after asking, and says it's gone only when Azure confirms it. Safe to run again.
. "$(dirname "$0")/env.sh"
[ "${1:-}" != --yes ] || YES=1
load; teardown
