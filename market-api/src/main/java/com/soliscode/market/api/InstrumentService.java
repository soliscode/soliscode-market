/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Collection;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/// Runtime-mutable registry of trading instruments.
///
/// Manages both the static configuration of each instrument (tick size, price
/// bounds, lot size, trading mode, price band settings) and its operator-
/// controlled dynamic state (`halted`, `suspended`).
///
/// All mutations are validated at ingress, propagated to relay processes via
/// the `AdminBroadcastChannel`, and applied synchronously on the command-drain
/// thread. Reads are lock-free and safe from any thread.
///
/// **Threading contract.** Listener callbacks fire synchronously on the
/// command-drain thread. Listeners must be fast and non-blocking; do not
/// call back into the service from within a listener.
///
/// **Lookup semantics.** `findInstrument` / `findInstrumentBySymbol` return
/// `Optional.empty()` for unknown instruments. `resolveInstrumentId(symbol)`
/// returns `-1` for unknown symbols.
public interface InstrumentService {

    // --- Reads ---

    /// Returns the instrument with the given id, or empty if unknown.
    ///
    /// @param instrumentId the instrument identifier
    /// @return the instrument, or empty
    Optional<Instrument> findInstrument(int instrumentId);

    /// Returns the instrument with the given FIX Symbol, or empty if unknown.
    ///
    /// @param symbol the FIX Symbol (tag 55)
    /// @return the instrument, or empty
    Optional<Instrument> findInstrumentBySymbol(String symbol);

    /// Returns the instrument a SecurityID (48) and SecurityIDSource (22) identify, or empty if
    /// none does (Feature 041). The default scans [#allInstruments]; the in-memory service
    /// overrides it with an index.
    ///
    /// @param source     the SecurityIDSource
    /// @param securityId the SecurityID
    /// @return the instrument, or empty
    default Optional<Instrument> findInstrumentBySecurityId(final SecurityIdSource source,
            final String securityId) {
        for (final Instrument i : allInstruments()) {
            if (source == i.reference().securityIdSource() && securityId.equals(i.reference().securityId())) {
                return Optional.of(i);
            }
        }
        return Optional.empty();
    }

    /// Returns an immutable snapshot of all instruments.
    ///
    /// @return snapshot of the current instrument map
    Collection<Instrument> allInstruments();

    /// Resolves a FIX Symbol (tag 55) to an internal `instrumentId`.
    /// Returns `-1` for unknown symbols.
    ///
    /// @param symbol the FIX Symbol (tag 55)
    /// @return the instrument identifier, or `-1` if unknown
    int resolveInstrumentId(String symbol);

    // --- Writes ---

    /// Creates a new instrument. The request is validated at ingress (id
    /// unique, symbol unique, tickSize and lotSize positive); on success the
    /// `CREATE_INSTRUMENT` command is published to the broadcast log. The
    /// returned future completes once the record has been applied locally.
    ///
    /// @param request the instrument specification
    /// @param who     the authenticated principal
    /// @param reason  mandatory non-blank reason for audit
    /// @return the created instrument (populated with server-assigned timestamps)
    CompletableFuture<Instrument> createInstrument(NewInstrumentRequest request,
                                                   Principal who, String reason);

    /// Applies a partial update to an existing instrument. Only fields present
    /// in `update` are modified; halted/suspended state is not touched.
    ///
    /// @param instrumentId the instrument to update
    /// @param update       partial-update DTO (nullable fields = unchanged)
    /// @param who          the authenticated principal
    /// @param reason       mandatory non-blank reason for audit
    /// @return the updated instrument
    CompletableFuture<Instrument> updateInstrument(int instrumentId, InstrumentUpdate update,
                                                   Principal who, String reason);

    /// Halts trading on the instrument. `PreTradeValidator` rejects new orders
    /// for this instrument until `resumeInstrument` is called.
    ///
    /// @param instrumentId the instrument to halt
    /// @param who          the authenticated principal
    /// @param reason       mandatory non-blank reason for audit
    /// @return future completing once the halt has been applied
    CompletableFuture<Void> haltInstrument(int instrumentId, Principal who, String reason);

    /// Clears the halted flag on the instrument, resuming normal order flow.
    ///
    /// @param instrumentId the instrument to resume
    /// @param who          the authenticated principal
    /// @param reason       mandatory non-blank reason for audit
    /// @return future completing once the resume has been applied
    CompletableFuture<Void> resumeInstrument(int instrumentId, Principal who, String reason);

    /// Suspends the instrument. New orders are rejected with reason
    /// "Instrument suspended". Distinct from halt — suspensions are
    /// longer-term regulatory or operational holds.
    ///
    /// @param instrumentId the instrument to suspend
    /// @param who          the authenticated principal
    /// @param reason       mandatory non-blank reason for audit
    /// @return future completing once the suspension has been applied
    CompletableFuture<Void> suspendInstrument(int instrumentId, Principal who, String reason);

    /// Clears the suspended flag on the instrument.
    ///
    /// @param instrumentId the instrument to unsuspend
    /// @param who          the authenticated principal
    /// @param reason       mandatory non-blank reason for audit
    /// @return future completing once the unsuspend has been applied
    CompletableFuture<Void> unsuspendInstrument(int instrumentId, Principal who, String reason);

    // --- Listener registration ---

    /// Register a listener for instrument-created events.
    ///
    /// @param listener callback invoked after `CREATE_INSTRUMENT` applies locally
    void onInstrumentCreated(InstrumentCreatedListener listener);

    /// Register a listener for instrument-updated events (config changes only).
    ///
    /// @param listener callback invoked after `UPDATE_INSTRUMENT` applies locally
    void onInstrumentUpdated(InstrumentUpdatedListener listener);

    /// Register a listener for instrument-halted events.
    ///
    /// @param listener callback invoked after `HALT_INSTRUMENT_SERVICE` applies locally
    void onInstrumentHalted(InstrumentHaltedListener listener);

    /// Register a listener for instrument-resumed events.
    ///
    /// @param listener callback invoked after `RESUME_INSTRUMENT_SERVICE` applies locally
    void onInstrumentResumed(InstrumentResumedListener listener);

    /// Register a listener for instrument-suspended events.
    ///
    /// @param listener callback invoked after `SUSPEND_INSTRUMENT_SERVICE` applies locally
    void onInstrumentSuspended(InstrumentSuspendedListener listener);

    /// Register a listener for instrument-unsuspended events.
    ///
    /// @param listener callback invoked after `UNSUSPEND_INSTRUMENT_SERVICE` applies locally
    void onInstrumentUnsuspended(InstrumentUnsuspendedListener listener);

    // --- Listener functional interfaces ---

    /// Notified after a new instrument has been created.
    @FunctionalInterface
    interface InstrumentCreatedListener {
        /// Invoked after a new instrument has been created locally.
        ///
        /// @param instrument the newly created instrument
        /// @param by         the principal that initiated the change
        void onInstrumentCreated(Instrument instrument, Principal by);
    }

    /// Notified after an instrument config update has been applied.
    /// `previous` holds the pre-update snapshot; `current` the post-update.
    @FunctionalInterface
    interface InstrumentUpdatedListener {
        /// Invoked after an instrument config update has been applied locally.
        ///
        /// @param previous the pre-update snapshot
        /// @param current  the post-update snapshot
        /// @param by       the principal that initiated the change
        void onInstrumentUpdated(Instrument previous, Instrument current, Principal by);
    }

    /// Notified after an instrument has been halted.
    @FunctionalInterface
    interface InstrumentHaltedListener {
        /// Invoked after an instrument has been halted locally.
        ///
        /// @param instrument the halted instrument
        /// @param by         the principal that initiated the change
        /// @param reason     the operator-supplied halt reason
        void onInstrumentHalted(Instrument instrument, Principal by, String reason);
    }

    /// Notified after an instrument has been resumed from halt.
    @FunctionalInterface
    interface InstrumentResumedListener {
        /// Invoked after an instrument has been resumed from halt locally.
        ///
        /// @param instrument the resumed instrument
        /// @param by         the principal that initiated the change
        /// @param reason     the operator-supplied resume reason
        void onInstrumentResumed(Instrument instrument, Principal by, String reason);
    }

    /// Notified after an instrument has been suspended.
    @FunctionalInterface
    interface InstrumentSuspendedListener {
        /// Invoked after an instrument has been suspended locally.
        ///
        /// @param instrument the suspended instrument
        /// @param by         the principal that initiated the change
        /// @param reason     the operator-supplied suspend reason
        void onInstrumentSuspended(Instrument instrument, Principal by, String reason);
    }

    /// Notified after an instrument has been unsuspended.
    @FunctionalInterface
    interface InstrumentUnsuspendedListener {
        /// Invoked after an instrument has been unsuspended locally.
        ///
        /// @param instrument the unsuspended instrument
        /// @param by         the principal that initiated the change
        /// @param reason     the operator-supplied unsuspend reason
        void onInstrumentUnsuspended(Instrument instrument, Principal by, String reason);
    }
}
