---
name: release
description: Make a release of the venue (0.1.N) from master — installed in the local Maven repository (never deployed), recorded in RELEASES.md, tagged, and the release commit and tag pushed to origin. Only when the user runs /release.
disable-model-invocation: true
---

# Release

A release is made only when the user runs `/release`. Merging a task does not make one. `release.sh` runs with `--push`: the release commit on `master` and the `v0.1.N` tag go to origin. The artifacts stay local: `release.sh` installs them in `~/.m2`, and nothing is deployed to a remote repository (no `mvn deploy`).

A release covers every task merged since the previous `v0.1.*` tag. `release.sh` lists them in the entry.

## Steps

1. **Preconditions.**
   - Be on `master`, with nothing to release outside `.idea/` and `.claude/` (`git status`). If the Java language server has modified Eclipse files (`.settings/`, `.classpath`, `.factorypath`), save them as a patch in the scratchpad, restore them, and reapply the patch at the end.
   - There must be at least one task merged since the last tag (`git log --first-parent --oneline $(git describe --tags --abbrev=0 --match 'v0.1.*')..HEAD`). If there is none, say so and stop.
2. **Suite record.** `release.sh` needs a green full suite on record for HEAD's tree, in `.git/release-evidence/$(git rev-parse 'HEAD^{tree}')`.
   - A task branch's run counts when the squash merge's tree is identical to the branch's.
   - If there is no record, wait until the simulator is idle (`pgrep -f 'soliscode-simulator'` finds nothing), then run `scripts/release/system-suite.sh` once on `master`.
   - If it is not green, stop and report by signature (see `CLAUDE.md`, "Test policy").
3. **Caller-visible changes.** Write them to a file in the scratchpad. Draw them from the merged tasks' commit messages and closing notes, and say what a caller of the venue sees differently: start-up behaviour, refusals, configuration keys, defaults, file names, wire behaviour. Group them by task, and write "None." if nothing changes. If the user gave notes with `/release`, use those. If `RELEASES.md` has an `## Unreleased` section, start from its "Caller-visible changes" (the tasks wrote them as they merged); `release.sh` replaces that section with the release's.
4. **Release:** `scripts/release/release.sh --caller-visible <file> --push`. Pass `--public` only if the user asked for a public release.
5. **Report** the version, the tag, the tasks it covers, and the caller-visible summary. The release commit and the tag are on origin; the artifacts are in the local Maven repository only.
