# Feature 034 — Venue Feature Catalog

A single declarative configuration block (`market.features`) that enumerates which FIX-protocol features the platform exposes — across order types, time-in-force values, sides, peg types, exec-inst flags, mass operations, quote management, multi-leg/cross, post-trade, market data, pre-trade behaviours, session-layer features, and auxiliary channels. Default-disabled, boot-time validated, with per-feature reject paths along the canonical FIX 4.4 vocabulary.

The catalog supersedes the scattered `market.rfq.enabled` / `market.drop-copy.enabled` / `market.market-data.incremental.enabled` / `market.admin.*.enabled` toggles, which remain accepted as deprecation aliases for one release cycle.

| Document | Purpose |
|----------|---------|
| [requirements.md](requirements.md) | Categories, dependency rules, reject-response semantics, ACs |
| [design.md](design.md) | Module placement, layer-by-layer consumption, validation pipeline, migration strategy |

**Architectural origin:** [`ADR 017 — Feature Catalog`](../../system/decisions/017-feature-catalog.md). Builds on [`ADR 015 — Configuration Service`](../../system/decisions/015-config-service.md) (catalog values are the static-baseline subset of the configuration model).

**Future tasks gated by this feature:**
- T-0025 — Auction TIFs and at-the-open / at-the-close order types (`order-types.{MOO,LOO,MOC,LOC}`, `time-in-force.{OPG,CLO}`)
- T-0026 — Short-sale marking and Reg-SHO uptick rule (`sides.{SELL_SHORT,SELL_SHORT_EXEMPT}`, `pre-trade.SHORT_SALE_PRICE_TEST`)
- T-0027 — Self-Match Prevention and wash-trade controls (`pre-trade.{SELF_MATCH_PREVENTION,WASH_TRADE_PREVENTION}`)
- T-0028 — ExecInst enforcement and AllOrNone (`exec-inst.*`)
- T-0029 — Mass-operation FIX messages (`mass-operations.{MASS_CANCEL,MASS_STATUS,MASS_ACTION}`)
- T-0030 — Advanced order types (`order-types.{TRAILING_STOP,DISCRETIONARY,OCO,BRACKET}`, `peg-types.LAST`)
- T-0031 — Cross orders and multi-leg orders (`cross-and-multileg.*`)
- T-0032 — MassQuote / quote-status (`quote-management.{MASS_QUOTE,QUOTE_STATUS_REQUEST}`)
- T-0033 — Post-trade allocation / confirmation (`post-trade.*`): not now, closed unbuilt (#576)
- T-0034 — Session-layer hardening (`session-layer.{PASSWORD_EXPIRY,TLS,FIXT_1_1}`)
- T-0035 — Per-instrument SecurityStatus (`market-data.{SECURITY_STATUS,TRADING_SESSION_STATUS,LULD_STATUS}`)
