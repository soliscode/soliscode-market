/// QuickFIX/J acceptor and FIX-to-command translation for admin FIX sessions.
///
/// Classes in this sub-package manage the FIX session lifecycle for operator admin
/// connections on port C and translate inbound FIX admin messages into
/// `AdminCommand` objects for dispatch by `AdminCommandRouter`.
///
///
///   - `AdminFIXAcceptor` - QuickFIX/J `Application` and
///       `ThreadedSocketAcceptor` lifecycle wrapper for admin FIX sessions.
///   - `AdminCompIdValidator` - Validates FIX Logon CompIDs against the
///       configured authorized list; rejects unknown sessions.
///   - `AdminFIXTranslator` - Translates FIX field values
///       (`SecurityTradingStatus`, `UserRequestType`) to
///       `AdminCommandType` wire values.
@NullMarked
package com.soliscode.market.admin.fix;

import org.jspecify.annotations.NullMarked;
