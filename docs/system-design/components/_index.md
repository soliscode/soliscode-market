# docs/components/

Per-component responsibilities and internal domain models. One subfolder per deployable/logical component.

| Folder | Component | Summary |
|--------|-----------|---------|
| [domain-api/](domain-api/_index.md) | market-api | Shared domain types and interfaces; annotation-free; the only module all layers depend on |
| [session-layer/](session-layer/_index.md) | market-session | FIX 4.4 order entry, FIX↔Command translation, pre-trade validation, OrderContext lifecycle |
| [matching-layer/](matching-layer/_index.md) | market-matching | CLOB engine, OrderManager, stop list, single-threaded per-instrument processing |
| [market-data/](market-data/_index.md) | market-marketdata | Configurable-depth book snapshot broadcast over FIX |
| [audit/](audit/_index.md) | market-audit | Off-critical-path async trade and event logging |
| [sequencer/](sequencer/_index.md) | market-sequencer | Assigns monotonic sequence numbers; sole writer of durable command log; one instance per matching shard |
| [transport/](transport/_index.md) | market-transport | Pluggable Transport/Codec implementations; in-process, socket, and high-perf variants |
| [application/](application/_index.md) | market-app | Spring Boot entry point; DI wiring; topology selection |
| [rfq/](rfq/_index.md) | market-rfq | RFQ lifecycle management; quote collection, selection, and anonymization; trade execution and market-data publication |
