/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// A [MembershipService] that additionally exposes the **replay/seed
/// surface**: the `apply*` hooks that bypass ingress validation and write
/// membership state directly (T-0144).
///
/// Three writers use this surface:
///
///   - the session layer's `FirmConfigLoader`, seeding YAML-declared
///     firms/sessions at startup;
///   - the command-log replayer, re-applying mutations on restart;
///   - the broadcast tailer in relay/standby processes, applying
///     mutations propagated from the primary.
///
/// The canonical implementation is `market-refdata`'s
/// `InMemoryMembershipService`; business-logic modules depend only on
/// this interface, never on the implementation.
public interface MembershipStore extends MembershipService {

    /// Applies a firm-created mutation without ingress validation.
    ///
    /// @param firm the firm to add
    /// @param by   the principal recorded on listener notifications
    void applyFirmCreated(Firm firm, Principal by);

    /// Applies a firm-updated mutation without ingress validation.
    ///
    /// @param previous the firm state before the update
    /// @param current  the firm state after the update
    /// @param by       the principal recorded on listener notifications
    void applyFirmUpdated(Firm previous, Firm current, Principal by);

    /// Applies a firm-suspended mutation without ingress validation.
    ///
    /// @param firm   the suspended firm
    /// @param by     the principal recorded on listener notifications
    /// @param reason the operator-supplied reason
    void applyFirmSuspended(Firm firm, Principal by, String reason);

    /// Applies a firm-resumed mutation without ingress validation.
    ///
    /// @param firm   the resumed firm
    /// @param by     the principal recorded on listener notifications
    /// @param reason the operator-supplied reason
    void applyFirmResumed(Firm firm, Principal by, String reason);

    /// Applies an account-created mutation without ingress validation.
    ///
    /// @param account the account to add
    /// @param by      the principal recorded on listener notifications
    void applyAccountCreated(Account account, Principal by);

    /// Applies an account-updated mutation without ingress validation.
    ///
    /// @param previous the account state before the update
    /// @param current  the account state after the update
    /// @param by       the principal recorded on listener notifications
    void applyAccountUpdated(Account previous, Account current, Principal by);

    /// Applies an account-closed mutation without ingress validation.
    ///
    /// @param account the closed account
    /// @param by      the principal recorded on listener notifications
    /// @param reason  the operator-supplied reason
    void applyAccountClosed(Account account, Principal by, String reason);

    /// Applies a session-added mutation without ingress validation.
    ///
    /// @param session the session to add
    /// @param by      the principal recorded on listener notifications
    void applySessionAdded(Session session, Principal by);

    /// Applies a session-updated mutation without ingress validation.
    ///
    /// @param previous the session state before the update
    /// @param current  the session state after the update
    /// @param by       the principal recorded on listener notifications
    void applySessionUpdated(Session previous, Session current, Principal by);

    /// Applies a session-removed mutation without ingress validation.
    ///
    /// @param session the removed session
    /// @param by      the principal recorded on listener notifications
    /// @param reason  the operator-supplied reason
    void applySessionRemoved(Session session, Principal by, String reason);

    /// T-0522 (ADR 057, section 5): notes the gateway of a client CompID whose session was removed
    /// before this process started (its stored row), so that the CompID cannot be added again on
    /// another gateway. Does nothing by default.
    ///
    /// @param clientCompId the removed session's client CompID
    /// @param gateway      its gateway
    default void noteRemovedGateway(final String clientCompId, final int gateway) {
    }

    /// T-0522 (ADR 057, section 5): the number of gateways, the highest a session may name.
    ///
    /// @return the number of gateways; no bound by default
    default int gatewayCount() {
        return Integer.MAX_VALUE;
    }
}
