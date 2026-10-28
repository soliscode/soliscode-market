# Electronic Market — Glossary

> Ubiquitous language and domain terms. All design documents and code should use these terms consistently.

---

| Term | Definition |
|------|-----------|
| Account | A FIX-level identifier (tag 1) used for self-match prevention detection; mapped to a compact integer account identity by the AccountRegistry in the session layer. |
| AccountRegistry | Session-layer map from FIX Account string (tag 1) to a compact int32 account ID, populated on first use; the int32 ID is encoded in MatchingCommand for SMP detection. |
| Allocation-free hot path | The design constraint requiring that the execution critical path (inbound queue to matching to outbound queue) must not allocate heap objects per order, eliminating GC pauses. |
| Anonymization | The process of replacing a dealer's session identity with an opaque quote identity in quote presentations, controlled by a configurable AnonymizationStrategy (full-disclosure, anonymous, or post-trade). |
| Ask | The sell side of an order book; ask orders are sorted by price (lowest first) then time. |
| AuctionStrategy | Pluggable interface that computes the uncrossing price and fill set for opening, intraday, and closing auctions. |
| Audit Layer | Off-critical-path layer responsible for trade records and async logging; consumes matching-layer events without affecting the matching hot path. |
| Bid | The buy side of an order book; bid orders are sorted by price (highest first) then time. |
| BookChanged | An event sent from the matching layer to the market data layer on the off-critical-path queue after each book-changing operation, carrying up to a configured number of price levels per side. |
| Cancel-on-disconnect (CoD) | Automatic cancellation of all resting orders for a session when its FIX connection is lost, triggered by a CancelAll command with the disconnected session's identity. |
| CancelAll | A MatchingCommand type that cancels all resting orders for a given session; used for cancel-on-disconnect. |
| CancelReplace | A MatchingCommand type that modifies the price or quantity of a resting order; also known as cancel/replace. |
| Circuit Breaker | A monitor that watches fill prices against a configurable volatility band and triggers transition to an intraday auction when breached, subject to cooldown and per-instrument daily cap. |
| CircuitBreakerMonitor | The component that implements the circuit breaker, monitoring fill prices and triggering trading state transitions when volatility bands are breached. |
| CLOB | Central Limit Order Book. The primary matching mechanism using price-time priority to match buy and sell orders for an instrument. |
| ClOrdID | Client Order Identity (FIX tag 11). A client-assigned identifier for an order that must be unique within a session; changes with each cancel/replace. |
| Codec | An interface governing the encoding and decoding of commands and events, separate from the Transport concern; two implementations: binary (SBE) and human-readable (TextCodec). |
| CommandLog | A durable, memory-mapped sequential log co-located with the matching layer where every received MatchingCommand is appended (with sequence number) before processing; used for deterministic book reconstruction on restart. |
| Cumulative quantity | The total filled quantity of an order to date, maintained by the matching layer. |
| Day | A TimeInForce value (FIX tag 59=0) meaning the order is active for the current trading session and cancelled at market close. |
| Dealer list | An optional per-instrument allowlist of SenderCompID values eligible to receive and respond to RFQs for that instrument. |
| Depth | The number of price levels published per side in market data snapshots; a server-wide configuration setting. |
| DepthCache | A component in the market data layer that maintains the current depth-of-book state for each instrument, updated by BookChanged events. |
| Drop copy | A read-only FIX session (port C) that receives a copy of all execution reports for a firm, used by compliance, risk, and back-office systems. |
| DurableTransport | A transport implementation backed by the durable log, providing persistence and replay semantics for multi-process deployments; not used in Topology A. |
| EventLog | A durable, memory-mapped sequential log co-located with the matching layer where every produced MatchingEvent is appended; serves as the audit source and confirms fully applied commands. |
| ExecID | A server-assigned execution identity (FIX tag 17), monotonically increasing and unique across all sessions and restarts. |
| ExecType | An enumeration of execution report types: New, Trade (partial or full fill), Cancelled, Replace, Rejected, Expired. FIX 4.4 uses symbolic wire values (0, F, 4, 5, 8, C). |
| ExecutionReport | A FIX message (MsgType=8) notifying a participant of any order state change, including new, partially filled, filled, cancelled, expired, and rejected. |
| ExecutionReportBuilder | The session-layer component that translates a MatchingEvent into a FIX ExecutionReport, performing ExecType mapping, OrdStatus derivation, OrderID/ExecID assignment, AvgPx computation, and OrderContext enrichment. |
| Fill | A match between a buy and sell order at an agreed price and quantity; also called a trade. |
| Firm identity | An integer firm ID mapped by the session layer from ParticipantRegistry, used for firm-level self-match prevention; zero if not configured. |
| FIX | Financial Information eXchange protocol. The external API between participants and the system, using FIX 4.4 tag-value encoding. |
| FIX 4.4 | The specific version of the FIX protocol used by this system for all external communication with participants. |
| FOK | Fill-or-Kill. A TimeInForce value (FIX tag 59=4) requiring the order to be fully filled immediately or cancelled entirely; resolved within the matching call. |
| GTC | Good Till Cancelled. A TimeInForce value (FIX tag 59=1). Lifetime is configurable via `market.sessions.gtc-carry-over`: when `false` (default), identical to Day — cancelled at market close and at EOD cut. When `true`, GTC orders survive the business-day boundary and are re-validated at next-day PRE_OPEN. |
| GTD | Good Till Date. A TimeInForce value (FIX tag 59=6) meaning the order expires at the specified ExpireDate/ExpireTime, or at the market close of its last trading day if that comes first (it stays overnight while its expiry is at or after the next open). |
| Iceberg order | An order that displays only a portion of its total quantity; the hidden portion refills when the displayed clip is fully consumed. Configurable display priority rule (SAME_PRIORITY or DISPLAY_FIRST). |
| In-process transport | A transport implementation using in-memory ring buffers for single-process topology (Topology A); objects are passed by reference with no encoding. |
| Instrument | A tradeable entity identified by a symbol (e.g. AAPL) and an integer instrument identity; each instrument has its own independent order book and may be configured for ORDER, RFQ, or BOTH trading modes. |
| Instrument identity | A signed 32-bit integer identifier mapped from the instrument symbol at startup; used to route commands to the correct InstrumentProcessor. |
| InstrumentProcessor | The single-threaded owner of all mutable state for one or more instruments; calls the OrderManager then the MatchingEngine; guarantees single-threaded access to the order book and stop list. |
| MdSbeInstrumentRouter | The component that routes incoming commands from the sequencer log to the correct InstrumentProcessor based on instrument identity. |
| IOC | Immediate-or-Cancel. A TimeInForce value (FIX tag 59=3) where any unfilled residual is cancelled immediately after the matching attempt. |
| Kill switch | An operator action to instantly cancel all orders for a firm, session, or account and block new order entry; distinct from cancel-on-disconnect and halt. |
| Layer isolation | The architectural principle that no layer has a compile-time dependency on any other layer's internals; all boundaries are crossed through the Transport interface or the sequencer log. |
| Leaves quantity | The remaining open quantity of an order after a fill or other event, maintained by the matching layer. |
| Limit order | An order that rests in the book at a specified price; fills at the resting price. FIX OrdType=2. |
| Market Data Layer | The layer responsible for maintaining a depth cache and publishing market data snapshots to subscribers on a dedicated FIX port (port B), separate from order entry. |
| Market order | An order that executes against the best available prices with no limit price specified. FIX OrdType=1. |
| MatchingCommand | A minimal message (~144 bytes SBE) sent from the session layer to the matching layer containing only matching-critical fields; session context is retained in the OrderContextStore. |
| MatchingEngine | A pluggable interface for order matching logic; the CLOB (price-time priority) is the first implementation. |
| MatchingEvent | A minimal message returned from the matching layer to the session layer containing fill or status fields for order state changes. |
| Matching Layer | The layer that processes commands in sequence order, applying them to order books via InstrumentProcessors; all hot-path state is pre-allocated with no per-order allocation. |
| Minimum quantity | A per-order constraint requiring a minimum fill size per execution (FIX tag 110); distinct from FOK which requires full fill. |
| MPSC | Multi-Producer Single-Consumer. A queue pattern used for inbound transport channels where multiple session threads produce commands consumed by a single sequencer or engine thread. |
| Object pooling | Pre-allocation of data structures at startup to eliminate per-order heap allocation on the execution critical path. |
| Off-critical-path | Work that is processed on separate threads or queues so it cannot stall the matching hot path; includes market data broadcast, audit, logging, and metrics. |
| Order | A request to buy or sell a quantity of an instrument at a specified price (limit) or at market. |
| Order Book | The collection of all resting limit orders for one instrument, sorted by price then time; composed of two sides: bids and asks. |
| Order identity | A signed 64-bit integer where the upper 16 bits encode the session identity and the lower 48 bits encode a per-session monotonic counter. |
| Order lifecycle | The state machine governing an order's progression: New, Partially Filled, Filled, Cancelled, or Rejected. |
| OrderCancelReject | A FIX message (MsgType=9) rejecting a cancel or cancel/replace request, with a CxlRejReason code. |
| OrderContext | A session-layer record keyed on order identity holding all non-matching fields (ClOrdID, Account, session identifiers, text fields) needed to construct FIX execution reports. |
| OrderContext Store | A session-layer map of orderId to OrderContext, with a secondary index of clOrdId to orderId for cancel lookups. |
| OrderID | The FIX wire representation (tag 37) of the internal order identity, expressed as a decimal string; stable across the lifetime of an order. |
| OrderManager | The component that maintains the full order lifecycle (New to Working to Done), owns the stop list, maps order identity to order state, and tracks session-to-order mappings for cancel-on-disconnect. |
| OrigClOrdID | The ClOrdID being cancelled or replaced (FIX tag 41); used to look up the existing order in the OrderContext Store. |
| Participant | An external entity that connects to the system via FIX to submit orders, request quotes, or subscribe to market data. |
| Participant role | An enum (REQUESTER, DEALER, BOTH) configured per SenderCompID controlling who may initiate RFQs and who may submit quotes. |
| Peg order | An order that automatically reprices to track the best bid, best ask, or midpoint. |
| pendingReplace | A boolean flag on OrderContext set when a CancelReplaceRequest is forwarded to the matching queue; subsequent cancel or replace requests are rejected while set. |
| Pre-trade checks | Validations applied in the session layer before order entry: tick-size conformance, price bounds, price band, quantity bounds, lot-size conformance, TransactTime staleness, trading hours, and GTD expiry. |
| Price | A 64-bit signed integer fixed-point value (price multiplied by 10⁹: 9 decimals, one scale for every instrument, ADR 046) eliminating floating-point rounding; e.g. $1.23 = 1,230,000,000. |
| Price band | A pre-trade validation check comparing the order price against a configurable market reference (e.g. best opposite price) to reject orders outside acceptable bounds. |
| PriceReference | An event sent from the matching layer to each session's inbound queue whenever the best bid or best ask changes, used by the session layer's price-band validator. |
| Price-time priority | The matching algorithm where orders are first sorted by price (best price first) then by arrival time (earliest first). |
| Quote | A dealer's price response to an RFQ containing a bid price, ask price, or both; valid until withdrawn or the RFQ session ends. |
| Quote Window | The period during which dealers may submit or update quotes for an RFQ; its close is governed by the active QuoteWindowStrategy. |
| QuoteWindowStrategy | A pluggable strategy governing when the quote collection window closes; implementations include timer, min-dealer-threshold, requester-controlled, and first-response. |
| RFQ | Request-for-Quote. A workflow where a requester asks one or more dealers for a price; dealers respond with quotes; the requester selects one and executes. |
| RfqCommand | A message sent from the session layer to the RFQ engine containing fields needed for quote-session management (NEW_RFQ, SUBMIT_QUOTE, ACCEPT_QUOTE, COUNTER_QUOTE, CANCEL_RFQ, WITHDRAW_QUOTE, TIMER_EXPIRY). |
| RFQ Engine | The layer responsible for RFQ lifecycle management: quote collection, selection, anonymization, and execution; runs on a dedicated port with its own sequencer log, independent of the CLOB matching engine. |
| RfqEvent | A message returned from the RFQ engine to the session layer carrying quote lifecycle notifications (DEALER_INVITED, QUOTE_STATUS_UPDATE, QUOTES_PRESENTED, TRADE_EXECUTED, RFQ_EXPIRED, RFQ_CANCELLED). |
| RfqSession | The server-side state of a single active RFQ: its lifecycle state (OPEN, QUOTES_PRESENTED, NEGOTIATING, EXECUTED, EXPIRED, CANCELLED), collected quotes, and active window strategy. |
| SBE | Simple Binary Encoding. Fixed-size binary frames used for internal messages in multi-process topologies; allocation-free on the hot path. |
| Sequence number | A monotonic integer assigned by the sequencer to each command, ensuring total ordering of all commands within a shard. |
| Sequencer | The component that assigns monotonic sequence numbers and is the sole writer of the durable command log; single-threaded, one instance per matching shard, no business logic. |
| SequencerLogTransport | The transport implementation through which the matching layer reads commands from the sequencer's durable log. |
| Session | A stateful FIX connection identified by a sender/target CompID pair, with a session identity assigned at logon. |
| Session identity | An unsigned 16-bit integer assigned at FIX logon, encoded in the upper 16 bits of order identities to allow the matching layer to recover session identity from any order identity. |
| Session Layer | The layer that manages FIX connections, translates FIX messages to domain commands and events back to FIX responses, runs pre-trade checks, and maintains OrderContext stores; one thread per FIX session. |
| Shard | A partition of the matching workload; each shard has its own sequencer and owns a disjoint set of instruments. |
| Side | An enumeration indicating Buy or Sell for orders; Buy, Sell, or TwoWay for RFQ messages. |
| SMP | Self-Match Prevention. A mechanism using account identity (and optionally firm identity) to detect and prevent an order from matching against another order from the same account or firm. |
| Snapshot | A point-in-time serialisation of a single instrument's order book and stop list, written to disk at a configurable interval, recording the command log position for efficient recovery replay. |
| SnapshotPublisher | The market data layer component that publishes FIX MarketDataSnapshotFullRefresh messages to subscribers when the DepthCache is updated. |
| SPSC | Single-Producer Single-Consumer. A queue pattern used for outbound transport channels where one matching thread produces events consumed by one session thread. |
| Stop list | The collection of all resting stop and stop-limit orders for one instrument, indexed by trigger price; orders leave the stop list when triggered. |
| Stop order | An order that rests in the stop list until the last trade price crosses its stop price, at which point it converts to a market order and enters matching. FIX OrdType=3. |
| Stop-limit order | An order that rests in the stop list until the last trade price crosses its stop price, at which point it converts to a limit order at the specified limit price. FIX OrdType=4. |
| Stop price | A 64-bit signed integer fixed-point trigger price on a stop or stop-limit order; activates when the last trade price crosses it. |
| TextCodec | A human-readable codec using pipe-delimited key=value pairs, one message per line; used for debugging and testing. Covers MatchingCommand, MatchingEvent, BookChanged, and PriceReference only. |
| Tick | An instrument's minimum price increment, configured as a decimal string (`tick: "0.01"`, `tick: "0.00390625"`) of at most 9 decimals. Every limit and stop price must be a multiple of it; a peg order moves in whole ticks. |
| TimeInForce | An enumeration controlling order lifetime: Day, GTC, IOC, FOK, or GTD. Encoded in FIX tag 59. |
| Topology A | Single-process deployment where all layers share one process; in-process transport passes object references directly; no codec or persistence; intended for development, testing, and simulation. |
| Topology B | Multi-process single-machine deployment where each layer runs in its own process, connected by socket or high-performance shared-memory transport. |
| Topology C | Multi-machine deployment where session, matching, and market-data processes may run on different hosts, connected by network transport. |
| Trade | A match between a buy and sell order at an agreed price and quantity; synonym for Fill. |
| TradeCaptureReport | A FIX message (MsgType=AE) sent to drop copy sessions (port C) for every fill, describing a single trade with both counterparty sides. |
| Trading mode | A per-instrument configuration value (ORDER, RFQ, BOTH) controlling which execution paths accept orders for that instrument. |
| TradingState | Per-instrument lifecycle state governing which order types are accepted and whether matching occurs; values include CLOSED, PRE_OPEN, CONTINUOUS, HALTED, SUSPENDED, and auction phases. |
| Transport | An interface crossing every layer boundary, abstracting the mechanism for sending commands and events; implementations include in-process ring buffer, TCP socket, and high-performance shared memory. |
| Watermark | A small metadata file recording the last command-log position successfully processed by the matching layer, providing a fast-seek alternative to scanning from the snapshot position during recovery. |
