# BOARD — migrated to GitLab

Task tracking moved to **GitLab issues** on 2026-06-05 (T-0141, [issue #141](https://gitlab.com/soliscode/soliscode-market/-/issues/141)).

- **Board**: https://gitlab.com/soliscode/soliscode-market/-/boards
- **Issues**: https://gitlab.com/soliscode/soliscode-market/-/issues — issue IID = task number (`T-0139` ↔ `#139`)
- **Workflow**: see [CLAUDE.md § Task Tracking](CLAUDE.md#task-tracking)

Tasks T-0001…T-0140 were migrated with IIDs preserved (#20/#30 never existed); 114 done tasks are closed issues, the 24 then-active tasks carry `workflow::planned` / `workflow::in-progress` / `workflow::blocked` labels. Each migrated issue keeps its original front-matter in a fenced metadata block.

Pre-migration files are archived verbatim:

- [docs/archive/BOARD.md](docs/archive/BOARD.md) — final active board (planned / in progress / blocked)
- [docs/archive/BOARD-DONE.md](docs/archive/BOARD-DONE.md) — completed-task archive
- [docs/archive/BOARD-CHANGELOG.md](docs/archive/BOARD-CHANGELOG.md) — reconcile history (now replaced by issue comments/activity)

Migration script: [scripts/board-to-gitlab/migrate.py](scripts/board-to-gitlab/migrate.py).
