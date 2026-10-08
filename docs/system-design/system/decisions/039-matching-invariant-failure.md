# ADR 039 — A command that fails a matching invariant is resolved and replayed, never thrown

**Status:** Accepted (2026-10-08) — implemented by T-0213 (#213). Amends the recovery
description in ADR-005 (persistence) and ADR-010 (sequencer): replay of the command log does
not stop at a command that fails.

## Context

Every command is written to the command log before the matching engine applies it (ADR-005,
ADR-010). Recovery rebuilds the engine's state by replaying that log.

The engine checked one invariant after every `submit()`: the book is not crossed (F-001 Rule
10). The check threw `IllegalStateException`. Three things followed from that:

- **Live.** The exception left `submit()` after the book had been changed. The matching loop
  caught it, logged it and went on. The order stayed in the book, its events were dropped, and
  the participant got no execution report.
- **Recovery.** The same command was in the log, so replay threw the same exception. Nothing
  caught it there, `matchingRecoveryCoordinator` failed, and the venue did not start. Every
  later boot failed the same way: one command was a single point of failure for the whole log.
- **The check ran in every trading state.** In an auction call matching is off and limit
  orders rest, so the first order priced through the other side tripped it. Auctions could
  collect orders at one price (the only case the tests covered) but not orders that cross,
  which is what an auction call is for.

Found in the suite run of 2026-10-07: the scheduler opened a closing-auction call at 15:55 UTC,
a bid at 105 and an ask at 100 were entered, and nine later test classes that replayed the
same command log failed at boot.

## Decision

1. **The crossed-book rule applies only while matching is on.** In `CONTINUOUS` and
   `POST_CLOSE` the book is never left crossed. In every other state a crossed book is the
   expected result of orders resting without matching, and the check does not run.
2. **Matching is never switched on over a crossed book.** A transition into a matching state
   uncrosses the book first, with the instrument's auction strategy, as an auction uncross
   does (F-016 Rule PH-13). This covers every route: from `PRE_OPEN`, from an auction call left
   without its `UNCROSSING` step, from a halt or suspension, and into `POST_CLOSE`. If the book
   cannot be uncrossed the transition is refused and matching stays off; an auction that cannot
   uncross ends in `HALTED`.
   - *Rejected alternative:* refuse every such transition while the book is crossed. A
     scheduled open or an operator resume would then fail whenever two participants had
     entered crossing orders, which is the normal case after a call.
3. **A breach while matching is on is resolved, not thrown.** It can only be an implementation
   fault. The engine removes what the command's order left resting and reports it `Cancelled`
   with refusal reason `BOOK_INVARIANT` (10); the order's fills stand. If the book is still
   crossed, the cross predates the command, and the instrument is halted; resuming it goes
   through the uncross of point 2. The breach is logged at ERROR.
   - *Rejected alternative:* keep the exception and halt the venue (fail-fast). The command is
     already durable, so failing fast does not keep the fault out of the log; it only moves the
     failure to every later boot.
   - *Rejected alternative:* roll the command back. The engine changes the book in place
     across a sweep; there is no undo, and adding one would cost the hot path.
4. **The outcome is recorded by being deterministic.** Points 2 and 3 depend only on the
   command and on engine state, both of which replay reconstructs. No extra record is written
   to the command log. The events they produce (fills, the `Cancelled`, the phase change to
   `HALTED`) go to the event log like any others.
5. **Recovery does not stop at a command that throws.** For any other exception a command
   raises, replay does what the live loop does: log it at ERROR with the sequence number, count
   it, and continue. The same code on the same state fails the same way, so the recovered
   venue matches the one that crashed. The count is in the "Recovery complete" log line and on
   `MatchingRecoveryCoordinator.replayFailures()`.

## Consequences

- An auction call accepts and acknowledges orders that cross, and the uncross trades them.
- A venue restarts from any command log it wrote. A command that failed live fails the same
  way on replay and is skipped in the same way.
- A participant whose order trips the check gets a `Cancelled` execution report with a venue
  text instead of silence.
- `RefusalReason` gains `BOOK_INVARIANT` (10). It travels in the existing refusal-reason byte
  (ADR-038); no schema change.
- An exception other than the crossed-book check still leaves the participant without a reply
  when it happens live. That is unchanged by this ADR; what changes is that it can no longer
  stop the next boot.
- A replay failure count above zero means the venue is running on a state a fault helped
  produce. It is logged, not gated: refusing to start would bring back the single point of
  failure this ADR removes.
