#!/bin/bash
# Does overlayfs "volatile" on this kernel drop fsync / fdatasync / O_SYNC for files in the upper layer?
# Run inside a privileged container with /rt on the host disk (anonymous volume).
N=${N:-1500}
uname -r
gcc -O1 -o /tmp/syncw /src/syncw.c || exit 1
mkdir -p /rt/low /rt/n/upper /rt/n/work /rt/n/m /rt/v/upper /rt/v/work /rt/v/m /rt/plain
mount -t overlay overlay -o lowerdir=/rt/low,upperdir=/rt/n/upper,workdir=/rt/n/work /rt/n/m || exit 1
mount -t overlay overlay -o volatile,lowerdir=/rt/low,upperdir=/rt/v/upper,workdir=/rt/v/work /rt/v/m || { echo "volatile mount refused"; exit 2; }
grep -c "volatile" /proc/mounts
for round in 1 2 3 4; do
  if [ $((round % 2)) = 1 ]; then order="n v"; else order="v n"; fi
  for m in $order; do
    line="round $round $m:"
    for mode in fsync fdatasync osync none; do
      line="$line $mode $(/tmp/syncw /rt/$m/m/$mode.$round $mode $N)s"
    done
    echo "$line"
  done
done
sync
umount /rt/n/m /rt/v/m
