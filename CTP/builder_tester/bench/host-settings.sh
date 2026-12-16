#!/bin/bash
# Host settings for builder-tester shell runs. Run as root. Works on func45 and on rnd06_dev.
# Nothing here survives a reboot, and every "apply" has a "revert".
#
#   host-settings.sh status
#   host-settings.sh zram-apply  <tester-user> [logical-size] [memory-limit]
#   host-settings.sh zram-revert
#   host-settings.sh dirty-apply
#   host-settings.sh dirty-revert
#   host-settings.sh swap-apply  [logical-size] [memory-limit]
#   host-settings.sh swap-revert
#
# zram-apply: a compressed RAM block device with an xfs filesystem on /mnt/bt_scratch, writable
#   by <tester-user> (jun2 on func45, qahome on rnd06_dev). The tester uses it when its
#   tester.conf has shell_scratch_dir=/mnt/bt_scratch. Defaults: logical size 3 x RAM (what a
#   case sees as disk size), memory limit RAM / 5 (the most real memory the device may take;
#   beyond it writes fail instead of the host running out of memory).
# dirty-apply: lets written data stay in memory longer before the kernel writes it to disk
#   (background threshold 15% of RAM, age 120 s). Only useful together with
#   shell_overlay_volatile=true, and of little use at full-suite load.
# swap-apply: a compressed RAM swap device used before the disk swap (priority 100), and
#   vm.swappiness=100. An idle test database server holds about 560 MiB of memory of which 80%
#   is empty or near-empty pages; these compress to almost nothing, so more test slots fit in
#   the same RAM. Defaults: logical size RAM / 2, memory limit RAM / 8. The disk swap is left
#   as it is.
set -euo pipefail

MNT=${BT_SCRATCH_MNT:-/mnt/bt_scratch}
STATE=/run/bt-host-settings
DIRTY_KEYS="vm.dirty_background_ratio vm.dirty_background_bytes vm.dirty_expire_centisecs"
MEM_KB=$(awk '/^MemTotal:/ {print $2}' /proc/meminfo)

need_root() { [ "$(id -u)" -eq 0 ] || { echo "run as root" >&2; exit 1; }; }
scratch_dev() { findmnt -n -o SOURCE --target "$MNT" 2>/dev/null | grep '^/dev/zram' || true; }
mounted_here() { [ "$(findmnt -n -o TARGET --target "$MNT" 2>/dev/null)" = "$MNT" ]; }

status() {
  echo "== memory"; free -m | sed -n 1,3p
  echo "== dirty-page settings"; sysctl vm.dirty_background_ratio vm.dirty_background_bytes vm.dirty_ratio vm.dirty_bytes vm.dirty_expire_centisecs
  [ -f "$STATE.dirty" ] && echo "(changed by this script; saved values in $STATE.dirty)"
  echo "== swap (compressed swap applied by this script: $(cat "$STATE.swap" 2>/dev/null || echo no))"; swapon --show; sysctl vm.swappiness
  echo "== scratch on $MNT"
  if mounted_here && [ -n "$(scratch_dev)" ]; then
    local dev; dev=$(scratch_dev); local b=/sys/block/${dev#/dev/}
    zramctl "$dev"
    # mm_stat: orig_data compr_data mem_used mem_limit mem_used_max same_pages ...
    awk '{printf "stored %.0f MiB, compressed to %.0f MiB, memory used %.0f MiB (peak %.0f MiB), limit %.0f MiB, zero-filled pages %d\n", $1/1048576, $2/1048576, $3/1048576, $5/1048576, $4/1048576, $6}' "$b/mm_stat"
    df -h "$MNT" | sed -n 2p
    ls -ld "$MNT"
  else
    echo "not set up"
  fi
}

zram_apply() {
  need_root
  local user=${1:?usage: zram-apply <tester-user> [logical-size] [memory-limit]}
  id "$user" >/dev/null
  local size=${2:-$((MEM_KB * 3 / 1024))M} limit=${3:-$((MEM_KB / 5 / 1024))M}
  if mounted_here; then echo "$MNT is already a mount point; run zram-revert first" >&2; exit 1; fi
  modprobe zram
  local dev; dev=$(zramctl --find --size "$size")
  echo "$limit" > "/sys/block/${dev#/dev/}/mem_limit"
  mkfs.xfs -q -f "$dev"
  # The bare mount point stays root-owned: if the device is gone after a reboot, the tester
  # cannot write here and falls back to its work directory instead of filling the root disk.
  mkdir -p "$MNT"; chown root:root "$MNT"; chmod 755 "$MNT"
  mount -o discard,noatime "$dev" "$MNT"
  if command -v restorecon >/dev/null 2>&1; then restorecon "$MNT" || true; fi   # SELinux label of a mount point
  chown "$user": "$MNT"; chmod 755 "$MNT"
  echo "$dev" > "$STATE.zram"
  echo "scratch ready: $dev, logical size $size, memory limit $limit, owner $user"
  status
}

zram_revert() {
  need_root
  local dev; dev=$(scratch_dev)
  [ -n "$dev" ] || dev=$(cat "$STATE.zram" 2>/dev/null || true)
  if mounted_here; then
    umount "$MNT" || { echo "$MNT is busy: stop shell runs that use it, then retry" >&2; exit 1; }
  fi
  if [ -n "$dev" ] && [ -b "$dev" ]; then zramctl --reset "$dev"; fi
  rm -f "$STATE.zram"
  modprobe -r zram 2>/dev/null || true   # stays loaded if another zram device is in use
  echo "scratch removed"
}

dirty_apply() {
  need_root
  if [ ! -f "$STATE.dirty" ]; then
    for k in $DIRTY_KEYS; do echo "$k=$(sysctl -n "$k")"; done > "$STATE.dirty"
  fi
  sysctl -w vm.dirty_background_bytes=$((MEM_KB * 1024 * 15 / 100)) vm.dirty_expire_centisecs=12000
  echo "saved the previous values in $STATE.dirty"
}

dirty_revert() {
  need_root
  [ -f "$STATE.dirty" ] || { echo "nothing to revert (no $STATE.dirty)"; exit 0; }
  # Setting a *_bytes key clears its *_ratio twin and the other way round, so only the one that
  # was in use is written back.
  local ratio bytes
  ratio=$(sed -n 's/^vm.dirty_background_ratio=//p' "$STATE.dirty")
  bytes=$(sed -n 's/^vm.dirty_background_bytes=//p' "$STATE.dirty")
  if [ "${bytes:-0}" != 0 ]; then sysctl -w vm.dirty_background_bytes="$bytes"; else sysctl -w vm.dirty_background_ratio="$ratio"; fi
  sysctl -w vm.dirty_expire_centisecs="$(sed -n 's/^vm.dirty_expire_centisecs=//p' "$STATE.dirty")"
  rm -f "$STATE.dirty"
}

swap_apply() {
  need_root
  [ -f "$STATE.swap" ] && { echo "already applied ($(cat "$STATE.swap")); run swap-revert first" >&2; exit 1; }
  local size=${1:-$((MEM_KB / 2 / 1024))M} limit=${2:-$((MEM_KB / 8 / 1024))M}
  modprobe zram
  local dev; dev=$(zramctl --find --size "$size")
  echo "$limit" > "/sys/block/${dev#/dev/}/mem_limit"
  mkswap "$dev" >/dev/null
  swapon -p 100 "$dev"
  echo "$dev $(sysctl -n vm.swappiness)" > "$STATE.swap"
  sysctl -w vm.swappiness=100
  echo "compressed swap ready: $dev, logical size $size, memory limit $limit"
  swapon --show
}

swap_revert() {
  need_root
  [ -f "$STATE.swap" ] || { echo "nothing to revert (no $STATE.swap)"; exit 0; }
  local dev old; read -r dev old < "$STATE.swap"
  # swapoff moves the pages back into RAM (or the disk swap): do it while no shell runs are active
  swapoff "$dev"
  zramctl --reset "$dev"
  sysctl -w vm.swappiness="$old"
  rm -f "$STATE.swap"
  echo "compressed swap removed"
}

case "${1:-}" in
  status) status ;;
  zram-apply) shift; zram_apply "$@" ;;
  zram-revert) zram_revert ;;
  dirty-apply) dirty_apply ;;
  dirty-revert) dirty_revert ;;
  swap-apply) shift; swap_apply "$@" ;;
  swap-revert) swap_revert ;;
  *) sed -n 2,25p "$0"; exit 2 ;;
esac
