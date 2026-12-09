/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.venue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.eventfeed.EventId;
import com.soliscode.market.eventfeed.Projection;
import com.soliscode.market.eventfeed.StatefulProjection;
import com.soliscode.market.eventfeed.audit.AdminAuditProjection;
import com.soliscode.market.eventfeed.market.BookProjection;
import com.soliscode.market.eventfeed.market.TradeStatsProjection;
import com.soliscode.market.eventfeed.reference.AdminSnapshotSource;
import com.soliscode.market.eventfeed.reference.ReferenceDataProjection;
import com.soliscode.market.eventfeed.reference.ReferenceEntities;
import com.soliscode.market.eventfeed.source.CommandLogRecord;
import com.soliscode.market.eventfeed.state.InstrumentStatusProjection;
import com.soliscode.market.eventfeed.state.KillSwitchProjection;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;
import com.soliscode.market.transport.chronicle.BookChangedLogRecord;
import com.soliscode.market.transport.codec.sbe.SbeCodec;

/// The projections to run over each venue source (ADR-037 §3). Both outputs —
/// the Kafka output (T-0197) and the WebUI venue plugin (T-0198) — build their
/// runtime from the same set, so their rows match.
///
/// [#standard] is the production set. It grows as the projection tasks land:
/// #189 reference data, #190 instrument status and kill switch, #191 book and trade stats.
///
/// @param commandLog projections over the command log
/// @param eventLog projections over the event log
/// @param bookChanged projections over the book-changed log
/// @param adminBroadcast projections over the admin broadcast
/// @param rfqEvents projections over RFQ's output (T-0307; T-0617)
/// @param stateful projections whose state is saved with the checkpoint (T-0197)
public record VenueProjections(
        List<Projection<? super CommandLogRecord>> commandLog,
        List<Projection<? super MatchingEvent>> eventLog,
        List<Projection<? super BookChangedLogRecord>> bookChanged,
        List<Projection<? super AdminBroadcastFrame.Decoded>> adminBroadcast,
        List<Projection<? super RfqEvent>> rfqEvents,
        List<StatefulProjection> stateful) {

    /// `book` levels per side (ADR-037 open question 3).
    public static final int BOOK_DEPTH = 10;
    /// Conflation interval of `book` and `trade-stats` (ADR-037 open question 2: ~1 s freshness).
    public static final long CONFLATION_INTERVAL_MILLIS = 250L;
    /// Recent fills `trade-stats` keeps for busts and corrections.
    public static final int TRADE_FILL_HISTORY = 1 << 18;

    /// T-0195: every state entity the [#standard] projections emit (not `feed-status`, the feed's own):
    /// what an output's tables can be bound to.
    public static final List<String> STANDARD_STATE_ENTITIES = List.of(ReferenceEntities.INSTRUMENTS,
            ReferenceEntities.INSTRUMENT_GROUPS, ReferenceEntities.FIRMS, ReferenceEntities.ACCOUNTS,
            ReferenceEntities.SESSIONS, ReferenceEntities.CONFIG, InstrumentStatusProjection.ENTITY,
            KillSwitchProjection.ENTITY, BookProjection.ENTITY, TradeStatsProjection.ENTITY);

    /// Copies each list defensively.
    ///
    /// @param commandLog projections over the command log
    /// @param eventLog projections over the event log
    /// @param bookChanged projections over the book-changed log
    /// @param adminBroadcast projections over the admin broadcast
    /// @param rfqEvents projections over RFQ's output
    /// @param stateful projections whose state is saved with the checkpoint
    public VenueProjections {
        commandLog = List.copyOf(commandLog);
        eventLog = List.copyOf(eventLog);
        bookChanged = List.copyOf(bookChanged);
        adminBroadcast = List.copyOf(adminBroadcast);
        rfqEvents = List.copyOf(rfqEvents);
        stateful = List.copyOf(stateful);
    }

    /// Returns the production projection set for a venue on the default (SBE) command codec.
    ///
    /// @param adminSnapshots the venue's admin REST API for the reference-data resync, or `null` to
    ///        build reference tables from the admin broadcast alone (YAML boot seeds then missing)
    /// @param clock epoch-millis clock
    /// @return the production projection set
    public static VenueProjections standard(final @Nullable AdminSnapshotSource adminSnapshots,
            final LongSupplier clock) {
        return standard(adminSnapshots, new SbeCodec(), clock);
    }

    /// Returns the production projection set.
    ///
    /// @param adminSnapshots the venue's admin REST API for the reference-data resync, or `null` to
    ///        build reference tables from the admin broadcast alone (YAML boot seeds then missing)
    /// @param commandCodec the venue's command-log codec (`market.codec.type`)
    /// @param clock epoch-millis clock
    /// @return the production projection set
    public static VenueProjections standard(final @Nullable AdminSnapshotSource adminSnapshots,
            final Codec<MatchingCommand, MatchingEvent> commandCodec, final LongSupplier clock) {
        return standard(adminSnapshots, commandCodec, clock, EventId.Current.NONE);
    }

    /// T-0617 (ADR 067, section 8): the production set, with RFQ's records known by the identities its output's
    /// source gives.
    ///
    /// @param adminSnapshots the venue's admin REST API for the reference-data resync, or `null`
    /// @param commandCodec the venue's command-log codec (`market.codec.type`)
    /// @param clock epoch-millis clock
    /// @param rfqEventIds the identity of each RFQ output record as it is projected
    /// @return the production projection set
    public static VenueProjections standard(final @Nullable AdminSnapshotSource adminSnapshots,
            final Codec<MatchingCommand, MatchingEvent> commandCodec, final LongSupplier clock,
            final EventId.Current rfqEventIds) {
        ReferenceDataProjection referenceData = new ReferenceDataProjection(adminSnapshots, clock);
        InstrumentStatusProjection instrumentStatus = new InstrumentStatusProjection(clock);
        KillSwitchProjection killSwitch = new KillSwitchProjection(commandCodec, clock);
        BookProjection book = new BookProjection(BOOK_DEPTH, CONFLATION_INTERVAL_MILLIS, clock);
        TradeStatsProjection tradeStats = new TradeStatsProjection(commandCodec, CONFLATION_INTERVAL_MILLIS,
                TRADE_FILL_HISTORY, clock).rfqEventIds(rfqEventIds);
        return builder()
                .adminBroadcast(referenceData)
                .adminBroadcast(new AdminAuditProjection())
                .eventLog(instrumentStatus)
                .commandLog(killSwitch.commandLog())
                .eventLog(killSwitch.eventLog())
                .bookChanged(book)
                .commandLog(tradeStats.commandLog())
                .eventLog(tradeStats.eventLog())
                .rfqEvents(tradeStats.rfqEvents())
                .stateful(referenceData)
                .stateful(instrumentStatus)
                .stateful(killSwitch)
                .stateful(book)
                .stateful(tradeStats)
                .build();
    }

    /// T-0524 (ADR 063, section 4): the production set over a matching cluster's output. The event-log list runs over
    /// the shards' output events (no command log: fills carry their instrument and side, and the kill-switch rows
    /// come from the acknowledgements alone); the book-changed list over the books the output's market data makes.
    ///
    /// @param adminSnapshots the venue's admin REST API for the reference-data resync, or `null`
    /// @param clock epoch-millis clock
    /// @param eventIds the identity of each output record as it is projected
    /// @return the set
    public static VenueProjections standardForOutput(final @Nullable AdminSnapshotSource adminSnapshots,
            final LongSupplier clock, final EventId.Current eventIds) {
        return standardForOutput(adminSnapshots, clock, eventIds, EventId.Current.NONE);
    }

    /// T-0617 (ADR 067, section 8): the production set over a matching cluster's output and RFQ's.
    ///
    /// @param adminSnapshots the venue's admin REST API for the reference-data resync, or `null`
    /// @param clock epoch-millis clock
    /// @param eventIds the identity of each matching output record as it is projected
    /// @param rfqEventIds the identity of each RFQ output record as it is projected
    /// @return the set
    public static VenueProjections standardForOutput(final @Nullable AdminSnapshotSource adminSnapshots,
            final LongSupplier clock, final EventId.Current eventIds, final EventId.Current rfqEventIds) {
        ReferenceDataProjection referenceData = new ReferenceDataProjection(adminSnapshots, clock);
        InstrumentStatusProjection instrumentStatus = new InstrumentStatusProjection(clock);
        KillSwitchProjection killSwitch = new KillSwitchProjection(new SbeCodec(), clock);
        BookProjection book = new BookProjection(BOOK_DEPTH, CONFLATION_INTERVAL_MILLIS, clock);
        TradeStatsProjection tradeStats = new TradeStatsProjection(new SbeCodec(), CONFLATION_INTERVAL_MILLIS,
                TRADE_FILL_HISTORY, clock).eventIds(eventIds).rfqEventIds(rfqEventIds);
        return builder()
                .adminBroadcast(referenceData)
                .adminBroadcast(new AdminAuditProjection())
                .eventLog(instrumentStatus)
                .eventLog(killSwitch.outputLog())
                .eventLog(tradeStats.outputLog())
                .bookChanged(book)
                .rfqEvents(tradeStats.rfqEvents())
                .stateful(referenceData)
                .stateful(instrumentStatus)
                .stateful(killSwitch)
                .stateful(book)
                .stateful(tradeStats)
                .build();
    }

    /// Returns a builder for a custom set, e.g. for tests.
    ///
    /// @return a builder with no projections
    public static Builder builder() {
        return new Builder();
    }

    /// Builds a [VenueProjections].
    public static final class Builder {

        private final List<Projection<? super CommandLogRecord>> commandLog = new ArrayList<>();
        private final List<Projection<? super MatchingEvent>> eventLog = new ArrayList<>();
        private final List<Projection<? super BookChangedLogRecord>> bookChanged = new ArrayList<>();
        private final List<Projection<? super AdminBroadcastFrame.Decoded>> adminBroadcast = new ArrayList<>();
        private final List<Projection<? super RfqEvent>> rfqEvents = new ArrayList<>();
        private final List<StatefulProjection> stateful = new ArrayList<>();

        private Builder() {
        }

        /// Adds a command-log projection.
        ///
        /// @param projection the projection
        /// @return this builder
        public Builder commandLog(final Projection<? super CommandLogRecord> projection) {
            commandLog.add(projection);
            return this;
        }

        /// Adds an event-log projection.
        ///
        /// @param projection the projection
        /// @return this builder
        public Builder eventLog(final Projection<? super MatchingEvent> projection) {
            eventLog.add(projection);
            return this;
        }

        /// Adds a book-changed-log projection.
        ///
        /// @param projection the projection
        /// @return this builder
        public Builder bookChanged(final Projection<? super BookChangedLogRecord> projection) {
            bookChanged.add(projection);
            return this;
        }

        /// Adds an admin-broadcast projection.
        ///
        /// @param projection the projection
        /// @return this builder
        public Builder adminBroadcast(final Projection<? super AdminBroadcastFrame.Decoded> projection) {
            adminBroadcast.add(projection);
            return this;
        }

        /// T-0307: adds an RFQ-event-journal projection.
        ///
        /// @param projection the projection
        /// @return this builder
        public Builder rfqEvents(final Projection<? super RfqEvent> projection) {
            rfqEvents.add(projection);
            return this;
        }

        /// T-0197: adds a projection whose state is saved with the checkpoint.
        ///
        /// @param projection the projection
        /// @return this builder
        public Builder stateful(final StatefulProjection projection) {
            stateful.add(projection);
            return this;
        }

        /// Returns the projection set.
        ///
        /// @return the projection set
        public VenueProjections build() {
            return new VenueProjections(commandLog, eventLog, bookChanged, adminBroadcast, rfqEvents, stateful);
        }
    }
}
