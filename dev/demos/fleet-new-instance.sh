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
# Story 10: a new instance starts with the fleet's settings. A fleet change, then a fourth instance joins and logs
# at the fleet's level with nobody running a command; a managed instance refuses a change of its own.
# doc/specs/demo-recordings.md, stories 9-11.

DEMO_TITLE="A new instance starts with the fleet's settings"
DEMO_SERVER=kind
DEMO_KUBE_NS=fleet-demo
DEMO_CONSOLE_ROWS=9   # the refusal wraps to three lines: the whole story needs 21 logctl rows (D6)

story() {
    hold 2
    say "A web shop running as three instances, managed by a LogAperture Hub. Their log is above."
    say "Payments are failing now and then. Debug the payment code on the fleet for an hour:"
    run logctl --fleet shop set logger com.example.shop.payment DEBUG for 1h
    expect_output 'shop-2 +applied'
    wait_each 'DEBUG +\[payment\.' 15 shop-0 shop-1 shop-2
    say "Traffic grows, and a fourth instance starts:"
    run kubectl scale statefulset shop --replicas=4
    wait_each 'DEBUG +\[payment\.' 60 shop-3
    say "Nobody ran a command for shop-3. The fleet's settings are the hub's, and every instance takes them."
    say "A change on one instance alone would drift from the rest, so a managed instance refuses it:"
    run kubectl exec shop-1 -- logctl set logger com.example.shop.payment INFO
    expect_output 'managed by LogAperture Hub'
    hold 3
}
