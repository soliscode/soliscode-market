# ADR 009 — RFQ Engine Design

## Decision

The RFQ engine is a separate, pluggable component (`market-rfq`) that communicates with the session layer through the existing `Transport<C, E>` interface using new `RfqCommand` and `RfqEvent` message types. The engine is fully isolated from the CLOB matching engine: instruments may operate in ORDER mode, RFQ mode, or BOTH, but the two execution paths share no liquidity and have no compile-time dependency on each other.

Three strategy interfaces (quote window, quote selection, anonymization) are defined in `market-api` and injected once at application startup by the `market-app` wiring class. Swapping a strategy requires only a config change and a process restart — no code changes are needed outside the wiring class. Live strategy swap without restart is not supported in v1.

The RFQ session layer runs on **FIX 4.4** on a dedicated port (default 9879), separate from the FIX 4.4 order entry port. QuickFIX/J supports multiple acceptors in the same JVM; both ports run simultaneously.

## Rationale

- **Dedicated port** — Both the order entry and RFQ acceptors use FIX 4.4. They are kept on separate ports to maintain distinct acceptor configurations (separate session identifiers, CompID pairs, independent sequence number spaces), enable per-port access control, and cleanly separate the order entry client population from RFQ participants. Running multiple QuickFIX/J acceptors in the same JVM is standard practice.
- **Transport interface reuse** — The `Transport<C, E>` interface is generic by design. Extending it with new command/event types costs no new infrastructure: in-process, socket, and high-perf transport all work for the RFQ path.
- **Separate deployable** — The RFQ engine may handle significantly different load profiles and latency requirements than the CLOB engine; keeping them separate allows independent scaling and deployment.
- **Layer isolation preserved** — The session layer, RFQ engine, and CLOB engine each depend only on `market-api`. No layer has a compile-time dependency on another layer's internals. The isolation law from `constitution.md §4` is preserved.
- **Full isolation from order book** — Shared liquidity between RFQ quotes and resting orders would require the CLOB engine to be aware of RFQ state, coupling two previously independent layers. The added complexity is not justified by the use cases.
- **Pluggable strategies** — Different markets require different quote-collection behaviours (competitive multi-dealer vs. bilateral), ranking criteria (best price vs. best price-and-size), and disclosure rules (anonymous vs. post-trade). Strategy interfaces allow any combination without forking the engine.

## Consequences

- A new `market-rfq` module is added alongside `market-matching`. `market-app` wires both engines at startup.
- `market-api` gains three new types: `RfqCommand`, `RfqEvent`, and the three strategy interfaces (`QuoteWindowStrategy`, `QuoteSelectionStrategy`, `AnonymizationStrategy`).
- The session layer gains a second QuickFIX/J `Acceptor` for FIX 4.4 on the configured RFQ port; the FIX 4.4 order entry acceptor is unchanged.
- The FIX 4.4 `FIXTranslator` gains handlers for 35=R (QuoteRequest), 35=S (Quote), 35=Z (QuoteCancel), and 35=AJ (QuoteResponse).
- The market data layer gains a subscription to `RfqTradeEvent` alongside `BookChanged`.
- `PreTradeValidator` gains six new rules (RF-1..RF-6) for RFQ-specific validation.
- Instruments that do not configure `trading-mode` default to `ORDER` for backwards compatibility.

## Implementation

See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) for class names and [../../components/rfq/overview.md](../../components/rfq/overview.md) for component breakdown.
