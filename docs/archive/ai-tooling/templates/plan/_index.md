# Plan Templates

Implementation planning and progress tracking. Separated from design documents so that design remains a stable reference while plans track work in progress.

## Structure

```
plan/
  initial/
    implementation-order.md       — module and feature build sequence
    progress.md                   — overall initial implementation status
    features/
      _feature-template/
        tasks.md                  — task breakdown for one feature
        progress.md               — per-feature completion tracking

  changes/
    _change-template/
      summary.md                  — scope, rationale, links to modified design docs
      tasks.md                    — task breakdown for this change
      progress.md                 — completion tracking for this change
```

## Workflow

### Initial Implementation

1. Complete system and tech design for all in-scope features
2. Fill in `initial/implementation-order.md` to define the build sequence
3. Create a `initial/features/NNN-feature-name/` folder for each feature, using the feature template
4. Break each feature into implementation tasks in `tasks.md`
5. Track progress in per-feature `progress.md` and roll up to `initial/progress.md`

### Post-Implementation Changes

When a design change occurs after the initial implementation:

1. Modify the relevant `system/` and `tech/` design documents in place
2. Record the change in `system/changelog.md` and/or `tech/changelog.md`
3. Create a new `changes/NNN-change-name/` folder from the change template
4. Fill in `summary.md` with scope, rationale, and links to the modified design docs
5. Break the implementation work into tasks in `tasks.md`
6. Track progress in `progress.md`
