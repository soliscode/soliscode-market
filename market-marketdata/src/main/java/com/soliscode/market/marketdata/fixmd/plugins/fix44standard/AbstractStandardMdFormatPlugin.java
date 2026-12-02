/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.plugins.fix44standard;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.VenueIds;
import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixmd.spi.MdRejectReason;
import com.soliscode.market.api.fixmd.spi.MdRequestView;
import com.soliscode.market.api.fixmd.spi.StartupContext;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.api.fixmd.spi.events.TradingSessionStatusEvent;
import com.soliscode.market.api.plugin.PluginApiVersion;
import com.soliscode.market.marketdata.fixmd.reject.MdRejectReasonValues;

/// Shared base for the in-tree "standard" FIX market-data dialect plugins
/// (T-0034). Holds the version-stable body encoding for the five MD message
/// classes — `35=W` snapshot, `35=X` incremental / trade-print, `35=f`
/// security status, `35=h` trading-session status — plus the `MDReqID`
/// splice-offset tracking and the `35=Y` reject encoder.
///
/// **Why a shared base.** The MD application-message *bodies* (tags
/// 268/269/270/271/55/83/279/326/327/340) are identical across FIX 4.4 and
/// FIX 5.0 SP2 — the version difference (FIXT.1.1 `BeginString`, `ApplVerID`)
/// rides in the session **header**, which the platform's `MdArtioFixFramer`
/// owns, not the body. So `Fix44StandardPlugin` and `Fix50Sp2StandardPlugin`
/// are **separate, independently-versionable plugin classes** (distinct
/// `formatId` / `schemaVersion` / `ServiceLoader` entries) that share this
/// body-encoding implementation rather than duplicating it (ADR-034). A
/// subclass supplies only its [#manifest()] and [#dictionarySource()]; a
/// version-specific body tweak can be overridden on one subclass without
/// touching the other.
///
/// **Conformance (T-0215).** The bodies follow the FIX 4.4 message definitions, so a decoder
/// generated from the stock FIX 4.4 dictionary reads them: the instrument of a `35=X` is inside
/// each entry, every `35=X` entry starts with `MDUpdateAction (279)`, a snapshot's entries are
/// book levels only, and `35=h` carries `TradingSessionID (336)`. There is **one extension**:
/// `RptSeq (83)` at message level on `35=W`, `35=X` book updates and `35=f`. FIX 4.4 has no
/// per-instrument sequence on these messages, and clients need one to detect a dropped update,
/// to line a snapshot up with the incremental stream, and to ask for a replay. The decoder Artio
/// generates from the stock dictionary accepts the tag and reads everything else unchanged.
/// `Fix44MarketDataStockDecoderConformanceTest` (in `market-app`) holds this.
///
/// **Allocation / threading.** Same contract as the encoders it was extracted
/// from: invoked on the matching dispatch thread, allocation-free, single-threaded
/// (`lastMdReqIdSpliceOffset` needs no synchronization).
public abstract class AbstractStandardMdFormatPlugin implements MdFixFormatPlugin {

    /// Default maximum encoded body length (8 KB), matching the F-026 budget.
    protected static final int DEFAULT_MAX_BODY_BYTES = 8 * 1024;

    // FIX tag numbers — body-only encoding; `MdArtioFixFramer` owns the
    // standard header (8/9/34/49/52/56) and trailer (10). These tag numbers are
    // identical in FIX 4.4 and FIX 5.0 SP2.
    private static final int TAG_MSG_TYPE = 35;
    private static final int TAG_RPT_SEQ = 83;
    private static final int TAG_SYMBOL = 55;
    // Feature 041 RD-5: the Instrument component's reference fields, in its FIX 4.4 order.
    private static final int TAG_SECURITY_ID = 48;
    private static final int TAG_SECURITY_ID_SOURCE = 22;
    private static final int TAG_SECURITY_TYPE = 167;
    private static final int TAG_MATURITY_DATE = 541;
    private static final int TAG_ISSUE_DATE = 225;
    private static final int TAG_COUPON_RATE = 223;
    /// `10^k` for `k` = 0..9, to put a coupon's mantissa at the price scale's 9 decimals.
    private static final long[] POWERS_OF_TEN = {
        1L, 10L, 100L, 1_000L, 10_000L, 100_000L, 1_000_000L, 10_000_000L, 100_000_000L, 1_000_000_000L,
    };
    private static final int TAG_NO_MD_ENTRIES = 268;
    private static final int TAG_MD_ENTRY_TYPE = 269;
    private static final int TAG_MD_ENTRY_PX = 270;
    private static final int TAG_MD_ENTRY_SIZE = 271;
    private static final int TAG_MD_ENTRY_ID = 278;
    private static final int TAG_MD_UPDATE_ACTION = 279;
    private static final int TAG_TRADING_SESSION_ID = 336;
    private static final int TAG_SECURITY_TRADING_STATUS = 326;
    private static final int TAG_HALT_REASON_INT = 327;
    private static final int TAG_TRAD_SES_STATUS = 340;
    private static final int TAG_MD_REQ_ID = 262;
    private static final int TAG_MD_REQ_REJ_REASON = 281;
    private static final int TAG_TEXT = 58;

    private static final char MD_ENTRY_TYPE_BID = '0';
    private static final char MD_ENTRY_TYPE_OFFER = '1';
    private static final char MD_ENTRY_TYPE_TRADE = '2';
    private static final char MD_UPDATE_ACTION_NEW = '0';

    private static final String MSG_TYPE_SNAPSHOT_FULL_REFRESH = "W";
    private static final String MSG_TYPE_INCREMENTAL_REFRESH = "X";
    private static final String MSG_TYPE_SECURITY_STATUS = "f";
    private static final String MSG_TYPE_TRADING_SESSION_STATUS = "h";
    private static final String MSG_TYPE_MARKET_DATA_REJECT = "Y";

    /// Splice offset recorded by the most recent `encodeBody*` call, per
    /// `MdFixFormatPlugin.lastMdReqIdSpliceOffset()`. Reset to `-1` at the start
    /// of every `encodeBody*` call; set to the post-`35=<MsgType><SOH>`
    /// body-relative offset for message types that carry `MDReqID` (`35=X`,
    /// `35=W`); left at `-1` for `35=h` / `35=f`. Single-threaded (matching
    /// dispatch thread) — no volatile, no synchronization.
    private int lastMdReqIdSpliceOffset = -1;

    /// Creates the base plugin. No construction-time state beyond zero-initialized fields.
    protected AbstractStandardMdFormatPlugin() {
    }

    /// Returns [PluginApiVersion#CURRENT]: the in-tree plugin is built with the venue (ADR 051).
    ///
    /// @return the plugin API version this plugin was built against
    @Override
    public String pluginApiVersion() {
        return PluginApiVersion.CURRENT;
    }

    @Override
    public void start(final StartupContext ctx) {
        // No per-startup state.
    }

    @Override
    public void stop() {
        // No per-shutdown state.
    }

    /// `35=X` for book changes: `[83] 268`, then per entry `279 269 55 270 271`. The instrument
    /// is inside each entry, where FIX 4.4 defines it for this message (T-0215).
    @Override
    public int encodeIncrementalRefreshBody(
            final IncrementalRefreshEvent event, final byte[] buf, final int offset) {
        lastMdReqIdSpliceOffset = -1;
        int pos = FixTagWriter.writeStringField(buf, offset, TAG_MSG_TYPE, MSG_TYPE_INCREMENTAL_REFRESH);
        lastMdReqIdSpliceOffset = pos - offset;
        if (event.rptSeq() > 0L) {
            pos = FixTagWriter.writeLongField(buf, pos, TAG_RPT_SEQ, event.rptSeq());
        }

        final BookDelta delta = event.delta();
        final int count = delta.entryCount();
        final CharSequence symbol = event.symbol();
        final InstrumentReference reference = event.reference();
        pos = FixTagWriter.writeIntField(buf, pos, TAG_NO_MD_ENTRIES, count);
        for (int i = 0; i < count; i++) {
            final char entryType = delta.side(i) == 0 ? MD_ENTRY_TYPE_BID : MD_ENTRY_TYPE_OFFER;
            pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_UPDATE_ACTION,
                    (char) ('0' + delta.updateAction(i)));
            pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_ENTRY_TYPE, entryType);
            pos = FixTagWriter.writeStringField(buf, pos, TAG_SYMBOL, symbol);
            pos = writeReference(buf, pos, reference);
            pos = FixTagWriter.writePriceField(buf, pos, TAG_MD_ENTRY_PX, delta.price(i));
            pos = FixTagWriter.writeLongField(buf, pos, TAG_MD_ENTRY_SIZE, delta.quantity(i));
        }
        return pos - offset;
    }

    /// `35=W`: `[83] 55 268`, then per level `269 270 271`, then, when the subscriber asked for
    /// trades and one has occurred, the last trade as `269=2 270 271`, with its RFQ mark after 271
    /// when it was an RFQ trade (T-0307: [SnapshotEvent#lastTradeMarkTag]) (T-0216; no trade id,
    /// because FIX 4.4 has no `MDEntryID` in a snapshot entry). An
    /// instrument's trading status travels in `SecurityStatus (35=f)`, not in a snapshot entry
    /// (T-0215). A trades-only subscriber's snapshot has no levels.
    @Override
    public int encodeSnapshotFullRefreshBody(
            final SnapshotEvent event, final byte[] buf, final int offset) {
        lastMdReqIdSpliceOffset = -1;
        int pos = FixTagWriter.writeStringField(buf, offset, TAG_MSG_TYPE, MSG_TYPE_SNAPSHOT_FULL_REFRESH);
        lastMdReqIdSpliceOffset = pos - offset;
        if (event.rptSeq() > 0L) {
            pos = FixTagWriter.writeLongField(buf, pos, TAG_RPT_SEQ, event.rptSeq());
        }
        pos = FixTagWriter.writeStringField(buf, pos, TAG_SYMBOL, event.symbol());
        pos = writeReference(buf, pos, event.reference());

        final BookChanged depth = event.depth();
        final boolean book = event.includesBook();
        final int bidCount = book ? depth.bidLevelCount() : 0;
        final int askCount = book ? depth.askLevelCount() : 0;
        final long tradeId = event.lastTradeId();
        pos = FixTagWriter.writeIntField(buf, pos, TAG_NO_MD_ENTRIES,
                bidCount + askCount + (tradeId != 0L ? 1 : 0));

        for (int i = 0; i < bidCount; i++) {
            pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_ENTRY_TYPE, MD_ENTRY_TYPE_BID);
            pos = FixTagWriter.writePriceField(buf, pos, TAG_MD_ENTRY_PX, depth.bidPrice(i));
            pos = FixTagWriter.writeLongField(buf, pos, TAG_MD_ENTRY_SIZE, depth.bidQuantity(i));
        }
        for (int i = 0; i < askCount; i++) {
            pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_ENTRY_TYPE, MD_ENTRY_TYPE_OFFER);
            pos = FixTagWriter.writePriceField(buf, pos, TAG_MD_ENTRY_PX, depth.askPrice(i));
            pos = FixTagWriter.writeLongField(buf, pos, TAG_MD_ENTRY_SIZE, depth.askQuantity(i));
        }
        if (tradeId != 0L) {
            pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_ENTRY_TYPE, MD_ENTRY_TYPE_TRADE);
            pos = FixTagWriter.writePriceField(buf, pos, TAG_MD_ENTRY_PX, event.lastTradePrice());
            pos = FixTagWriter.writeLongField(buf, pos, TAG_MD_ENTRY_SIZE, event.lastTradeQuantity());
            pos = writeMark(buf, pos, event.lastTradeMarkTag(), event.lastTradeMarkValue());
        }
        return pos - offset;
    }

    /// A trade print: `35=X` with one entry, `279=0 269=2 278=<trade id> 55 270 271`, and an RFQ
    /// trade's mark after 271 (T-0307: [TradePrintEvent#markTag]). It carries
    /// no `RptSeq (83)`: a trade is not a step in the book's sequence, and its venue trade id
    /// goes in `MDEntryID (278)` (T-0215; it used to be written into tag 83).
    @Override
    public int encodeTradePrintBody(
            final TradePrintEvent event, final byte[] buf, final int offset) {
        lastMdReqIdSpliceOffset = -1;
        int pos = FixTagWriter.writeStringField(buf, offset, TAG_MSG_TYPE, MSG_TYPE_INCREMENTAL_REFRESH);
        lastMdReqIdSpliceOffset = pos - offset;
        pos = FixTagWriter.writeIntField(buf, pos, TAG_NO_MD_ENTRIES, 1);
        pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_UPDATE_ACTION, MD_UPDATE_ACTION_NEW);
        pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_ENTRY_TYPE, MD_ENTRY_TYPE_TRADE);
        if (event.tradeId() > 0L) {
            long incarnation = event.tradeIncarnation();
            if (incarnation != 0L) {
                // T-0511: the same text as on the trade's ExecutionReports and drop copy.
                pos = FixTagWriter.writeTag(buf, pos, TAG_MD_ENTRY_ID);
                pos += VenueIds.putTradeId(buf, pos, incarnation, event.tradeId());
                buf[pos++] = FixTagWriter.SOH;
            } else {
                pos = FixTagWriter.writeLongField(buf, pos, TAG_MD_ENTRY_ID, event.tradeId());
            }
        }
        pos = FixTagWriter.writeStringField(buf, pos, TAG_SYMBOL, event.symbol());
        pos = writeReference(buf, pos, event.reference());
        pos = FixTagWriter.writePriceField(buf, pos, TAG_MD_ENTRY_PX, event.price());
        pos = FixTagWriter.writeLongField(buf, pos, TAG_MD_ENTRY_SIZE, event.quantity());
        pos = writeMark(buf, pos, event.markTag(), event.markValue());
        return pos - offset;
    }

    /// T-0307 (ADR 049 §8): an RFQ trade's mark, `<tag>=<value>`, in its trade entry after
    /// `MDEntrySize (271)`. The tag is MDMkt (275), TradingSessionSubID (625) or TradeCondition
    /// (277), each of which follows 271 in the FIX 4.4 `MDIncGrp` and `MDFullGrp`, and the entry
    /// writes nothing else after 271. Nothing for tag `0` (an order-book trade, or no mark) or an
    /// empty value.
    ///
    /// @param buf    output buffer
    /// @param offset write offset
    /// @param tag    the mark's tag, `0` for none
    /// @param value  the mark's value
    /// @return the post-write offset
    private static int writeMark(final byte[] buf, final int offset, final int tag, final CharSequence value) {
        if (tag == 0 || value.isEmpty()) {
            return offset;
        }
        return FixTagWriter.writeStringField(buf, offset, tag, value);
    }

    @Override
    public int encodeSecurityStatusBody(
            final SecurityStatusEvent event, final byte[] buf, final int offset) {
        lastMdReqIdSpliceOffset = -1;
        int pos = FixTagWriter.writeStringField(buf, offset, TAG_MSG_TYPE, MSG_TYPE_SECURITY_STATUS);
        if (event.rptSeq() > 0L) {
            pos = FixTagWriter.writeLongField(buf, pos, TAG_RPT_SEQ, event.rptSeq());
        }
        pos = FixTagWriter.writeStringField(buf, pos, TAG_SYMBOL, event.symbol());
        pos = writeReference(buf, pos, event.reference());
        pos = FixTagWriter.writeIntField(buf, pos, TAG_SECURITY_TRADING_STATUS, event.tradingStatus());
        final int haltReason = event.haltReason();
        if (haltReason != 0) {
            pos = FixTagWriter.writeIntField(buf, pos, TAG_HALT_REASON_INT, haltReason);
        }
        return pos - offset;
    }

    @Override
    public int encodeTradingSessionStatusBody(
            final TradingSessionStatusEvent event, final byte[] buf, final int offset) {
        lastMdReqIdSpliceOffset = -1;
        int pos = FixTagWriter.writeStringField(buf, offset, TAG_MSG_TYPE, MSG_TYPE_TRADING_SESSION_STATUS);
        // TradingSessionID (336) is required on this message (T-0215).
        pos = FixTagWriter.writeStringField(buf, pos, TAG_TRADING_SESSION_ID, event.tradingSessionId());
        pos = FixTagWriter.writeCharField(buf, pos, TAG_TRAD_SES_STATUS, event.tradSesStatus());
        return pos - offset;
    }

    /// Feature 041 RD-5: the instrument's reference fields that it has, after `Symbol (55)`, in
    /// the Instrument component's order: `48 22 167 541 225 223`. Nothing for an instrument
    /// without reference data, so its messages are unchanged. Allocation-free: the dates are the
    /// reference's precomputed `YYYYMMDD` strings and the coupon is written from its mantissa.
    ///
    /// @param buf       output buffer
    /// @param offset    write offset
    /// @param reference the instrument's reference data
    /// @return the post-write offset
    private static int writeReference(final byte[] buf, final int offset, final InstrumentReference reference) {
        if (reference.isEmpty()) {
            return offset;
        }
        int pos = offset;
        final String securityId = reference.securityId();
        final SecurityIdSource source = reference.securityIdSource();
        if (securityId != null && source != null) {
            pos = FixTagWriter.writeStringField(buf, pos, TAG_SECURITY_ID, securityId);
            pos = FixTagWriter.writeStringField(buf, pos, TAG_SECURITY_ID_SOURCE, source.fixValue());
        }
        final String securityType = reference.securityType();
        if (securityType != null) {
            pos = FixTagWriter.writeStringField(buf, pos, TAG_SECURITY_TYPE, securityType);
        }
        final String maturity = reference.fixMaturityDate();
        if (maturity != null) {
            pos = FixTagWriter.writeStringField(buf, pos, TAG_MATURITY_DATE, maturity);
        }
        final String issue = reference.fixIssueDate();
        if (issue != null) {
            pos = FixTagWriter.writeStringField(buf, pos, TAG_ISSUE_DATE, issue);
        }
        final int couponScale = reference.couponScale();
        if (reference.couponRate() != null && couponScale <= PriceScale.DECIMALS) {
            // At most 100 with at most 9 decimals: the scaled value fits a long.
            pos = FixTagWriter.writePriceField(buf, pos, TAG_COUPON_RATE,
                    reference.couponMantissa() * POWERS_OF_TEN[PriceScale.DECIMALS - couponScale]);
        }
        return pos;
    }

    @Override
    public int lastMdReqIdSpliceOffset() {
        return lastMdReqIdSpliceOffset;
    }

    @Override
    public @Nullable Object parseDialectMdReqExtensions(final Session session, final MdRequestView request) {
        return null;
    }

    @Override
    public int encodeMdRequestReject(
            final Session session, final MdRejectReason reason, final CharSequence mdReqId,
            final byte[] outBuf, final int outOffset) {
        int pos = FixTagWriter.writeStringField(outBuf, outOffset, TAG_MSG_TYPE, MSG_TYPE_MARKET_DATA_REJECT);
        pos = FixTagWriter.writeStringField(outBuf, pos, TAG_MD_REQ_ID, mdReqId);
        final char rejReason = MdRejectReasonValues.toFix44(reason);
        if (rejReason != MdRejectReasonValues.FIX44_NONE) {
            pos = FixTagWriter.writeCharField(outBuf, pos, TAG_MD_REQ_REJ_REASON, rejReason);
        }
        final byte[] text = MdRejectReasonValues.textTokenBytes(reason);
        pos = FixTagWriter.writeBytesField(outBuf, pos, TAG_TEXT, text, 0, text.length);
        return pos - outOffset;
    }
}
