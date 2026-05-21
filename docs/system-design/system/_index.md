# docs/system/

Language-agnostic system specification: goals, constraints, domain model, wire contracts, and architectural decisions. Nothing in this folder mentions Java, Spring, or Maven.

<!-- AC counts: verify against individual feature requirements.md -->

| File | Contents |
|------|----------|
| [constitution.md](constitution.md) | Project goals, in/out of scope, NFRs (N-01..N-11), layer isolation laws, anti-patterns, 17 success criteria — read this first |
| [architecture.md](architecture.md) | Layer diagram, three deployment topologies, data-flow diagrams (§3.1–§3.20 including §3.3a, §3.5a, §3.5b, §3.6a, §3.9a), threading model, config key tables, transport × codec matrix, T-01..T-15 and C-01..C-04 requirements |
| [domain-model.md](domain-model.md) | Core domain concepts (Order, Instrument, Price), MatchingCommand/Event message fields, session-layer and matching-layer concepts, order states, order types, TimeInForce values |
| [api-contracts.md](api-contracts.md) | Wire format field tables (MatchingCommand, MatchingEvent, PriceReference, BookChanged), FIX 4.4 message list (external API), key FIX tag table, TextCodec format |
| [performance-targets.md](performance-targets.md) | SLI / SLO / SLA matrix for every user-visible action across the FIX session lifecycle, with parallel production-hardware and development-hardware columns; anchored against tier-1 equities (Nasdaq INET / NYSE Pillar / Cboe BOE) for CLOB and bilateral RFQ venues (FXall / MarketAxess) for RFQ. Consolidates and operationalises N-01, N-02, N-11, §4.2 stage budget, §3.7.6 RTO formula, kill-switch ≤ 1 s, observability alert thresholds, Feature 012/013/014/015 HA targets |
| [decisions/](decisions/_index.md) | Architectural Decision Records (ADRs) 001–025 |
