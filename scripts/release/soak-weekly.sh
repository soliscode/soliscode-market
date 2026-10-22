#!/usr/bin/env bash
# T-0272 — the scheduled soak run: soaks the latest release at full length, from a worktree of its
# own (SOAK_WORKTREE, default <repo>/../market-soak) on master, so that it never touches a
# development checkout. The soak tests are master's; the venue they test is the release's jar.
#
# Usage: scripts/release/soak-weekly.sh [soak-suite.sh arguments]
#
# It waits up to six hours for a quiet machine (soak-suite.sh --wait-limit 360) and otherwise skips
# the week. Scheduled by launchd from scripts/release/com.soliscode.market.soak-weekly.plist; see
# docs/tech-design/reference/build-and-test.md, "Soak tests".
set -euo pipefail

repo="$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
work="${SOAK_WORKTREE:-$(dirname "$repo")/market-soak}"
git -C "$repo" fetch -q origin master 2>/dev/null || true
if [[ ! -d "$work" ]]; then
    git -C "$repo" worktree add -q --detach "$work" master
else
    git -C "$work" checkout -q --detach master
fi
cd "$work"
echo "soak-weekly: $(date) in ${work} at $(git rev-parse --short HEAD)"
exec scripts/release/soak-suite.sh --wait-limit 360 "$@"
