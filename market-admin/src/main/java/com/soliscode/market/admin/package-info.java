/// Operator admin API for the Electronic Market — REST and FIX 4.4 admin session interfaces.
///
/// This module exposes a dual-interface admin surface: a Spring `@RestController`
/// serving `/admin/**` HTTP endpoints, and a QuickFIX/J acceptor for FIX admin sessions
/// (port C). Both interfaces route commands through `AdminCommandRouter`, which dispatches
/// each `AdminCommand` to the correct target process via `AdminTransport`.
///
/// ## Key classes
///
///   - `AdminCommandRouter` - Routes each `AdminCommand` to the correct
///       `AdminTransport` target. Enforces the two-step kill-switch protocol
///       (BLOCK_TARGET before KILL_SWITCH) and fans out `QUERY_SYSTEM_HEALTH`.
///   - `AdminRestController` - Spring `@RestController` for all `/admin/**`
///       HTTP endpoints. The only class in this module with Spring annotations.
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

