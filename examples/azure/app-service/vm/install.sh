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

# Installs or updates the hub and logctl on the VM as guide/fleets/set-up-a-hub.md says, with the release's own systemd
# unit. Runs as root, from the folder env.sh's install_hub copied it to. vm/prepare.sh has run before.
set -euo pipefail
cd "$(dirname "$0")"
disk=/var/lib/logaperture-hub/disk
mountpoint -q $disk || { echo "the storage disk isn't mounted at $disk" >&2; exit 1; }

# 1. The release, in /opt/logaperture. Replaced whole, so nothing of an older one stays.
rm -rf /opt/logaperture.new && mkdir /opt/logaperture.new
(cd /opt/logaperture.new && jar xf "$OLDPWD/logaperture.zip")
top=$(ls /opt/logaperture.new)
chmod 0755 /opt/logaperture.new/"$top"/bin/logctl /opt/logaperture.new/"$top"/bin/logaperture-hub
rm -rf /opt/logaperture.old; [ ! -d /opt/logaperture ] || mv /opt/logaperture /opt/logaperture.old
mv /opt/logaperture.new/"$top" /opt/logaperture && rmdir /opt/logaperture.new && rm -rf /opt/logaperture.old
chmod -R go-w /opt/logaperture
ln -sfn /opt/logaperture/bin/logctl /usr/local/bin/logctl

# 2 to 4. The key, the join token and the config file. Only the hub's account can read them.
install -d -o root -g logaperture-hub -m 0750 /etc/logaperture-hub
install -o root -g logaperture-hub -m 0640 hub.p12 hub.p12.password join-tokens /etc/logaperture-hub/
cat > hub.conf <<CONF
name=test-hub
listen=0.0.0.0:8443
tls.keystore=hub.p12
tls.keystore.password-file=hub.p12.password
storage=$disk/state
tokens.file=join-tokens
CONF
install -o root -g logaperture-hub -m 0640 hub.conf /etc/logaperture-hub/hub.conf
install -d -o logaperture-hub -g logaperture-hub -m 0700 $disk/state

# 5. Start it, with the release's unit as it ships.
install -m 0644 /opt/logaperture/examples/hub/systemd/logaperture-hub.service /etc/systemd/system/
systemctl daemon-reload
systemctl enable -q logaperture-hub
systemctl restart logaperture-hub
cd /
for _ in $(seq 60); do sudo -u logaperture-hub logctl hub status > /dev/null 2>&1 && break; sleep 1; done
sudo -u logaperture-hub logctl hub status > /dev/null || { journalctl -u logaperture-hub -n 20 --no-pager >&2; exit 1; }
rm -rf /tmp/hub-install
