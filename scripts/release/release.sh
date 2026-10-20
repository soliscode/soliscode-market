#!/usr/bin/env bash
# T-0263 — produces a release of the market: version 0.1.N, installed in the local Maven
# repository, recorded in RELEASES.md and tagged v0.1.N.
#
# Usage: scripts/release/release.sh --caller-visible <file> [--push]
#
#   --caller-visible <file>  Markdown for the "Caller-visible changes" section: what a caller
#                            (the simulator, an operator's configuration) sees differently. Write
#                            "None." when nothing is.
#   --push                   push the release commit and the tag to origin.
#
# It refuses to run unless:
#   - the current branch is master, and the working tree has no changes outside .idea/ and
#     .claude/;
#   - this tree has a green full system suite on record (scripts/release/system-suite.sh).
# It then runs the gated install with -Drevision=0.1.N, appends the release to RELEASES.md,
# commits it, and tags the commit.
set -euo pipefail

caller_visible=""
push=false
while [[ $# -gt 0 ]]; do
    case "$1" in
        --caller-visible) caller_visible="$2"; shift 2 ;;
        --push) push=true; shift ;;
        *) echo "release: unknown argument $1" >&2; exit 2 ;;
    esac
done
if [[ -z "$caller_visible" || ! -f "$caller_visible" ]]; then
    echo "release: --caller-visible <file> is required (write \"None.\" in it if nothing is)" >&2
    exit 2
fi

root="$(git rev-parse --show-toplevel)"
cd "$root"

branch="$(git rev-parse --abbrev-ref HEAD)"
if [[ "$branch" != "master" ]]; then
    echo "release: on ${branch}; a release is made from master only" >&2
    exit 1
fi
dirty="$(git status --porcelain --untracked-files=no -- . ':!.idea' ':!.claude')"
if [[ -n "$dirty" ]]; then
    echo "release: the working tree has changes:" >&2
    echo "$dirty" >&2
    exit 1
fi

tree="$(git rev-parse 'HEAD^{tree}')"
evidence="$(git rev-parse --git-dir)/release-evidence/${tree}"
if [[ ! -f "$evidence" ]]; then
    echo "release: no green full system suite on record for tree ${tree}" >&2
    echo "         (run the gated install, then scripts/release/system-suite.sh)" >&2
    exit 1
fi

# `|| true`: with no release yet, grep matches nothing and fails, which would end the script.
last="$(git tag -l 'v0.1.*' | sed 's/^v0\.1\.//' | { grep -E '^[0-9]+$' || true; } | sort -n | tail -1)"
n=$(( ${last:-0} + 1 ))
version="0.1.${n}"
previous="${last:+v0.1.${last}}"
echo "release: ${version} from $(git rev-parse --short HEAD) (tree ${tree})"

mvn -o -DskipTests -Djacoco.check.skip=true -Dskip.system.tests=true -Drevision="${version}" install \
    > "$(mktemp -t market-release-install.XXXXXX)" 2>&1 \
    || { echo "release: the gated install with -Drevision=${version} failed" >&2; exit 1; }

# The tasks merged since the previous release. The first release lists none: before it, the
# history is the git log.
tasks=""
if [[ -n "$previous" ]]; then
    tasks="$(git log --format='- %s' "${previous}..HEAD" | grep -E '^- T-[0-9]{4}' || true)"
fi

notes="$(mktemp -t market-release-notes.XXXXXX)"
{
    echo
    echo "## ${version} — $(date -u +%Y-%m-%d)"
    echo
    echo "Commit \`$(git rev-parse --short HEAD)\`. Full system suite: $(sed -n 's/^summary=//p' "$evidence")."
    echo
    echo "Install coordinates: \`com.soliscode:<module>:${version}\`; the venue's executable jar is"
    echo "\`com.soliscode:market-app:${version}:jar:boot\`."
    echo
    echo "### Caller-visible changes"
    echo
    cat "$caller_visible"
    echo
    echo "### Tasks"
    echo
    if [[ -n "$tasks" ]]; then
        echo "$tasks"
    elif [[ -n "$previous" ]]; then
        echo "- (none since ${previous})"
    else
        echo "- The first release: the tasks before it are in the git log."
    fi
} > "$notes"

if [[ ! -f RELEASES.md ]]; then
    printf '# Market releases\n\nEach release is installed in the local Maven repository as `0.1.N` and tagged `v0.1.N`.\nSee docs/tech-design/reference/build-and-test.md, "Releases".\n' > RELEASES.md
fi
# Newest first: the new section goes after the file's header (its first blank line).
python3 - "$notes" <<'PY'
import sys
notes = open(sys.argv[1]).read()
text = open("RELEASES.md").read()
head, sep, rest = text.partition("\n## ")
new = head.rstrip("\n") + "\n" + notes + ("\n## " + rest if sep else "")
open("RELEASES.md", "w").write(new)
PY

git add RELEASES.md
git commit -q -m "Release ${version}"
git tag -a --cleanup=verbatim "v${version}" -F "$notes"
echo "release: ${version} installed, recorded in RELEASES.md, tagged v${version}"
if $push; then
    git push -q origin master "v${version}"
    echo "release: pushed master and v${version}"
fi
