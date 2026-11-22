/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.api.BookSnapshotProvider;

/// ADR 041 / ADR-028 (T-0092) — the matching layer's [BookSnapshotProvider]: one instrument's
/// complete matching state (its book in time priority, stops, All-Or-None orders, pegs, the auction
/// in progress, its trading state and closing price: [InstrumentProcessor]'s snapshot section) at
/// the last command applied.
///
/// In a matching cluster the shard's service calls it when it applies the command that starts a
/// migration, so every member copies the instrument at the same command, and the copy goes to the
/// target shard on the output stream in chunks, written in the background: the matching thread only
/// writes the section into a buffer. [MatchingInstruments#restoreInstrument] restores it on the
/// target.
///
/// Thread safety: the matching thread only, between commands.
public final class InstrumentBookSnapshots implements BookSnapshotProvider {

    private final MatchingInstruments instruments;
    private final SnapshotBuffer buffer = SnapshotBuffer.forWriting();

    /// Creates the provider over a shard's instruments.
    ///
    /// @param instrumentsArg the shard's instruments
    public InstrumentBookSnapshots(final MatchingInstruments instrumentsArg) {
        this.instruments = instrumentsArg;
    }

    /// Captures one instrument at the last command applied ([MatchingInstruments#lastSequence]).
    ///
    /// @param instrumentId the instrument
    /// @return its state
    /// @throws IllegalStateException if the instrument is not on this shard, or is a shadow
    @Override
    public Snapshot snapshot(final int instrumentId) {
        if (instruments.isShadow(instrumentId)) {
            throw new IllegalStateException("Instrument " + instrumentId + " is still moving to this shard");
        }
        buffer.reset(false);
        if (!instruments.writeInstrument(instrumentId, buffer)) {
            throw new IllegalStateException("Instrument " + instrumentId + " is not on this shard");
        }
        return new Snapshot(instrumentId, instruments.lastSequence(), buffer.toByteArray());
    }
}
