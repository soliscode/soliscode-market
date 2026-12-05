# CLAUDE.md

A production-grade electronic market in Java 25 with Maven. It covers FIX 4.4 order entry over Artio, a CLOB matching engine, RFQ, market-data broadcast, audit, end of day, admin and orchestration. The repository root is the Maven multi-module project. Design documentation lives under `docs/`.

## Where things are

| Path | What |
|------|------|
| `docs/system-design/system/constitution.md` | Goals, scope, NFRs, layer-isolation laws, anti-patterns. Read before writing code. |
| `docs/system-design/system/architecture.md` | Layers, topologies (A, B, C, cluster), data flows, threading model |
| `docs/system-design/system/decisions/` | ADRs, one file each, with an index in `_index.md` |
| `docs/system-design/features/NNN-*/` | Per-feature `requirements.md` and `design.md`. Read the feature's folder before designing or implementing it. |
| `docs/system-design/system/api-contracts.md`, `domain-model.md` | Wire formats, FIX messages, order states and types |
| `docs/tech-design/reference/` | Java conventions, build and test (`build-and-test.md`), static analysis, settings, framework patterns |
| `docs/tech-design/modules/` | Per-module Java design |
| `RELEASES.md` | Every release, with its caller-visible changes and settings changes |
| `scripts/publish-javadoc.sh`, `scripts/pages-site.sh`, `.gitlab-ci.yml` | Publishing each release's Javadoc to the members-only Pages site, `https://soliscode.gitlab.io/soliscode-market/` (T-0468; `build-and-test.md`, "The published Javadoc"). All three are soliscode-parent's, installed unchanged by `soliscode:docs` from the tag `docs/.doc-templates-version` records; never edit them here. |
| `docs/archive/` | Retired material, including the old agent set (`ai-tooling/`). Nothing there is current. |

The system design (`docs/system-design/`) is language-agnostic. Java class names, libraries and Spring details belong in `docs/tech-design/`.

Project skills in `.claude/skills/` load when needed:
- `gitlab-task`: the task workflow, in full.
- `fix-protocol`: the FIX specification reference.
- `release`: makes a local release. It runs only when the user types `/release`.
- `codex-review`: the design and MR review of every task (see "Tasks"). Both reviewers, the `code-reviewer` agent (`.claude/agents/`) and Codex, review to `.claude/review-standard.md`; Codex reaches it through `AGENTS.md`.

## The soliscode plugin

The Claude Code plugin `soliscode` is pinned to soliscode-parent 0.1.19 in `.claude/settings.json` (T-0461), for its `soliscode:docs` skill, which writes and updates the documentation from the parent's templates. Its session hook adds the shared SolisCode rules to the context; this project's values for them are in `.claude/soliscode-project.md`. If the rules are not in the context, or the hook reports that the plugin does not match the project, stop and tell the user to install it from the root (`claude plugin marketplace add https://gitlab.com/soliscode/soliscode-parent.git#v0.1.19`, then `claude plugin install soliscode@soliscode-0.1.19 --scope project`, then restart). If the hook reports another release loaded (a release also enabled at user scope can load in place of the pin), also run `claude plugin disable soliscode@soliscode-0.1.<that release> --scope local`, which turns it off for this repository only (`.claude/settings.local.json`), and restart. A move of `<parent>` changes the version in `pom.xml`, `.claude/settings.json` (the marketplace's name, its `ref` and the enabled plugin) and `AGENTS.md` in one commit.

This file wins where it departs from the shared rules. It departs from these:
- **Tasks:** the task workflow reaches GitLab through the GitLab MCP tools, by this project's `gitlab-task` skill; reviewers read an issue, and post to it, with `glab`. The plugin's `soliscode:gitlab-task`, `soliscode:proceed` and `soliscode:commit-and-merge` are not used.
- **Filing a task:** a novel suite failure is filed as a task of its own with its forensics ("Build and test"), without waiting for the user's ask. So is a review's "To file" finding, an edge case in an exceptional event (`.claude/review-standard.md`; the `codex-review` skill, step 4; #551), or it goes as a comment on an open issue that covers it.
- **Commits:** `.mcp.json` is committed: it holds the GitLab MCP server the task workflow uses.
- **Commit only when the user asks:** here, executing a task runs it to the end, its review, its suite, the squash merge and the push ("Finish", below).
- **Branches and pushes:** the default branch is `master`, not `main`; what is pushed is `master` and what `/release` pushes.
- **Reviews:** this project's `codex-review` skill and `code-reviewer` agent, to `.claude/review-standard.md`, not `soliscode:codex-review` or the plugin's reviewers.
- **Performance tests:** the parent's performance gate is not turned on; market's are `market-perf-tests` (see "Build and test").
- **The approval hook** asks before `-Djacoco.check.skip=true` in a `verify`, which market's list below does not name: the perf-IT commands in `build-and-test.md` (§9, "Performance Testing Across Topologies") prompt. Answering the prompt is the approval, for that command.

## Tasks (GitLab)

All work is tracked as issues in `soliscode/soliscode-market` (project `82409862`). Issue IID = task number = tag `T-####`. A task's status is its state plus a `workflow::planned`, `workflow::in-progress` or `workflow::blocked` label. Load the `gitlab-task` skill for the procedure. The rules:

- **One branch per task.** Run `git checkout -b T-####-<slug>` off `master` before the first edit, and swap the label to in-progress.
- Progress notes go as issue comments. Decisions that are the user's go to the user.
- **Review:** every design review and every MR review uses the `codex-review` skill.
  1. The stand-in reviewer (the `code-reviewer` agent, Opus at high effort) goes first, and runs again until it approves.
  2. Codex (`codex review`, the CLI) then reviews that approved version once. It runs again only if its findings lead to changes in behaviour, and the stand-in reviews those changes first.
  3. If Codex is at its limit, the stand-in's approval is enough to merge.
- **Finish:** tick every acceptance box, review (above), get a green `scripts/release/system-suite.sh` on the committed branch (not needed when the branch changes no file under `market-*/`, `scripts/`, `config/` or `.mvn/`, and no `pom.xml`: no test reads what it changes; #551), squash-merge with `Closes #N`, push, close the issue, then reconcile the blocked issues.
- **Context:** recommend clearing it (`/clear`, or a new session) at the points below. Say so in one line in the closing report; don't clear it yourself.
  - **After a task merges** and its issue is closed, before the next one starts. The issue, this file, the skills and memory carry what the next task needs.
  - **After a `/release`** and its report to the simulator.
  - **Before a task in an unrelated area,** even mid-session.
  - **When a session has been compacted** and a new task is about to start.
  - Not in the middle of a task: its review rounds, its suite and its merge belong to one context.
- **Releases** happen only when the user runs `/release`. Merging a task doesn't make one. `release.sh` runs with `--push`, so the release commit and its `v0.1.N` tag go to origin. The artifacts stay local: they are installed in `~/.m2` and never deployed to a remote repository. Then `/release` publishes the release's Javadoc with `scripts/publish-javadoc.sh 0.1.N`; a failed publish is reported and the script rerun, never the release.

### Ship the whole acceptance list

When the user says to execute a filed task, the deliverable is every acceptance checkbox in its body.

- Don't split it into sub-scopes, file follow-up or carryover tasks for listed work, relabel listed work "out of scope", or close the task with a box unticked.
- If the list looks too large for one session, say so **before starting**. Ask whether to split it into filed tasks, descope it, or attempt it all.
- A regression the work exposes is part of the task. The task doesn't close until it's fixed.

## Build and test

All commands run from the repository root.

```bash
mvn -pl <module> test -Djacoco.check.skip=true            # one module's unit tests
mvn -pl <module> test -Dtest=ClassName#method             # one test
mvn -DskipTests -DskipITs -Dskip.system.tests=true -Djacoco.check.skip=true install   # gated install: compile, Checkstyle, ErrorProne, javadoc, all modules (not the architecture rules or coverage)
mvn -pl <modules> -amd verify -P soliscode-merge -Dskip.system.tests=true -Ddependency-check.skip=true   # the touched modules and their dependents: unit tests and untagged ITs with every gate, the architecture rules and coverage among them
mvn -pl market-system-tests test -Dskip.system.tests=false -Djacoco.skip=true -Dtest=SomeSystemTest   # targeted system tests
scripts/release/system-suite.sh                           # the full system suite, recorded for the tree
java -jar market-app/target/market-app-0.1-SNAPSHOT-boot.jar   # run the venue (main class com.soliscode.market.app.MarketApplication)
```

- **`-DskipTests` does not skip the integration tests** (parent 0.1.19, T-0475): Failsafe reads `-DskipITs` alone. A `*IT` class runs by its tag: untagged in `-P soliscode-merge` and a plain `verify`/`install`; `@Tag("release")` only in a plain one, which is `release.sh`'s install; `@Tag("on-demand")` only with `-P soliscode-on-demand`, which runs every tag. The merge category cannot install. `build-and-test.md`, "Integration tests".
- **`-DskipTests` alone does not skip the system suite.** The root POM sets `skip.system.tests=false`, and `install` also runs the CVE scan (`dependency-check`). Pass `-Dskip.system.tests=true` for a jars-only install. Add `-Ddependency-check.skip=true` only when dependencies are unchanged.
- **System tests run against the installed jars.** Re-run the gated install after code edits, before running system tests.
- **Never `mvn install` from a git worktree.** Worktrees share `~/.m2`, and the install would swap the snapshot jars another branch's suite is using. In a worktree, use `mvn -pl <m> -am test`.
- **Register new system tests.** A new `*SystemTest` or `*SmokeTest` must be added to a `ForkGroup*` suite (`ForkGroupMembershipTest` fails the build otherwise). A new long-running test goes in `market-soak-tests` as a `*SoakIT`.
- **Commit before running `system-suite.sh`.** It records a green result only for a clean, committed tree, and `release.sh` requires that record.

### Test policy: one pass per tier

| Tier | When | What | Budget |
|------|------|------|--------|
| 1 | while editing | the touched modules' unit tests, all of them (not a `-Dtest` subset) | ~30 s |
| 2a | task close | the touched modules' and their dependents' `verify -P soliscode-merge` (above, `-amd`): unit tests, untagged ITs, the architecture rules and the coverage check, line and per-method; then the gated install | ~5–20 min (more the more modules depend on the touched ones) + ~3 min |
| 2b | task close | targeted system test classes for the touched area | ~1 min |
| 2c | task close | **one** full suite through `system-suite.sh` | ~5–15 min |
| 3 | weekly, and before a public release | soak tests against a release: `scripts/release/soak-suite.sh` | hours |

Not routine:
- A full-reactor `mvn test`.
- Re-running the suite to confirm or attribute a flake. A run is green iff `Failures: 0, Errors: 0`.
  - A rerun-recovered flake that matches a documented family is noted on its issue and doesn't block: the T-0157 shared-bundle wedge. (The T-0123 per-logon window is closed for order entry by T-0325; a first-order-after-logon loss is now a novel signature.)
  - A **novel** failure signature is filed with its forensics (suite log, `/tmp/tbmp-fail-*`), not re-run.
- Soak runs outside tier 3, or repeated to confirm a result.

## Static-analysis gates

The gates come from the parent POM, `com.soliscode:soliscode-parent:0.1.19` (`~/dev/soliscode-parent`, installed in `~/.m2`): Checkstyle on main and test code (since 0.1.9 with method limits: cyclomatic complexity 15, NPath 500, length 200; since 0.1.13 a copyright header on every `.java` file, `[CopyrightHeader]`), ErrorProne and NullAway (every warning fails the compile; since 0.1.19 NullAway in JSpecify mode, which checks generic type arguments and array contents), Javadoc (doclint `all`), JaCoCo line coverage and, since 0.1.9, each method's missed complexity at most 3, the ArchUnit architecture rules (0.1.9: no package cycles, no `new RuntimeException`, no field injection, no `java.util.logging`, and others; they run at `prepare-package`, so `mvn test` skips them and `-DskipTests` skips them too), the enforcer (dependency convergence, duplicate classes; since 0.1.19 upper-bound versions, no version ranges, and banned artifacts such as `commons-logging`, JUnit 4 and the `javax.*` EE APIs) and the licence gate (since 0.1.19 no strong copyleft in `compile` or `runtime` scope). The parent fixes each one, so no `-D` switch narrows it; only the skips it allows (`-DskipTests` for the tests and the architecture rules, `-Djacoco.check.skip=true` for the coverage check) leave one out of a run. Market adds its own Checkstyle rules (`config/checkstyle/market-rules.xml`), `ban-kafka-clients` and the OWASP gate. `docs/tech-design/reference/build-and-test.md` ("The parent build") says what comes from where.

Before calling Java work done:
1. Run `mvn -pl <modules> -am validate compile`, or the gated install.
2. Run `mvn -pl <modules> -amd verify -P soliscode-merge -Dskip.system.tests=true -Ddependency-check.skip=true` on the touched modules and the modules that depend on them (`-amd`), so a dependent's unit test that relied on the old behaviour runs too. The modules they depend on come from `~/.m2`, so these must be current (the gated install of the branch's base, or `-am` to build them too). Only a `verify` with unit tests runs the architecture rules (`-DskipTests` skips them) and the coverage check, line and per-method (`-Djacoco.check.skip=true` skips it), so neither the gated install nor tier 1 catches a package cycle, a generic exception or an untested method.
3. Confirm zero new violations and zero new warnings. Passing unit tests is not a substitute.

Don't use these without the user's approval **in the current session** (approval on another task doesn't carry over):
- `-Dmaven.test.skip=true` (it skips test compilation; `-DskipTests` is fine)
- configuration that narrows a parent gate: a plugin configuration, property or profile switch the parent's `build-and-test.md` lists under "Flags never to use" or "What a child cannot change" (Checkstyle `excludes` or `suppressionsLocation`, Javadoc `excludePackageNames`, JaCoCo `excludes`, `-P '!error-prone'`, and so on). The parent's gate guard refuses most of them at `validate`.
- a per-file `<SuppressionSingleFilter>`
- `@SuppressWarnings("NullAway")` or `@SuppressWarnings("checkstyle:…")` on production code

If a gate fires on code you didn't touch:
1. Stop and tell the user which gate, which file and how many findings.
2. Offer three options: (a) fix it in line, (b) file a cleanup task (the default), or (c) a narrow suppression paired with a filed issue to remove it.

How to read and fix findings: `docs/tech-design/reference/static-analysis.md`.

## Design constraints

- **Layer isolation.** `market-session`, `-matching`, `-rfq` and `-marketdata` depend only on `market-api` at compile scope (and, through it, `market-plugin-api`), never on transport, codec or refdata implementations. All injection happens in `market-app`. `market-sequencer` may also use `market-transport`, since it wraps Chronicle Queue (ADR 010). The authoritative graph is in `build-and-test.md` §2.
- **Spring stays in the composition modules:** `market-app` (all DI wiring), `market-admin` (its REST/JMX surface only), and the standalone apps `market-orchestrator` and `market-event-feed`. Every other module has zero Spring imports.
- **The hot path doesn't allocate.** The path from inbound queue through matching to outbound must not allocate per order. Use pools and pre-allocated buffers.
- **Single-threaded per instrument.** Each instrument's `OrderBook` and `StopList` belong to one `InstrumentProcessor`, so no locking is needed.
- **`MatchingCommand` stays small.** It carries only matching-critical fields plus audit enrichment (SBE schema in `market-transport`), and it is all that the matching engine decodes. On a matching cluster, a new order's log entry also carries the order as the client sent it (the client block, `ClientBlock` in `market-api`; T-0520), which the engine never decodes or copies. Session context also stays in `OrderContextStore` until gateways read their state back (ADR 054, T-0513).
- **Kafka stays in `market-event-feed`.** The `ban-kafka-clients` enforcer rule keeps it out of every venue module.

## Modules

| Module | Responsibility |
|--------|----------------|
| `market-plugin-api` | The plugin interfaces and the ten core types they use, with a version of their own (`0.1.n` until its 1.0, now 0.1.0; ADR 051): the dependency root. A change to them raises `n` once between releases and replaces its signature list (ADR 051 §2). |
| `market-api` | Shared domain types and interfaces, over `market-plugin-api` |
| `market-refdata` | In-memory reference data (membership, instruments, groups, system config). Wired by `market-app`; business modules use it at test scope only. |
| `market-transport` | `Transport` and `Codec` implementations (in-process, SBE, text, Aeron, Chronicle), plus the event journal |
| `market-session` | FIX session layer: Artio, FIX↔command translation, `OrderContextStore`, pre-trade checks |
| `market-sequencer` | Sequence numbers and the durable command log, one per matching shard |
| `market-matching` | Order lifecycle, CLOB engine, matching threads, stop list, persistence |
| `market-cluster` | Matching as an Aeron Cluster service (ADR 041). It holds every `io.aeron.cluster` import. |
| `market-aggregation` | A replica of the aggregation cluster (ADR 054, ADR 055): reads every shard's recordings, keeps each client order's record, and its checkpoints are a store. No Spring. |
| `market-rfq` | RFQ lifecycle: quote collection, selection, anonymization, execution |
| `market-marketdata` | Depth-of-book broadcast (FIX and SBE), the MD event pump, the HA relay |
| `market-audit` | Off-critical-path logging and trade records |
| `market-eod` | End of day: settlement positions, files, daily volume reset |
| `market-event-feed-core` | Read-only Chronicle tailers, projections, checkpoints, `FeedSink` (ADR 037). No Kafka or Spring. |
| `market-event-feed` | The event feed's Kafka output: a standalone Spring Boot process, and the only module allowed `kafka-clients` |
| `market-admin` | Admin interface: FIX admin sessions, REST, JMX |
| `market-app` | The Spring Boot entry point. All DI wiring and topology selection. |
| `market-orchestrator` | Production orchestration: coordinator, agent, venue state machine (ADR 026) |
| `market-test-support` | Shared test infrastructure: FIX and MD test clients, topology base classes |
| `market-system-tests` | End-to-end tests over the FIX wire (skipped by default `mvn test`) |
| `market-container-tests` | Container and orchestration tests (opt-in) |
| `market-perf-tests` | JMH benchmarks and latency, throughput and allocation gates |
| `market-soak-tests` | Soak tests against a released jar (T-0272) |
| `market-coverage` | Jacoco aggregation |

## Conventions

- **Java style:** Checkstyle enforces it: the parent's rules (`soliscode/checkstyle.xml` in soliscode-build-tools) and market's own (`config/checkstyle/market-rules.xml`: the venue clock, layer isolation, Spring confinement). That means final parameters (catch and for-each variables too) and fields, constants in UPPER_SNAKE_CASE (the logger is `LOG`), no `System.out`/`System.err` prints, `main()` only in a class named `*Main` or `*Application`, no public static fields, import order, and lines up to 120 characters. Naming follows `docs/tech-design/reference/java-conventions.md`.
- **Copyright header:** every `.java` file, new ones included, starts with
  `/*`, ` * Copyright 2025 Evan Bergstrom`, ` * SPDX-License-Identifier: Apache-2.0`, ` */` (Checkstyle `[CopyrightHeader]`). Market is Apache-2.0 (`LICENSE.txt`, `NOTICE`).
- **Tests:** unit tests live in each module's `src/test/java`, tagged `@Tag("unit")` or `@Tag("integration")`. New public behaviour gets a unit test in its own module.
- **Java navigation:** use the `LSP` tool (jdtls-lsp plugin) for semantic questions: definitions, references, implementations, call hierarchy. Run `findReferences` before renaming or removing a non-private symbol. It has no diagnostics or rename operations: compile with `mvn -pl <m> compile -q` and edit the call sites it lists.
- **Mermaid:** no semicolons in diagrams (node text, edge labels, `Note over`). Mermaid treats `;` as a statement end.
- **Commits:**
  - Stage explicitly. Don't use `git commit -a` or a bare `git stash`.
  - Never commit `.idea/dictionaries/project.xml`, or the Eclipse `.classpath`, `.factorypath` and `.settings/` changes the Java language server writes.
- **Parallel subagents in the shared tree don't run git.** They share one HEAD, so the parent owns git, or the agents use worktree isolation.
