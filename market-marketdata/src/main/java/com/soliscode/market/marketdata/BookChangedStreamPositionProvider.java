package com.soliscode.market.marketdata;

/// Provides the current tail position of the BookChanged event stream.
///
/// Topology B: wraps ChronicleQueue.lastIndex().
/// Topology C: reads an Aeron Publication.position() counter.
/// Injected by market-app.
public interface BookChangedStreamPositionProvider {

    /// Returns the current tail position (last written index) of the BookChanged stream.
    ///
    /// @return the tail position of the stream
    long tailPosition();
}
