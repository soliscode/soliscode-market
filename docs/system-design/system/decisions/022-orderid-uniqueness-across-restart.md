# Decision 022 — orderId Uniqueness Across Process Restart

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the saved order-id bound, which the design removes. How order ids stay unique across several gateways is open (the review's section 13), and is settled in the design of step 4 (T-0522). Until that merges, this ADR describes the venue as it is.

## Decision

Cross-process `orderId` collision arises today because:

- `orderId = (sessionId << 48) | counter`
- `sessionId` is a process-local 16-bit `AtomicInteger` that resets to `1` on each process startup
- `counter` is a per-`SessionHandler` field that resets to `0` on each handler construction

After a restart, a new process re-issues `sessionId=1`, the new handler starts `counter=0`, and the very first `orderId` (`0x0001_0000_0000_0001`) collides with the prior process's first allocation. `OrderContextStore.findByOrderId(orderId)` then resolves to whichever context the store last `put(...)`, breaking outbound routing.

This ADR fixes the collision by **persisting a venue-wide `orderId` counter** rather than by widening the encoding:

1. **Global venue-wide counter.** A new `OrderIdAllocator` owns the lower-48-bit counter portion of the `orderId`. Every `SessionHandler.nextOrderId()` calls `allocator.allocateNext()` for its counter value, then ORs with `sessionId` to form the full 64-bit `orderId`. Per-handler `orderCounter` fields are retired.

2. **Persistent forward-buffered watermark.** The allocator backs its counter with a small file (`${market.persistence.event-log-path}-orderid-watermark`, one little-endian int64). On allocation, if the in-memory counter is about to cross the persisted bound, the allocator advances the bound by a forward-buffer of `N` (default 10 000) and `FileChannel.force(true)`s before allocating. On startup the allocator reads the bound and resumes the counter at that value — every post-restart `orderId` lower-48 is strictly greater than every pre-restart `orderId` lower-48, so no two `orderId`s collide.

3. **Encoding unchanged.** `orderId = (sessionId << 48) | counter` keeps the existing bit layout. `sessionId` stays 16 bits, `counter` stays 48 bits. No SBE schema change, no matching-layer change, no documentation-wide bit-layout edits.

4. **Hot-path cost.** Steady-state allocation is one CAS-loop atomic-long increment plus a volatile read of `forwardBound` — allocation-free, no I/O. Crossing the buffer triggers a single `fdatasync` per N allocations (default 10 000); at any realistic order rate the I/O cost amortises to well under 1% of CPU.

## Consequences

### For participants

No participant-visible behaviour change. `orderId` numerical values continue to fall within the same `[sessionId:16][counter:48]` shape; FIX `OrderID` (tag 37) is unaffected.

### For venue operators

- One new persistent file: `${market.persistence.event-log-path}-orderid-watermark`. Format: 8 bytes, little-endian int64 (the next-allocation-and-buffer upper bound). Single fixed-size record, in-place rewrite, daily roll cycle inapplicable.
- `fdatasync` cost: one synchronous flush per `N` order allocations (forward buffer size, default 10 000). At 100 000 orders/sec the venue performs ~10 fsyncs/sec — negligible against the matching-layer command-log fsyncs that already run at every command.
- Backup/replication tier for the orderId watermark file should match the matching command log's tier; corruption falls back to "start from 0" with a WARN, the same operational class as `SessionEventLogWatermark`.
- 48-bit counter budget: 2⁴⁸ ≈ 281 trillion `orderId`s before exhaustion. At 100 000 orders/sec sustained, exhaustion takes ~89 years — operationally infinite.

### For the matching layer

**No change.** The matching layer treats `orderId` as opaque and uses the existing 16-bit `sessionId` field on the SBE wire for `CancelAll` routing. The `OrderManager.sessionOrders` index, `InstrumentProcessor.routeEvent`, and the SBE schemas are all untouched.

A previous draft of this decision considered widening `sessionId` to 32 bits in the encoding. That direction was rejected once the SBE wire impact surfaced: `MatchingCommand`, `RfqCommand`, `AdminCommand`, and `MatchingEvent` all carry a `uint16 sessionId` field whose offset is fixed in the schema. Widening to `uint32` would shift every following field's offset, break existing command-log records, and require a clean-restart upgrade path. The global-counter approach achieves the same correctness with none of the schema impact.

### For the session layer

- New class: `OrderIdAllocator` (in `market-session`). Open/close lifecycle modelled on `SessionEventLogWatermark`. Thread-safe (lock-free fast path with CAS, slow path serialised on a private monitor for the forward-bound extension).
- `SessionHandler.Builder` gains an optional `orderIdAllocator(OrderIdAllocator)` setter. `SessionHandler.nextOrderId()` delegates to the allocator when wired; falls back to its existing per-handler `orderCounter` when the allocator is absent (Topology A, or any deployment with `market.persistence.enabled=false`).
- `MarketAcceptor` is constructor-extended (or post-construction-injected) with the allocator and passes it to every new `SessionHandler` it builds.
- `SessionConfiguration` adds an `OrderIdAllocator` `@Bean` gated on `market.persistence.enabled=true`. The bean is wired into `MarketAcceptor` before the FIX acceptor begins accepting logons (existing `@DependsOn` ordering on `OrderEntryFIXAcceptor` covers this implicitly, since `MarketAcceptor` and the allocator are both eager-init beans).

### For tests

- `OrderIdAllocatorTest`: open/allocate/close lifecycle, fdatasync semantics, persisted-bound resume across simulated restart, forward-buffer exhaustion, missing-file first-boot, corrupt-tail recovery.
- `SessionHandlerTest`: `nextOrderId()` delegates to the allocator when wired; falls back to local counter when not.
- `TopologyCStagedAuctionRecoverySystemTest.shouldDrainStagedMocAtPreCloseTransitionAfterRecovery` is strengthened: assert that the MOC owner's own fill `ExecutionReport` (`ExecType=Trade`, `ClOrdID=mocClOrdId`) reaches the reconnected client. The current pinning shape (asserting only the contra-side print) was T-0056's compromise pending T-0057; this ADR removes the compromise.
- New edge-case system test: submit N orders → restart → submit M orders → assert no two `orderId`s collide across the (N+M) set. Topology B and Topology C variants.

## Rationale

### Why a global counter rather than wider sessionId

The earlier draft of this ADR proposed `[sessionId:32][counter:32]` with a persistent 32-bit `sessionId` allocator. Implementation surfaced that the SBE wire schemas carry `sessionId` as `uint16` in four message types (`MatchingCommand`, `RfqCommand`, `AdminCommand`, `MatchingEvent`), and the matching layer's `OrderManager.processCancelAll(command.sessionId(), ...)` indexes on this wire field. Widening the schema would (a) shift offsets in every affected message — a binary-incompatible schema change — and (b) require a migration story for venues with persisted command logs.

The global-counter design avoids both costs. The 16-bit `sessionId` field stays as is; only the **counter dimension** of the `orderId` becomes venue-globally unique, which is sufficient for `OrderContextStore.findByOrderId(...)` to resolve unambiguously across restart.

### Why a forward-buffered fsync rather than per-allocation persistence

A naive "persist on every allocation" design adds `fdatasync` to the order hot path — a 100k-order/sec venue would perform 100 000 fsyncs/sec, exceeding most SSD steady-state IOPS budgets and contradicting the constitution's allocation-free / I/O-free hot-path requirement (N-03).

A forward-buffer trades one piece of correctness reasoning (the on-disk bound is a *forward* commitment, not a *high-water mark*) for an order-of-magnitude reduction in I/O. The on-disk value `B` means "no allocation will ever exceed `B`" — a strictly conservative guarantee. The in-memory counter advances freely up to `B`; when it would cross `B`, the allocator persists `B + N` *first*, then permits the allocation. A crash mid-issue is harmless: the next process reads `B` (the last fully-persisted value), starts its counter at `B`, and issues `B + 1, B + 2, ...`. None of these can collide with anything the prior process issued, because the prior process never issued anything `≥ B`.

The forward-buffer size `N` (default 10 000) trades disk-write frequency against gap waste. At a 1 MHz allocation rate, `N = 10 000` produces 100 fsyncs/sec — comfortable. The wasted-orderId gap on each restart is at most `N`; over the venue's lifetime this is invisible against the 2⁴⁸ counter range.

### Why retire per-handler `orderCounter`

The per-handler counter exists today only because `orderId` allocation was a per-process operation; making it venue-global removes the per-handler state without losing any property. Venue-global allocation has the additional benefit that `orderId` ordering across sessions is total — not strictly required for correctness but useful for log analysis and audit.

### Why not also strengthen the matching layer

The matching layer's `OrderManager.sessionOrders` index keys on `sessionId` (the 16-bit wire field) and uses it to look up orders for `CancelAll`. With a 16-bit `sessionId` that wraps and re-issues across restart, two distinct sessions across processes can share a `sessionId` and have their orders intermixed in the matching index.

This *does* re-emerge as a concern but only in a narrow scenario:

1. Process A allocates `sessionId=42` to participant X; X submits orders that survive into the matching layer's order book.
2. Process A restarts.
3. Process B allocates `sessionId=42` to participant Y (low probability per logon, but accumulates).
4. Y submits a `CancelAll`. The matching layer cancels both X's restart-survivors and Y's fresh orders.

ADR 020's senderCompID-based outbound routing already breaks for the same reason (the encoded `sessionId` is stale; the fallback resolves to the live participant). Out of caution we should observe whether this matters in practice; if it does, the corrective action is to re-key the matching layer's `sessionOrders` index by `senderCompID` rather than by `sessionId` — a separate, larger redesign that is **out of scope for T-0057**. ADR 022's narrow goal is `OrderContextStore` correctness; the matching-layer `CancelAll` edge case is documented here as a known limitation and tracked as a follow-up if it materialises.

## Implementation

### `OrderIdAllocator`

```java
public final class OrderIdAllocator {

    private static final long FORWARD_BUFFER = 10_000L;

    private final Path filePath;
    private @Nullable FileChannel channel;
    private final ByteBuffer buffer = ByteBuffer.allocate(Long.BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);

    private final AtomicLong counter = new AtomicLong(0L);
    private volatile long forwardBound = 0L;

    public OrderIdAllocator(String filePath) { this.filePath = Paths.get(filePath); }

    public void open() throws IOException {
        channel = FileChannel.open(filePath, READ, WRITE, CREATE);
        long persisted = readPersisted();
        forwardBound = persisted;
        counter.set(persisted);   // resume at the persisted bound
    }

    public long allocateNext() {
        while (true) {
            long c = counter.get();
            long fb = forwardBound;
            if (c + 1 < fb) {
                if (counter.compareAndSet(c, c + 1)) {
                    return c + 1;
                }
            } else {
                synchronized (this) {
                    if (counter.get() + 1 >= forwardBound) {
                        long newFb = forwardBound + FORWARD_BUFFER;
                        persistToDisk(newFb);   // FileChannel.force(true)
                        forwardBound = newFb;
                    }
                }
            }
        }
    }

    public void close() { /* close channel; tolerate IOException */ }
}
```

The `lower 48 bits` constraint is enforced at the call site (`SessionHandler.nextOrderId()`), not inside the allocator — the allocator is unaware of the orderId encoding.

### `SessionHandler.nextOrderId`

```java
public long nextOrderId() {
    long counterValue;
    if (orderIdAllocator != null) {
        counterValue = orderIdAllocator.allocateNext();
    } else {
        counterValue = ++orderCounter;
    }
    return ((long) sessionId << 48) | (counterValue & 0x0000_FFFF_FFFF_FFFFL);
}
```

The local-counter fallback path is preserved for Topology A (`market.persistence.enabled=false`), where there is no restart scenario and per-handler counter is sufficient.

### Spring wiring

```java
@Bean(destroyMethod = "close")
@ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
public OrderIdAllocator orderIdAllocator(MarketProperties props) throws IOException {
    String path = props.persistence().eventLogPath() + "-orderid-watermark";
    var allocator = new OrderIdAllocator(path);
    allocator.open();
    return allocator;
}
```

The allocator is constructor-injected (or setter-injected) into `MarketAcceptor`, which threads it into every new `SessionHandler.Builder` it constructs.

### Edge cases

- **First boot, no watermark file.** `open()` creates the file; in-memory counter and `forwardBound` start at `0`. First `allocateNext()` triggers the slow path: persist `FORWARD_BUFFER` (= 10 000), set `forwardBound = 10 000`, then issue `1`.
- **Watermark file truncated / corrupt.** `read()` returns `0` with a WARN; allocator restarts at `0`. Operational mitigation is the same as `SessionEventLogWatermark` — back the watermark file with the same RAID/replication tier as the matching command log.
- **Crash mid-`fdatasync`.** Either the previous bound persists (allocation continues from the old bound, no collision) or the new bound persists (allocation continues from the new bound, no collision). The intermediate state — bound updated in memory but not on disk — is impossible because the in-memory `forwardBound` field is not updated until `force(true)` returns.
- **Crash with counter advanced beyond persisted bound.** Cannot happen: `allocateNext()` only advances `counter` when `c + 1 < forwardBound`, and `forwardBound` is updated only after the synchronous persist completes.
- **Topology A.** No `OrderIdAllocator` bean; `SessionHandler` falls back to its existing per-handler counter. No restart scenario, no collision concern.

## Deferred

- **Larger forward buffer for very-high-throughput venues.** `FORWARD_BUFFER = 10 000` is conservative (one fsync per ten thousand allocations). Venues that sustain 1M+ allocations/sec may want `FORWARD_BUFFER = 100 000` or expose it as a config knob. Defer until benchmarks identify the bottleneck.
- **`MarketAcceptor.sessionOrders` re-keying.** The narrow `CancelAll` edge case (two cross-process sessions sharing `sessionId`) is documented above as a known limitation. If observed in production, the corrective action is a separate task that re-keys by `senderCompID`. Not blocking T-0057.
- **Multi-region / multi-machine HA.** A two-region active-active venue would need a globally-unique `orderId` allocator across regions. Existing F-012 / F-014 territory; not in scope.

## Implementation phasing

This ADR is delivered under [BOARD T-0057](https://gitlab.com/soliscode/soliscode-market/-/issues/57). The implementation is small enough to land as one chunk:

- **Chunk 1 — `OrderIdAllocator` + `SessionHandler` wiring + tests.** New `OrderIdAllocator` class. `SessionHandler.Builder` gains the optional setter; `nextOrderId()` delegates when wired. Spring `@Bean` in `SessionConfiguration`. `MarketAcceptor` threads the allocator into the builder. Unit tests for the allocator (open/allocate/close, restart resumption, forward-buffer extension, fdatasync, corrupt-tail). Topology A continues to work via the existing per-handler counter fallback.
- **Chunk 2 — system-test strengthening.** Re-strengthen `TopologyCStagedAuctionRecoverySystemTest.shouldDrainStagedMocAtPreCloseTransitionAfterRecovery`. Add the new collision-prevention edge-case system test (submit N → restart → submit M → assert no orderId collisions). Topology B equivalent.

The scope reduction (no encoding change, no documentation-wide bit-layout edits, no SBE schema impact) makes the original three-chunk plan unnecessary.

## Cross-references

- [Feature 005 — FIX Session Layer](../../features/005-fix-session/_index.md) — owns `SessionHandler.nextOrderId()`. The orderId encoding is unchanged; only the counter source changes.
- [Feature 014 — Session HA](../../features/014-session-ha/_index.md) — the recovery feature this ADR strengthens; complements ADR 020's outbound-routing fallback with a counter-level uniqueness guarantee.
- [ADR 005 — Persistence and Recovery](005-persistence-recovery.md) — establishes the pattern of small fsync-backed watermark files alongside the command log; the orderId watermark is one more such file.
- [ADR 008 — Session Layer Design](008-session-layer-design.md) — establishes the `OrderContextStore`-keyed-by-`orderId` design; this ADR keeps the design and only changes how `orderId`'s lower 48 bits are sourced.
- [ADR 020 — Ownership Identity Across Restart](020-ownership-identity-across-restart.md) — the paired ADR for ownership semantics across restart; ADR 022 ensures the orderId itself is unambiguous so ADR 020's fast path is correct.
- [BOARD T-0057](https://gitlab.com/soliscode/soliscode-market/-/issues/57) — implementation task tracking this ADR.
- [BOARD T-0056](https://gitlab.com/soliscode/soliscode-market/-/issues/56) — the prior task whose strengthened system test exposed the cross-process orderId collision; ADR 022 enables that strengthening.
