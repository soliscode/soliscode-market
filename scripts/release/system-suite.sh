#!/usr/bin/env bash
# T-0263 — runs the full system suite once, and records a green result for the source tree it
# ran on, so that scripts/release/release.sh can tell that this exact tree passed.
#
# Usage: scripts/release/system-suite.sh [extra mvn arguments]
#
# Run it after the gated install (the suite runs against the installed jars). The record is
# written only if the working tree has no changes outside .idea/ and .claude/ (tool and IDE
# settings), and only if the run ends with "Failures: 0, Errors: 0". It is kept in
# .git/release-evidence/<tree hash>: a squash merge whose tree is identical to the task branch's
# carries the branch's record.
set -uo pipefail

root="$(git rev-parse --show-toplevel)"
cd "$root" || exit 2

dirty="$(git status --porcelain --untracked-files=no -- . ':!.idea' ':!.claude')"
tree="$(git rev-parse 'HEAD^{tree}')"
log="$(mktemp -t market-system-suite.XXXXXX)"

echo "system-suite: tree ${tree}; log ${log}"
mvn -o -pl market-system-tests test -Dskip.system.tests=false -Djacoco.skip=true "$@" 2>&1 | tee "$log" >/dev/null
status=${PIPESTATUS[0]}

summary="$(grep -E '^\[(INFO|WARNING|ERROR)\] Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+(, Flakes: [0-9]+)?$' "$log" | head -1)"
echo "system-suite: mvn exit ${status}; ${summary:-no summary line}"

if [[ $status -ne 0 ]] || ! grep -qE 'Failures: 0, Errors: 0' <<<"$summary"; then
    echo "system-suite: not green; nothing recorded"
    exit 1
fi
if [[ -n "$dirty" ]]; then
    echo "system-suite: green, but the working tree has changes; nothing recorded:"
    echo "$dirty"
    exit 0
fi

evidence="$(git rev-parse --git-dir)/release-evidence"
mkdir -p "$evidence"
{
    echo "tree=${tree}"
    echo "commit=$(git rev-parse HEAD)"
    echo "branch=$(git rev-parse --abbrev-ref HEAD)"
    echo "date=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "summary=${summary#*] }"
} > "${evidence}/${tree}"
echo "system-suite: green; recorded for tree ${tree}"
