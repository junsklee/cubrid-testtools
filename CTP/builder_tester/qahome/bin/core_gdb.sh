#!/bin/bash
# Opens a core of a regression run's crash archive with gdb, with the libraries of the image it crashed in: those of
# the tester's host are others, and gdb would show wrong frames for them.
#
#   core_gdb.sh ARCHIVE [CORE] [gdb arguments, e.g. -batch -ex 'thread apply all bt']
#
# ARCHIVE: ~/ERROR_BACKUP/AUTO_<build>_<time>.tar.gz, or the directory it was unpacked to. CORE: a name in it
# (core.1234); without it the only one. An archive that kept only the stacks has a text in the core's place that names
# the one with a core. QDR_IMAGE: the image, cubridci/cubridci:test_rl8.10 without it.
set -e
archive=$(readlink -f "$1") || { sed -n 2,10p "$0"; exit 2; }
[ -e "$archive" ] || { sed -n 2,10p "$0"; exit 2; }
shift
core=""; case "$1" in core*) core=$1; shift;; esac
dir=$archive
if [ -f "$archive" ]; then
    tmp=$(mktemp -d "${TMPDIR:-/tmp}/core_gdb.XXXXXX")
    trap 'rm -rf "$tmp"' EXIT
    tar xzf "$archive" -C "$tmp"
    dir=$tmp/$(basename "$archive" .tar.gz)
fi
# a real core first: CTP's check archives every file called core*, a database's as well
all=$(cd "$dir" && find . -name 'core*' -type f ! -path './init_path/*' | sort)
[ -n "$core" ] || core=$(cd "$dir" && while IFS= read -r f; do case "$(file -b "$f")" in *"core file"*) echo "${f##*/}"; break;; esac; done <<< "$all")
[ -n "$core" ] || { core=${all%%$'\n'*}; core=${core##*/}; }
file=$(cd "$dir" && find . -name "$core" -type f | head -n 1)
[ -n "$file" ] || { echo "no core file $core in $archive" >&2; exit 1; }
case "$(file -b "$dir/$file")" in
    *"core file"*) ;;
    *) cat "$dir/$file"; exit 1;;
esac
tty=-i; [ ! -t 0 ] || [ ! -t 1 ] || tty=-it
# the core names its files by their paths in the container: $CUBRID was /root/CUBRID, a link to /opt/cubrid
exe=$(file -b "$dir/$file" | sed -n "s/.*execfn: '\([^']*\)'.*/\1/p"); exe=${exe##*/}
[ -n "$exe" ] || { exe=$(file -b "$dir/$file" | sed -n "s/.*from '\([^' ]*\).*/\1/p"); exe=${exe##*/}; }
docker run --rm $tty --network none --entrypoint bash -v "$dir":/archive:ro "${QDR_IMAGE:-cubridci/cubridci:test_rl8.10}" -c '
    rm -rf /opt/cubrid /root/CUBRID /home/CUBRID
    for d in /opt/cubrid /root/CUBRID /home/CUBRID; do ln -sfn /archive/CUBRID $d; done
    export LD_LIBRARY_PATH=/archive/CUBRID/lib:/archive/CUBRID/cci/lib
    exe=$1; core=$2; shift 2
    [ -x "/archive/CUBRID/bin/$exe" ] || exe=cub_server
    # gdb 8.2 dies in "bt full" on a static member of a debug server
    exec gdb -iex "set print static-members off" "/archive/CUBRID/bin/$exe" "/archive/$core" "$@"' core_gdb "$exe" "$file" "$@"
