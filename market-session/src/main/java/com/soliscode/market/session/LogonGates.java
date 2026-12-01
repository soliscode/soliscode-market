/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;

/// The venue's logon-time admission gates (Feature 042 design §3.2), shared by every order-entry
/// protocol: a session's logon is refused while the venue recovers or expires overdue good-till-date
/// orders, during a planned handoff, while its last disconnect's cancel-all is pending, and, for a
/// dealer, while its RFQ quotes are being withdrawn (Feature 011 Rule DC-3).
///
/// Each gate answers with a [Cause]; the protocol maps it to its refusal (FIX ends the Logon without
/// a text, FIXP answers with a code and a text). The gates' state is set from the wiring and read on
/// the session layer's threads, so each part of it is volatile or atomic.
public final class LogonGates {

    /// Why a logon is refused.
    public enum Cause {
        /// The venue has not finished recovering.
        RECOVERING("recovery not complete"),
        /// Good-till-date orders overdue at recovery are still being expired (F-009 Rule P-20).
        OVERDUE_EXPIRY("overdue good-till-date orders are being expired"),
        /// A planned handoff holds new logons.
        QUIESCING("planned maintenance"),
        /// The cancel-all of the session's last disconnect is not confirmed yet.
        CANCEL_ALL_PENDING("pending CancelAll"),
        /// The dealer's RFQ quotes are still being withdrawn (Feature 011 Rule DC-3).
        RFQ_WITHDRAWING("RFQ quotes being withdrawn");

        private final String logText;

        Cause(final String logTextArg) {
            this.logText = logTextArg;
        }

        /// Returns the reason as the venue's log states it.
        ///
        /// @return the text
        public String logText() {
            return logText;
        }
    }

    private final PendingCancelAllRegistry pendingCancelAllRegistry;
    private final Map<String, Integer> dealerCompIdToId;
    private final AtomicBoolean recoveryComplete;
    private volatile boolean quiescenceWaiting;
    private volatile BooleanSupplier overdueExpiryPending = () -> false;
    private volatile RfqLogonGate rfqLogonGate = new RfqLogonGate();

    /// Creates the gates.
    ///
    /// @param recoveredArg whether the venue starts recovered (an in-process matching transport, and no persistence)
    /// @param pendingCancelAllRegistryArg the cancel-all of each session's last disconnect
    /// @param dealerCompIdToIdArg the dealers' ids by their CompIDs
    public LogonGates(final boolean recoveredArg, final PendingCancelAllRegistry pendingCancelAllRegistryArg,
                      final Map<String, Integer> dealerCompIdToIdArg) {
        this.recoveryComplete = new AtomicBoolean(recoveredArg);
        this.pendingCancelAllRegistry = pendingCancelAllRegistryArg;
        this.dealerCompIdToId = dealerCompIdToIdArg;
    }

    /// Returns why a session's logon is refused, or `null` when it is admitted. The gates are
    /// checked in a fixed order, and the first that holds answers.
    ///
    /// @param senderCompId the venue's CompID on the session
    /// @param targetCompId the client's CompID on the session
    /// @return the cause, or `null`
    public @Nullable Cause check(final String senderCompId, final String targetCompId) {
        if (!recoveryComplete.get()) {
            return Cause.RECOVERING;
        }
        if (overdueExpiryPending.getAsBoolean()) {
            return Cause.OVERDUE_EXPIRY;
        }
        if (quiescenceWaiting) {
            return Cause.QUIESCING;
        }
        if (pendingCancelAllRegistry.contains(senderCompId, targetCompId)) {
            return Cause.CANCEL_ALL_PENDING;
        }
        Integer dealerId = dealerCompIdToId.get(targetCompId);
        if (dealerId != null && rfqLogonGate.isPending(dealerId)) {
            return Cause.RFQ_WITHDRAWING;
        }
        return null;
    }

    /// Returns whether the venue has finished recovering.
    ///
    /// @return `true` once logons may be taken
    public boolean recoveryComplete() {
        return recoveryComplete.get();
    }

    /// Records that the venue has finished recovering.
    public void setRecoveryComplete() {
        recoveryComplete.set(true);
    }

    /// Sets the condition under which logons wait for the overdue good-till-date orders' expiry.
    ///
    /// @param pending `true` while logons must be held
    public void setOverdueExpiryHold(final BooleanSupplier pending) {
        this.overdueExpiryPending = pending;
    }

    /// Holds or releases new logons for a planned handoff.
    ///
    /// @param waiting `true` to refuse new logons
    public void setQuiescenceWaiting(final boolean waiting) {
        this.quiescenceWaiting = waiting;
    }

    /// Sets the RFQ logon gate shared with the RFQ response poller.
    ///
    /// @param gate the gate
    public void setRfqLogonGate(final RfqLogonGate gate) {
        this.rfqLogonGate = gate;
    }

    /// Returns the RFQ logon gate.
    ///
    /// @return the gate
    public RfqLogonGate rfqLogonGate() {
        return rfqLogonGate;
    }
}
