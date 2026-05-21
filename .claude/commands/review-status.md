Summarize the status of all design reviews found in `docs/reviews/`.

## Instructions

1. **List all review files** in `docs/reviews/` (ignore `_index.md`). File names follow the pattern `YYYY-MM-DD-{reviewer}.md`. Separate synthesis files (`*-synthesis.md`) from domain reviewer files.

2. **If a synthesis file exists for the most recent date**, read it first and extract:
   - The `## Overall Review Status:` line
   - The Tier 1 issue count
   - The Tier 2 issue count
   - The Tier 3 issue count
   - The compound risk count
   Display this as a highlighted banner at the top of the output:

   ```
   ┌─────────────────────────────────────────────────────────────┐
   │ Latest Synthesis — 2026-03-04                               │
   │ Overall Status: BLOCKED                                     │
   │ Tier 1 (act before implementation): 3                       │
   │ Tier 2 (resolve before feature complete): 5                 │
   │ Tier 3 (documentation gaps): 8                              │
   │ Compound risks: 2                                           │
   └─────────────────────────────────────────────────────────────┘
   ```

3. **For each domain review file** (excluding synthesis files), read its contents and extract:
   - The date and reviewer keyword from the filename
   - The review status line (`## Review Status: ...`) — one of: `APPROVED`, `APPROVED WITH CONDITIONS`, or `BLOCKED`
   - If `APPROVED WITH CONDITIONS`: the number of items listed under `## Conditions`
   - If `BLOCKED`: the number of items listed under `## Blocking Issues`
   - If no status line is found, mark the file as `UNREADABLE`

4. **Produce a summary table** sorted by date descending (most recent first), then by reviewer name:

   ```
   | Date       | Reviewer     | Status                    | Issues |
   |------------|--------------|---------------------------|--------|
   | 2026-03-04 | rfq          | BLOCKED                   | 3 blocking |
   | 2026-03-04 | matching     | APPROVED WITH CONDITIONS  | 2 conditions |
   | 2026-03-04 | fix          | APPROVED                  | — |
   ```

5. **Highlight open issues**: After the table, list any domain reviews that are currently `BLOCKED` or `APPROVED WITH CONDITIONS`, grouped by status. For each:
   - Show the file path
   - List the blocking issues or conditions verbatim from the review file

6. **Show a rollup** (domain reviews only, excluding synthesis):
   - Total reviews: N
   - Approved: N
   - Approved With Conditions: N (total conditions: N)
   - Blocked: N (total blocking issues: N)

7. **Synthesis files**: List all synthesis files found with their dates. Note whether a synthesis exists for the most recent review set. If the most recent date has domain review files but no synthesis file, suggest running `/design-review synthesize`.

8. If `docs/reviews/` contains no review files, report that no reviews have been run yet and suggest running `/design-review all`.
