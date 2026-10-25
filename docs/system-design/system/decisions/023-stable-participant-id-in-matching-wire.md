# Decision 023 — Stable participantId in the matching-layer wire

## Decision

The matching layer's `OrderManager.sessionOrders` index keys per-session order lists on the 16-bit wire `sessionId` field. With process-local `sessionId` allocation, two cross-process sessions whose `sessionId_lower16` happens to coincide (1 in 65 535 per logon, accumulating with logon volume) end up with their orders sharing a bucket; a `CancelAll` from the second session would also cancel the first's restart-survivors. ADR 022 documented this as a known limitation with the right corrective action (re-key the index on a stable per-participant identity).

This ADR closes that gap by:

1. **Introducing a stable `participantId`.** The session layer maps each FIX `senderCompID` to a venue-monotonic `int32 participantId` via a new `ParticipantIdAllocator` (text append-only file, modelled on `OrderIdAllocator`). The mapping is allocated on first encounter of a `senderCompID` and persisted; subsequent encounters of the same `senderCompID` return the same id, including across process restart.

2. **Adding `participantId` to the matching wire.** A new `int32 participantId` field is appended to the `MatchingCommand` SBE schema (offset `160`, blockLength `160 → 164`, schema `version: 1 → 2`, field `sinceVersion="2"`). Older wire records read the field as `0`. The Java `MatchingCommand` interface gains a `participantId()` accessor with a default returning `0`.

3. **Re-keying the matching index on `participantId`** with sessionId fallback. `OrderManager.sessionOrders` keys orders by `command.participantId()` when non-zero; when zero (legacy / Topology A / unit tests with stub commands) the bucket key falls back to `command.sessionId()`. `OrderState.participantId` captures the field at NewOrder time so add and remove always use the same key. `processCancelAll(...)` reads the same key.

4. **Stamping `participantId` on every outbound command.** `SessionHandler` resolves `participantId` from `MarketAcceptor`'s `ParticipantIdAllocator` at logon and stamps it via the `ParticipantIdWriter` market-api interface (implemented by `MutableMatchingCommand`) immediately before `SessionDispatcher.dispatch(...)`. The `CancelOnDisconnectHandler`'s CoD-fired `CancelAll` uses the same allocator, looking up the disconnecting session's `senderCompID` (idempotent in the persistent allocator).

## Consequences

### For participants

No participant-visible behaviour change. `OrderID` (FIX tag 37), `senderCompID`, and the FIX wire format are unchanged. The participantId is internal to the venue's matching ↔ session protocol.

### For venue operators

- One new persistent file: `${market.persistence.event-log-path}-participant-id-map`. Format is one `<senderCompID>\t<participantId>\n` line per allocation; ASCII; human-readable. Single fsync per first-time `senderCompID` encounter (FIX session logon rate, not order rate).
- The `participantId` field is appended to `MatchingCommand` on the SBE wire — schema version bumped from `1` to `2`. Old command-log records (blockLength `160`) are read as having `participantId=0`; the matching layer indexes them under the sessionId fallback (legacy behaviour), so a clean upgrade path with cold-start log replay works without migration. Hot-state command logs spanning the upgrade are NOT supported — operators should snapshot before upgrade and rebuild from snapshot post-upgrade (consistent with ADR 005's persistence model).

### For the matching layer

- `OrderManager.sessionOrders` is keyed by `participantId` (when set) or `sessionId` (fallback). The fallback preserves backward-compat for the existing test corpus and Topology A.
- `OrderState` gains a `participantId` field, captured at NewOrder time.
- `cancelAllForSession`, `cancelAllForFirm`, `cancelAllForAccount` (kill-switch / cancel-on-disconnect / cancel-on-firm-suspension) are unchanged in name; the first one is now functionally "cancel all for *bucket key*" but the public name preserves operator intuition.
- The matching-layer hot path is unchanged in steady state (one extra read of `command.participantId()` per command; no extra allocation, no extra I/O).

### For the session layer

- New class `ParticipantIdAllocator` in `market-session`. Open/close lifecycle modelled on `SessionEventLogWatermark`. Thread-safe.
- New `Builder.participantId(int)` setter on `SessionHandler`. The handler stamps `participantId` on every outbound command via `ParticipantIdWriter` (market-api interface).
- New setter on `MarketAcceptor`: `setParticipantIdAllocator(...)`. The allocator is resolved at `onLogon` and threaded into the new `SessionHandler.Builder`.
- New setter on `CancelOnDisconnectHandler`: `setParticipantIdAllocator(...)`. The handler stamps `participantId` on the CoD-fired `CancelAll`.

### For market-api

- New interface `ParticipantIdWriter` with `void setParticipantId(int)`. Lets the session layer stamp `participantId` onto commands without depending on `market-transport`'s `MutableMatchingCommand`. `MutableMatchingCommand` implements the interface.
- `MatchingCommand` gains a default `int participantId()` returning `0`.

### For tests

- New unit tests:
  - `ParticipantIdAllocatorTest` — open/allocate/close lifecycle, persistence across simulated restart, idempotent re-lookup, malformed-line skip on open.
- Existing test corpus continues to work via the sessionId-fallback in the matching layer's index. No test stub updates required.
- New system test `TopologyCCancelAllParticipantIsolationSystemTest` — verifies end-to-end that a CoD-fired `CancelAll` from process B's `RCCLIENT2` (whose `sessionId=1` recycles process A's `RCCLIENT1`'s `sessionId=1`) cancels only RCCLIENT2's fresh orders, leaving RCCLIENT1's restart-survivors resting on the book. Asserts the survivors are still on the book by submitting a crossing sell from a reconnecting RCCLIENT1 and observing a full fill at the survivors' aggregate quantity.

## Rationale

### Why a new field rather than re-using `sessionId`

`sessionId` is a routing key (used by `SessionResponsePoller` to dispatch outbound events back to the originating session); making it venue-monotonic would have required widening the SBE wire field from `uint16` to `uint32`, which is a binary-incompatible schema change with no migration story for in-flight command logs. ADR 022 documented this trade-off when rejecting the encoding-widening approach for orderId. ADR 023 keeps `sessionId` at 16 bits for routing and adds `participantId` at 32 bits for ownership — they're orthogonal concerns and the wire schema accommodates both without breaking existing offsets.

### Why a sessionId fallback instead of fully re-keying

A clean cut-over to participantId-only keying would have required updating ~10 test stubs that build `MatchingCommand` instances without going through `MutableMatchingCommand` (and thus not implementing `ParticipantIdWriter`). Each stub returns a custom `MatchingCommand` whose default `participantId()` returns `0`. The fallback (`indexKey(cmd) = participantId != 0 ? participantId : sessionId`) lets these tests keep working with their existing `sessionId`-based command construction; production commands always carry a non-zero `participantId` (allocated by `ParticipantIdAllocator`) so the fallback never triggers in production. The trade-off is a 2-line conditional in the matching layer; the alternative is touching every test stub.

### Why text-format persistence for the allocator

The `ParticipantIdAllocator` file is an append-only `<senderCompID>\t<participantId>\n` text log. ASCII format is human-readable for operational diagnosis (e.g. checking which `senderCompID` got which id), the file is small (one line per distinct participant ever to log on — bounded by venue membership, on the order of hundreds to low thousands), and append-only writes with `fdatasync` are simpler than a more sophisticated binary structure. The cost is parsing on startup, which is irrelevant at ~ms scale.

### Why `0` is the participantId sentinel

`0` is a natural "no participant" sentinel — system-driven commands like `STATE_TRANSITION` have no FIX participant origin and their entries in `sessionOrders` are not meaningful (they're not ownable). The matching layer reads `participantId=0` and falls back to `sessionId=0` (also a sentinel via `MarketAcceptor.allocateSessionId()`'s zero-skip), keeping the index clean.

## Implementation

This ADR is delivered under [BOARD T-0062](https://gitlab.com/soliscode/soliscode-market/-/issues/62). Implementation is divided into four chunks, each landed and verified:

- **Chunk 1 — SBE schema + interface.** SBE schema bumped to `version=2` with the `participantId` field at offset 160. `MatchingCommand` interface gains the accessor; `FlyweightMatchingCommand` and `MutableMatchingCommand` implement it. `MutableMatchingCommand` also implements the new market-api `ParticipantIdWriter` interface. SBE codec round-trip test extended.
- **Chunk 2 — `ParticipantIdAllocator` + plumbing.** New allocator class in `market-session`. Spring `@Bean` gated on `market.persistence.enabled`. `MarketAcceptor.setParticipantIdAllocator(...)`; resolved at `onLogon` and threaded into `SessionHandler.Builder.participantId(...)`. `SessionHandler.stampParticipantId(...)` stamps the field on every outbound command. `CancelOnDisconnectHandler.setParticipantIdAllocator(...)` stamps on the CoD-fired CancelAll.
- **Chunk 3 — Matching-layer re-keying.** `OrderManager.sessionOrders` is keyed via the new `indexKey(...)` helper. `OrderState.participantId` captures the field at NewOrder time. All add/remove sites use the helper.
- **Chunk 4 — System test.** `TopologyCCancelAllParticipantIsolationSystemTest` verifies the end-to-end correctness property under a real cross-process `sessionId` collision.

## Cross-references

- [ADR 022 — orderId Uniqueness Across Process Restart](022-orderid-uniqueness-across-restart.md) — the prior ADR that documented this gap as a known limitation; ADR 023 closes it.
- [ADR 020 — Ownership Identity Across Restart](020-ownership-identity-across-restart.md) — established that participant identity is `senderCompID`; this ADR brings that principle through to the matching-layer index.
- [ADR 005 — Persistence and Recovery](005-persistence-recovery.md) — the persistence model the new allocator's append-only log adheres to (snapshot + log replay; clean-restart upgrade for breaking schema bumps).
- [BOARD T-0062](https://gitlab.com/soliscode/soliscode-market/-/issues/62) — implementation task tracking this ADR.
