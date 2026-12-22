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

# Installs LogAperture Hub on the VM's first boot, the steps of https://logaperture.org/fleets/set-up-a-hub/.
# A Terraform template: main.tf fills in the values in dollar-braces; a doubled dollar is a plain one.
# Output in /var/log/cloud-init-output.log. Safe to run again: sudo bash /var/lib/cloud/instance/user-data.txt
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
hub_name='${hub_name}' vault='${key_vault_name}' client_id='${identity_client_id}'
version='${logaperture_version}' sha256='${logaperture_sha256}' url='${logaperture_url}'
url=$${url:-https://repo1.maven.org/maven2/org/logaperture/logaperture/$version/logaperture-$version.zip}
disk=/var/lib/logaperture-hub/disk label=logaperture-hub
say() { echo "logaperture-hub setup: $*"; }

# A JDK (logctl attaches to the hub), and the hub's own account.
command -v javac > /dev/null || apt-get -o DPkg::Lock::Timeout=300 -qq update
command -v javac > /dev/null || apt-get -o DPkg::Lock::Timeout=300 -qq install -y openjdk-21-jdk-headless unzip > /dev/null
id logaperture-hub > /dev/null 2>&1 || useradd --system --no-create-home --shell /usr/sbin/nologin logaperture-hub

# 1. The release, checked, in /opt/logaperture.
if [ "$(cat /opt/logaperture/VERSION 2> /dev/null)" != "$version" ]; then
  work=$(mktemp -d)
  curl -fsSL --retry 5 -o "$work/logaperture.zip" "$url"
  echo "$sha256  $work/logaperture.zip" | sha256sum -c -
  unzip -q "$work/logaperture.zip" -d "$work"
  rm -rf /opt/logaperture && mv "$work/logaperture-$version" /opt/logaperture && rm -rf "$work"
  echo "$version" > /opt/logaperture/VERSION
  chmod -R go-w /opt/logaperture
  ln -sfn /opt/logaperture/bin/logctl /usr/local/bin/logctl
fi

# 2 and 3. The key and the join token, from Key Vault with the VM's identity. Key Vault gives the key
# as a PKCS#12 file with an empty password.
secret() { # <name>: prints the secret's value
  local token
  token=$(curl -fsS -H Metadata:true \
    "http://169.254.169.254/metadata/identity/oauth2/token?api-version=2018-02-01&resource=https://vault.azure.net&client_id=$client_id" \
    | python3 -c 'import json,sys; print(json.load(sys.stdin)["access_token"])')
  curl -fsS -H "Authorization: Bearer $token" "https://$vault.vault.azure.net/secrets/$1?api-version=7.4" \
    | python3 -c 'import json,sys; print(json.load(sys.stdin)["value"])'
}
install -d -o root -g logaperture-hub -m 0750 /etc/logaperture-hub
for try in $(seq 30); do # a new role assignment can take a few minutes to reach Key Vault
  if key=$(secret hub 2> /dev/null) && tokens=$(secret join-tokens 2> /dev/null); then break; fi
  [ "$try" != 30 ] || { say "couldn't read the key and token from Key Vault $vault"; exit 1; }
  sleep 20
done
umask 027
base64 -d <<< "$key" > /etc/logaperture-hub/hub.p12
: > /etc/logaperture-hub/hub.p12.password
echo "$tokens" > /etc/logaperture-hub/join-tokens
chgrp logaperture-hub /etc/logaperture-hub/hub.p12 /etc/logaperture-hub/hub.p12.password /etc/logaperture-hub/join-tokens
umask 022

# The storage disk: LUN 0, formatted only when it is blank, and mounted by its label.
# --8<-- [start:disk]
if ! mountpoint -q $disk; then
  dev=
  for _ in $(seq 150); do # Terraform attaches the disk after the VM starts
    [ -e /dev/disk/azure/scsi1/lun0 ] && dev=$(readlink -f /dev/disk/azure/scsi1/lun0) && break
    sleep 2
  done
  [ -n "$dev" ] || { say "the storage disk (LUN 0) isn't attached"; exit 1; }
  rc=0; type=$(blkid -p -o value -s TYPE "$dev") || rc=$?
  if [ $rc = 2 ] && [ -z "$(wipefs -n "$dev")" ] && [ "$(lsblk -nro NAME "$dev" | wc -l)" = 1 ]; then
    mkfs.ext4 -q -L $label "$dev" # blank: nothing on it, not even a partition table
  elif [ "$(blkid -p -o value -s LABEL "$dev")" != $label ]; then
    say "$dev isn't blank and isn't labelled $label, so it was left alone"; exit 1
  fi
  mkdir -p $disk
  grep -q "LABEL=$label " /etc/fstab || echo "LABEL=$label $disk ext4 defaults,nofail 0 2" >> /etc/fstab
  mount $disk
fi
# --8<-- [end:disk]

# 4. The config file.
cat > /etc/logaperture-hub/hub.conf << CONF
name=$hub_name
listen=0.0.0.0:8443
tls.keystore=hub.p12
tls.keystore.password-file=hub.p12.password
storage=$disk/state
tokens.file=join-tokens
CONF
chgrp logaperture-hub /etc/logaperture-hub/hub.conf && chmod 0640 /etc/logaperture-hub/hub.conf

# 5. Start it, with the release's systemd unit.
install -m 0644 /opt/logaperture/examples/hub/systemd/logaperture-hub.service /etc/systemd/system/
systemctl daemon-reload
systemctl enable -q logaperture-hub
systemctl restart logaperture-hub
cd /
hubctl() { sudo -u logaperture-hub logctl "$@"; }
for _ in $(seq 60); do hubctl hub status > /dev/null 2>&1 && break; sleep 2; done

# 6. Set up the storage, but only a folder this script made, on the disk it labelled. Storage that
# holds anything is left as it is: the hub serves from it by itself, or stays in maintenance for a
# person to look at.
# --8<-- [start:setup]
if [ ! -e $disk/state ]; then
  install -d -o logaperture-hub -g logaperture-hub -m 0700 $disk/state
  hubctl hub setup --yes
  hubctl hub serve
fi
# --8<-- [end:setup]
hubctl hub status
