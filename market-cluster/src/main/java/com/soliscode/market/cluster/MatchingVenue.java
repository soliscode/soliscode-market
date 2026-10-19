package com.soliscode.market.cluster;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Transport;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.matching.MatchingInstruments;

/// ADR 041 — the matching state one cluster member runs: the instruments of its shard, and the
/// admin processor that holds the bustable-fill index. Built fresh on every member by a [Factory],
/// with every processor sending its events to the member's output stream.
///
/// @param instruments the instruments
/// @param admin the admin processor, or `null`
public record MatchingVenue(MatchingInstruments instruments, @Nullable AdminCommandProcessor admin) {

    /// Builds a member's venue. In production, `market-app` builds it from the venue's configuration;
    /// the spike builds it from a test fixture.
    @FunctionalInterface
    public interface Factory {

        /// Builds an empty venue whose processors send every event to `output`.
        ///
        /// @param output the transport the processors send their events to (in place of the session
        ///        transports); typed as the matching side's session transports are
        /// @return the venue
        MatchingVenue create(Transport<Object, Object> output);
    }
}
