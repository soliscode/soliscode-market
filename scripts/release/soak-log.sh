#!/usr/bin/env bash
# T-0272 — writes docs/tech-design/reference/soak-results.md from the soak records
# (<git common dir>/soak-evidence/<version>/*.properties, written by scripts/release/soak-suite.sh):
# one row per test in each run, newest first. scripts/release/release.sh runs it, so each release
# commit carries the log as it stands.
#
# Usage: scripts/release/soak-log.sh
set -euo pipefail

root="$(git rev-parse --show-toplevel)"
cd "$root"
evidence="$(git rev-parse --git-common-dir)/soak-evidence"
out="docs/tech-design/reference/soak-results.md"

python3 - "$evidence" "$out" <<'PY'
import glob, os, sys

evidence, out = sys.argv[1], sys.argv[2]
runs = []
for path in glob.glob(os.path.join(evidence, "*", "*.properties")):
    props = {}
    with open(path) as f:
        for line in f:
            key, sep, value = line.rstrip("\n").partition("=")
            if sep:
                props[key] = value
    runs.append(props)
runs.sort(key=lambda r: r.get("started", ""), reverse=True)

rows = []
for run in runs:
    tests = sorted({k.split(".", 1)[0] for k in run if "." in k and k.split(".", 1)[1] == "verdict"})
    for test in tests or ["(none)"]:
        hours = run.get(f"{test}.minutes", "")
        hours = f"{int(hours) / 60:.1f} h" if hours.isdigit() else ""
        result = run.get(f"{test}.summary") or run.get(f"{test}.reason", "")
        verdict = run.get(f"{test}.verdict", run.get("verdict", ""))
        rows.append(f"| {run.get('started', '')[:16].replace('T', ' ')} | {run.get('version', '')} | {test} "
                    f"| {run.get('length', '')} | {hours} | {verdict} | {result} | {run.get('machine', '')} |")

text = """# Soak results

T-0272. Every soak run of a release (`scripts/release/soak-suite.sh`), newest first: one row per soak
test. Written by `scripts/release/soak-log.sh` from the run records; each release commit carries it as
it stands. A full-length run in which every test passed is what `scripts/release/release.sh --public`
needs. See [build-and-test.md](build-and-test.md), "Soak tests". Length is `short`, `full`, or
`partial` for a run stopped early by decision (it counts for no release).

| Started (UTC) | Release | Test | Length | Ran | Verdict | Result | Machine |
|---|---|---|---|---|---|---|---|
"""
text += "\n".join(rows) + ("\n" if rows else "")
os.makedirs(os.path.dirname(out), exist_ok=True)
with open(out, "w") as f:
    f.write(text)
print(f"soak-log: {len(rows)} row(s) in {out}")
PY
