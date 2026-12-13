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

# Usage: ./update.sh [--from-source] [--yes]
# Installs LogAperture and the shop again on an environment that exists: another release, or a changed checkout.
. "$(dirname "$0")/env.sh"
options "$@"; ready
get_logaperture; build_shop
follow_ip; start_vm; queries
install_hub; install_shop
say "Updated to LogAperture $VERSION. For about 90 seconds the fleet still counts the instances that were replaced."
