#!/bin/bash
# crash_check.sh FUNCTION ARGS... : one of CTP's crash functions (shell_utils.sh: do_check_more_errors,
# do_save_snapshot_by_type) for a case of a regression run. Design: docs/QAHOME_REGRESSION.md, section 8.
#
# It runs after the case (RegressionScript), and inside it whenever CTP itself checks there: CTP's "cubrid"
# wrapper does so before every deletedb and after a failed server start or checkdb. The case's own copy of
# shell_utils.sh sends those calls here (CaseCrashes.install), into a shell of their own, so that nothing below
# touches the case's shell. Beside this script are CTP's original shell_utils.sh and crash.env, the address of the
# account that QAHome's crash links open.
#
# CTP's functions find cores, fatal errors and failed recoveries, write them into the case's result, and back up
# $CUBRID, the case and init_path with cp and tar into ~/ERROR_BACKUP. Only that backup is replaced:
#   - before the first copy the tester is asked what to keep (crash.N.ask, crash.N.answer): "full", the archive CTP
#     would make, for the first crashes with a SUMMARY; "stacks" for repeats, or when the disk has no room. It also
#     names the archive: CTP's name, unless another crash of this second on this host has it;
#   - "full": the directories are mounted into the backup directory instead of copied, so cores and volumes do not
#     need their size twice on the tester's disk; tar writes them sparse and with fast compression;
#   - "stacks": the full stacks, logs and configuration, and a small text in the place of each core.
# ~/ERROR_BACKUP is a directory of the case's work directory here; the tester moves the archives out of it.

QDR_OUT=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
umask 022
. "$QDR_OUT/crash.env" || exit 9
mkdir -p "$HOME" "$QDR_OUT/ERROR_BACKUP"
ln -sfn "$QDR_OUT/ERROR_BACKUP" "$HOME/ERROR_BACKUP"
# the readme names the case by its repository and branch; the checkout belongs to the host's user
[ -f "$HOME/.gitconfig" ] || git config --global --add safe.directory '*' > /dev/null 2>&1
if [ -s "$QDR_OUT/core_excludes" ]; then
    export CTP_CORE_EXCLUDE_FILE=$QDR_OUT/core_excludes
else
    unset CTP_CORE_EXCLUDE_FILE
fi

QDR_FUNCTION=$1
QDR_LINE=""
QDR_KEEP=""
QDR_ASK=""
QDR_OLD_DIR=""
QDR_MOUNTS=()

# After a case that was killed during its own check: what that one left mounted and half written.
qdr_tidy() {
    awk -v d="$QDR_OUT/ERROR_BACKUP/" 'index($5, d) == 1 {print $5}' /proc/self/mountinfo | sort -r | while IFS= read -r m; do
        umount -l "$m"
    done
    find "$QDR_OUT/ERROR_BACKUP" -xdev -mindepth 1 -maxdepth 1 \( -type d -o -name '*.part' \) -exec rm -rf {} +
}

[ "$1" != qdr_tidy ] || { qdr_tidy; exit; }

source "$QDR_OUT/shell_utils.sh" || { echo "regression: CTP's shell_utils.sh cannot be read"; exit 9; }

hostname() {
    if [ "$1" = "-i" ]; then echo "$TEST_SSH_HOST"; else command hostname "$@"; fi
}

qdr_put() {
    command cat > "$1.tmp" && command mv -f "$1.tmp" "$1"
}

# qdr_save: the case's result so far is what the tester answers when this container goes no further, with QDR_LINE in the
# place of a crash's text that is not complete.
qdr_save() {
    { [ ! -f "$QDR_RESULT" ] || command cat "$QDR_RESULT"; [ -z "$QDR_LINE" ] || echo "$QDR_LINE"; } | qdr_put "$QDR_OUT/result"
}

# qdr_rename_in OLD NEW FILE FROM: in FILE after its first FROM bytes. The names have the same length and the file
# stays the same one: a process of the case may have it open.
qdr_rename_in() {
    [ -f "$3" ] || return
    { head -c "$4" "$3"; tail -c "+$(($4 + 1))" "$3" | sed "s/$1/$2/g"; } > "$QDR_ASK.new" && command cat "$QDR_ASK.new" > "$3"
}

qdr_ask() {
    local name=${backup_dir##*/} new n=1 i=0 kb
    # the text of a crash is complete here, before anything big is written; that of a snapshot comes last
    [ "$QDR_FUNCTION" != do_check_more_errors ] || QDR_LINE=""
    qdr_save
    kb=$(du -skc "$CUBRID" "$test_case_dir" "$init_path" 2> /dev/null | tail -n 1 | cut -f1)
    # nothing slow between the directory and its question: the tester takes them in turn
    while ! mkdir "$QDR_OUT/crash.$n" 2> /dev/null; do
        if [ ! -d "$QDR_OUT/crash.$n" ]; then
            echo "regression: cannot write to $QDR_OUT"
            QDR_KEEP=stacks QDR_ASK=/dev/null
            return
        fi
        n=$((n + 1))
    done
    QDR_ASK=$QDR_OUT/crash.$n
    [ ! -f "$result_file_full_name" ] || qdr_put "$QDR_ASK.result" < "$result_file_full_name"
    printf '%s %s\n' "$name" "$kb" | qdr_put "$QDR_ASK.ask"
    # half an hour: on a busy disk the tester may have to make room first
    while [ ! -f "$QDR_ASK.answer" ] && [ $i -lt 9000 ]; do
        command sleep 0.2
        i=$((i + 1))
    done
    read -r QDR_KEEP new 2> /dev/null < "$QDR_ASK.answer"
    [ "$QDR_KEEP" = full ] || QDR_KEEP=stacks
    if [ -n "$new" ] && [ "$new" != "$name" ] && command mv "$backup_dir" "${backup_dir%/*}/$new"; then
        # CTP's own variables, so that the rest of its function works on the new name
        QDR_OLD_DIR=$backup_dir
        backup_dir=${backup_dir%/*}/$new
        backup_name=$new
        backup_fname=$new
        current_datetime=${new: -15}
        qdr_rename_in "$name" "$new" "$result_file_full_name" "${QDR_RESULT_SIZE:-0}"
        qdr_rename_in "$name" "$new" "$backup_dir/readme.txt" 0
        [ ! -f "$result_file_full_name" ] || qdr_put "$QDR_ASK.result" < "$result_file_full_name"
        qdr_save
    fi
}

# CTP calls it as "cp -rfp SRC DST"; DST may be the backup directory itself
cp() {
    local src=$2 dst=$3 f c
    [ -n "$QDR_KEEP" ] || qdr_ask
    [ -z "$QDR_OLD_DIR" ] || dst=${dst/#"$QDR_OLD_DIR"/$backup_dir}
    [ ! -d "$dst" ] || dst=${dst%/}/${src##*/}
    if [ "$QDR_KEEP" = full ]; then
        mkdir -p "$dst"
        if mount --rbind "$src" "$dst" 2> /dev/null; then
            QDR_MOUNTS+=("$dst")
        else
            rmdir "$dst"
            command cp -rfp "$src" "$dst"
        fi
        return
    fi
    case "$src" in
        "$CUBRID")
            mkdir -p "$dst"
            for f in "$src"/fullstack*; do
                [ ! -f "$f" ] || command cp -p "$f" "$dst/"
            done
            (cd "$src" && find log conf -type f -size -5120k -print0 2> /dev/null | command tar -c --null -T - 2> /dev/null) |
                command tar -x -C "$dst" 2> /dev/null
            ;;
        "$test_case_dir")
            mkdir -p "$dst/cases"
            command cp -p "$src/cases/$case_name.sh" "$result_file_full_name" "$dst/cases/" 2> /dev/null
            ;;
        *) return ;;
    esac
    # analyze_failure.sh finds a core by its name: a text there says why it is not in this archive
    [ -f temp_log ] || return
    while IFS= read -r c; do
        case "$c" in
            "$src"/*)
                f=$dst/${c#"$src"/}
                mkdir -p "${f%/*}"
                sed 1d "$QDR_ASK.answer" 2> /dev/null > "$f"
                ;;
        esac
    done < temp_log
}

# CTP calls it as "tar zcvf NAME.tar.gz NAME" in ~/ERROR_BACKUP, and removes NAME after it
tar() {
    local rc i
    if [ "$1" != zcvf ]; then
        command tar "$@"
        return
    fi
    command tar --create --sparse --use-compress-program='gzip -1' --warning=no-file-changed --warning=no-file-ignored \
        --file="$2.part" "$3"
    rc=$?
    # before CTP removes NAME: what is mounted there is the case's own $CUBRID
    for ((i = ${#QDR_MOUNTS[@]} - 1; i >= 0; i--)); do
        umount -R "${QDR_MOUNTS[$i]}" 2> /dev/null || umount -R -l "${QDR_MOUNTS[$i]}"
    done
    # 1: a file changed while it was read (the log of a process that still runs)
    if [ $rc -le 1 ]; then
        [ -z "$HOST_UID" ] || chown "$HOST_UID:$HOST_GID" "$2.part"
        command mv -f "$2.part" "$2"
    else
        command rm -f "$2.part"
    fi
    echo "$QDR_KEEP $rc" | qdr_put "$QDR_ASK.archived"
    return $rc
}

# qdr_full_stack CORE: what "analyzer.sh -f" prints, which CTP keeps as fullstack.N and QAHome's analysis takes the title and
# the text of an issue from. CTP's analyzer prints nothing at all when gdb dies, and the image's gdb 8.2 does so on a static
# member among the variables of a debug server's main thread. Then once more without static members, and when that does not
# help either, the frames without variables, from the brief stack.
qdr_full_stack() {
    local out=$QDR_OUT/fullstack.$$ home=$QDR_OUT/gdb.$$
    command analyzer.sh -f "$1" > "$out"
    if [ ! -s "$out" ]; then
        mkdir -p "$home"
        echo "set print static-members off" > "$home/.gdbinit"
        HOME=$home command analyzer.sh -f "$1" > "$out"
        command rm -f "$home/.gdbinit"
        rmdir "$home"
    fi
    if [ ! -s "$out" ]; then
        command analyzer.sh "$1" | awk '
            /^\tSUMMARY +: \[/ && !n {sub(/^[^[]*\[/, ""); sub(/\]$/, ""); print "SUMMARY:" $0; found = 1; next}
            /^-+$/ {n++; next}
            n == 1
            END {if (found) print "\n(Without variables: gdb ends when it prints those of this core.)"}' > "$out"
    fi
    command cat "$out"
    command rm -f "$out"
}

# CTP's analyzer ends a brief stack with what QAHome's table core_issue knows of it. Without the database settings
# (conf/common.conf) that lookup fails; then its answer for an unknown crash, the only one real runs show, is added, and
# what it says of the missing file, which no row of a node has, is left out.
analyzer.sh() {
    local text
    if [ "$1" = "-f" ]; then
        qdr_full_stack "$2"
        return
    fi
    text=$(command analyzer.sh "$@" | command grep -avxF '==> Skip common properties initialization')
    printf '%s\n' "$text"
    case "$text" in
        *"ISSUE RESULT:"*) ;;
        *"CORE ANALYZER"*)
            printf '%s\n' "--------------------------------------------------------" "	ISSUE RESULT: NEW ISSUE" \
                "	DESCRIPTION : Please report it to BTS." ""
            ;;
    esac
}

QDR_CASE=${2%/cases*}
QDR_RESULT=$QDR_CASE/cases/${QDR_CASE##*/}.result
# what the result had before this check: the names of an earlier crash there are not this one's
QDR_RESULT_SIZE=$(stat -c %s "$QDR_RESULT" 2> /dev/null)

qdr_cores() {
    find "$init_path" "$CUBRID" "$QDR_CASE" -name 'core*' -type f "$@" 2> /dev/null
}

qdr_look() {
    [ -z "$QDR_LINE" ] && [ -n "$(qdr_cores -print -quit)" ] || return
    QDR_LINE=": NOK found core file (CTP's check of it did not finish)"
    qdr_save
}

# A process of this container is still writing its core. On a busy disk that takes minutes; after twenty it is as it is.
qdr_dumping() {
    [ $SECONDS -lt 1200 ] && grep -qs '^CoreDumping:[[:space:]]*1' "${QDR_PROC:-/proc}"/[0-9]*/status
}

# A crash counts also when this check is cut off, by a gdb that never ends for example: until CTP's text is complete, a
# line like its own stands in for it. A check that did not end has excluded no core either.
if [ "$1" = do_save_snapshot_by_type ]; then
    QDR_LINE=": NOK found $3 error (CTP's snapshot of it did not finish)"
    qdr_save
else
    qdr_look
    if qdr_dumping; then
        # CTP's check would take half a core for the whole
        while qdr_dumping; do
            command sleep 0.2
            qdr_look
        done
        # the case is over: its cores once more (RegressionScript has counted them)
        [ ! -f "$QDR_OUT/cores.found" ] || qdr_cores | wc -l > "$QDR_OUT/cores.found"
    fi
fi
"$@"
QDR_EXIT=$?
QDR_LINE=""
# Only what is there already: the tester takes it for a case that is over, or that crashed
[ ! -f "$QDR_OUT/result" ] || qdr_save
exit $QDR_EXIT
