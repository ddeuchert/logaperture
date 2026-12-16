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
# Story 9: every instance at once. Three instances of the shop, managed by a LogAperture Hub as fleet shop; one
# command raises a level on all of them, and it ends on all of them. doc/specs/demo-recordings.md, stories 9-11.

DEMO_TITLE="Every instance at once"
DEMO_SERVER=kind
DEMO_KUBE_NS=fleet-demo

story() {
    hold 2
    say "A web shop running as three instances behind a load balancer, managed by a LogAperture Hub. Their log is above."
    expect_absent ' DEBUG '
    say "Debug the checkout code on every instance for a while: 30 seconds here, an hour in real life."
    run logctl --fleet shop set logger com.example.shop.checkout DEBUG for 30s
    expect_output 'shop-2 +applied'
    wait_each 'DEBUG +\[checkout\.' 15 shop-0 shop-1 shop-2
    hold 3
    say "Now wait. Nobody has to put it back on each instance..."
    # Each instance reverts on its own sweep tick, a few seconds apart: wait until none has logged DEBUG for a while.
    wait_gone ' DEBUG ' 90
    hold 4
    wait_gone ' DEBUG ' 30
    say "One command changed every instance, and it ended on every instance."
    hold 3
}
