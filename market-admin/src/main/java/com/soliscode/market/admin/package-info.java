/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Operator admin API for the Electronic Market — REST and FIX 4.4 admin session interfaces.
///
/// This module exposes a dual-interface admin surface: Spring `@RestController`s
/// serving `/admin/**` HTTP endpoints (plus JMX `@ManagedResource` MBeans), and a
/// FIX acceptor for admin sessions (port C). Both interfaces route commands through
/// `AdminCommandRouter`, which dispatches each `AdminCommand` to the correct target
/// process via `AdminTransport`.
///
/// **Spring annotation confinement (T-0146).** This module is one of the two
/// sanctioned exceptions to the "Spring lives in `market-app`" rule: it may use
/// Spring **web and JMX** annotations (`@RestController`, `@*Mapping`,
/// `@ManagedResource`, …) for the operator-facing surface, but no wiring
/// annotations — `@Configuration` / `@Bean` / `@Component` stay in `market-app`'s
/// `AdminConfiguration`, which constructs and registers every bean in this module.
///
/// ## Key classes
///
///   - `AdminCommandRouter` - Routes each `AdminCommand` to the correct
///       `AdminTransport` target. Enforces the two-step kill-switch protocol
///       (BLOCK_TARGET before KILL_SWITCH) and fans out `QUERY_SYSTEM_HEALTH`.
///   - `AdminRestController` - Spring `@RestController` for the core `/admin/**`
///       HTTP endpoints; sibling controllers (`AdminConfigRestController`,
///       `AdminInstrumentRestController`, `AdminMembershipRestController`) and the
///       JMX `@ManagedResource` MBeans complete the operator surface.
///   - `AdminCommandLogger` - Structured audit log writer capturing operator identity
///       (FIX CompID or REST username plus source IP) for every command and response.
///   - `AdminCommandRateLimiter` - Token-bucket rate limiter per connection; kill-switch
///       and read-only query commands are exempt (Rule AD-17).
///   - `AdminHealthAggregator` - Fans out `QUERY_SYSTEM_HEALTH` to all target
///       processes in parallel and aggregates the responses.
///   - `response.AdminResponseConverter` - Maps `AdminResponse` status codes to
///       HTTP status codes (OK to 200, TIMEOUT to 504, UNAUTHORIZED to 401, etc.).
///   - `fix.AdminFIXAcceptor` - QuickFIX/J `Application` plus
///       `ThreadedSocketAcceptor` lifecycle wrapper for admin FIX sessions.
///
///
/// ## Sub-packages
///
///   - `com.soliscode.market.admin.response` - JSON response/error body records and
///       the `AdminResponseConverter` that translates status to HTTP.
///   - `com.soliscode.market.admin.fix` - QuickFIX/J acceptor, CompID validator, and
///       FIX-to-command translator for the admin FIX session.
///
///
/// ## Design notes
/// `AdminRestController` is the only class carrying Spring annotations. All other
/// classes are annotation-free POJOs constructed by `AdminConfiguration` in
/// `market-app`. In Topology A, all admin components are embedded in the main process.
/// In Topology B/C, `AdminApplication` runs as a separate process.
@NullMarked
package com.soliscode.market.admin;

import org.jspecify.annotations.NullMarked;

