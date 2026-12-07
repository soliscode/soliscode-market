# market-api Module Design

> Java design for the `market-api` module -- the shared dependency root. Defines all cross-module interfaces, domain types, enums, and message structures. Every other module depends on `market-api` at compile time. This module contains no business logic, no I/O, no framework annotations, and no external dependencies. Service implementations live in consuming modules: the in-memory reference-data services moved to `market-refdata` (T-0144); a small closed set of sanctioned cross-layer utilities remains (see §1).

**Package:** `com.soliscode.market.api`

> **T-0413 (ADR 051).** The plugin interfaces (`com.soliscode.market.api.fixoe.spi`, `com.soliscode.market.api.fixmd.spi` and `.events`) and the ten core types they use (`Session`, `SessionType`, `SessionProtocol`, `RfqRole`, `InstrumentReference`, `SecurityIdSource`, `PriceScale`, `FillEvent`, `BookDelta`, `BookChanged`) moved, under the same packages, to [`market-plugin-api`](market-plugin-api.md), on which this module depends; they are documented there, and change only under its version rule. What this page says of them otherwise still describes them.

---

## 1. Module Constraints

| Constraint | Rationale |
|-----------|-----------|
| Annotation-free | No Spring, no QuickFIX/J, no SBE, no Agrona annotations. All framework wiring happens in `market-app`. |
| Dependency-free | No Maven dependency on any `market-*` module but `market-plugin-api` (T-0413), nor on a third-party library beyond the annotations (`jspecify`, `error_prone_annotations`). |
| Interfaces over classes | All cross-module contracts are expressed as interfaces. Concrete implementations belong in consuming modules — the in-memory reference-data services live in `market-refdata` (T-0144). Sanctioned exceptions, all cross-layer and allocation-free: `SortedLongKeyMap` (appears in the `AuctionStrategy` contract), `PollIdle`, `ExecInstFlags`, `FeatureRejectText`, `PegConfig`, `GroupableField`, `ConfigValidationException`. |
| Minimal surface area | Only types genuinely required by multiple modules are included. Module-internal types stay in their module. |
| No SBE-generated types | SBE flyweight encoders/decoders are generated in `market-transport`. `market-api` defines the logical accessor interfaces that flyweight and POJO implementations both satisfy. |

---

## 2. Interface Inventory

### 2.1 Transport\<C, E\>

The primary layer-isolation mechanism. Every boundary between layers is crossed through a `Transport` instance. Business-logic modules (`market-session`, `market-matching`, `market-rfq`) depend only on this interface -- never on a concrete transport.

```java
/**
 * Bidirectional transport channel between two layers.
 *
 * <p>{@code C} is the command type flowing from producer to consumer
 * (e.g. {@code MatchingCommand} from session to matching).
 * {@code E} is the event type flowing from consumer back to producer
 * (e.g. {@code MatchingEvent} from matching to session).</p>
 *
 * <p>Thread safety: implementations must document their threading contract.
 * {@code send()} may be called from multiple threads (MPSC) or a single thread (SPSC)
 * depending on the transport instance. {@code poll()} is always called from a single
 * consumer thread.</p>
 */
public interface Transport<C, E> {

    /**
     * Sends a command to the consumer side.
     *
     * <p>Backpressure: if the underlying buffer is full, this method returns {@code false}.
     * The caller must handle the rejection (e.g. reject the order, retry, or log).
     * This method never blocks.</p>
     *
     * @param command the command to send; must not be null
     * @return {@code true} if the command was enqueued; {@code false} if the buffer is full
     */
    boolean send(C command);

    /**
     * Polls for the next available event from the consumer side.
     *
     * <p>Non-blocking. Returns {@code null} if no event is available.</p>
     *
     * @return the next event, or {@code null} if the queue is empty
     */
    E poll();

    /**
     * Drains up to {@code limit} events from the consumer side, passing each to the handler.
     *
     * <p>More efficient than repeated {@code poll()} calls for batch processing.
     * Returns the number of events drained (0 to {@code limit}).</p>
     *
     * @param handler callback invoked for each drained event; must not be null
     * @param limit   maximum number of events to drain in this call
     * @return the number of events drained
     */
    int drain(java.util.function.Consumer<E> handler, int limit);

    /**
     * Closes this transport and releases any associated resources.
     *
     * <p>After {@code close()}, {@code send()} returns {@code false} and
     * {@code poll()} returns {@code null}. Idempotent.</p>
     */
    void close();
}
```

**Design notes:**

- The generic type parameters `C` and `E` are intentionally unconstrained (no upper bound). This allows the same interface to be used for `Transport<MatchingCommand, MatchingEvent>`, `Transport<RfqCommand, RfqEvent>`, and any future command/event pairs.
- `InProcessTransport` wraps JCTools queues and passes object references -- no codec involved. `SocketTransport` and `HighPerfTransport` delegate to a `Codec` for serialization. The `Transport` interface itself is codec-agnostic.
- Topology selection replaces the concrete `Transport` without any change to business-logic modules. The session layer, matching layer, and RFQ engine all program against `Transport<C, E>`.
- **The client block (T-0520, ADR 054).** Two default methods carry the order as the session layer accepted it: `send(C command, ClientBlock block)` for a new order's command, and `sendSuspended(int instrumentId, ClientBlock block)` for an order that entered suspended and has no command. The defaults send the command and drop the block, and take no suspended order's entry: only a matching cluster's transport has a log entry to put a block in. `ClientBlock` is the block's codec (plain little-endian bytes over a `byte[]`, no dependency): `encode` writes an `OrderContext` and the order's texts into a reused instance, and returns `false`, leaving it empty, when the block would be longer than `MAX_LENGTH` (1,864 bytes); `decode` gives a `ClientBlock.Order`, or throws `ClientBlock.RefusedException` for a version or a type that it does not read or a length that disagrees. The layout is in `api-contracts.md`. `RejectCause.ORDER_TOO_LONG` is the cause of the refusal of an order whose block does not fit.
- **`RejectCause.UNSUPPORTED_PRICE_TYPE` (T-0482).** The cause of an order's refusal for its `PriceType (423)`: a value the venue does not take, one that does not fit the instrument's price basis, or a discount or premium on a pegged order (Feature 040 §6.4). It is the last constant, because presets index causes by position; its FIX-spec code is 11, and no preset changes it.
- **`RejectCause.UNSUPPORTED_QTY_TYPE` (T-0483).** The cause of an order's refusal for its `QtyType (854)` or `ContractMultiplier (231)`: a value the venue does not take, units on an instrument whose contract multiplier is above 1, or a multiplier other than the instrument's (Feature 040 §6.5). It is the last constant, because presets index causes by position; its FIX-spec code is 11, and no preset changes it.
- **`RejectCause.UNSUPPORTED_TRADING_SESSION` (T-0485).** The cause of an order's refusal for its `NoTradingSessions (386)` group: a `TradingSessionID (336)` other than the venue's one session (1), a `TradingSessionSubID (625)` other than the opening (2) or the closing (4) auction, a 625 on a pegged order or that does not fit the order's time in force, more than one entry, or a group out of place (Feature 040 §6.6). It is the last constant, because presets index causes by position; its FIX-spec code is 11, and no preset changes it.

### 2.2 Codec\<C, E\>

Encoding/decoding abstraction. Independent of transport -- codec and transport are separately configurable.

```java
/**
 * Encodes commands and decodes events for wire transmission.
 *
 * <p>Two implementations are provided: {@code SbeCodec} (zero-copy binary,
 * production default) and {@code TextCodec} (human-readable key=value, debugging).
 * In Topology A (in-process), no codec is used -- objects are passed by reference.</p>
 *
 * <p>Thread safety: a single {@code Codec} instance is not thread-safe.
 * Each thread that encodes or decodes must own its own instance (or use
 * thread-local instances). Implementations pre-allocate internal buffers
 * at construction time.</p>
 */
public interface Codec<C, E> {

    /**
     * Encodes a command into the given buffer starting at the specified offset.
     *
     * <p>The caller provides a pre-allocated buffer. The codec writes into it
     * without allocating heap memory. Returns the number of bytes written.</p>
     *
     * @param command the command to encode; must not be null
     * @param buffer  the target buffer; must have sufficient remaining capacity
     * @param offset  the byte offset within the buffer to begin writing
     * @return the number of bytes written
     */
    int encode(C command, java.nio.ByteBuffer buffer, int offset);

    /**
     * Decodes an event from the given buffer starting at the specified offset.
     *
     * <p>For zero-copy codecs (SBE), the returned object may be a flyweight
     * backed by the buffer -- it is valid only until the next decode call
     * or until the buffer is reused. Callers that need to retain the data
     * must copy it before the next decode.</p>
     *
     * @param buffer the source buffer containing encoded data
     * @param offset the byte offset within the buffer to begin reading
     * @return the decoded event
     * @throws IllegalArgumentException if the buffer contains malformed data
     */
    E decode(java.nio.ByteBuffer buffer, int offset);

    /**
     * Encodes an event (reverse direction) into the given buffer.
     *
     * <p>Used by the consumer side to send events back to the producer.</p>
     *
     * @param event  the event to encode; must not be null
     * @param buffer the target buffer
     * @param offset the byte offset within the buffer
     * @return the number of bytes written
     */
    int encodeEvent(E event, java.nio.ByteBuffer buffer, int offset);

    /**
     * Decodes a command (reverse direction) from the given buffer.
     *
     * <p>Used by the consumer side to read inbound commands.</p>
     *
     * @param buffer the source buffer
     * @param offset the byte offset within the buffer
     * @return the decoded command
     * @throws IllegalArgumentException if the buffer contains malformed data
     */
    C decodeCommand(java.nio.ByteBuffer buffer, int offset);
}
```

**Design notes:**

- The `Codec` uses `java.nio.ByteBuffer` rather than Agrona `DirectBuffer` to keep `market-api` free of Agrona dependencies. Concrete implementations in `market-transport` wrap Agrona `UnsafeBuffer` internally.
- Error handling on malformed input: `decode` and `decodeCommand` throw `IllegalArgumentException`. The calling transport catches this and logs the error without crashing the consumer thread.
- The zero-copy contract for `SbeCodec`: decoded flyweights are backed by the source buffer and are valid only until the next decode call. Callers must not hold references across decode boundaries.

### 2.3 MatchingEngine

The pluggable matching engine interface. `ClobMatchingEngine` (price-time priority CLOB) is the first implementation. Future engines (e.g. pro-rata, auction) implement the same interface.

```java
/**
 * Pluggable matching engine contract.
 *
 * <p>Called by {@code InstrumentProcessor} after {@code OrderManager} has validated
 * the command and updated order state. The engine operates on a single instrument's
 * order book. Each {@code MatchingEngine} instance is owned by exactly one
 * {@code InstrumentProcessor} thread -- no locking is required.</p>
 *
 * <p>Thread safety: NOT thread-safe. Single-threaded access guaranteed by
 * the owning {@code InstrumentProcessor}.</p>
 */
public interface MatchingEngine {

    /**
     * Submits a command to the matching engine and returns the resulting events.
     *
     * <p>The returned list is a pre-allocated, reusable internal field. It is cleared
     * at the start of each {@code submit()} call and populated during the matching sweep.
     * The caller must consume the list contents before the next {@code submit()} call --
     * references into the list are invalidated on the next call.</p>
     *
     * <p>After every {@code submit()} call, the engine verifies the order book is not
     * crossed (best bid < best ask). If a crossed state is detected, the engine
     * throws {@code IllegalStateException} immediately -- this is a programming error.</p>
     *
     * @param command the matching command (NewOrder, Cancel, CancelReplace, CancelAll)
     * @return the list of resulting events (fills, acknowledgements, rejections);
     *         never null; may be empty (e.g. Cancel of an unknown order returns a
     *         Rejected event)
     * @throws IllegalStateException if the book is crossed after processing
     */
    java.util.List<MatchingEvent> submit(MatchingCommand command);
}
```

**Design notes:**

- The return type is `List<MatchingEvent>` rather than an event callback or iterator. The list is pre-allocated and reused -- no per-call heap allocation.
- The `submit()` method handles all command types (NewOrder, Cancel, CancelReplace, CancelAll) via the `commandType` field on `MatchingCommand`. There is no need for separate methods per command type because command dispatch is determined by the single `commandType` discriminator.
- The engine does not handle stop-order triggering directly. `InstrumentProcessor` checks the `StopList` after each `submit()` call using the sweep price range, and resubmits triggered stops as new `MatchingCommand`s.

### 2.4 LeaseManager

Coordinates active-passive failover in Topology B/C. In Topology A, `InMemoryLeaseManager` holds the lease by construction.

```java
/**
 * Manages an exclusive lease for active-passive failover.
 *
 * <p>The fencing token is a monotonically increasing integer that increases
 * each time the lease changes hands. Operations guarded against split-brain
 * (writing to session SPSC queues, submitting synthetic stop commands) pass
 * the current fencing token. A stale token from a previous primary is rejected.</p>
 *
 * <p>Thread safety: all methods are safe to call from any thread.
 * {@code isHeld()} and {@code currentFencingToken()} use cached state
 * and are non-blocking.</p>
 */
public interface LeaseManager {

    /**
     * Attempts to acquire the lease.
     *
     * <p>If the lease is free, acquires it and returns a new fencing token
     * (strictly greater than any previously issued token). If the lease is
     * held by another process, returns {@code -1}.</p>
     *
     * @return the fencing token if acquired; {@code -1} if not
     */
    long tryAcquire();

    /**
     * Renews the lease with the given fencing token.
     *
     * <p>Must be called at an interval strictly less than TTL / 2 to prevent
     * lease expiry. If the token is stale (lease was lost and reacquired by
     * another process), this method is a no-op.</p>
     *
     * @param fencingToken the token returned by {@code tryAcquire()}
     */
    void heartbeat(long fencingToken);

    /**
     * Voluntarily releases the lease.
     *
     * <p>Used for planned handoff. If the token is stale, this is a no-op.</p>
     *
     * @param fencingToken the token returned by {@code tryAcquire()}
     */
    void release(long fencingToken);

    /**
     * Returns whether this process currently holds the lease.
     *
     * <p>Non-blocking; uses cached local state. May briefly return {@code true}
     * after the lease has been lost (heartbeat miss) -- the fencing token
     * protocol prevents stale writes from being accepted.</p>
     *
     * @return {@code true} if the lease is believed to be held
     */
    boolean isHeld();

    /**
     * Returns the current fencing token.
     *
     * <p>Valid only when {@code isHeld()} returns {@code true}. The value
     * is undefined when the lease is not held.</p>
     *
     * @return the current fencing token
     */
    long currentFencingToken();
}
```

**Implementations:**

| Implementation | Module | Topology | Mechanism |
|---------------|--------|----------|-----------|
| `InMemoryLeaseManager` | `market-matching` | A | `AtomicBoolean` + `AtomicLong`; no external service |
| `EtcdLeaseManager` | `market-matching` | B / C | etcd TTL lease; etcd revision number as fencing token |

### 2.5 QuoteWindowStrategy

Governs when the RFQ quote-collection window closes. Defined in `market-api`; implementations live in `market-rfq`.

```java
/**
 * Determines when an RFQ quote-collection window should close.
 *
 * <p>Injected once at application startup. Strategy selection is a config-time
 * decision. Live strategy swap without restart is not supported in v1.</p>
 *
 * <p>Thread safety: implementations must be safe for single-threaded access
 * within the RFQ consumer thread. No concurrent calls.</p>
 */
public interface QuoteWindowStrategy {

    /**
     * Called when a new RFQ session opens. Returns the absolute epoch-millisecond
     * deadline for the quote window, or {@code Long.MAX_VALUE} if the window has
     * no time-based expiry (e.g. requester-controlled close).
     *
     * @param rfqId           the RFQ identity
     * @param instrumentId    the instrument identity
     * @param requestedExpiry requester-supplied deadline (epoch ms), or 0 if none
     * @return the absolute epoch-millisecond deadline for the window
     */
    long onRfqOpened(long rfqId, int instrumentId, long requestedExpiry);

    /**
     * Called each time a quote is submitted to an open RFQ.
     * Returns {@code true} if the window should close now (e.g. first-response
     * strategy, or min-dealer threshold reached).
     *
     * @param rfqId      the RFQ identity
     * @param quoteCount the number of quotes collected so far (including this one)
     * @return {@code true} if the window should close immediately
     */
    boolean onQuoteReceived(long rfqId, int quoteCount);
}
```

**Implementations (all in `market-rfq`):**

| Class | Config value | Behavior |
|-------|-------------|----------|
| `TimerWindowStrategy` | `TIMER` | Closes after a configured duration |
| `MinDealerWindowStrategy` | `MIN_DEALER` | Closes when a minimum number of dealer quotes are received |
| `RequesterControlledStrategy` | `REQUESTER_CLOSE` | Requester explicitly closes the window |
| `FirstResponseStrategy` | `FIRST_RESPONSE` | Closes on the first quote received |

### 2.6 QuoteSelectionStrategy

Ranks collected quotes when the window closes.

```java
/**
 * Ranks and selects quotes from the collected set when the quote window closes.
 *
 * <p>Thread safety: single-threaded access within the RFQ consumer thread.</p>
 */
public interface QuoteSelectionStrategy {

    /**
     * Ranks the given quotes and returns them in priority order (best first).
     *
     * <p>The input list contains only quotes with status {@code ACTIVE_TRADEABLE}.
     * The returned list determines the presentation order to the requester.
     * The first element is the best quote. The returned list may be shorter
     * than the input if the strategy filters out some quotes.</p>
     *
     * @param quotes the collected quotes to rank; not empty
     * @param side   the RFQ side (BUY or SELL); determines price ranking direction
     * @return ranked quotes in priority order (best first); never null or empty
     */
    java.util.List<Quote> rank(java.util.List<Quote> quotes, Side side);
}
```

**Implementations (all in `market-rfq`):**

| Class | Config value | Behavior |
|-------|-------------|----------|
| `BestPriceStrategy` | `BEST_PRICE` | Ranks by price only |
| `BestPriceAndSizeStrategy` | `BEST_PRICE_AND_SIZE` | Ranks by price, then by quoted quantity |
| `WeightedStrategy` | `WEIGHTED` | Configurable weighted ranking |

### 2.7 RfqDisclosure

*As built (T-0313, RQ-13). Replaces the never-wired `AnonymizationStrategy` interface and its
`RfqStage` enum, both removed.*

An enum: an RFQ's disclosure model, which decides which messages name the other side. It is set per
venue, instrument group and instrument (`market.rfq.anonymization.strategy`), and the RFQ engine
reads it per instrument through `DealerPolicy.disclosure(instrumentId)` (market-rfq).

| Value | `namesWhileQuoting()` | `namesOnTheFill()` |
|-------|:-:|:-:|
| `FULL_DISCLOSURE` | true | true |
| `POST_TRADE` | false | true |
| `ANONYMOUS` (the default) | false | false |

"While quoting" covers the invitation, the quotes shown and the status answers restating them. The
engine passes the other side's participant id on those events when the model names it, else 0
(`RfqEvent.counterpartyId()`, section 4.8). The session layer turns it into Parties (453).

### 2.8 CodCompletionNotifier

A narrow callback interface that decouples the `market-audit` module from session-layer internals. `AuditEventConsumer` calls this interface when all terminal events for a cancel-on-disconnect session have been stored in the QFJ `MessageStore`, signalling that the reconnect gate may be cleared.

Defined in `market-api` so that `market-audit` can invoke it without acquiring a compile-time dependency on `market-session` or `PendingCancelAllRegistry`. The concrete implementation (a lambda or anonymous class wrapping `PendingCancelAllRegistry.decrementAndClearIfZero()`) is supplied by `market-app` at wiring time.

```java
/**
 * Callback invoked by {@code AuditEventConsumer} when all terminal events
 * for a CoD-cancelled session have been stored in the QFJ MessageStore.
 *
 * <p>The implementation is wired by {@code market-app}. In production it
 * decrements the pending count in {@code PendingCancelAllRegistry} and
 * removes the entry when the count reaches zero, releasing the Logon gate
 * for the reconnecting participant.</p>
 *
 * <p>Thread safety: called from the audit consumer thread. Implementations
 * must be thread-safe because the session layer reads the registry from the
 * QFJ acceptor thread.</p>
 */
public interface CodCompletionNotifier {

    /**
     * Called when the audit consumer has confirmed that all terminal events
     * for the given FIX session identity have been persisted.
     *
     * @param senderCompId the FIX SenderCompID of the disconnected session
     * @param targetCompId the FIX TargetCompID of the disconnected session
     */
    void onCodComplete(String senderCompId, String targetCompId);
}
```

**Design notes:**

- The interface is narrow by design. `market-audit` only needs to signal completion; it has no need to inspect the registry state or call any other session-layer operation.
- In `market-app`, `TopologyAConfiguration` wires the lambda `(s, t) -> pendingCancelAllRegistry.decrementAndClearIfZero(s, t)`.
- A no-op implementation (`(s, t) -> {}`) is supplied when CoD is globally disabled.
- The interface is consumed by `market-audit` (`AuditEventConsumer`) and produced/implemented by `market-app`.

### 2.9 AuctionStrategy

Pluggable auction uncrossing algorithm. Defined in `market-api` so that `market-matching` can reference it without coupling to a specific implementation. `market-app` selects and injects the implementation at startup based on the `market.auction.strategy` config key. Feature 016.

```java
/**
 * Pluggable auction uncrossing algorithm.
 *
 * <p>Called by {@code AuctionManager} when the instrument transitions to an
 * uncrossing phase (OPENING_AUCTION, CLOSING_AUCTION, INTRADAY_AUCTION).
 * The strategy computes the single execution price that maximises volume
 * and produces the resulting fill set.</p>
 *
 * <p>Thread safety: implementations are stateless and may be shared across
 * instruments. All mutable state for a specific auction is returned in the
 * {@code AuctionResult}.</p>
 */
public interface AuctionStrategy {

    /**
     * Computes the uncrossing price and fill set for the given order book state.
     *
     * <p>The strategy receives read-only access to the bid and ask sides via
     * their {@code SortedLongKeyMap} structures. It must not modify either side.
     * The matching layer applies the returned fills via synthetic commands after
     * this method returns.</p>
     *
     * <p>Allocation note: implementations are permitted to allocate an
     * {@code AuctionResult} per call. Auctions are infrequent and not on the
     * per-order hot path — the allocation-free constraint (N-03) does not apply.</p>
     *
     * @param bids            read-only view of the bid side; key = Long.MAX_VALUE - price
     * @param asks            read-only view of the ask side; key = price
     * @param referencePrice  last-trade or last-auction price used for tie-breaking; 0 if unavailable
     * @return the auction result; {@link AuctionResult#hasCrossing()} is false when the book
     *         has no crossing (no fills produced)
     */
    AuctionResult uncross(
            SortedLongKeyMap<java.util.ArrayDeque<?>> bids,
            SortedLongKeyMap<java.util.ArrayDeque<?>> asks,
            long referencePrice);

    /** T-0290 (ADR 046): as above, knowing the instrument's tick (1 or more) so that a
     *  derived price (the midpoint) is on it. The default ignores the tick. */
    default AuctionResult uncross(
            SortedLongKeyMap<java.util.ArrayDeque<?>> bids,
            SortedLongKeyMap<java.util.ArrayDeque<?>> asks,
            long referencePrice,
            long tick) {
        return uncross(bids, asks, referencePrice);
    }
}
```

**Implementations (all in `market-matching`):**

| Class | Config value | Behavior |
|-------|-------------|----------|
| `MaxVolumeAuctionStrategy` | `MAX_VOLUME` | Max-volume price selection with minimum-surplus / reference-price / high-price tie-breaking (Rule AU-2) |
| `MaxVolumeMidpointAuctionStrategy` | `MAX_VOLUME_MIDPOINT` | Max-volume with midpoint tie-breaking (Rule AU-3) |

**Design note on `SortedLongKeyMap` parameter type:** The `uncross()` method receives the raw `SortedLongKeyMap` structures so that the strategy can traverse price levels and queues without any wrapper allocation. The raw element type `ArrayDeque<?>` is used here because `OrderEntry` is a `market-matching`-internal class; the strategy iterates the map via `forEach` and reads price (the key) and queue size from the `ArrayDeque`. If the strategy needs per-order data (e.g. for FIFO fill ordering), it operates on the concrete `ArrayDeque<OrderEntry>` cast inside `market-matching` implementations. This design avoids a circular dependency while keeping the interface in `market-api`.

### 2.10 AdminCommandHandler

Server-side handler for admin commands received via `AdminTransport`. Each target process (`market-session`, `market-matching`, `market-sequencer`, `market-marketdata`) provides its own implementation. Feature 021.

Defined in `market-api` so that any target-process module can implement it without a compile-time dependency on `market-admin` or `market-transport`. The `AdminTransport` (in `market-transport`) invokes the handler on its dedicated listener thread.

```java
/**
 * Server-side handler for admin commands received via AdminTransport.
 *
 * <p>Each target process provides one implementation that handles the subset
 * of {@link AdminCommandType} values relevant to that process. Commands not
 * recognised by an implementation return
 * {@code AdminResponse} with {@code status = NOT_FOUND}.</p>
 *
 * <p>Thread safety: the handler is called from a single {@code AdminCommandListener}
 * thread per target process. Implementations must be thread-safe relative to the
 * process's own main thread (e.g. using {@code volatile} reads or hand-off queues
 * for state-changing commands).</p>
 *
 * <p>Lease check: for state-changing commands (types that modify book or session state),
 * implementations must check whether the current process holds the active lease before
 * applying the command. If not, return {@link AdminResponseStatus#NOT_LEADER}.</p>
 */
public interface AdminCommandHandler {

    /**
     * Handles the given admin command and returns a synchronous response.
     *
     * @param command the inbound admin command; never null
     * @return the response to be returned to the admin process; never null
     */
    AdminResponse handle(AdminCommand command);
}
```

**Implementations:**

| Module | Class | Commands Handled |
|--------|-------|-----------------|
| `market-session` | `SessionAdminCommandHandler` | `SUSPEND_PARTICIPANT`, `UNSUSPEND_PARTICIPANT`, `QUERY_*` session-layer types, `BLOCK_TARGET`, `UNBLOCK_TARGET` |
| `market-matching` | `AdminCommandProcessor` | State-transition commands, kill-switch commands |
| `market-sequencer` | `SequencerAdminCommandHandler` | Sequencer-level queries and health checks |

### 2.11 MarketStateStore

Read-only view of per-instrument `TradingState` exported from the matching layer for consumption by the session layer. In multi-process topologies (Topology B/C), `InstrumentProcessor` writes the state to a VarHandle-based shared-memory region on each phase transition; the session process reads through this interface on the pre-trade validation path. Feature 016.

```java
/**
 * Read-only view of per-instrument trading state for session-layer consumers.
 *
 * <p>In Topology A (single process), the implementation delegates directly to
 * {@code SessionTradingStateCache} (a {@code ConcurrentHashMap}-based store
 * updated by {@code TradingScheduler} and operator commands).</p>
 *
 * <p>In Topology B/C, the implementation reads from a VarHandle-mapped
 * shared-memory region written by the matching layer's {@code InstrumentProcessor}
 * on each {@code PhaseChange} event.</p>
 *
 * <p>Thread safety: all implementations must be safe for concurrent reads
 * from multiple session threads.</p>
 */
public interface MarketStateStore {

    /**
     * Returns the current trading state for the given instrument.
     *
     * <p>Returns {@link TradingState#CONTINUOUS} if the instrument is not
     * found (safe default for development deployments where the trading
     * schedule is not configured).</p>
     *
     * @param instrumentId the integer instrument identifier
     * @return the current trading state; never null
     */
    TradingState getState(int instrumentId);
}
```

**Implementations:**

| Module | Class | Topology |
|--------|-------|----------|
| `market-session` | `SessionTradingStateCache` | A (wraps `ConcurrentHashMap<Integer, TradingState>`) |
| `market-session` | `SharedMemoryMarketStateStore` | B/C (reads VarHandle-mapped region written by `InstrumentProcessor`) |

---

## 3. Domain Enumerations

All enums use PascalCase class names and `UPPER_SNAKE_CASE` values. Each enum value carries its SBE wire value and, where applicable, its FIX protocol mapping.

### 3.1 Side

```java
public enum Side {
    BUY(0),   // FIX tag 54 = 1
    SELL(1);  // FIX tag 54 = 2

    private final int wireValue;

    Side(int wireValue) { this.wireValue = wireValue; }

    public int wireValue() { return wireValue; }
}
```

### 3.2 RfqSide

Extended side enum for RFQ, which supports two-sided quotes.

```java
public enum RfqSide {
    BUY(0),      // FIX tag 54 = 1
    SELL(1),     // FIX tag 54 = 2
    TWO_WAY(2); // Two-sided indicative RFQ

    private final int wireValue;

    RfqSide(int wireValue) { this.wireValue = wireValue; }

    public int wireValue() { return wireValue; }
}
```

### 3.3 OrderType

```java
public enum OrderType {
    LIMIT(0),       // FIX OrdType = 2
    MARKET(1),      // FIX OrdType = 1
    IOC(2),         // FIX OrdType = 2 with TimeInForce = IOC
    FOK(3),         // FIX OrdType = 2 with TimeInForce = FOK
    STOP(4),        // FIX OrdType = 3
    STOP_LIMIT(5);  // FIX OrdType = 4

    private final int wireValue;

    OrderType(int wireValue) { this.wireValue = wireValue; }

    public int wireValue() { return wireValue; }
}
```

### 3.4 TimeInForce

```java
public enum TimeInForce {
    DAY(0),  // FIX tag 59 = 0
    GTC(1),  // FIX tag 59 = 1
    IOC(3),  // FIX tag 59 = 3
    FOK(4),  // FIX tag 59 = 4
    GTD(6);  // FIX tag 59 = 6

    private final int wireValue;

    TimeInForce(int wireValue) { this.wireValue = wireValue; }

    public int wireValue() { return wireValue; }
}
```

### 3.5 ExecType

```java
public enum ExecType {
    NEW(0),           // FIX 4.4: '0'
    PARTIAL_FILL(1),  // FIX 4.4: 'F' (Trade); SBE distinguishes via leavesQty > 0
    FILL(2),          // FIX 4.4: 'F' (Trade); SBE distinguishes via leavesQty = 0
    CANCELLED(3),     // FIX 4.4: '4' -- note: SBE wire value is 3, not 4
    REJECTED(4),      // FIX 4.4: '8' -- note: SBE wire value is 4, not 8
    REPLACE(5),       // FIX 4.4: '5'
    EXPIRED(6);       // FIX 4.4: 'C'

    private final int wireValue;

    ExecType(int wireValue) { this.wireValue = wireValue; }

    public int wireValue() { return wireValue; }
}
```

**Note on SBE-to-FIX mapping:** The SBE wire values (0-6) are sequential for encoding efficiency. The FIX 4.4 wire values use different codes ('0', 'F', '4', '5', '8', 'C'). The `ExecutionReportBuilder` in `market-session` performs the translation. `PARTIAL_FILL` and `FILL` both map to FIX `ExecType=F` (Trade); the distinction is made by checking `leavesQty`.

### 3.6 CommandType

Discriminator for `MatchingCommand` subtypes. The SBE schema field at byte offset 0 is named `commandType`; the SBE message envelope uses `templateId` as the schema-level message discriminator, but within the message payload the byte-0 discriminator field is `commandType`. This design uses `commandType` as the authoritative field name throughout.

```java
public enum CommandType {
    NEW_ORDER(1),
    CANCEL(2),
    CANCEL_REPLACE(3),
    CANCEL_ALL(4),
    STATE_TRANSITION(5),      // Feature 016: instrument state transitions (PRE_OPEN, OPENING_AUCTION, etc.)
    KILL_SWITCH_SESSION(6),   // Feature 020: cancel all orders and block entry for a session
    KILL_SWITCH_FIRM(7),      // Feature 020: cancel all orders and block entry for a firm
    KILL_SWITCH_ACCOUNT(8);   // Feature 020: cancel all orders and block entry for an account

    private final int wireValue;

    CommandType(int wireValue) { this.wireValue = wireValue; }

    public int wireValue() { return wireValue; }
}
```

**Command type usage summary:**

| Value | Name | Source | Target | Notes |
|-------|------|--------|--------|-------|
| 1 | NEW_ORDER | Session layer | Matching layer | New order submission |
| 2 | CANCEL | Session layer | Matching layer | Cancel a resting order |
| 3 | CANCEL_REPLACE | Session layer | Matching layer | Modify price or quantity |
| 4 | CANCEL_ALL | Session layer | Matching layer | Cancel all orders for a session (cancel-on-disconnect) |
| 5 | STATE_TRANSITION | Admin/TradingScheduler | Matching layer | Instrument state transition; `instrumentId=-1` for system-wide |
| 6 | KILL_SWITCH_SESSION | Admin layer (via sequencer) | Matching layer | Bulk cancel + block for a session |
| 7 | KILL_SWITCH_FIRM | Admin layer (via sequencer) | Matching layer | Bulk cancel + block for a firm |
| 8 | KILL_SWITCH_ACCOUNT | Admin layer (via sequencer) | Matching layer | Bulk cancel + block for an account |
| 9 | CLOSE_DAY | `EndOfDayRun` through `VenueCommandSender` (gateway 1 on a matching cluster) | Every shard | T-0523 (ADR 061), replaces `EOD_CUT`: `price` the business date `yyyymmdd`, `quantity` 1 for a start, `orderId` the venue command id (`VenueCommandIds`). A shard closes every date up to it that it has not closed, cancelling its Day orders once, and answers one `DAY_CLOSED` whatever it did |
| 13 | BREACH_LEVEL | The breach-level decider (the deciding replica on a matching cluster, T-0588; the session process elsewhere) | Every instrument of every shard | T-0587 (ADR 059): the whole breach state of one firm's limit, in reused fields (`firmId`; `side` the `BreachLimit`; `quantity` the bit set; `orderType` the `BreachAction`; `minQuantity` the list's digest; `stopPrice` the gap in ns; `price` the operator limit; T-0588: `orderId` the last release applied). Cancels the firm's orders when the action `isCancelling()`; acknowledged by `BREACH_LEVEL_ACK` (the release in `executionTimestampNs`) |
| 14 | BREACH_RELEASE | A gateway on a matching cluster (T-0588, ADR 060) | Shard 0 | An operator's release of a firm's limit (`firmId`, `side` the `BreachLimit`). No instrument applies it; the clustered service echoes it as `BREACH_RELEASE_ACK` (10), which the deciding replica reads |

### 3.7 EventType

Discriminator for `MatchingEvent` subtypes. The byte-0 field in the `MatchingEvent` SBE payload is named `eventType` (analogous to `commandType` on the command side). The SBE message envelope uses a separate `templateId` value at the schema level; `eventType` is the payload-level discriminator used by this design.

```java
public enum EventType {
    EXEC_REPORT(1),
    BOOK_CHANGED(2),
    PRICE_REFERENCE(3),
    PHASE_CHANGE(4),      // Feature 016: instrument/market phase transition notification
    KILL_SWITCH_ACK(5);   // Feature 020: acknowledgement from matching layer after kill switch processing

    private final int wireValue;

    EventType(int wireValue) { this.wireValue = wireValue; }

    public int wireValue() { return wireValue; }
}
```

**Event type usage summary:**

| Value | Name | Direction | Notes |
|-------|------|-----------|-------|
| 1 | EXEC_REPORT | Matching → Session (per-session SPSC) | Order lifecycle event (New, Fill, Cancelled, etc.) |
| 2 | BOOK_CHANGED | Matching → Market Data (off-critical-path queue) | Depth snapshot after each book-changing operation |
| 3 | PRICE_REFERENCE | Matching → event log | Instrument reference price (T-0190) |
| 4 | BUST_CORRECTION | Matching → Session / event log | Trade bust or correction |
| 5 | PHASE_CHANGE | Matching → Session + event log | Instrument phase transition (Feature 016); updates `SessionTradingStateCache` |
| 6 | KILL_SWITCH_ACK | Matching → event log | Kill switch / release completed on every instrument (Feature 020, T-0190) |
| 7 | DAY_CLOSED | Matching → event log and session layer; on a cluster the shard's output, session 0 | T-0523 (ADR 061), replaces `EOD_CUT`: a shard's answer to a `CLOSE_DAY` |
| 11 | STATE_ACK | On a matching cluster, the shard's output, session 0 | T-0523 (ADR 061): the echo of a venue-wide `STATE_TRANSITION`; gateways pass over it |

**Venue-state event encodings (T-0190).** `PHASE_CHANGE`, `PRICE_REFERENCE` and `KILL_SWITCH_ACK` reuse
the `MatchingEvent` fields as below. `PRICE_REFERENCE` and `KILL_SWITCH_ACK` are written to the event
log only; `PHASE_CHANGE` is also delivered to the session layer, which keeps `SessionTradingStateCache`
in step with it. Every consumer that reads order events from the log (session catch-up, audit) skips
all three via `EventType.isExecutionReport`. The market event feed projects them into the `instrument-status` and
`kill-switch` tables (ADR-037).

| Event | `orderId` | `execType` | `fillPrice` | Other |
|-------|-----------|------------|-------------|-------|
| `PHASE_CHANGE` | instrumentId | `TradingState` wire value | `AuctionSubPhase` wire value | `fillQuantity` = phase deadline; `leavesQuantity` = admin transition token (0 if none) |
| `PRICE_REFERENCE` | instrumentId | source: 1 = with a phase change (last trade price), 2 = auction uncross (execution price) | the price | emitted only when the price is > 0 |
| `KILL_SWITCH_ACK` | target id (session / firm / account) | `KillSwitchScope` wire value (1 session, 2 firm, 3 account) | 1 = blocked, 0 = released | `leavesQuantity` = the command's sequence number |
| `BREACH_LEVEL_ACK` (9, T-0587) | firm id | `BreachLimit` wire value (1 open exposure, 2 resting orders) | `BreachAction` wire value | `fillQuantity` = bit set; `cumulativeQuantity` = gap in ns; `receiptTimestampNs` = operator limit; `fillId` = list digest; `leavesQuantity` = the command's sequence number; `executionTimestampNs` = the last release its decider applied (T-0588); `eventSeqNo` = 0 |
| `BREACH_RELEASE_ACK` (10, T-0588) | firm id | `BreachLimit` wire value | — | `leavesQuantity` = the command's number; on a matching cluster only; its record number names the release |
| `DAY_CLOSED` (7, T-0523) | the shard's first close date (0 if none) | the outcome, `DayClose` (0 already, 1 closed, 2 started, 3 already at a starting point) | the command's date | `cumulativeQuantity` = closed date before; `fillQuantity` = closed date after; `fillId` = venue command id; `receiptTimestampNs` = the shard's starting point (0 if none); `instrumentId` = the shard's id (0 off a cluster); `leavesQuantity` and `eventSeqNo` = the command's sequence number |
| `STATE_ACK` (11, T-0523) | — | the target `TradingState` wire value | the command's `minQuantity` (the marker) | `fillQuantity` = the command's `displayQuantity` (sub-phase plus one); `fillId` = venue command id; `leavesQuantity` = the command's sequence number; `eventSeqNo` = 0 |

**On a matching cluster (T-0587, ADR 059)** a member has no event log: the clustered service writes each
`KILL_SWITCH_ACK` and `BREACH_LEVEL_ACK` to the shard's output with session 0 (`ControlAck` in
`market-matching`), and every gateway and replica keeps the blocks from them.

**T-0587 types.** `BreachAction` (`NONE` 0, `ALERT` 1, `THROTTLE` 2, `REJECT_NEW` 3, `CANCEL_ALL` 4, `HALT` 5;
a higher wire value is stronger; `isCancelling`, `refusesNew`) and `BreachLimit` (`FIRM_OPEN_EXPOSURE` 1,
`FIRM_RESTING_ORDERS` 2). `RejectCause.BREACH_LEVEL` is a breach level's refusal (`OrdRejReason` 99 in the
FIX preset). `AdminCommandType.BREACH_RELEASE` (72) is an operator's release, `firmId` and the limit in
`parameter`, not sequenced.

**T-0523 types (ADR 061).** `VenueCommandIds`: a venue command id, `[0:1][producer:12][count:51]`, carried in the
`orderId` of `CLOSE_DAY`, the kill switches, `KILL_SWITCH_RELEASE` and a venue-wide `STATE_TRANSITION`
(instrument -1); 0 is none, never passed over. `DayClose`: the outcomes of a `CLOSE_DAY` and the reading of
a `DAY_CLOSED` record (dates `yyyymmdd` as a number, 0 for none); `endsDay` is true for closed only, and
already at a starting point counts as already. `KILL_SWITCH_ACK` carries the venue command id in `fillId`.

A `PHASE_CHANGE` is emitted for every transition — scheduled, admin (halt / resume / resume-auction /
suspend / unsuspend / intraday-auction trigger, sequenced as `STATE_TRANSITION`) and automatic; an
auction uncross emits `PHASE_CHANGE(…, UNCROSSING)` before its fills, then the next phase.
`PRICE_REFERENCE` follows each phase change once the instrument has traded, and each uncross that
executes.

**Start-up announcement (T-0206).** When the matching thread starts — after recovery, before its
first command — every instrument emits its current state as a `PHASE_CHANGE` (no token), followed by
a `PRICE_REFERENCE` if it has traded. So do instruments first seen later (before their first command
is applied) and, on promotion, a standby's instruments (a standby emits nothing while it does not
hold the lease). Each processor announces once. The event log thus describes every instrument from
venue start, and the session trading-state cache takes the recovered state after a restart instead
of its YAML-seeded default. The session cache fires its transition listeners (the `35=f`
broadcast) only when a `PHASE_CHANGE` changes the state or sub-phase, so the announcement does not
re-broadcast unchanged states. `KILL_SWITCH_ACK` is emitted once per `KILL_SWITCH_*` / `KILL_SWITCH_RELEASE` command,
after it has been applied on every instrument.

**Fill identity (T-0209).** `MatchingEvent.fillId()` is venue-unique and restart-stable:
`(commandSeqNo << 20) | n` (see Feature 022 tech design §3.3). It is carried on every transport (SBE
`MatchingEvent` field 12, text codec `fillId`) and as the trailing `long` of each event-log entry,
for fills, busts (ExecType 7) and corrections (ExecType 8); 0 for other events and for auction fills.

**Admin transition token.** An admin `STATE_TRANSITION` carries a token in `stopPrice`, echoed in
`leavesQuantity` of the `PHASE_CHANGE`s it emits. The admin handler writes the target state to the
session cache so the next order is gated at once, but a still-queued older `PHASE_CHANGE` would then
overwrite it. So the handler instead waits (bounded, 2 s) until the session poller has applied the
tagged `PHASE_CHANGE`, and with it every earlier one. It writes the cache directly only if the JVM
has no `PHASE_CHANGE` feed or the wait times out.

### 3.8 RfqCommandType

```java
public enum RfqCommandType {
    QUOTE_REQUEST(1),      // FIX 35=R
    QUOTE(2),              // FIX 35=S
    QUOTE_CANCEL(3),       // FIX 35=Z
    QUOTE_RESPONSE(4),     // FIX 35=AJ
    TIMER_EXPIRY(5);       // Synthetic, no FIX origin

    private final int wireValue;

    RfqCommandType(int wireValue) { this.wireValue = wireValue; }

    public int wireValue() { return wireValue; }
}
```

### 3.9 RfqEventType

```java
public enum RfqEventType {
    QUOTE_REQUEST_BROADCAST(1),
    QUOTE_STATUS_UPDATE(2),
    QUOTE_PRESENTED(3),
    TRADE_EXECUTED(4),
    RFQ_CANCELLED(5),
    QUOTE_EXPIRED(6);

    private final int wireValue;

    RfqEventType(int wireValue) { this.wireValue = wireValue; }

    public int wireValue() { return wireValue; }
}
```

### 3.10 RfqStage (removed)

Removed by T-0313 with `AnonymizationStrategy`. The disclosure model is `RfqDisclosure` (section 2.7).

### 3.11 RfqSessionState

```java
public enum RfqSessionState {
    OPEN,
    QUOTES_PRESENTED,
    NEGOTIATING,
    EXECUTED,
    EXPIRED,
    CANCELLED
}
```

### 3.12 TimerType

Discriminator for synthetic timer commands in the RFQ engine.

```java
public enum TimerType {
    WINDOW_EXPIRED(1),
    QUOTE_EXPIRED(2);

    private final int wireValue;

    TimerType(int wireValue) { this.wireValue = wireValue; }

    public int wireValue() { return wireValue; }
}
```

### 3.13 TradingMode

Per-instrument configuration controlling which execution paths accept orders.

```java
public enum TradingMode {
    ORDER,
    RFQ,
    BOTH
}
```

### 3.14 TradingState

Per-instrument lifecycle state maintained by `InstrumentStateStore` in the matching layer and cached in `SessionTradingStateCache` in the session layer. Governs which order types are accepted and whether matching occurs. Feature 016. See domain-model.md §TradingState.

```java
public enum TradingState {
    CLOSED,
    PRE_OPEN,
    OPENING_AUCTION,
    CONTINUOUS,
    INTRADAY_AUCTION,
    PRE_CLOSE,
    CLOSING_AUCTION,
    POST_CLOSE,
    HALTED,
    SUSPENDED
}
```

**Usage:** `InstrumentStateStore` (matching layer, single-threaded) and `SessionTradingStateCache` (session layer, `ConcurrentHashMap`) both use `TradingState` values. `PreTradeValidator` reads from `SessionTradingStateCache` at step 3 (instrument trading state check) and rejects orders when the state is `HALTED`, `SUSPENDED`, or `CLOSED`.

### 3.15 AuctionSubPhase

Discriminates phases within the `OPENING_AUCTION`, `INTRADAY_AUCTION`, and `CLOSING_AUCTION` states. Feature 016.

```java
public enum AuctionSubPhase {
    /** Order collection phase: the book is open for order submission. */
    COLLECTING,
    /** Uncrossing phase: the auction price is being computed and fills applied. */
    UNCROSSING,
    /** Not in an auction state; sub-phase is irrelevant. */
    NONE
}
```

### 3.16 PostCloseMode

Controls which orders are accepted and how they are priced in the `POST_CLOSE` trading state. Feature 016.

```java
public enum PostCloseMode {
    /**
     * Only orders at the official closing price are accepted;
     * all other orders are rejected with OrdRejReason=2.
     */
    TRADE_AT_LAST,
    /**
     * No new order entry is accepted in POST_CLOSE.
     * All orders are rejected with OrdRejReason=2.
     */
    NO_ENTRY
}
```

### 3.17 CircuitBreakerReference

Reference price source used by `CircuitBreakerMonitor` to evaluate the volatility band. Feature 016.

```java
public enum CircuitBreakerReference {
    /** Use the price of the most recent auction uncrossing as the reference. */
    LAST_AUCTION,
    /** Use the last CLOB trade price as the reference. */
    LAST_TRADE
}
```

### 3.18 AuctionStrategyType

Config-level discriminator selecting the `AuctionStrategy` implementation. Resolved by `market-app` at startup. Feature 016.

```java
public enum AuctionStrategyType {
    /** Max-volume price with minimum-surplus / reference-price / high-price tie-breaking (Rule AU-2). */
    MAX_VOLUME,
    /** Max-volume price with midpoint tie-breaking (Rule AU-3). */
    MAX_VOLUME_MIDPOINT
}
```

### 3.19 AdminCommandType

Discriminator for admin commands sent from the admin layer to target processes. Feature 021.

```java
public enum AdminCommandType {
    // Instrument state-transition commands (routed to matching layer via sequencer)
    HALT_INSTRUMENT(1),
    RESUME_INSTRUMENT(2),
    RESUME_INSTRUMENT_AUCTION(3),   // resume via opening auction
    SUSPEND_INSTRUMENT(4),
    UNSUSPEND_INSTRUMENT(5),
    TRIGGER_INTRADAY_AUCTION(6),

    // Kill-switch commands (routed to matching layer via sequencer)
    KILL_SWITCH_SESSION(7),
    KILL_SWITCH_FIRM(8),
    KILL_SWITCH_ACCOUNT(9),

    // Session-layer commands (routed directly to session process)
    SUSPEND_PARTICIPANT(10),
    UNSUSPEND_PARTICIPANT(11),

    // Read-only query commands (routed to target process directly)
    QUERY_INSTRUMENT_STATE(20),
    QUERY_INSTRUMENT_BOOK(21),
    QUERY_ALL_INSTRUMENTS(22),
    QUERY_ALL_SESSIONS(23),
    QUERY_SESSION_DETAIL(24),
    QUERY_PARTICIPANT(25),
    QUERY_SYSTEM_HEALTH(26);

    private final int wireValue;

    AdminCommandType(int wireValue) { this.wireValue = wireValue; }

    public int wireValue() { return wireValue; }
}
```

**Command type routing:**

| Range | Target | Notes |
|-------|--------|-------|
| 1–9 | Matching layer (via sequencer) | State-mutating commands; sequencer assigns sequence number |
| 10–11 | Session layer (direct) | Session-state commands; bypass sequencer |
| 20–26 | Per-target (read-only) | Diagnostic queries; bypass sequencer; return current state |

### 3.20 AdminResponseStatus

Status code returned in `AdminResponse`. Feature 021.

```java
public enum AdminResponseStatus {
    OK(0),
    ERROR(1),
    INVALID_STATE(2),
    NOT_FOUND(3),
    TIMEOUT(4),
    NOT_LEADER(5),
    UNAUTHORIZED(6),
    BAD_REQUEST(7),
    RATE_LIMITED(8),
    ACCEPTED(9),     // T-0588: queued for the process that applies it (HTTP 202)
    UNAVAILABLE(10); // T-0588: could not be queued (HTTP 503)

    private final int wireValue;

    AdminResponseStatus(int wireValue) { this.wireValue = wireValue; }

    public int wireValue() { return wireValue; }
}
```

---

## 4. Message Types

### 4.1 MatchingCommand

The minimal command sent from the session layer to the matching layer. Contains only matching-critical fields (~72 bytes SBE). All session-level context (clOrdId, account string, text) is retained in the session layer's `OrderContextStore`.

**Design choice: accessor interface, not a concrete class.** `MatchingCommand` is defined as an interface with accessor methods. This allows two implementations:
- In `market-transport`, a flyweight implementation backed by an Agrona `DirectBuffer` (zero-allocation SBE encoding/decoding).
- In `market-matching` (or tests), a mutable POJO implementation for in-process use and testing.

The `InProcessTransport` passes the POJO directly by reference. `SbeCodec` reads/writes the flyweight. Both satisfy the same `MatchingCommand` interface.

```java
/**
 * A command from the session layer to the matching layer.
 *
 * <p>Contains only matching-critical fields. All session-level data
 * (clOrdId, account string, text) stays in the session layer.</p>
 *
 * <p>Implementations may be flyweights backed by a buffer (valid only until
 * the buffer is reused) or standalone POJOs. Callers must not hold references
 * to flyweight instances across processing boundaries.</p>
 */
public interface MatchingCommand {

    /** 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll */
    int commandType();

    /** Upper 16 bits of orderId; identifies the session for CancelAll. */
    int sessionId();

    /** Integer instrument identifier mapped from symbol at startup. */
    int instrumentId();

    /**
     * Monotonic order identity. Upper 16 bits = sessionId, lower 48 bits =
     * per-session counter.
     */
    long orderId();

    /** 0=Buy, 1=Sell */
    int side();

    /** 0=Limit, 1=Market, 2=IOC, 3=FOK, 4=Stop, 5=StopLimit */
    int orderType();

    /**
     * Integer account ID mapped from FIX Account string by the session layer.
     * 0 = no account / SMP disabled.
     */
    int accountId();

    /**
     * Integer firm ID mapped from participant registry.
     * 0 = firm-level SMP not configured.
     */
    int firmId();

    /** Limit price; fixed-point × 10⁹; 0 for market orders. */
    long price();

    /** Stop trigger price; fixed-point × 10⁹; 0 if not applicable. */
    long stopPrice();

    /** Order quantity in shares/contracts. */
    long quantity();

    /** Iceberg display clip size; 0 = non-iceberg (regular order). */
    long displayQuantity();

    /** Minimum fill quantity per execution (FIX tag 110); 0 if not specified. */
    long minQuantity();
}
```

**Field inventory:**

| Field | Type | Bytes | Required for | Notes |
|-------|------|-------|-------------|-------|
| commandType | uint8 | 1 | All | Discriminator |
| sessionId | uint16 | 2 | CancelAll | Encoded in orderId upper bits for other commands |
| instrumentId | int32 | 4 | NewOrder, Cancel, CancelReplace | Routes to correct InstrumentProcessor |
| orderId | int64 | 8 | NewOrder, Cancel, CancelReplace | Unique order identity |
| side | uint8 | 1 | NewOrder, CancelReplace | |
| orderType | uint8 | 1 | NewOrder | |
| accountId | int32 | 4 | NewOrder | For SMP detection; 0 = no account |
| firmId | int32 | 4 | NewOrder | For firm-level SMP; 0 = not configured |
| price | int64 | 8 | NewOrder, CancelReplace | Fixed-point × 10⁹ |
| stopPrice | int64 | 8 | NewOrder (Stop/StopLimit) | Fixed-point × 10⁹ |
| quantity | int64 | 8 | NewOrder, CancelReplace | |
| displayQuantity | int64 | 8 | NewOrder (iceberg) | 0 = non-iceberg |
| minQuantity | int64 | 8 | NewOrder | 0 = not specified |
| padding | - | 7 | - | Alignment to 8-byte boundary |
| **Total** | | **72** | | |

Unused fields for a given command type are set to zero.

### 4.2 MatchingEvent

The event returned from the matching layer to the session layer. Contains fill/status fields.

```java
/**
 * An event from the matching layer to the session layer.
 *
 * <p>One event per order state change or fill. Fill price and fill quantity
 * are zero for non-fill events (New, Cancelled, Rejected, Replace).</p>
 *
 * <p>Same flyweight/POJO duality as {@code MatchingCommand}.</p>
 */
public interface MatchingEvent {

    /** 1=ExecReport, 2=BookChanged, 3=PriceReference, 4=PhaseChange, 5=KillSwitchAck */
    int eventType();

    /** Key into the session layer's OrderContext store. */
    long orderId();

    /** 0=New, 1=PartialFill, 2=Fill, 3=Cancelled, 4=Rejected, 5=Replace, 6=Expired */
    int execType();

    /** Fixed-point × 10⁹; 0 if no fill this event. */
    long fillPrice();

    /** Quantity of this fill; 0 if no fill. */
    long fillQuantity();

    /** Remaining open quantity after this event. */
    long leavesQuantity();

    /** Total filled quantity to date. */
    long cumulativeQuantity();

    /**
     * Chronicle Queue index at which this event was written to the matching event log.
     *
     * <p>Assigned by {@code EventLogWriter} immediately after the Chronicle Queue append.
     * Monotonically increasing per matching shard. The session layer uses this value to
     * discard duplicate events after an unplanned matching-layer failover (see Feature 009
     * Rule P-17). Set to {@code 0} in Topology A where no event log exists.</p>
     */
    long eventSeqNo();
}
```

**Field inventory (SBE layout, 52 bytes):**

| Field | Type | Bytes | Notes |
|-------|------|-------|-------|
| eventType | uint8 | 1 | Discriminator |
| orderId | int64 | 8 | |
| execType | uint8 | 1 | |
| fillPrice | int64 | 8 | 0 for non-fill events |
| fillQuantity | int64 | 8 | 0 for non-fill events |
| leavesQuantity | int64 | 8 | |
| cumulativeQuantity | int64 | 8 | |
| eventSeqNo | int64 | 8 | Chronicle Queue index; 0 in Topology A |
| padding | - | 2 | Alignment |
| **Total** | | **52** | |

### 4.3 BookChanged

An event sent from the matching layer to the market data layer (off-critical-path) after each book-changing operation. Carries up to `depth` price levels per side.

```java
/**
 * Book depth snapshot event for market data distribution.
 *
 * <p>Sent on the off-critical-path queue. Buffer is pooled per instrument
 * to avoid heap allocation on the matching thread. The consumer releases
 * the buffer back to the pool after reading.</p>
 *
 * <p>Thread safety: single-writer (matching thread), single-reader
 * (market data consumer thread).</p>
 */
public interface BookChanged {

    int instrumentId();

    int bidLevelCount();

    int askLevelCount();

    /** Best bid first (descending price). Index 0 = best bid. */
    long bidPrice(int level);

    /** Aggregate quantity at bid price level. */
    long bidQuantity(int level);

    /** Best ask first (ascending price). Index 0 = best ask. */
    long askPrice(int level);

    /** Aggregate quantity at ask price level. */
    long askQuantity(int level);
}
```

**Variable-size layout:** `8 + (bidCount + askCount) * 16` bytes. Maximum = `8 + depth * 32` bytes.

### 4.4 PriceReference

An event sent from the matching layer to each session's inbound queue whenever the best bid or best ask changes.

```java
/**
 * Best bid/ask price notification for session-layer price-band validation.
 *
 * <p>Emitted on the same trigger as BookChanged. Used by the session layer's
 * BestPriceCache for BEST_OPPOSITE pre-trade checks.</p>
 */
public interface PriceReference {

    int instrumentId();

    /** Fixed-point × 10⁹; 0 if no bid liquidity. */
    long bestBidPrice();

    /** Fixed-point × 10⁹; 0 if no ask liquidity. */
    long bestAskPrice();
}
```

**Fixed-size layout: 24 bytes.**

### 4.5 FillEvent

*As built (T-0307, ADR 049): the RFQ engine no longer produces `FillEvent`s. It offers each trade's
print to `RfqTradePrintSink` (`offer(instrumentId, tradeId, price, quantity, requesterBought,
timeNanos)`, `NONE` where market data does not run), which the market-data event pump hands to
`MatchingEventListener.onRfqTrade` (default no-op). Settlement uses `FillEvent` for each RFQ leg
(fill id the RFQ trade id, order id the RFQ id). `RfqEvent` gains `accountId()` and
`transactTimeMs()` (defaults 0) and the `EOD_CUT` event type (14); `RfqCommand` gains `accountId()`;
`RfqCommandType.EOD_CUT` (13). `TradePrintEvent` and `SnapshotEvent` (`fixmd.spi.events`) gain the
RFQ mark members (see market-marketdata.md).*

An event enqueued by the RFQ engine (via `RfqTradeReporter`) and by the matching layer to notify the market-data thread of a fill. Carries the fields needed to update the last-trade price and session-statistics field groups in `DepthCacheEntry`. Defined in `market-api` because both `market-matching` (CLOB fills) and `market-rfq` (RFQ fills) produce these events, and `market-marketdata` consumes them -- all three modules depend only on `market-api`.

```java
/**
 * A fill notification sent to the market-data thread.
 *
 * <p>Produced by two sources:</p>
 * <ul>
 *   <li><strong>CLOB fills:</strong> the matching layer's {@code InstrumentProcessor}
 *       enqueues a {@code FillEvent} for each execution on the shared
 *       {@code SpscArrayQueue<FillEvent>} after writing the {@code MatchingEvent}.</li>
 *   <li><strong>RFQ fills:</strong> {@code RfqTradeReporter} enqueues a {@code FillEvent}
 *       on the same queue when an RFQ trade executes.</li>
 * </ul>
 *
 * <p>Both producers write to the same {@code SpscArrayQueue<FillEvent>} wired by
 * {@code market-app}. The queue is optional: it is created only when the
 * {@code LAST_TRADE} or {@code SESSION_STATS} field group is enabled at startup.
 * When neither field group is enabled, {@code RfqTradeReporter} and
 * {@code InstrumentProcessor} skip the enqueue entirely.</p>
 *
 * <p>Thread safety: single-writer (matching or RFQ thread), single-reader
 * (market-data consumer thread). The queue itself is JCTools {@code SpscArrayQueue}
 * which enforces the SPSC contract. Because both matching and RFQ threads write
 * to the same queue, {@code market-app} must ensure at most one producer is
 * active at a time per queue, or use an {@code MpscArrayQueue} if both sources
 * are simultaneously active.</p>
 */
public interface FillEvent {

    /** Integer instrument identifier. */
    int instrumentId();

    /**
     * Execution price; fixed-point × 10⁹.
     *
     * <p>Used to update {@code DepthCacheEntry.lastPx} for the LAST_TRADE field group
     * and cumulative notional for the SESSION_STATS field group.</p>
     */
    long fillPrice();

    /** Fill quantity in shares/contracts. */
    long fillQuantity();

    /**
     * Fill source: 0=CLOB, 1=RFQ.
     *
     * <p>The market-data thread stores the source alongside the last-trade price
     * to support venue-segmented last-trade display (FIX {@code MDEntryType=2}
     * LastPrice with a {@code TrdType} qualifier).</p>
     */
    int source();
}
```

**Fill source constants** (used by the `source()` accessor):

| Value | Name | Producer |
|-------|------|----------|
| 0 | CLOB | `InstrumentProcessor` after each matching sweep |
| 1 | RFQ | `RfqTradeReporter` on `TRADE_EXECUTED` |

**Queue wiring (from `market-app`):**

In Topology A, `market-app` creates a single `SpscArrayQueue<FillEvent>` shared by all matching threads and the RFQ thread. Since multiple threads may write, the queue should be an `MpscArrayQueue` when both CLOB and RFQ fills are possible. `market-app` injects the appropriate queue type based on configuration (`market.rfq.enabled` and field-group config). The market-data consumer drains it via `BookChangeConsumer.drainFillEvents()`.

### 4.7 RfqCommand

Command from the session layer to the RFQ engine.

```java
/**
 * A command from the session layer to the RFQ engine.
 *
 * <p>Contains fields needed for quote-session management. Unused fields
 * for a given command type are set to zero.</p>
 */
public interface RfqCommand {

    /** 1=QuoteRequest, 2=Quote, 3=QuoteCancel, 4=QuoteResponse, 5=TimerExpiry */
    int commandType();

    /** Sender's sessionId; routes RfqEvents to correct session SPSC. */
    int sessionId();

    /** 0=Buy, 1=Sell, 2=TwoWay; 0 if not applicable. */
    int side();

    /** 1=WindowExpired, 2=QuoteExpired; 0 for non-timer commands. */
    int timerType();

    /**
     * FIX tag 537 QuoteType from a Quote (35=S) message.
     * 0=Indicative, 1=Tradeable, 2=RestrictedTradeable.
     * 0xFF (255) = not specified (absent from FIX message); {@code QuoteTypeEnforcer}
     * applies the configured default or rejects per Rule QT-1.
     * Set to 0 for all non-Quote command types.
     */
    int quoteType();

    /** Unique RFQ identity. */
    long rfqId();

    /** Quote identity; 0 if not applicable. */
    long quoteId();

    /** Integer instrument identity; 0 for timer commands. */
    int instrumentId();

    /** Dealer's bid price; fixed-point × 10⁹; 0 if not applicable. */
    long bidPrice();

    /** Dealer's ask price; fixed-point × 10⁹; 0 if not applicable. */
    long askPrice();

    /** Bid quantity; 0 if not applicable. */
    long bidQuantity();

    /** Ask quantity; 0 if not applicable. */
    long askQuantity();

    /** Requested or quoted or execution quantity. */
    long quantity();
}
```

**Fixed-size layout: 72 bytes.**

**Field inventory (SBE layout):**

| Field | Type | Bytes | Offset | Notes |
|-------|------|-------|--------|-------|
| commandType | uint8 | 1 | 0 | Discriminator |
| sessionId | uint16 | 2 | 1 | Sender session identity |
| side | uint8 | 1 | 3 | 0=Buy, 1=Sell, 2=TwoWay |
| timerType | uint8 | 1 | 4 | 1=WindowExpired, 2=QuoteExpired, 3=SelectionTimeout, 4=NegotiationTimeout; 0 otherwise |
| quoteType | uint8 | 1 | 5 | 0=Indicative, 1=Tradeable, 2=RestrictedTradeable, 255=NotSpecified; set only for commandType=2 (Quote) |
| *(padding)* | — | 2 | 6 | Alignment to 8-byte boundary |
| rfqId | int64 | 8 | 8 | Unique RFQ identity |
| quoteId | int64 | 8 | 16 | 0 if not applicable |
| instrumentId | int32 | 4 | 24 | 0 for timer commands |
| *(padding)* | — | 4 | 28 | Alignment |
| bidPrice | int64 | 8 | 32 | Fixed-point × 10⁹; 0 if not applicable |
| askPrice | int64 | 8 | 40 | Fixed-point × 10⁹; 0 if not applicable |
| bidQuantity | int64 | 8 | 48 | 0 if not applicable |
| askQuantity | int64 | 8 | 56 | 0 if not applicable |
| quantity | int64 | 8 | 64 | Requested, quoted, or execution quantity |
| **Total** | | **72** | | |

**Design notes:**

- `quoteType` occupies one byte of the three-byte padding block that previously occupied offsets 5–7; the remaining two bytes remain as alignment padding at offsets 6–7. The total schema size is unchanged at 72 bytes.
- The sentinel value 255 (`0xFF`) indicates that FIX tag 537 was absent from the inbound `Quote` (35=S) message. `QuoteTypeEnforcer.enforceQuoteType(command)` reads `quoteType()`, treats 255 as "not specified", and applies Rule QT-1: if `require-dealer-specification=true` the quote is rejected; otherwise the configured default is used.
- For all command types other than `commandType=2` (Quote), `quoteType` is set to 0. `QuoteTypeEnforcer` is only invoked on Quote commands.

### 4.8 RfqEvent

Event from the RFQ engine to the session layer.

```java
/**
 * An event from the RFQ engine to the session layer.
 *
 * <p>Routed to the target session's SPSC queue using {@code targetSessionId}.</p>
 */
public interface RfqEvent {

    /** 1=QuoteRequestBroadcast, 2=QuoteStatusUpdate, 3=QuotePresented,
     *  4=TradeExecuted, 5=RfqCancelled, 6=QuoteExpired */
    int eventType();

    /** Recipient sessionId; matches per-session SPSC routing key. */
    int targetSessionId();

    /** QuoteStatus for QuoteStatusUpdate; reason code for others; 0 otherwise. */
    int status();

    long rfqId();

    /** 0 if not applicable. */
    long quoteId();

    int instrumentId();

    /** 0=Buy, 1=Sell; 0 if not applicable. */
    int side();

    /** Fixed-point × 10⁹; set for QuotePresented and TradeExecuted. */
    long price();

    /** Set for QuoteRequestBroadcast, QuotePresented, TradeExecuted. */
    long quantity();
}
```

**Fixed-size layout: 48 bytes.**

*As built (T-0313): `RfqEvent` gains `counterpartyId()`, the other side's participant id (ADR 048)
when the RFQ's disclosure model names it, else 0. It is set on invitations, presented quotes, the
status answers restating them, and fills. SBE schema 13 carries it (market-transport.md).*

### 4.9 Quote (Value Object)

Used by `QuoteSelectionStrategy.rank()`. Represents a dealer's collected quote within an RFQ session.

```java
/**
 * A dealer's quote within an RFQ session, used for ranking and selection.
 *
 * <p>This is a value object passed to strategy interfaces. It is not
 * a wire message -- it exists only in the RFQ engine's in-memory state.</p>
 */
public interface Quote {

    long quoteId();

    int dealerSessionId();

    /** Fixed-point × 10⁹; 0 if one-sided ask quote. */
    long bidPrice();

    /** Fixed-point × 10⁹; 0 if one-sided bid quote. */
    long askPrice();

    long quantity();
}
```

---

### 4.10 AuctionResult (Value Object)

Returned by `AuctionStrategy.uncross()`. Contains the computed auction price and the ordered list of fills to apply. Defined in `market-api` because `AuctionStrategy` (also in `market-api`) returns it; consuming implementations in `market-matching` construct and read it. Feature 016.

```java
/**
 * The output of an {@link AuctionStrategy#uncross} computation.
 *
 * <p>When {@link #hasCrossing()} is {@code false} the auction produced no
 * fills; {@link #auctionPrice()} returns 0 and {@link #fills()} is empty.</p>
 *
 * <p>Allocation note: instances are allocated by the strategy on each auction
 * invocation. Auctions are infrequent and not on the per-order hot path —
 * the allocation-free constraint (N-03) does not apply.</p>
 */
public interface AuctionResult {

    /**
     * Returns {@code true} if the book crossed and at least one fill was produced.
     */
    boolean hasCrossing();

    /**
     * The single uniform execution price for this auction.
     * Fixed-point × 10⁹. Returns 0 when {@link #hasCrossing()} is false.
     */
    long auctionPrice();

    /**
     * Ordered list of fills produced by the auction, in FIFO (price-time) order.
     * Each element identifies the bid-side order and ask-side order to match,
     * and the quantity to fill.
     *
     * @return an unmodifiable ordered list; empty when {@link #hasCrossing()} is false
     */
    java.util.List<AuctionFill> fills();
}

/**
 * A single fill produced during auction uncrossing.
 *
 * <p>Carries only the order identities and fill quantity; price is the uniform
 * {@link AuctionResult#auctionPrice()} and is not repeated per fill.</p>
 */
public interface AuctionFill {

    /** Order ID of the resting bid-side order to fill. */
    long bidOrderId();

    /** Order ID of the resting ask-side order to fill. */
    long askOrderId();

    /** Quantity to fill against these two orders. */
    long fillQuantity();
}
```

**Usage:** `AuctionManager.runAuction()` (in `market-matching`) calls `AuctionStrategy.uncross()`, receives an `AuctionResult`, then iterates `fills()` and submits one synthetic `MatchingCommand` per `AuctionFill`.

---

## 5. Records and Value Objects

### 5.1 OrderContext

Session-layer record holding all non-matching fields needed to construct FIX execution reports. Keyed on `orderId` in the `OrderContextStore`.

```java
/**
 * Session-layer order context.
 *
 * <p>Holds all session-level fields that are NOT sent to the matching layer.
 * Used by ExecutionReportBuilder to construct FIX execution reports from
 * minimal MatchingEvent data.</p>
 *
 * <p>Mutable: fields like {@code pendingReplace}, {@code cumNotional}, and
 * {@code cumQty} are updated as events arrive. Accessed only from the
 * owning session thread -- no synchronization required.</p>
 */
public class OrderContext {

    private long orderId;
    private String clOrdId;
    private String origClOrdId;
    private String senderCompId;
    private String targetCompId;
    private String account;
    private String symbol;
    private int side;                // FIX Side value (1=Buy, 2=Sell)
    private int ordType;             // FIX OrdType value
    private int timeInForce;         // FIX TimeInForce value
    private boolean pendingReplace;
    private long cumQty;
    private long cumNotionalHi;      // For AvgPx computation: a 128-bit sum (WideSum, ADR 046)
    private long cumNotionalLo;
    private long leavesQty;

    // Accessors and mutators omitted for brevity.
    // This is a mutable POJO, not a Java record, because fields are
    // updated incrementally as events arrive.
}
```

**`pendingReplace` flag semantics:**
- Set to `true` when the session layer forwards a `CancelReplaceRequest` to the matching queue.
- A subsequent `CancelReplaceRequest` or `CancelRequest` arriving while `pendingReplace=true` is immediately rejected with `OrderCancelReject (CxlRejReason=3)` -- not forwarded.
- Cleared on any resolution event: `ExecType=Replace`, `ExecType=Fill`, `ExecType=Cancelled`, `ExecType=Rejected`.
- `ExecType=PartialFill` does not clear the flag.

### 5.2 AdminCommand

Wire-serializable record for operator admin commands sent from the admin layer to target market processes. Defined in `market-api` so that `market-session`, `market-matching`, and `market-sequencer` can implement `AdminCommandHandler` without depending on `market-admin` or `market-transport`. Feature 021.

```java
/**
 * An operator admin command, sent from the admin process to one target market process.
 *
 * <p>This is a POJO record (not a wire flyweight). {@code AdminTransport} in
 * {@code market-transport} is responsible for SBE encoding/decoding to/from the
 * 28-byte wire frame (SBE templateId=7). The session, matching, and sequencer
 * layers receive a decoded {@code AdminCommand} POJO from the transport's
 * {@code AdminCommandListener}.</p>
 */
public record AdminCommand(
    /** Discriminates the operation; see {@link AdminCommandType}. */
    AdminCommandType commandType,

    /**
     * FIX session to target for session-layer commands; upper 16 bits of an
     * orderId for kill-switch-session; 0 if not applicable.
     */
    int sessionId,

    /** Integer instrument identifier; 0 for commands not targeting a specific instrument. */
    int instrumentId,

    /** Integer firm identifier; 0 if not applicable (kill-switch-firm uses this field). */
    int firmId,

    /** Integer account identifier; 0 if not applicable (kill-switch-account uses this field). */
    int accountId,

    /**
     * General-purpose parameter; semantics depend on {@code commandType}.
     * Examples: participant suspension reason code; 0 if unused.
     */
    int parameter,

    /**
     * Monotonically increasing identifier assigned by the admin layer.
     * Returned verbatim in the {@link AdminResponse} for correlation.
     */
    long correlationId
) {}
```

**SBE wire layout (templateId=7, 28 bytes fixed):**

| Field | Type | Bytes | Offset | Notes |
|-------|------|-------|--------|-------|
| commandType | uint8 | 1 | 0 | `AdminCommandType.wireValue()` |
| *(padding)* | — | 1 | 1 | Alignment |
| sessionId | uint16 | 2 | 2 | |
| instrumentId | int32 | 4 | 4 | |
| firmId | int32 | 4 | 8 | |
| accountId | int32 | 4 | 12 | |
| parameter | int32 | 4 | 16 | |
| correlationId | int64 | 8 | 20 | |
| **Total** | | **28** | | |

**Note:** The SBE schema XML in `market-transport` is the authoritative layout definition. The `AdminCommand` record in `market-api` is a POJO decoded by the transport layer — it is not itself a wire buffer. The exact padding strategy is owned by the SBE schema; the field set above is canonical.

### 5.3 AdminResponse

Wire-serializable record returned by `AdminCommandHandler.handle()` implementations. Defined in `market-api` for the same reasons as `AdminCommand`. Feature 021.

```java
/**
 * The response from a target market process to an admin command.
 *
 * <p>Encoded by {@code AdminTransport} as a length-prefixed SBE frame
 * (templateId=8). The admin process receives a decoded {@code AdminResponse}
 * POJO from the transport's blocking {@code send()} call.</p>
 *
 * <p>The {@code payload} field carries optional text content (e.g. instrument
 * state summary for query responses). It is an empty string for state-changing
 * commands. Encoded as a variable-length SBE varString.</p>
 */
public record AdminResponse(
    /** Matches the {@link AdminCommand#correlationId()} of the originating command. */
    long correlationId,

    /** Outcome of the command; see {@link AdminResponseStatus}. */
    AdminResponseStatus status,

    /**
     * For state-mutating commands routed through the sequencer, the sequence
     * number assigned to the command by the sequencer. 0 for read-only queries
     * and for commands that bypass the sequencer.
     */
    long sequenceNumber,

    /**
     * Optional text payload for query responses (e.g. JSON snapshot).
     * Empty string for state-changing commands.
     */
    String payload
) {}
```

**SBE wire layout (templateId=8, 19-byte fixed header + variable payload):**

| Field | Type | Bytes | Notes |
|-------|------|-------|-------|
| correlationId | int64 | 8 | |
| status | uint8 | 1 | `AdminResponseStatus.wireValue()` |
| sequenceNumber | int64 | 8 | 0 for query responses and non-sequenced commands |
| payloadLength | uint16 | 2 | Byte length of the following payload |
| payload | varString | variable | UTF-8 text; 0 bytes for state-changing commands |

---

## 6. Utility Types

### 6.1 SortedLongKeyMap\<V\>

Allocation-free sorted map for price-level indexing. Lives in `market-api` because it is used by both `market-matching` (order book) and potentially `market-marketdata` (depth cache).

```java
/**
 * Allocation-free sorted map from {@code long} keys to values.
 *
 * <p>Backed by pre-allocated parallel arrays ({@code long[]} keys,
 * {@code V[]} values) with binary-search insert and
 * {@code System.arraycopy} shift.</p>
 *
 * <p>Performance characteristics:</p>
 * <ul>
 *   <li>O(log N) lookup by key</li>
 *   <li>O(N) insert and remove (array shift)</li>
 *   <li>O(1) best-key access ({@code firstKey()}/{@code lastKey()})</li>
 *   <li>Cache-line-friendly sequential iteration for depth traversal</li>
 * </ul>
 *
 * <p>O(N) insert/remove is acceptable for the expected number of active
 * price levels (N < ~500). No heap allocation after construction.</p>
 *
 * <p>Thread safety: NOT thread-safe. Single-threaded access guaranteed
 * by the owning InstrumentProcessor.</p>
 */
public class SortedLongKeyMap<V> {

    public SortedLongKeyMap(int capacity);

    /** Returns the value for the given key, or null if not present. */
    public V get(long key);

    /** Inserts or replaces; returns the previous value, or null. */
    public V put(long key, V value);

    /** Removes and returns the value for the given key, or null. */
    public V remove(long key);

    /** Returns the smallest key, or throws if empty. */
    public long firstKey();

    /** Returns the largest key, or throws if empty. */
    public long lastKey();

    /** Returns the current number of entries. */
    public int size();

    /** Returns true if the map contains no entries. */
    public boolean isEmpty();

    /** Iterates entries in key order. Allocation-free if the consumer
     *  does not capture the entry. */
    public void forEach(LongObjConsumer<V> consumer);
}

@FunctionalInterface
public interface LongObjConsumer<V> {
    void accept(long key, V value);
}
```

---

### 6.2 PriceScale and WideSum (ADR 046, T-0290)

`PriceScale` is the venue's one price scale: every price is an `int64` count of 10⁻⁹ (`DECIMALS = 9`, `UNIT = 1_000_000_000L`), so 1/256 is 3,906,250 and every binary tick down to 1/512 is exact. No other class defines a scale; `OeDecimals.PRICE_DECIMALS` and `Notional` read it.

| Method | Purpose |
|--------|---------|
| `format(long)` / `appendTo(StringBuilder, long)` | The price as a decimal without trailing zeros (`99.515625`, `100`), as it appears on FIX, in settings, admin REST and the venue's records; `appendTo` does not allocate |
| `mantissa(long)`, `exponent(long)` | The digits and decimals for an allocation-free FIX encoder |
| `parse(String)`, `parseNullable(String)` | A decimal to a price, exactly; refuses more than 9 decimals or a value too large |
| `toBigDecimal(long)` | Exact `BigDecimal`, for a JDBC `DECIMAL(19, 9)` column |

`WideSum` is allocation-free arithmetic on a signed 128-bit value held as two `long`s: an order's cumulative `quantity × price`, which outgrows a `long` at 10⁹ once the quantity passes about 9 × 10⁷ at a price of 100. `divideRoundHalfUp` gives AvgPx, the quotient rounded half up to the price scale.

## 7. Type Relationships and Module Consumption

### What each consumer module needs from market-api

| Consumer Module | Types Used |
|----------------|------------|
| `market-session` | `Transport<MatchingCommand, MatchingEvent>`, `Transport<RfqCommand, RfqEvent>`, `MatchingCommand`, `MatchingEvent`, `PriceReference`, `RfqCommand`, `RfqEvent`, `OrderContext`, `AdminCommandHandler`, `MarketStateStore`, `Side`, `OrderType`, `TimeInForce`, `ExecType`, `CommandType`, `EventType`, `RfqCommandType`, `RfqEventType`, `TradingMode`, `TradingState`, `AdminCommand`, `AdminResponse`, `AdminResponseStatus` |
| `market-matching` | `MatchingEngine`, `MatchingCommand`, `MatchingEvent`, `BookChanged`, `PriceReference`, `FillEvent`, `LeaseManager`, `AuctionStrategy`, `AuctionResult`, `AuctionFill`, `AdminCommandHandler`, `MarketStateStore`, `Side`, `OrderType`, `ExecType`, `CommandType`, `EventType`, `TradingState`, `AuctionSubPhase`, `PostCloseMode`, `CircuitBreakerReference`, `AuctionStrategyType`, `AdminCommand`, `AdminResponse`, `AdminResponseStatus`, `SortedLongKeyMap`, `LongObjConsumer` |
| `market-rfq` | `Transport<RfqCommand, RfqEvent>`, `RfqCommand`, `RfqEvent`, `FillEvent`, `Quote`, `QuoteWindowStrategy`, `QuoteSelectionStrategy`, `RfqDisclosure`, `LeaseManager`, `RfqSide`, `RfqCommandType`, `RfqEventType`, `RfqSessionState`, `TimerType` |
| `market-transport` | `Transport<C, E>`, `Codec<C, E>`, `MatchingCommand`, `MatchingEvent`, `BookChanged`, `PriceReference`, `RfqCommand`, `RfqEvent`, `AdminCommand`, `AdminResponse`, `AdminCommandHandler`, `AdminCommandType`, `AdminResponseStatus` |
| `market-sequencer` | `MatchingCommand` (opaque — sequencer does not inspect payload), `Transport<C, E>` |
| `market-marketdata` | `BookChanged`, `PriceReference`, `FillEvent`, `LeaseManager` |
| `market-audit` | `MatchingEvent`, `EventType`, `ExecType`, `CodCompletionNotifier` |
| `market-admin` | `AdminCommand`, `AdminResponse`, `AdminCommandType`, `AdminResponseStatus` |
| `market-app` | All types (wires all modules together) |

### Transport Instantiation Matrix

The `Transport` interface is instantiated with different type parameters for different layer boundaries:

| Boundary | Transport Type | Direction |
|----------|---------------|-----------|
| Session to Sequencer | `Transport<MatchingCommand, MatchingEvent>` | Commands outbound, events inbound (to session) |
| Matching to Session | (same transport, reverse direction via SPSC queues) | Events outbound from matching |
| Matching to Market Data | Off-path queue carrying `BookChanged`; optional separate queue carrying `FillEvent` | Events only |
| Matching to Audit | Off-path queue carrying `MatchingEvent` | Events only |
| Session to RFQ Engine | `Transport<RfqCommand, RfqEvent>` | Commands outbound, events inbound |

---

## 8. Package Structure

All `market-api` types reside in a single flat package:

```
com.soliscode.market.api/
    Transport.java
    Codec.java
    MatchingEngine.java
    LeaseManager.java
    QuoteWindowStrategy.java
    QuoteSelectionStrategy.java
    CodCompletionNotifier.java
    AuctionStrategy.java
    AdminCommandHandler.java
    MarketStateStore.java
    MatchingCommand.java
    MatchingEvent.java
    BookChanged.java
    PriceReference.java
    FillEvent.java
    AuctionResult.java
    AuctionFill.java
    RfqCommand.java
    RfqEvent.java
    Quote.java
    OrderContext.java
    AdminCommand.java
    AdminResponse.java
    SortedLongKeyMap.java
    LongObjConsumer.java
    Side.java
    RfqSide.java
    OrderType.java
    TimeInForce.java
    ExecType.java
    CommandType.java
    EventType.java
    RfqCommandType.java
    RfqEventType.java
    RfqDisclosure.java
    RfqSessionState.java
    TimerType.java
    TradingMode.java
    TradingState.java
    AuctionSubPhase.java
    PostCloseMode.java
    CircuitBreakerReference.java
    AuctionStrategyType.java
    AdminCommandType.java
    AdminResponseStatus.java
```

No sub-packages. The module is intentionally flat — it contains only interfaces, enums, records, one mutable class (`OrderContext`), and one utility class (`SortedLongKeyMap`).

---

## 9. Design Decisions and Rationale

### 9.1 Why accessor interfaces instead of concrete classes for messages

`MatchingCommand` and `MatchingEvent` are interfaces (not classes or records) to support the flyweight pattern. In multi-process topologies, `SbeCodec` wraps an Agrona `DirectBuffer` and exposes accessors without allocating an intermediate object. In single-process topology, `InProcessTransport` passes a mutable POJO by reference. Both implementations satisfy the same interface contract.

If these were concrete classes, the flyweight optimization would require either:
- Copying SBE-decoded fields into a POJO (defeating zero-copy), or
- Making all modules depend on Agrona (violating the dependency-free constraint of `market-api`).

### 9.2 Why ByteBuffer in Codec instead of Agrona DirectBuffer

`market-api` must be dependency-free. `java.nio.ByteBuffer` is JDK-standard. Concrete codec implementations in `market-transport` wrap `ByteBuffer` in Agrona `UnsafeBuffer` internally.

### 9.3 Why SortedLongKeyMap lives in market-api

The sorted map is used by both `ClobMatchingEngine` (bid/ask price levels) and potentially by `DepthCache` in `market-marketdata`. Placing it in `market-api` avoids duplicating the implementation or creating a dependency between `market-matching` and `market-marketdata`.

### 9.4 Why OrderContext is a mutable class, not a record

`OrderContext` fields are updated incrementally as events arrive (cumQty, cumNotional, leavesQty, pendingReplace). Java records are immutable. A mutable class avoids creating a new record instance on every event, which would violate the allocation-free goal on the session thread's event processing path.

### 9.5 Why enum wire values differ from FIX values

SBE wire values are sequential (0, 1, 2, 3, ...) for compact encoding and fast lookup via array indexing. FIX 4.4 values are historical and non-sequential. The translation between the two is performed once at the session layer boundary (`FIXTranslator` inbound, `ExecutionReportBuilder` outbound).

### 9.6 Why FillEvent is defined in market-api

`FillEvent` is consumed by `market-marketdata` and produced by both `market-matching` and `market-rfq`. Placing the interface in `market-api` allows all three modules to compile against a single definition without creating a cross-module dependency between them. The alternative — defining `FillEvent` in `market-marketdata` — would require `market-matching` and `market-rfq` to depend on `market-marketdata`, which would violate layer isolation.

### 9.7 commandType vs templateId naming

The SBE schema has two levels of discrimination:
1. **Message-level:** the SBE `templateId` (in the `MessageHeader`) identifies which SBE message type is being read. This is a codec-level concept that lives in `market-transport`'s generated code.
2. **Payload-level:** the byte-0 field within the `MatchingCommand` payload is named `commandType` in the SBE schema (see `serialization.md` §MatchingCommand). This is the application-level discriminator exposed through the `MatchingCommand` interface's `commandType()` accessor.

`market-api` uses `commandType` and `eventType` exclusively as the authoritative discriminator names, because those are the field names that appear in the SBE schema XML and are visible through the accessor interface. The `templateId` name belongs to the `MessageHeader` framing layer and is never accessed directly by business-logic modules.

### 9.8 Canonical SBE templateId Allocation

SBE encodes a `MessageHeader` before each message payload. The `templateId` field in the header identifies the SBE message schema, enabling decoders to dispatch to the correct flyweight before reading any payload field. This section documents the canonical, collision-free allocation of all `templateId` values used by this system.

| templateId | SBE Message | Direction | Notes |
|-----------|-------------|-----------|-------|
| 1 | `MatchingCommand` | Session/Admin → Matching | 72-byte fixed frame; `commandType` byte-0 further discriminates subtypes |
| 2 | `MatchingEvent` | Matching → Session | 52-byte fixed frame; `eventType` byte-0 further discriminates subtypes |
| 3 | `PriceReference` | Matching → Session (per-session SPSC) | 24-byte fixed frame; distinct from `MatchingEvent` (templateId=2) for routing clarity |
| 4 | `BookChanged` | Matching → Market Data (off-path) | Variable-size frame; `16 + depth × 32` bytes max |
| 5 | `RfqCommand` | Session → RFQ Engine | 72-byte fixed frame; `commandType` byte-0 discriminates subtypes |
| 6 | `RfqEvent` | RFQ Engine → Session | 48-byte fixed frame; `eventType` byte-0 discriminates subtypes |
| 7 | `AdminCommand` | Admin layer → Matching/Session | Feature 021; reserved for operator admin commands |
| 8 | `AdminResponse` | Matching/Session → Admin layer | Feature 021; reserved for operator admin responses |

**Allocation rules:**
- `templateId` values are unique across the entire system, not per-transport or per-direction.
- Values 1–8 are reserved. New message types must use values ≥ 9.
- `templateId` is the framing discriminator (`market-transport`); `commandType`/`eventType` are the payload-level discriminators (`market-api`). Business-logic modules never read `templateId` directly.
- `PriceReference` (templateId=3) is distinct from `MatchingEvent` (templateId=2) at the SBE header level even though it is logically a matching-layer-to-session event. This separation allows the per-session SPSC transport to route `PriceReference` events to `BestPriceCache` without the overhead of checking `eventType` on every `MatchingEvent`.

---

## 10. Change Log

| Date | Change | Reason |
|------|--------|--------|
| 2026-03-18 | Added `eventSeqNo()` accessor to `MatchingEvent` interface; updated field table from 44 to 52 bytes | CM-01: `api-contracts.md` §MatchingEvent defines an 8-byte `eventSeqNo` field (Chronicle Queue index for dedup after failover) that was absent from the market-api design |
| 2026-03-18 | Added `FillEvent` interface (§4.5); added `FillEvent.java` to package structure; updated type consumption table to include `FillEvent` for `market-matching`, `market-rfq`, and `market-marketdata`; updated Transport Instantiation Matrix | AL-05: `market-marketdata.md` references `SpscArrayQueue<FillEvent>` and `RfqTradeReporter` emits to the market-data transport, but `FillEvent` was not defined anywhere in `market-api`; both `market-matching` and `market-rfq` produce fill events and `market-marketdata` consumes them, requiring the interface in the shared module |
| 2026-03-18 | Updated §3.6 `CommandType` description to explain `commandType` is the payload-level SBE field name; updated §3.7 `EventType` description analogously; added §9.7 explaining the `commandType` vs `templateId` distinction | AL-03: naming inconsistency between `serialization.md` (uses `commandType` as byte-0 SBE field name) and `java-conventions.md` Appendix (uses `templateId`); design now consistently uses `commandType`/`eventType` as the authoritative accessor names, with explanation that `templateId` is the SBE message-header framing concept |
| 2026-03-18 | Renumbered §4.5 RfqCommand → §4.7, §4.6 RfqEvent → §4.8, §4.7 Quote → §4.9 | Required to accommodate new §4.5 FillEvent and preserve section ordering |
| 2026-03-18 | Added `CommandType` values 5=STATE_TRANSITION, 6=KILL_SWITCH_SESSION, 7=KILL_SWITCH_FIRM, 8=KILL_SWITCH_ACCOUNT to §3.6; added command type usage summary table | CM-14: Feature 016 uses commandType=5 for instrument state transitions; Feature 020 uses commandType 6/7/8 for kill switch variants; prior design only listed values 1–4 |
| 2026-03-18 | Added `EventType` values 4=PHASE_CHANGE (Feature 016) and 5=KILL_SWITCH_ACK (Feature 020) to §3.7; updated `MatchingEvent` javadoc comment; added event type usage summary table | CM-19: resolved collision — both features initially claimed eventType=4; canonical order: PhaseChange=4 (earlier feature), KillSwitchAck=5 |
| 2026-03-18 | Added `CodCompletionNotifier` interface (§2.8); added `CodCompletionNotifier.java` to package structure (§8); updated type consumption table to include `CodCompletionNotifier` for `market-audit`; updated package structure description | CM-16: Feature 008 tech design defines `CodCompletionNotifier` as a `market-api` interface enabling `market-audit` to signal CoD completion to the session layer without a cross-module dependency; it was absent from the interface inventory |
| 2026-03-18 | Added §9.8 documenting the canonical SBE templateId allocation (1=MatchingCommand, 2=MatchingEvent, 3=PriceReference, 4=BookChanged, 5=RfqCommand, 6=RfqEvent, 7=AdminCommand, 8=AdminResponse) | CM-15: Feature 011 and Feature 021 both assign SBE templateId values without a single authoritative table; collision risk resolved by establishing the canonical allocation in market-api design |
| 2026-03-19 | Added §2.9 `AuctionStrategy` interface, §2.10 `AdminCommandHandler` interface, §2.11 `MarketStateStore` interface | Feature 016 and Feature 021 require these interfaces in `market-api` so that `market-matching` and `market-session` can reference them without depending on `market-admin` or `market-transport`; `market-matching.md` §8 dependency tree lists all three as `market-api (compile)` types |
| 2026-03-19 | Added §3.14 `TradingState` enum (10 values), §3.15 `AuctionSubPhase` (3 values), §3.16 `PostCloseMode` (2 values), §3.17 `CircuitBreakerReference` (2 values), §3.18 `AuctionStrategyType` (2 values), §3.19 `AdminCommandType` (14 values, wire 1–26), §3.20 `AdminResponseStatus` (6 values, wire 0–5) | Feature 016 and Feature 021 enums were listed in `market-matching.md` §8 dependency tree as `market-api` enums but were absent from this design |
| 2026-03-19 | Added §4.10 `AuctionResult` and `AuctionFill` value-object interfaces | `AuctionStrategy.uncross()` must return `AuctionResult`; because `AuctionStrategy` is in `market-api`, its return type must also be in `market-api`; `OrderBook` (the natural parameter type in `market-matching`) would create a circular dependency, so the interface uses `SortedLongKeyMap<ArrayDeque<?>>` for book access and returns `AuctionResult`/`AuctionFill` which carry only scalar fields |
| 2026-03-19 | Added §5.2 `AdminCommand` record and §5.3 `AdminResponse` record | `market-matching.md` §8 explicitly lists `AdminCommand` and `AdminResponse` as `market-api` records; `AdminCommandHandler.handle()` (§2.10) takes and returns these types; both must be in `market-api` so that implementing modules have no compile dependency on `market-admin` |
| 2026-03-19 | Updated §7 type consumption table: expanded rows for `market-session`, `market-matching`, `market-transport` to include all new types; corrected `market-admin` row; added `market-app` row | Table was stale — did not reflect Feature 016 or Feature 021 types, and omitted `market-app` as a consumer |
| 2026-03-19 | Updated §8 package structure to add `AuctionStrategy.java`, `AuctionResult.java`, `AuctionFill.java`, `AdminCommandHandler.java`, `MarketStateStore.java`, `AdminCommand.java`, `AdminResponse.java`, `TradingState.java`, `AuctionSubPhase.java`, `PostCloseMode.java`, `CircuitBreakerReference.java`, `AuctionStrategyType.java`, `AdminCommandType.java`, `AdminResponseStatus.java` | Required to reflect all types added in this update session |
