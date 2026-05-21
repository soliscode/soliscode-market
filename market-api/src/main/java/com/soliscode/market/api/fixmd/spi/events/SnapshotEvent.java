package com.soliscode.market.api.fixmd.spi.events;

import java.util.OptionalInt;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BookChanged;

/// Read-only view handed to
/// [com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin#encodeSnapshotFullRefreshBody]
/// when the platform needs a full-refresh body for one subscriber.
public interface SnapshotEvent {

    /// Returns the instrument identifier this snapshot covers.
    ///
    /// @return the instrument ID
    int instrumentId();

    /// Returns the FIX `Symbol (55)` string for the instrument. Plugins that
    /// emit `Symbol` (FIX 4.4) write this value directly to the wire; plugins
    /// that emit `SecurityID (48)` use [#instrumentId()] instead.
    ///
    /// @return the instrument symbol; never `null`
    CharSequence symbol();

    /// Returns the per-instrument monotonic `RptSeq` value to emit on the wire
    /// (FIX tag 83).
    ///
    /// @return the report sequence number
    long rptSeq();

    /// Returns a level-indexed read-only view of the bid and ask depth at the time
    /// the event was published. The returned view is a flyweight and MUST NOT be
    /// retained past the SPI call return.
    ///
    /// @return the depth view
    BookChanged depth();

    /// Returns the event-emit time in nanoseconds since the Unix epoch (not the
    /// framing time).
    ///
    /// @return the sending-time timestamp
    long sendingTimeNanos();

    /// Returns the FIX `SecurityTradingStatus (326)` value packed as an `int` when
    /// this snapshot is being dispatched as part of a halt or end-of-day cycle;
    /// empty otherwise. The encoder casts the value back to `char` when emitting it.
    ///
    /// @return the halt-status code, or empty if not a halt-time snapshot
    OptionalInt haltStatus();

    /// Returns the opaque plugin-local subscription state previously produced by
    /// [com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin#parseDialectMdReqExtensions],
    /// or `null` if the plugin returned `null` at subscription time.
    ///
    /// @return the per-subscription plugin state, or `null`
    @Nullable Object pluginLocalState();
}
