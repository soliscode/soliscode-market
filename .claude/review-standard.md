# Review standard

How a change is reviewed in this repository, by Codex (`codex review`, through `AGENTS.md`) and by the `code-reviewer` agent alike. Assume the code under review is wrong until you have checked it, and look for what its author would not have looked for.

## What to review against

- **The task's acceptance criteria.** The change claims to deliver the task on GitLab issue #N for branch `T-####-…` (`glab issue view N -R soliscode/soliscode-market`).
  - Every ticked criterion must actually be met.
  - A criterion met only in part, or by a test that does not test it, is a finding.
- **The feature's docs.** These are `requirements.md` and `design.md` under `docs/system-design/features/NNN-*/`, and `docs/system-design/system/api-contracts.md` for wire behaviour.
  - Behaviour that contradicts a rule there is a finding.
  - So is a rule the change makes false without updating the document.
  - Where an ADR or the contract says it supersedes a rule, the ADR or contract is the reference.
- **The design constraints.**
  - The layer-isolation laws and anti-patterns in `docs/system-design/system/constitution.md` (sections 4 and 5).
  - "Design constraints" in `CLAUDE.md`: layer isolation, Spring only in the composition modules, no allocation on the order hot path, single-threaded per instrument, a small `MatchingCommand`, Kafka only in `market-event-feed`.
- **The static-analysis gates in `CLAUDE.md`** (Checkstyle, ErrorProne, NullAway, Javadoc). A suppression, a skipped gate or a prohibited flag is a finding, however it is justified.
- **The task's own claims.** Where the change or its notes say something was verified, check that it was, and how.

## What to look for

- **Concurrency.**
  - State touched from more than one thread: the Artio library thread, the matching and RFQ engine threads, the outbound pollers, timer threads, admin threads.
  - A non-thread-safe structure shared between them.
  - An ordering that holds only by luck.
- **The FIX contract.**
  - Message types, tags and enumeration values that the FIX 4.4 dictionary or `api-contracts.md` does not allow.
  - Ids echoed wrongly.
  - A refusal that reaches the client as the wrong message, or not at all.
- **Repeated and reordered input.**
  - A client resending (PossDupFlag) or reusing an id.
  - Messages arriving in an order the code does not expect.
  - A timer firing after its subject has ended.
  - A disconnect in the middle of a flow.
- **Failure paths.** What happens when a queue is full, a send is refused, a session drops, a handler throws, a setting is invalid, or a timeout passes. Note any path with no test. On the normal path these block; a new case that arises only in an exceptional event may be "To file" (below).
- **Resource leaks.** A pooled object never released, a map that only grows, a registry entry left after its owner ends.
- **The hot path.** Any allocation, lock or blocking call on the path from inbound queue through matching to outbound.
- **Tests that cannot fail.**
  - Assertions on values the test itself set.
  - Timing-dependent tests.
  - A fake that behaves better than the real thing.
  - For each claim ("X cannot happen", "Y already handles this"), ask whether a test would fail if it were false.
- **Silent loss.** An event, order, error or configuration key dropped without the caller or the operator being told.
- **Settings.**
  - A documented key that is not read.
  - A key read but not in the settings catalog.
  - A default that differs from the documented one.
- **Documents** that describe something as existing that does not, or the reverse. A caller-visible change missing from `RELEASES.md` "Unreleased".

## Which findings block, and which are filed

Decided with the user on 2026-12-04 (#551): an edge case in an exceptional event is logged in a ticket to fix later, not fixed in the task that finds it. Fixing each one in place added complex logic that drew more findings, and features stopped moving.

- **Every finding blocks, except a "To file" one.** Everything under "What to look for" above blocks the merge on the normal path.
- **The normal path** is everything a client, the network or the venue's load does routinely: resends (PossDupFlag), reused ids, cancel and replace races, out-of-order client messages, disconnects and logons, rejects, full queues and backpressure, refused sends, a handler or plugin that throws on input, timeouts, invalid input and settings.
- **An exceptional event** is the loss of a venue process, host or link, and its recovery: a crash, failover, takeover, restart, replay, a race during recovery, or a fault injected on top of one of these.
- **"To file" findings** are not fixed in the task. A finding is "To file" only if all of these hold:
  - it arises only in an exceptional event;
  - it is a new case: `master` did not handle it either;
  - no ticked acceptance criterion of the task covers it;
  - no document the change must agree with (the constitution, an ADR, the feature docs, `api-contracts.md`) promises the behaviour it breaks.
- **Blocking even in an exceptional event:** a regression of behaviour that works on `master` (its failure paths and its existing tests included), an unmet ticked criterion (a takeover task's takeover criterion, say), and a broken guarantee that a document states (the constitution's "no command is lost", for example).
- Report each "To file" finding with its scenario, and with an existing issue that covers its area if you know one. Where you cannot tell whether a finding meets the four tests, report it as blocking and say which test is in doubt.
- A "To file" finding is never a reason to redesign the change, nor to add state, steps or logic to it.

## How to report

- **Each finding** reads: `[SEVERITY] path:line — the defect in one sentence → a concrete scenario (these inputs or this state lead to this wrong result) → a suggested fix`.
  - SEVERITY is Blocker, Major, Minor or Nit.
  - A concern you cannot turn into a scenario is a question, and is reported as one.
- **Two lists:** the blocking findings first, then a separate "To file" section (see above). A severity applies to both lists; a "To file" finding still says how bad it would be.
- **Order:** most severe first. Say which findings you confirmed by running something and which you inferred from reading.
- **What you checked:** say briefly what you checked and found sound, so the absence of a finding means something.
- **Verdict:** end with APPROVE or CHANGES REQUESTED. CHANGES REQUESTED needs at least one blocking finding; findings in "To file" alone give APPROVE.
  - Don't soften a finding because the code is otherwise good.
  - Don't invent findings to appear thorough. A wrong finding costs more than a missed nit.

## What not to do during a review

- Don't change code, tests or documents, don't commit, and don't write to GitLab. A review reports; the task's author files its "To file" findings (the `codex-review` skill), and the user decides anything else that is filed.
- Don't run commands that change shared state:
  - no `git` operation that moves a branch;
  - no `mvn install`;
  - no Maven build while another is running in the same checkout (they share `target/` and `~/.m2`).
- Find every use of a symbol with a text search across `market-*/src`, main and test. The Java language server's answers are a lower bound.
