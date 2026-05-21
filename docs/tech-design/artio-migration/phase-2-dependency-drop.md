# T-0124 — Drop QFJ dependency + final cleanup

**Goal:** remove QFJ from the project entirely; formally retire ADR 024.

**Closure gate:** `grep -r "quickfix" market-*/src` returns no matches; `quickfixj` jars no longer in `mvn dependency:tree`; all 18 modules build green.

## Files to edit

| Path | Change |
|---|---|
| `pom.xml` (root) | Delete `org.quickfixj:quickfixj-core`, `quickfixj-messages-fix44`, `quickfixj-messages-fix50` entries from `<dependencyManagement>` |
| `market-app/pom.xml` | Delete QFJ dependency declaration (if not already gone in T-0123) |
| `market-session/pom.xml` | Same |
| `market-admin/pom.xml` | Same |
| `market-marketdata/pom.xml` | Already done in T-0121/T-0122 — verify |
| `market-test-support/pom.xml` | Same — verify |
| `market-system-tests/pom.xml` | Same — verify |
| `docs/tech-design/reference/dependency-management.md` | Delete QFJ row; verify Artio + Aeron rows reflect current pinned versions |
| `docs/system-design/system/decisions/024-fix-engine-defer-artio-migration.md` | Add a final "fully retired" marker referencing T-0124 close |

## Acceptance checklist

- [ ] `grep -r "quickfix" market-*/src` returns no matches.
- [ ] `mvn dependency:tree` shows no `quickfixj` artifacts at any depth.
- [ ] All 18 modules build green; full reactor + perf-IT triad green.
- [ ] `mvn test` green.
- [ ] ADR 024 marked fully retired with reference to T-0124 close date.
- [ ] Migration ADR (031) cross-references T-0124 close.

## Out of scope

None. This is the final task in the migration sequence.

## Closure ritual

After T-0124 closes:
- Update `MEMORY.md`'s `project_artio_migration_deferred.md` entry — remove (the migration is complete).
- Optional: add a `project_artio_migration_done.md` memory capturing the final perf numbers and any operational gotchas discovered during the rollout, for posterity.
