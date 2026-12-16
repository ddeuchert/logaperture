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

# Prepares the VM once, for setup.sh: a JDK, the hub's account, and the hub's storage disk, as
# guide/fleets/set-up-a-hub.md asks of a host. Runs as root. Safe to run again.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
cloud-init status --wait > /dev/null 2>&1 || true
if ! command -v javac > /dev/null; then
  echo "Installing a JDK (output in /var/log/logaperture-test-apt.log)"
  # Azure's own Ubuntu mirror refused connections once, then was very slow; archive.ubuntu.com was fast
  # from the same VM. So use that one, and still try a few times.
  sed -i 's|http://azure\.archive\.ubuntu\.com/|http://archive.ubuntu.com/|' /etc/apt/sources.list.d/*.sources /etc/apt/sources.list 2> /dev/null || true
  # An install left from an earlier setup.sh that was stopped would hold apt's locks.
  pkill -x apt-get 2> /dev/null && sleep 5 || true
  apt_opts=(-o DPkg::Lock::Timeout=300 -o Acquire::Retries=3)
  : > /var/log/logaperture-test-apt.log
  for try in 1 2 3 4 5; do
    # An install that was stopped leaves dpkg half done, and apt-get refuses to install until it is finished. If an
    # earlier dpkg still holds the lock this fails, apt-get waits for the lock, and the next try finishes it.
    dpkg --configure -a >> /var/log/logaperture-test-apt.log 2>&1 || true
    if { apt-get "${apt_opts[@]}" update -q && apt-get "${apt_opts[@]}" install -yq openjdk-21-jdk-headless; } >> /var/log/logaperture-test-apt.log 2>&1; then
      break
    fi
    if [ "$try" = 5 ]; then
      tail -20 /var/log/logaperture-test-apt.log >&2; echo "installing the JDK failed after 5 tries" >&2; exit 1
    fi
    echo "The package mirror didn't answer (try $try of 5). Trying again in 60 seconds."
    sleep 60
  done
fi
id logaperture-hub > /dev/null 2>&1 || useradd --system --no-create-home --shell /usr/sbin/nologin logaperture-hub

# The storage goes on its own disk, mounted at /var/lib/logaperture-hub/disk (the guide's path). Only a disk with
# nothing on it is formatted. install.sh makes the hub's folder on it.
disk=/var/lib/logaperture-hub/disk
if ! mountpoint -q $disk; then
  dev=
  for _ in $(seq 30); do
    for d in /dev/disk/azure/data/by-lun/0 /dev/disk/azure/scsi1/lun0; do
      [ -e "$d" ] && dev=$(readlink -f "$d") && break 2
    done
    sleep 2
  done
  [ -n "$dev" ] || { echo "the data disk was not found" >&2; exit 1; }
  [ "$(lsblk -nro NAME "$dev" | wc -l)" = 1 ] || { echo "$dev has partitions, so it was left alone" >&2; exit 1; }
  # blkid exits with 2 when it finds nothing. Any other failure, such as a read error, must not lead to formatting.
  rc=0; type=$(blkid -p -o value -s TYPE "$dev") || rc=$?
  if [ $rc = 2 ]; then
    found=$(wipefs -n "$dev")
    [ -z "$found" ] || { echo "$dev isn't empty, so it was left alone" >&2; exit 1; }
    mkfs.ext4 -q "$dev"; type=ext4
  elif [ $rc != 0 ]; then
    echo "could not read $dev (blkid exit $rc), so it was left alone" >&2; exit 1
  fi
  [ "$type" = ext4 ] || { echo "$dev has $type on it, so it was left alone" >&2; exit 1; }
  mkdir -p $disk
  uuid=$(blkid -p -o value -s UUID "$dev")
  grep -q "$uuid" /etc/fstab || echo "UUID=$uuid $disk ext4 defaults,nofail 0 2" >> /etc/fstab
  mount $disk
fi
