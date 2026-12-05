#!/usr/bin/env bash
# T-0263 — produces a release of the market: version 0.1.N, installed in the local Maven
# repository, recorded in RELEASES.md and tagged v0.1.N.
#
# Usage: scripts/release/release.sh --caller-visible <file> [--public [--soak-max-commits N]] [--push]
#
#   --caller-visible <file>  Markdown for the "Caller-visible changes" section: what a caller
#                            (the simulator, an operator's configuration) sees differently. Write
#                            "None." when nothing is.
#   --public                 T-0272: a public release. Refused unless a full-length soak run
#                            (scripts/release/soak-suite.sh) passed on a release whose commit is
#                            this one or at most N commits before it (--soak-max-commits, default
#                            10). The release is numbered 0.1.N as any other, and its entry says it
#                            is public and which soak run it rests on.
#   --push                   push the release commit and the tag to origin.
#
# It refuses to run unless:
#   - the current branch is master, and the working tree has no changes outside .idea/ and
#     .claude/;
#   - this tree has a green full system suite on record (scripts/release/system-suite.sh);
#   - for --public, a soak run as above is on record.
# It then runs the gated install with -Drevision=0.1.N, compares the settings catalog with the
# previous release's (T-0277, scripts/release/settings-diff.py), appends the release to RELEASES.md,
# refreshes the soak log (scripts/release/soak-log.sh), commits them, and tags the commit.
set -euo pipefail

caller_visible=""
push=false
public=false
soak_max_commits=10
while [[ $# -gt 0 ]]; do
    case "$1" in
        --caller-visible) caller_visible="$2"; shift 2 ;;
        --public) public=true; shift ;;
        --soak-max-commits) soak_max_commits="$2"; shift 2 ;;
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

# T-0272: a public release rests on a passed full-length soak of a release at most
# $soak_max_commits commits back.
soaked=""
if $public; then
    soak_dir="$(git rev-parse --git-common-dir)/soak-evidence"
    for record in $(ls -t "$soak_dir"/*/*.properties 2>/dev/null || true); do
        grep -q '^verdict=pass$' "$record" && grep -q '^length=full$' "$record" || continue
        soak_commit="$(sed -n 's/^commit=//p' "$record")"
        git merge-base --is-ancestor "$soak_commit" HEAD 2>/dev/null || continue
        if [[ "$(git rev-list --count "${soak_commit}..HEAD")" -le "$soak_max_commits" ]]; then
            soaked="$record"
            break
        fi
    done
    if [[ -z "$soaked" ]]; then
        echo "release: --public needs a passed full-length soak of a release at most ${soak_max_commits} commits" >&2
        echo "         before HEAD (scripts/release/soak-suite.sh --version 0.1.N)" >&2
        exit 1
    fi
    echo "release: public; soaked by ${soaked}"
fi

# `|| true`: with no release yet, grep matches nothing and fails, which would end the script.
last="$(git tag -l 'v0.1.*' | sed 's/^v0\.1\.//' | { grep -E '^[0-9]+$' || true; } | sort -n | tail -1)"
n=$(( ${last:-0} + 1 ))
version="0.1.${n}"
previous="${last:+v0.1.${last}}"
echo "release: ${version} from $(git rev-parse --short HEAD) (tree ${tree})"

# T-0585 (ADR 051 §2): the plugin API's number against the release before this one, run before the
# tag exists (after it, the newest tag would be this release and the check would compare the tree
# with itself). The install below skips the unit tests, so this is the release's own run of it.
api_log="$(mktemp -t market-release-plugin-api.XXXXXX)"
mvn -o -pl market-plugin-api test -Dtest=PluginApiSignaturesTest -Djacoco.check.skip=true > "$api_log" 2>&1 \
    || { echo "release: the plugin API changed without a new 0.1.n, or its check failed (log: ${api_log})" >&2; exit 1; }

# T-0475: since parent 0.1.19 this install also runs the integration tests (Failsafe does not
# read -DskipTests), the @Tag("release") ones among them; a failure names its log.
install_log="$(mktemp -t market-release-install.XXXXXX)"
mvn -o -DskipTests -Djacoco.check.skip=true -Dskip.system.tests=true -Drevision="${version}" install \
    > "$install_log" 2>&1 \
    || { echo "release: the gated install with -Drevision=${version} failed (log: ${install_log})" >&2; exit 1; }

# T-0277: what changed in the published settings catalog since the previous release.
settings_new="market-app/target/classes/META-INF/market-settings.json"
settings_old="${MAVEN_LOCAL_REPO:-$HOME/.m2/repository}/com/soliscode/market-app/0.1.${last:-0}/market-app-0.1.${last:-0}-settings.json"
settings_notes="$(mktemp -t market-release-settings.XXXXXX)"
python3 scripts/release/settings-diff.py "$settings_old" "$settings_new" > "$settings_notes" \
    || { echo "release: the settings catalog could not be compared" >&2; exit 1; }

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
    if [[ -n "$soaked" ]]; then
        echo "**Public release.** Soaked: release $(sed -n 's/^version=//p' "$soaked"), $(sed -n 's/^length=//p' "$soaked") length, started $(sed -n 's/^started=//p' "$soaked"):"
        sed -nE 's/^([A-Za-z]+)\.summary=(.*)/- \1: \2/p' "$soaked"
        echo
    fi
    echo "Install coordinates: \`com.soliscode:<module>:${version}\`; the venue's executable jar is"
    echo "\`com.soliscode:market-app:${version}:jar:boot\`."
    echo
    echo "### Caller-visible changes"
    echo
    cat "$caller_visible"
    echo
    echo "### Settings"
    echo
    cat "$settings_notes"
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
# Newest first: the new section goes after the file's header (its first blank line). It replaces
# the "## Unreleased" section, whose caller-visible changes the release skill passed in (T-0280).
python3 - "$notes" <<'PY'
import sys
notes = open(sys.argv[1]).read()
text = open("RELEASES.md").read()
head, sep, rest = text.partition("\n## ")
if sep and rest.startswith("Unreleased\n"):
    _, sep2, rest = rest.partition("\n## ")
    sep = sep2
new = head.rstrip("\n") + "\n" + notes + ("\n## " + rest if sep else "")
open("RELEASES.md", "w").write(new)
PY

scripts/release/soak-log.sh > /dev/null
git add RELEASES.md docs/tech-design/reference/soak-results.md
git commit -q -m "Release ${version}"
git tag -a --cleanup=verbatim "v${version}" -F "$notes"
echo "release: ${version} installed, recorded in RELEASES.md, tagged v${version}"
if $push; then
    git push -q origin master "v${version}"
    echo "release: pushed master and v${version}"
fi
