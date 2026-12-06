/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.fix;

import java.util.Locale;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.BreachLimit;

/// Static translation: SecurityTradingStatus / UserRequestType values → AdminCommandType.
///
/// Thread safety: stateless -- all methods may be called from any thread.
public class AdminFIXTranslator {

    /// Creates an AdminFIXTranslator.
    public AdminFIXTranslator() {}

    /// Translates a SecurityTradingStatus integer value (from SecurityStatusRequest 35=e)
    /// to the corresponding AdminCommandType.
    ///
    /// Standard values: 2=HALT_INSTRUMENT, 17=RESUME_INSTRUMENT, 3=SUSPEND_INSTRUMENT.
    /// Vendor values: 21 (TriggerAuction or ResumeViaAuction resolved from SubscriptionRequestType).
    ///
    /// @param securityTradingStatus the raw integer field value from FIX message
    /// @param subscriptionRequestType discriminates vendor value 21 when needed
    ///
    /// @return the AdminCommandType wire value
    /// @throws UnknownAdminCommandException if the value is not mapped
    public int fromSecurityTradingStatus(final int securityTradingStatus, final int subscriptionRequestType) {
        return switch (securityTradingStatus) {
            case 2  -> AdminCommandType.HALT_INSTRUMENT.wireValue();
            case 3  -> AdminCommandType.SUSPEND_INSTRUMENT.wireValue();
            case 17 -> AdminCommandType.RESUME_INSTRUMENT.wireValue();
            case 21 -> subscriptionRequestType == 1
                        ? AdminCommandType.TRIGGER_INTRADAY_AUCTION.wireValue()
                        : AdminCommandType.RESUME_INSTRUMENT_AUCTION.wireValue();
            case 100 -> AdminCommandType.UNSUSPEND_INSTRUMENT.wireValue();
            default -> throw new UnknownAdminCommandException(
                    "Unknown SecurityTradingStatus: " + securityTradingStatus);
        };
    }

    /// Translates a UserRequestType integer value (from UserRequest 35=BE) to AdminCommandType.
    ///
    /// Standard values: 4=KILL_SWITCH_SESSION.
    /// Vendor values: 5=SUSPEND_PARTICIPANT, 6=UNSUSPEND_PARTICIPANT, 7=QUERY_SESSION_DETAIL,
    ///                8=UNBLOCK_SESSION, 9=UNBLOCK_FIRM, 10=UNBLOCK_ACCOUNT, 11=QUERY_BLOCKED.
    /// Phase 6 vendor values: 12=UPDATE_CONFIG_TYPED, 13=RESET_CONFIG_TYPED.
    /// T-0587 vendor value: 14=BREACH_RELEASE, its firm and limit in Username(553) as
    /// `firmId:limit` ([#breachRelease]).
    ///
    /// @param userRequestType the raw integer field value from FIX message
    ///
    /// @return the AdminCommandType wire value
    /// @throws UnknownAdminCommandException if the value is not mapped
    public int fromUserRequestType(final int userRequestType) {
        return switch (userRequestType) {
            case 4  -> AdminCommandType.KILL_SWITCH_SESSION.wireValue();
            case 5  -> AdminCommandType.SUSPEND_PARTICIPANT.wireValue();
            case 6  -> AdminCommandType.UNSUSPEND_PARTICIPANT.wireValue();
            case 7  -> AdminCommandType.QUERY_SESSION_DETAIL.wireValue();
            case 8  -> AdminCommandType.UNBLOCK_TARGET.wireValue();
            case 9  -> AdminCommandType.UNBLOCK_TARGET.wireValue();   // UNBLOCK_FIRM
            case 10 -> AdminCommandType.UNBLOCK_TARGET.wireValue();   // UNBLOCK_ACCOUNT
            case 11 -> AdminCommandType.QUERY_BLOCKED.wireValue();
            case 12 -> AdminCommandType.UPDATE_CONFIG_TYPED.wireValue();
            case 13 -> AdminCommandType.RESET_CONFIG_TYPED.wireValue();
            case 14 -> AdminCommandType.BREACH_RELEASE.wireValue();
            default -> throw new UnknownAdminCommandException(
                    "Unknown UserRequestType: " + userRequestType);
        };
    }

    /// The firm and limit of a `BREACH_RELEASE` UserRequest (T-0587, ADR 059 section 4), from its
    /// Username(553): `firmId:limit`, the limit `firm-open-exposure` (or `1`) or `firm-resting-orders`
    /// (or `2`).
    ///
    /// @param username the Username field, or `null`
    /// @return the firm and the limit's wire value, or `null` if the field names none
    public @Nullable BreachTarget breachRelease(final @Nullable String username) {
        if (username == null) {
            return null;
        }
        int colon = username.indexOf(':');
        if (colon <= 0) {
            return null;
        }
        int firm;
        try {
            firm = Integer.parseInt(username.substring(0, colon).trim());
        } catch (final NumberFormatException e) {
            return null;
        }
        String name = username.substring(colon + 1).trim().toUpperCase(Locale.ROOT).replace('-', '_');
        BreachLimit limit = null;
        for (final BreachLimit candidate : BreachLimit.values()) {
            if (candidate.name().equals(name) || String.valueOf(candidate.wireValue()).equals(name)) {
                limit = candidate;
            }
        }
        return firm > 0 && limit != null ? new BreachTarget(firm, limit) : null;
    }

    /// The firm and limit that a `BREACH_RELEASE` names.
    ///
    /// @param firmId the firm
    /// @param limit the limit
    public record BreachTarget(int firmId, BreachLimit limit) {
    }

    /// Returns true when the given AdminCommandType wire value identifies a
    /// config mutation (SET or RESET) that must be routed to `SystemConfigService`
    /// rather than `AdminCommandRouter`.
    ///
    /// @param commandTypeWireValue the AdminCommandType wire value
    /// @return true for UPDATE_CONFIG_TYPED and RESET_CONFIG_TYPED
    public boolean isConfigCommand(final int commandTypeWireValue) {
        return commandTypeWireValue == AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()
                || commandTypeWireValue == AdminCommandType.RESET_CONFIG_TYPED.wireValue();
    }

    /// Translates a `MassActionType` (FIX tag 1373) char from
    /// `OrderMassActionRequest (35=CA)` into the corresponding
    /// [AdminCommandType] wire value.
    ///
    /// FIX 4.4 SP1+ standard values:
    ///
    /// - `'1'` SuspendOrders → [AdminCommandType#SUSPEND_PARTICIPANT]
    /// - `'2'` ReleaseOrdersFromSuspension → [AdminCommandType#UNSUSPEND_PARTICIPANT]
    /// - `'3'` CancelOrders — kill-switch route. The session/firm/account
    ///   distinction comes from the `MassActionScope (1374)` companion
    ///   tag, resolved separately by [#fromMassActionScope]. This
    ///   method itself returns [AdminCommandType#KILL_SWITCH_SESSION]
    ///   as the default; the handler invokes [#fromMassActionScope] to
    ///   refine to FIRM or ACCOUNT when required.
    ///
    /// @param massActionType the raw integer field value from the
    ///                       inbound 35=CA's tag 1373
    /// @return the corresponding [AdminCommandType] wire value
    /// @throws UnknownAdminCommandException when the action type is unmapped
    public int fromMassActionType(final int massActionType) {
        return switch (massActionType) {
            case '1' -> AdminCommandType.SUSPEND_PARTICIPANT.wireValue();
            case '2' -> AdminCommandType.UNSUSPEND_PARTICIPANT.wireValue();
            case '3' -> AdminCommandType.KILL_SWITCH_SESSION.wireValue();
            default -> throw new UnknownAdminCommandException(
                    "Unknown MassActionType: " + massActionType);
        };
    }

    /// Refines [AdminCommandType#KILL_SWITCH_SESSION] to FIRM or
    /// ACCOUNT based on the `MassActionScope (1374)` value when the
    /// action is `'3'` CancelOrders. For SuspendOrders / Release the
    /// scope is informational and does not change the command type.
    ///
    /// FIX 4.4 SP1+ scope values supported:
    ///
    /// - `1` AllOrdersForASecurity — not yet supported; caller emits
    ///   35=BZ reject with `MassActionRejectReason=0`.
    /// - `7` AllOrders — broadcast across all instruments. Maps to
    ///   `KILL_SWITCH_SESSION` when `TargetCompID` of the session is
    ///   the scope, or `KILL_SWITCH_FIRM` / `KILL_SWITCH_ACCOUNT` when
    ///   the request carries a target identifier (caller resolves).
    ///
    /// In v1 we accept scope=7 only and rely on the inbound request's
    /// optional fields to disambiguate session-vs-firm-vs-account
    /// targeting. This method returns the broadly-correct kill-switch
    /// type for scope=7 by default; the handler may override based on
    /// inbound-request fields.
    ///
    /// @param massActionScope `MassActionScope (1374)` value
    /// @return the corresponding [AdminCommandType] wire value
    /// @throws UnknownAdminCommandException for v1-unsupported scopes
    public int fromMassActionScope(final int massActionScope) {
        return switch (massActionScope) {
            case 7 -> AdminCommandType.KILL_SWITCH_SESSION.wireValue();
            default -> throw new UnknownAdminCommandException(
                    "Unsupported MassActionScope: " + massActionScope);
        };
    }
}
