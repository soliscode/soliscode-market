#!/usr/bin/env bash
# T-0272 — runs the soak tests (market-soak-tests) against a release, unattended, and records the
# result for that release, so that scripts/release/release.sh --public can tell that it was soaked.
#
# Usage: scripts/release/soak-suite.sh [--version 0.1.N] [--length full|short] [--no-wait]
#                                      [extra mvn arguments]
#
#   --version   the release to soak (default: the latest v0.1.N tag). Its boot jar must be in the
#               local Maven repository: scripts/release/release.sh installs it.
#   --length    full (default; what a release is judged on) or short (about 20 minutes a test).
#   --no-wait   start at once instead of waiting for a quiet machine.
#   --wait-limit <minutes>
#               give up (exit 3, nothing recorded) if the machine is not quiet within this long
#               (default: wait as long as it takes).
#
# It waits until the machine is quiet (the one-minute load average below SOAK_QUIET_LOAD, default
# half the CPUs, for three checks a minute apart), then runs every *SoakIT, keeping the machine awake
# (caffeinate -i, where there is one). Each run's evidence is under market-soak-tests/target/soak/.
#
# Every run is recorded, passed or failed, in <git common dir>/soak-evidence/<version>/<time>.properties:
# the release, its commit, the length, the verdict, and each test's result. A full-length run in
# which every test passed is what release.sh --public needs. scripts/release/soak-log.sh turns the
# records into docs/tech-design/reference/soak-results.md.
set -uo pipefail

version=""
length="full"
wait_quiet=true
wait_limit=""
extra=()
while [[ $# -gt 0 ]]; do
    case "$1" in
        --version) version="$2"; shift 2 ;;
        --length) length="$2"; shift 2 ;;
        --no-wait) wait_quiet=false; shift ;;
        --wait-limit) wait_limit="$2"; shift 2 ;;
        *) extra+=("$1"); shift ;;
    esac
done
if [[ "$length" != "full" && "$length" != "short" ]]; then
    echo "soak-suite: --length is full or short, not ${length}" >&2
    exit 2
fi

root="$(git rev-parse --show-toplevel)"
cd "$root" || exit 2

if [[ -z "$version" ]]; then
    last="$(git tag -l 'v0.1.*' | sed 's/^v0\.1\.//' | { grep -E '^[0-9]+$' || true; } | sort -n | tail -1)"
    if [[ -z "$last" ]]; then
        echo "soak-suite: no release tag to soak; give --version" >&2
        exit 2
    fi
    version="0.1.${last}"
fi
commit="$(git rev-list -n 1 "v${version}" 2>/dev/null || true)"
if [[ -z "$commit" ]]; then
    echo "soak-suite: no tag v${version}" >&2
    exit 2
fi
repository="$(mvn -o -q help:evaluate -Dexpression=settings.localRepository -DforceStdout 2>/dev/null || true)"
repository="${repository:-$HOME/.m2/repository}"
jar="${repository}/com/soliscode/market-app/${version}/market-app-${version}-boot.jar"
if [[ ! -f "$jar" ]]; then
    echo "soak-suite: release ${version} is not installed (${jar} is missing)" >&2
    exit 2
fi

if $wait_quiet; then
    cpus="$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"
    quiet_load="${SOAK_QUIET_LOAD:-$(( cpus / 2 ))}"
    echo "soak-suite: waiting for the one-minute load average to stay below ${quiet_load}"
    quiet=0
    waited=0
    while [[ $quiet -lt 3 ]]; do
        if [[ -n "$wait_limit" && $waited -ge $wait_limit ]]; then
            echo "soak-suite: the machine was not quiet within ${wait_limit} minutes; not run" >&2
            exit 3
        fi
        load="$(uptime | sed -E 's/.*load averages?: *([0-9.]+).*/\1/')"
        if [[ "${load%.*}" -lt "$quiet_load" ]]; then quiet=$(( quiet + 1 )); else quiet=0; fi
        if [[ $quiet -lt 3 ]]; then
            sleep 60
            waited=$(( waited + 1 ))
        fi
    done
fi

awake=()
if command -v caffeinate >/dev/null 2>&1; then
    awake=(caffeinate -i)
fi
started="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
marker="$(mktemp -t market-soak-start.XXXXXX)"
log="$(mktemp -t market-soak-suite.XXXXXX)"
echo "soak-suite: release ${version} (${commit:0:8}), length ${length}; log ${log}"
# ${a[@]+"${a[@]}"}: an empty array is "unbound" under set -u in the bash macOS ships (3.2).
${awake[@]+"${awake[@]}"} mvn -o -pl market-soak-tests verify -Dskip.soak.tests=false -Djacoco.skip=true \
    -Dmarket.soak.version="${version}" -Dmarket.soak.length="${length}" ${extra[@]+"${extra[@]}"} > "$log" 2>&1
status=$?

# Each test's result, from the runs this invocation made.
results=()
while IFS= read -r file; do
    results+=("$file")
done < <(find market-soak-tests/target/soak -name result.properties -newer "$marker" 2>/dev/null | sort)
rm -f "$marker"

verdict="pass"
if [[ $status -ne 0 || ${#results[@]} -eq 0 ]]; then
    verdict="fail"
fi
for file in ${results[@]+"${results[@]}"}; do
    grep -q '^verdict=pass$' "$file" || verdict="fail"
done

evidence="$(git rev-parse --git-common-dir)/soak-evidence/${version}"
mkdir -p "$evidence"
record="${evidence}/$(date -u +%Y%m%dT%H%M%SZ).properties"
{
    echo "version=${version}"
    echo "commit=${commit}"
    echo "length=${length}"
    echo "started=${started}"
    echo "ended=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "verdict=${verdict}"
    echo "machine=$(uname -sm), $(getconf _NPROCESSORS_ONLN 2>/dev/null || echo '?') CPUs"
    for file in ${results[@]+"${results[@]}"}; do
        test="$(sed -n 's/^test=//p' "$file")"
        echo "${test}.dir=$(dirname "$file")"
        sed -nE "s/^(verdict|minutes|summary|reason)=/${test}.\1=/p" "$file"
    done
} > "$record"

echo "soak-suite: ${verdict}; recorded in ${record}"
for file in ${results[@]+"${results[@]}"}; do
    echo "soak-suite:   $(sed -n 's/^test=//p' "$file"): $(sed -n 's/^verdict=//p' "$file") — $(sed -nE 's/^(summary|reason)=//p' "$file" | head -1)"
done
[[ "$verdict" == "pass" ]]
