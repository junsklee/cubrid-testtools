#!/bin/bash
# What a re-run of a failed case adds to the run of a case (docs/QAHOME_REGRESSION.md, section 11), run by
# RegressionScript inside the container. RerunCase puts it into the case's regression directory with what it needs:
#
#   rerun_case.sh before ROOT SCRIPT   in the case's directory, before the case: fix/<n> goes to ROOT/<path> for each
#                                      line "<n><TAB><path>" of fix/list (only this container sees it), and SCRIPT
#                                      sources capture.sh from its first line, as CTP's rerun_capture_install does it
#   rerun_case.sh after                what capture.sh kept, as capture.tgz (one directory: capture)
#
# Exit status 1: the fix is not in place, and the case must not run. Without the capture it runs all the same.
out=$(cd "$(dirname "$0")" && pwd)
dir=$(cat "$out/capture.dir" 2>/dev/null)
case "$1" in
    before)
        root=$2 script=$3
        if [ -f "$out/fix/list" ]; then
            while IFS=$'\t' read -r n path; do
                if ! { mkdir -p "$(dirname "$root/$path")" && cat "$out/fix/$n" > "$root/$path" && cmp -s "$out/fix/$n" "$root/$path"; }; then
                    echo "regression: cannot write the fix file $path"
                    exit 1
                fi
            done < "$out/fix/list"
        fi
        if [ -n "$dir" ] && mkdir -p "$HOME/$dir/capture" && cp "$out/capture.sh" "$HOME/$dir/capture.sh"; then
            # one more command in front of the first line: the line count does not change
            line="[ -f \"\$HOME/$dir/capture.sh\" ] && . \"\$HOME/$dir/capture.sh\"; "
            awk -v l="$line" 'NR == 1 { print l $0; next } { print }' "$script" > "$script.qdr_tmp" \
                && chmod --reference="$script" "$script.qdr_tmp" && mv -f "$script.qdr_tmp" "$script" \
                || { rm -f "$script.qdr_tmp"; echo "regression: no log capture: cannot change $script"; }
        fi
        exit 0;;
    after)
        [ -z "$dir" ] || [ ! -d "$HOME/$dir/capture" ] || tar czf "$out/capture.tgz" -C "$HOME/$dir" capture 2>/dev/null || rm -f "$out/capture.tgz"
        exit 0;;
esac
exit 2
