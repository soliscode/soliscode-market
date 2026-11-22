/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

import java.util.List;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;

/// SPI implemented by every market-data format the venue emits — including
/// the in-tree default plugin. F-037 design rationale + the full contract
/// live in `docs/system-design/features/037-sbe-market-data-feed/`.
///
/// Plugins are discovered at venue boot via `ServiceLoader` (Rule PLG-2).
/// External jars supply a class that implements this interface plus a
/// `META-INF/services/com.soliscode.market.marketdata.spi.MdSbeFormatPlugin`
/// entry naming the class.
///
/// ## Identity (Rule PLG-3)
///
/// `(formatId, schemaVersion)` MUST be unique across all loaded plugins.
/// Duplicates cause boot to fail with an error naming both jars.
///
/// ## Lifecycle
///
/// 1. Plugin instantiated by `ServiceLoader` (no-arg constructor).
/// 2. Registry calls {@link #formatId()}, {@link #schemaVersion()},
///    {@link #channels()}, {@link #router()} during validation.
/// 3. Registry calls {@link #start()} when the MD subsystem comes
///    online. Plugin opens transport bindings here.
/// 4. Matching dispatch thread invokes {@link #onBookChanged} /
///    {@link #onBookDelta} / {@link #onTrade} / {@link #onSecurityState}
///    / {@link #onSystemEvent} for each event.
/// 5. Registry calls {@link #stop()} at venue shutdown.
///
/// ## Threading + allocation rules (Rule PLG-5)
///
/// Callback methods are invoked on the matching dispatch thread.
/// Implementations MUST be allocation-free on the hot path (encode-once-
/// into-pre-allocated-buffer-then-publish) and MUST NOT block. Long-
/// running work (TCP retransmission service replies, snapshot refresh
/// loops) MUST be off-loaded to a dedicated thread the plugin starts in
/// {@link #start()}.
///
/// Exceptions thrown from callbacks are caught by the dispatcher (Rule
/// PLG-6); they do not affect other plugins. The plugin will see a
/// `WARN` log naming the plugin id + event seqNum; repeated failures
/// raise an admin alert.
public interface MdSbeFormatPlugin {

    /// Stable plugin identity. Convention: lowercase-dotted-segments.
    /// Examples: `venue.default.v1`, `acme.itch.v1`, `bbo.fast.v2`.
    ///
    /// @return non-null, non-empty string
    String formatId();

    /// Schema version. Distinct `(formatId, schemaVersion)` pairs may
    /// coexist; duplicates fail boot per Rule PLG-3. Positive integer.
    ///
    /// @return version >= 1
    int schemaVersion();

    /// Channels this plugin owns. Each binding declares its transport
    /// (Aeron multicast / TCP / IPC / file), its logical channel name,
    /// and its per-channel sequence-number counter. The in-tree
    /// default plugin returns one binding (the live channel) in
    /// Phase 1; A/B (Phase 2) returns two; snapshot channel (Phase 2)
    /// adds a third.
    ///
    /// @return non-null, possibly empty list. Plugins that return an
    ///         empty list are registered for lifecycle but do not
    ///         participate in the publish path — useful for testing
    ///         the dispatcher in isolation.
    List<MdSbeChannelBinding> channels();

    /// Instrument routing: which channel carries which instrumentId.
    /// In-tree default returns "everything → channel-0"; sharded
    /// plugins return arbitrary mappings.
    ///
    /// @return non-null
    MdSbeInstrumentRouter router();

    // --- Lifecycle ---------------------------------------------------

    /// Called after channel bindings are resolved and before the first
    /// callback dispatch. Plugins open transports (Aeron Publications,
    /// TCP listeners) here. Implementations MUST be idempotent against
    /// double-`start` (the registry calls start exactly once, but
    /// defensive guards are good practice).
    ///
    /// May throw to signal "this plugin cannot run": the registry logs
    /// the failure and continues with the other plugins (Rule PLG-6).
    ///
    /// @throws Exception if the plugin cannot start (e.g. transport open fails)
    void start() throws Exception;

    /// Called at venue shutdown. Plugins close transports + release
    /// resources here. MUST be safe to call from a shutdown hook.
    void stop();

    // --- Matching-event callbacks ------------------------------------
    // All callbacks invoked on the matching dispatch thread.
    // Per Rule PLG-5, MUST be allocation-free and MUST NOT block.

    /// Full snapshot of an instrument's book. Plugins typically encode
    /// this as their `SnapshotFullRefresh` (or equivalent) wire message.
    /// Source: matching layer's `BookChanged` event (every book-changing
    /// command emits one).
    ///
    /// @param event the matching-layer event reference; valid only for
    ///              the duration of the callback (do not retain).
    void onBookChanged(BookChanged event);

    /// Periodic full-state snapshot, intended for a separate "snapshot"
    /// channel that subscribers use to recover from mid-stream gaps or
    /// to bootstrap a late join (F-037 Phase 2; T-0099 N5).
    ///
    /// **Distinct from `onBookChanged`.** `onBookChanged` is invoked on
    /// the matching dispatch thread for every book-changing command, and
    /// publishes to the live channel. `onSnapshotRefresh` is invoked on
    /// the plugin's own snapshot-refresh thread (the venue's
    /// {@code SnapshotRefresher}, which iterates every active instrument
    /// every {@code snapshot.refresh-interval-seconds}), and publishes to
    /// a different (snapshot) channel. The two paths share the encoder
    /// shape but must use independent encode buffers / encoder flyweights
    /// since they run on different threads.
    ///
    /// **Default no-op.** Plugins that do not implement a separate
    /// snapshot channel return immediately. The
    /// {@code SnapshotRefresher} treats this as "snapshot refresh not
    /// supported by this plugin" and skips it.
    ///
    /// @param event the matching-layer snapshot reference (sourced via
    ///              the {@link MdSbeSnapshotProvider} SPI); valid only for the
    ///              duration of the callback (do not retain).
    default void onSnapshotRefresh(final BookChanged event) {
        // No-op default — only F-037 SBE Default Plugin implements this
        // in T-0099 N5; other plugins ignore it until they wire their
        // own snapshot channel.
    }

    /// Incremental change between the prior book state and the current
    /// state. Plugins typically encode this as their `IncrementalRefresh`
    /// (or equivalent) wire message. Source: matching layer's
    /// `BookDelta` event (emitted alongside `BookChanged` for delta-
    /// capable subscribers).
    ///
    /// @param event the matching-layer event reference; valid only for
    ///              the duration of the callback (do not retain).
    void onBookDelta(BookDelta event);

    /// Public trade print. Source: matching layer's fill events,
    /// translated by the M4 dispatcher into `MdSbeTrade`.
    ///
    /// @param trade the trade value object; safe to retain (record).
    void onTrade(MdSbeTrade trade);

    /// Per-instrument trading-state transition (halt, suspend, resume,
    /// auction phase change). Source: admin commands + auction state
    /// machine, translated by the M4 dispatcher.
    ///
    /// @param event the state-transition event; safe to retain (record).
    void onSecurityState(MdSbeSecurityStateEvent event);

    /// Venue-wide event (session start/end, market state transition).
    /// Source: trading scheduler + admin commands, translated by the
    /// M4 dispatcher.
    ///
    /// @param event the system event; safe to retain (record).
    void onSystemEvent(MdSbeSystemEvent event);
}
