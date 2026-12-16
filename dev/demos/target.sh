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
# Story 11: --target, no hub needed. The same shop without a hub: one logctl command on every pod through kubectl,
# and a restarted pod back at its own level, which is when a hub is the better choice.
# doc/specs/demo-recordings.md, stories 9-11.

DEMO_TITLE="--target, no hub needed"
DEMO_SERVER=kind
DEMO_KUBE_NS=shop
DEMO_CONSOLE_ROWS=9   # three instances' answers take 12 rows: the whole story needs 21 logctl rows (D6)

story() {
    hold 2
    say "The same web shop, three instances on Kubernetes, without a hub. Their log is above."
    say "Run one logctl command on every pod, through your own kubectl:"
    run logctl --target k8s:shop/statefulset/shop set logger com.example.shop.checkout DEBUG for 10m --yes
    expect_output '3 of 3 instances done'
    wait_each 'DEBUG +\[checkout\.' 15 shop-0 shop-1 shop-2
    say "It changed the instances that were running. One restarts, as instances do:"
    run kubectl delete pod shop-1
    # The new shop-1 starts its orders from the beginning again.
    wait_for '^[0-9:]{8} shop-1 INFO .*Order 11421 placed' 60
    hold 10
    expect_absent '^[0-9:]{8} shop-1 DEBUG '
    say "For instances that come and go, and should all carry the same settings, use a hub."
    hold 3
}
