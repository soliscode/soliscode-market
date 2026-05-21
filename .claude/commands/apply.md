Apply the recommended fixes for one or more issues from a design review synthesis.

## Arguments

- **$1** — review type: `design` or `tech`
- **$2...$N** — issue IDs to fix, e.g. `T1-3 T2-7 T2-8`

## Instructions

1. **Find the most recent synthesis file** for the given review type:
   - `design` → the most recently dated `docs/reviews/*-synthesis.md` file (sort by date prefix, take the latest)
   - `tech` → the most recently dated `docs/reviews/*-tech-synthesis.md` file

2. **Read the synthesis file** in full.

3. **For each issue ID provided** (process them in order):
   a. Find the issue entry in the synthesis by its tag (e.g. `T1-3`, `T2-7`).
   b. Read the full issue description and recommended fix.
   c. Identify every file that must be changed. Read each file (or the relevant section) before editing.
   d. Apply the recommended fix exactly. If the recommendation is ambiguous or would cause a problem (e.g. would introduce allocations on the hot path, violate an existing design constraint, or contradict another part of the design), pause and explain the conflict to the user before proceeding.
   e. Confirm the change is complete before moving to the next issue ID.

4. **Do not perform a dive** for any issue unless the recommended fix is unclear or conflicted. If a dive file already exists in the `docs/reviews/*-dives/` folder for the issue, read it first — it may contain a refined recommendation that supersedes the synthesis.

5. After all issues are applied, give a brief summary of what was changed and which files were modified.
