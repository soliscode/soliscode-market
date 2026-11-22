/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Spring Boot entry point, dependency injection wiring, and lifecycle management for the
/// Electronic Market.
///
/// This module is the composition root of the application. It contains no business logic —
/// all order matching, FIX translation, RFQ lifecycle, and market-data processing live in their
/// respective domain modules. `market-app` selects concrete implementations of
/// `Transport` and `Codec` based on the configured deployment topology, then wires
/// all domain beans together through Spring `@Configuration` classes.
///
/// ## Key classes
///
///   - `MarketApplication` - `@SpringBootApplication` entry point. Sets the active
///       Spring profile from `market.topology` and bootstraps the application context.
///   - `MarketProperties` - Typed nested Java record bound via
///       `@ConfigurationProperties(prefix = "market")`. Single source of truth for all
///       `market.*` configuration keys.
///   - `MarketConfigValidator` - Validates configuration consistency before any domain
///       bean is instantiated (e.g. rejects `topology-a` combined with
///       `persistence.enabled=true`).
///   - `SessionConfiguration` - Wires `MarketAcceptor`, `SessionHandler`,
///       `FIXTranslator`, `OrderContextStore`, `SessionDispatcher`, and
///       `ExecutionReportBuilder`.
///   - `MatchingConfiguration` - Wires `MatchingThreadPool`,
///       `InstrumentRouter`, per-instrument `InstrumentProcessor` instances,
///       `OrderManager`, and `ClobMatchingEngine`.
///   - `RfqConfiguration` - Wires the RFQ engine components; conditional on
///       `market.rfq.enabled=true`.
///   - `MarketDataConfiguration` - Wires `MdEventPump`,
///       `DepthCacheStore`, `MarketDataAcceptor`, and `SnapshotPublisher`.
///   - `AuditConfiguration` - Wires `AuditEventConsumer` and
///       `TradeRecordWriter`.
///   - `AdminConfiguration` - Wires all `market-admin` beans; conditional on
///       `market.admin.enabled=true` (default true).
///
///
/// ## Design constraints
///
///   - Spring **wiring** annotations (`@Configuration`, `@Bean`, `@Component`,
///       `@Scheduled`, `@ConditionalOnProperty`, `@ConfigurationProperties`) are
///       confined to this module. Two sanctioned exceptions hold Spring
///       annotations of other kinds (T-0146): `market-admin`'s operator-facing
///       surface (`@RestController` / `@*Mapping` / JMX `@Managed*` — its beans
///       are still wired here, in `AdminConfiguration`) and the standalone
///       `market-orchestrator` Spring Boot application (ADR 026). All
///       business-logic modules contain zero Spring imports.
///   - No business logic: validation, matching, and FIX translation reside in domain modules.
///   - Profile safety: invalid profile combinations fail fast at startup via
///       `MarketConfigValidator`.
@NullMarked
package com.soliscode.market.app;

import org.jspecify.annotations.NullMarked;

