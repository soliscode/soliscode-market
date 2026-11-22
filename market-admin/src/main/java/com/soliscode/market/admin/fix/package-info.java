/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Admin FIX-to-command translation + per-session handler.
///
/// Classes in this sub-package translate inbound admin FIX messages into
/// `AdminCommand` objects for dispatch by `AdminCommandRouter`. The Artio
/// engine + library wiring that hosts the handler lives in market-app's
/// session-Artio configuration (T-0131 — pending the dedicated admin engine).
///
///   - `ArtioAdminHandler` - Artio `SessionAcquireHandler` + `SessionHandler`
///       implementing the admin FIX protocol
///       (35=f / 35=BF / 35=h / 35=BZ / 35=j).
///   - `AdminCompIdValidator` - Validates FIX Logon CompIDs against the
///       configured authorized list; rejects unknown sessions.
///   - `AdminFIXTranslator` - Translates FIX field values
///       (`SecurityTradingStatus`, `UserRequestType`) to
///       `AdminCommandType` wire values.
@NullMarked
package com.soliscode.market.admin.fix;

import org.jspecify.annotations.NullMarked;
