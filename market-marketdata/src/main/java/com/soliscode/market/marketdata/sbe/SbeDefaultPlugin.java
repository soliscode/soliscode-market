/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.agrona.ExpandableArrayBuffer;
import org.agrona.MutableDirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.marketdata.sbe.v1.generated.IncrementalRefreshEncoder;
import com.soliscode.market.marketdata.sbe.v1.generated.MessageHeaderEncoder;
import com.soliscode.market.marketdata.sbe.v1.generated.SecurityState;
import com.soliscode.market.marketdata.sbe.v1.generated.SecurityStatusEncoder;
import com.soliscode.market.marketdata.sbe.v1.generated.Side;
import com.soliscode.market.marketdata.sbe.v1.generated.SnapshotFullRefreshEncoder;
import com.soliscode.market.marketdata.sbe.v1.generated.SystemEventCode;
import com.soliscode.market.marketdata.sbe.v1.generated.SystemEventEncoder;
import com.soliscode.market.marketdata.sbe.v1.generated.TradeMechanism;
import com.soliscode.market.marketdata.sbe.v1.generated.TradeReportEncoder;
import com.soliscode.market.marketdata.sbe.v1.generated.UpdateAction;
import com.soliscode.market.marketdata.spi.MdSbeChannelBinding;
import com.soliscode.market.marketdata.spi.MdSbeFormatPlugin;
import com.soliscode.market.marketdata.spi.MdSbeInstrumentRouter;
import com.soliscode.market.marketdata.spi.MdSbeSecurityState;
import com.soliscode.market.marketdata.spi.MdSbeSecurityStateEvent;
import com.soliscode.market.marketdata.spi.MdSbeSystemEvent;
import com.soliscode.market.marketdata.spi.MdSbeTrade;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

/// In-tree default {@link MdSbeFormatPlugin} that emits the F-037 v1 SBE
/// schema. Encodes-once into a thread-local pre-allocated buffer and
/// publishes via the configured {@link MdSbeChannelBinding}.
///
/// **Milestone scope.** M3 lands the encoder logic against an
/// {@link InMemoryChannelBinding}; M5 replaces it with an Aeron-multicast
/// binding. The encoding code path is unchanged across milestones.
///
/// **Threading.** Callbacks fire on the matching dispatch thread; the
/// encode buffer is per-instance (one matching thread today). When
/// matching scales out to multiple threads, swap to `ThreadLocal`.
///
/// **Encoder buffer size.** 8 KB default — fits a 50-level snapshot
/// (~30 bytes per side × 50 = 3000 bytes) plus header. Configurable
/// via the constructor argument.
public final class SbeDefaultPlugin implements MdSbeFormatPlugin {

    /// Stable identity. Bumping to v2 means a new schema; v1 stays
    /// available on a separate channel during the migration window.
    public static final String FORMAT_ID = "venue.default";
    /// Schema version of this plugin's SBE wire format — the version every
    /// message header carries, taken from the generated codec so the version
    /// the control plane advertises can never drift from the wire (schema
    /// version 2 since ADR 046 / T-0290: prices are a mantissa with exponent −9).
    public static final int SCHEMA_VERSION = MessageHeaderEncoder.SCHEMA_VERSION;

    /// Default per-plugin encode buffer size. 8 KB fits a 50-level
    /// snapshot per side comfortably.
    public static final int DEFAULT_ENCODE_BUFFER_BYTES = 8 * 1024;

    private static final Logger LOG = LoggerFactory.getLogger(SbeDefaultPlugin.class);

    private final MdSbeChannelBinding liveChannel;
    private final MdSbeInstrumentRouter router;
    private final MutableDirectBuffer encodeBuffer;
    private final AtomicBoolean started = new AtomicBoolean(false);
    /// Optional retransmission store. When non-null, every successful
    /// publish on the live channel also appends the encoded bytes to
    /// the store keyed by the same seqNum stamped on the wire.
    /// Phase 1 mode: null. Phase 2 wiring (T-0099 N4) provides it.
    private final @Nullable RingBufferRetransmissionStore retransmissionStore;

    /// Optional snapshot channel (T-0099 N5). When non-null, the
    /// `SnapshotRefresher` invokes {@link #onSnapshotRefresh(BookChanged)}
    /// on its own thread; the plugin encodes a `SnapshotFullRefresh` into
    /// the dedicated snapshot encode buffer and publishes on this channel.
    /// Independent from {@link #liveChannel}'s seqNum counter.
    private final @Nullable MdSbeChannelBinding snapshotChannel;

    /// Optional snapshot-channel retransmission store, mirroring
    /// {@link #retransmissionStore} for the snapshot channel.
    private final @Nullable RingBufferRetransmissionStore snapshotRetransmissionStore;

    /// Dedicated encode buffer for the snapshot-refresh thread. Allocated
    /// only when {@link #snapshotChannel} is non-null — ensures the
    /// snapshot thread never shares state with the matching thread's
    /// {@link #encodeBuffer}.
    private final @Nullable MutableDirectBuffer snapshotEncodeBuffer;

    // SBE encoder flyweights — re-used across calls. Per-thread when matching
    // becomes multi-threaded; for now matching dispatch is single-threaded.
    private final MessageHeaderEncoder header = new MessageHeaderEncoder();
    private final IncrementalRefreshEncoder incEnc = new IncrementalRefreshEncoder();
    private final SnapshotFullRefreshEncoder snapEnc = new SnapshotFullRefreshEncoder();
    private final TradeReportEncoder tradeEnc = new TradeReportEncoder();
    private final SecurityStatusEncoder statusEnc = new SecurityStatusEncoder();
    private final SystemEventEncoder sysEnc = new SystemEventEncoder();

    // Separate flyweights for the snapshot-refresh thread. The encoders are
    // stateful (they wrap and remember the current position); sharing them
    // across threads would race on the wrap state. Only used when
    // `snapshotChannel` is non-null.
    private final MessageHeaderEncoder snapshotHeader = new MessageHeaderEncoder();
    private final SnapshotFullRefreshEncoder snapshotRefreshEnc = new SnapshotFullRefreshEncoder();

    /// No-arg constructor for ServiceLoader discovery. Creates an
    /// `InMemoryChannelBinding` named `live` — production deployments
    /// inject an Aeron-backed binding via M5's Spring wiring.
    public SbeDefaultPlugin() {
        this(new InMemoryChannelBinding("live", MdSbeTransportKind.AERON_MULTICAST),
             DEFAULT_ENCODE_BUFFER_BYTES);
    }

    /// Constructor used by tests + production wiring to inject a
    /// specific channel binding and buffer size; no retransmission
    /// store (Phase 1 mode).
    ///
    /// @param liveChannelArg the channel to publish on
    /// @param encodeBufferBytes pre-allocated encode buffer size
    public SbeDefaultPlugin(final MdSbeChannelBinding liveChannelArg, final int encodeBufferBytes) {
        this(liveChannelArg, encodeBufferBytes, null);
    }

    /// Constructor accepting an optional retransmission store for the
    /// live channel; no snapshot channel (Phase 1 + Phase 2 N4 mode).
    ///
    /// @param liveChannelArg the channel to publish on
    /// @param encodeBufferBytes pre-allocated encode buffer size
    /// @param retransmissionStoreArg optional live-channel retransmission store
    public SbeDefaultPlugin(final MdSbeChannelBinding liveChannelArg,
                             final int encodeBufferBytes,
                             final @Nullable RingBufferRetransmissionStore retransmissionStoreArg) {
        this(liveChannelArg, encodeBufferBytes, retransmissionStoreArg, null, null);
    }

    /// Full constructor — accepts optional retransmission store, snapshot
    /// channel, and snapshot retransmission store (Phase 2 N5 mode).
    ///
    /// When {@code snapshotChannelArg} is non-null, the plugin reports it
    /// in {@link #channels()} and handles {@link #onSnapshotRefresh}
    /// (encoding `SnapshotFullRefresh` to a dedicated encode buffer +
    /// publishing on the snapshot channel + appending to the snapshot
    /// retransmission store when present).
    ///
    /// @param liveChannelArg the live channel to publish book events on
    /// @param encodeBufferBytes pre-allocated encode buffer size (each
    ///                          thread that publishes gets its own buffer
    ///                          sized to this value)
    /// @param retransmissionStoreArg optional live-channel retransmission store
    /// @param snapshotChannelArg optional snapshot channel
    /// @param snapshotRetransmissionStoreArg optional snapshot-channel
    ///                                       retransmission store; ignored
    ///                                       when `snapshotChannelArg` is null
    public SbeDefaultPlugin(final MdSbeChannelBinding liveChannelArg,
                             final int encodeBufferBytes,
                             final @Nullable RingBufferRetransmissionStore retransmissionStoreArg,
                             final @Nullable MdSbeChannelBinding snapshotChannelArg,
                             final @Nullable RingBufferRetransmissionStore
                                     snapshotRetransmissionStoreArg) {
        this.liveChannel = liveChannelArg;
        this.router = id -> liveChannelArg.channelName();
        this.encodeBuffer = new ExpandableArrayBuffer(encodeBufferBytes);
        this.retransmissionStore = retransmissionStoreArg;
        this.snapshotChannel = snapshotChannelArg;
        this.snapshotRetransmissionStore = snapshotChannelArg != null
                ? snapshotRetransmissionStoreArg
                : null;
        this.snapshotEncodeBuffer = snapshotChannelArg != null
                ? new ExpandableArrayBuffer(encodeBufferBytes)
                : null;
    }

    @Override
    public String formatId() {
        return FORMAT_ID;
    }

    @Override
    public int schemaVersion() {
        return SCHEMA_VERSION;
    }

    @Override
    public List<MdSbeChannelBinding> channels() {
        if (snapshotChannel == null) {
            return List.of(liveChannel);
        }
        return List.of(liveChannel, snapshotChannel);
    }

    @Override
    public MdSbeInstrumentRouter router() {
        return router;
    }

    @Override
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        LOG.info("SbeDefaultPlugin started: formatId={} v={} channel={}",
                FORMAT_ID, SCHEMA_VERSION, liveChannel.channelName());
    }

    @Override
    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        LOG.info("SbeDefaultPlugin stopped");
    }

    /// Returns the live channel binding. Test-only.
    ///
    /// @return the live channel binding
    public MdSbeChannelBinding liveChannel() {
        return liveChannel;
    }

    /// Returns the snapshot channel binding, or null if no snapshot
    /// channel was configured. Test-only.
    ///
    /// @return the snapshot channel binding, or null if none was configured
    public @Nullable MdSbeChannelBinding snapshotChannel() {
        return snapshotChannel;
    }

    /// Publish + (conditionally) append to the retransmission store.
    /// Single point of integration so all 5 encoder paths share the
    /// same publish-then-capture sequence.
    private void publishAndCapture(final long seqNum, final int length) {
        liveChannel.publish(encodeBuffer, 0, length);
        if (retransmissionStore != null) {
            retransmissionStore.append(seqNum, encodeBuffer, 0, length);
        }
    }

    // --- Encoders ------------------------------------------------------

    @Override
    public void onBookChanged(final BookChanged event) {
        long seqNum = liveChannel.nextSeqNum();
        snapEnc.wrapAndApplyHeader(encodeBuffer, 0, header)
                .seqNum(seqNum)
                .sendTime(System.nanoTime())
                .instrumentId(event.instrumentId())
                .lastBookSeqNo(event.sequenceNumber())
                .state(SecurityState.TRADING);

        SnapshotFullRefreshEncoder.BidsEncoder bids =
                snapEnc.bidsCount(event.bidLevelCount());
        for (int i = 0; i < event.bidLevelCount(); i++) {
            var entry = bids.next()
                    .level((short) i);
            entry.price().mantissa(event.bidPrice(i));
            entry.quantity(event.bidQuantity(i))
                    .orderCount(0);
        }
        SnapshotFullRefreshEncoder.AsksEncoder asks =
                snapEnc.asksCount(event.askLevelCount());
        for (int i = 0; i < event.askLevelCount(); i++) {
            var entry = asks.next()
                    .level((short) i);
            entry.price().mantissa(event.askPrice(i));
            entry.quantity(event.askQuantity(i))
                    .orderCount(0);
        }

        int length = MessageHeaderEncoder.ENCODED_LENGTH + snapEnc.encodedLength();
        publishAndCapture(seqNum, length);
    }

    /// T-0099 N5 — periodic snapshot refresh. Encodes a
    /// `SnapshotFullRefresh` into the dedicated snapshot encode buffer
    /// (not the live-channel one — this method runs on the
    /// `SnapshotRefresher` thread, while `onBookChanged` runs on the
    /// matching dispatch thread; sharing buffers would race).
    ///
    /// No-op when {@link #snapshotChannel} is null (plugin built without
    /// a snapshot channel — the `SnapshotRefresher` should not have been
    /// wired in that case).
    @Override
    public void onSnapshotRefresh(final BookChanged event) {
        if (snapshotChannel == null || snapshotEncodeBuffer == null) {
            return;
        }
        long seqNum = snapshotChannel.nextSeqNum();
        snapshotRefreshEnc.wrapAndApplyHeader(snapshotEncodeBuffer, 0, snapshotHeader)
                .seqNum(seqNum)
                .sendTime(System.nanoTime())
                .instrumentId(event.instrumentId())
                .lastBookSeqNo(event.sequenceNumber())
                .state(SecurityState.TRADING);

        SnapshotFullRefreshEncoder.BidsEncoder bids =
                snapshotRefreshEnc.bidsCount(event.bidLevelCount());
        for (int i = 0; i < event.bidLevelCount(); i++) {
            var entry = bids.next()
                    .level((short) i);
            entry.price().mantissa(event.bidPrice(i));
            entry.quantity(event.bidQuantity(i))
                    .orderCount(0);
        }
        SnapshotFullRefreshEncoder.AsksEncoder asks =
                snapshotRefreshEnc.asksCount(event.askLevelCount());
        for (int i = 0; i < event.askLevelCount(); i++) {
            var entry = asks.next()
                    .level((short) i);
            entry.price().mantissa(event.askPrice(i));
            entry.quantity(event.askQuantity(i))
                    .orderCount(0);
        }

        int length = MessageHeaderEncoder.ENCODED_LENGTH + snapshotRefreshEnc.encodedLength();
        snapshotChannel.publish(snapshotEncodeBuffer, 0, length);
        if (snapshotRetransmissionStore != null) {
            snapshotRetransmissionStore.append(seqNum, snapshotEncodeBuffer, 0, length);
        }
    }

    @Override
    public void onBookDelta(final BookDelta event) {
        long seqNum = liveChannel.nextSeqNum();
        incEnc.wrapAndApplyHeader(encodeBuffer, 0, header)
                .seqNum(seqNum)
                .sendTime(System.nanoTime())
                .instrumentId(event.instrumentId())
                .bookSeqNo(event.sequenceNumber());

        IncrementalRefreshEncoder.EntriesEncoder entries =
                incEnc.entriesCount(event.entryCount());
        for (int i = 0; i < event.entryCount(); i++) {
            var entry = entries.next()
                    .side(event.side(i) == 0 ? Side.BUY : Side.SELL)
                    .action(actionFromWire(event.updateAction(i)))
                    .level((short) 0);  // BookDelta doesn't carry level; subscriber re-derives
            entry.price().mantissa(event.price(i));
            entry.quantity(event.quantity(i));
        }

        int length = MessageHeaderEncoder.ENCODED_LENGTH + incEnc.encodedLength();
        publishAndCapture(seqNum, length);
    }

    @Override
    public void onTrade(final MdSbeTrade trade) {
        long seqNum = liveChannel.nextSeqNum();
        tradeEnc.wrapAndApplyHeader(encodeBuffer, 0, header)
                .seqNum(seqNum)
                .sendTime(System.nanoTime())
                .instrumentId(trade.instrumentId())
                .tradeId(trade.tradeId())
                .quantity(trade.quantity())
                .aggressorSide(trade.aggressorIsBuy() ? Side.BUY : Side.SELL)
                .executionTime(trade.executionTimeNanos())
                .mechanism(trade.mechanism() == MdSbeTrade.Mechanism.RFQ
                        ? TradeMechanism.RFQ : TradeMechanism.ORDER_BOOK)
                .tradeIncarnation(trade.tradeIncarnation());
        tradeEnc.price().mantissa(trade.price());

        int length = MessageHeaderEncoder.ENCODED_LENGTH + tradeEnc.encodedLength();
        publishAndCapture(seqNum, length);
    }

    @Override
    public void onSecurityState(final MdSbeSecurityStateEvent event) {
        long seqNum = liveChannel.nextSeqNum();
        statusEnc.wrapAndApplyHeader(encodeBuffer, 0, header)
                .seqNum(seqNum)
                .sendTime(System.nanoTime())
                .instrumentId(event.instrumentId())
                .state(stateToWire(event.state()))
                .reasonCode(event.reasonCode());

        int length = MessageHeaderEncoder.ENCODED_LENGTH + statusEnc.encodedLength();
        publishAndCapture(seqNum, length);
    }

    @Override
    public void onSystemEvent(final MdSbeSystemEvent event) {
        long seqNum = liveChannel.nextSeqNum();
        sysEnc.wrapAndApplyHeader(encodeBuffer, 0, header)
                .seqNum(seqNum)
                .sendTime(System.nanoTime())
                .eventCode(systemEventCodeToWire(event.eventCode()));

        int length = MessageHeaderEncoder.ENCODED_LENGTH + sysEnc.encodedLength();
        publishAndCapture(seqNum, length);
    }

    // --- Translators between SPI value types and SBE wire enums --------

    private static UpdateAction actionFromWire(final int wireValue) {
        return switch (wireValue) {
            case 0 -> UpdateAction.NEW;
            case 1 -> UpdateAction.CHANGE;
            case 2 -> UpdateAction.DELETE;
            default -> UpdateAction.NEW;
        };
    }

    private static SecurityState stateToWire(final MdSbeSecurityState s) {
        return switch (s) {
            case TRADING -> SecurityState.TRADING;
            case HALTED -> SecurityState.HALTED;
            case SUSPENDED -> SecurityState.SUSPENDED;
            case AUCTION_PREOPEN -> SecurityState.AUCTION_PREOPEN;
            case AUCTION_OPENING -> SecurityState.AUCTION_OPENING;
            case AUCTION_CLOSING -> SecurityState.AUCTION_CLOSING;
            case CLOSED -> SecurityState.CLOSED;
        };
    }

    private static SystemEventCode systemEventCodeToWire(final int code) {
        return switch (code) {
            case MdSbeSystemEvent.CODE_SESSION_START -> SystemEventCode.SESSION_START;
            case MdSbeSystemEvent.CODE_SESSION_END -> SystemEventCode.SESSION_END;
            case MdSbeSystemEvent.CODE_MARKET_OPEN -> SystemEventCode.MARKET_OPEN;
            case MdSbeSystemEvent.CODE_MARKET_CLOSE -> SystemEventCode.MARKET_CLOSE;
            case MdSbeSystemEvent.CODE_MARKET_STATE_CHANGE -> SystemEventCode.MARKET_STATE_CHANGE;
            default -> SystemEventCode.SESSION_START;
        };
    }
}
