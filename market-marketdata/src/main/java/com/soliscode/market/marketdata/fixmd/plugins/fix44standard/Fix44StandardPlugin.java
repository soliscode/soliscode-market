package com.soliscode.market.marketdata.fixmd.plugins.fix44standard;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.OptionalInt;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixmd.spi.MdRejectReason;
import com.soliscode.market.api.fixmd.spi.MdRequestView;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.api.fixmd.spi.StartupContext;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.api.fixmd.spi.events.TradingSessionStatusEvent;
import com.soliscode.market.marketdata.fixmd.reject.MdRejectReasonValues;

/// In-tree reference plugin for the standard FIX 4.4 market-data dialect.
///
/// Strangler-fig extraction of F-026's `SnapshotEncoder` / `DepthWriter` /
/// `DeltaEncoder` — produces the same body tag set, same field ordering, and
/// FIX 4.4 standard wire format: `MDEntryPx (270)` is emitted as a decimal
/// price (e.g. `270=96` or `270=99.5`) per the FIX 4.4 `Price` type, even
/// though the internal representation is a `long` scaled by `10_000`. The
/// `FixTagWriter.writePriceField` helper performs the scaled-int → decimal
/// conversion on the hot path without allocation. Wire framing is owned by
/// Artio's `MdArtioFixFramer` (see `MdArtioProductionWiringIT`).
///
/// **FIX body shape:**
///   - `83=<RptSeq>` (when `rptSeq > 0`)
///   - `55=<Symbol>` — string symbol; never SecurityID
///   - `268=<NoMDEntries>` — bid count + ask count combined
///   - per bid: `269=0 | 270=<decimalPrice> | 271=<qty>`
///   - per ask: `269=1 | 270=<decimalPrice> | 271=<qty>`
///
/// Trade and security-status bodies use the analogous structure. `MsgType (35)`
/// IS emitted by the body encoders as the first field; `MdArtioFixFramer`
/// keeps it in the standard FIX header position (after `9=BodyLength`)
/// and uses its trailing SOH to locate the splice point for `262=<MDReqID>`.
public final class Fix44StandardPlugin implements MdFixFormatPlugin {

    /// Canonical `formatId` for this plugin.
    public static final String FORMAT_ID = "fix.4.4.standard";

    /// SPI schema version implemented by this plugin.
    public static final int SCHEMA_VERSION = 1;

    private static final String BEGIN_STRING = "FIX.4.4";
    private static final int DEFAULT_MAX_BODY_BYTES = 8 * 1024;

    // FIX tag numbers (FIX 4.4) — body-only encoding; `MdArtioFixFramer`
    // owns the standard header (8/9/34/49/52/56) and trailer (10).
    private static final int TAG_MSG_TYPE = 35;
    private static final int TAG_RPT_SEQ = 83;
    private static final int TAG_SYMBOL = 55;
    private static final int TAG_NO_MD_ENTRIES = 268;
    private static final int TAG_MD_ENTRY_TYPE = 269;
    private static final int TAG_MD_ENTRY_PX = 270;
    private static final int TAG_MD_ENTRY_SIZE = 271;
    private static final int TAG_MD_UPDATE_ACTION = 279;
    private static final int TAG_SECURITY_TRADING_STATUS = 326;
    private static final int TAG_HALT_REASON_INT = 327;
    private static final int TAG_TRAD_SES_STATUS = 340;
    private static final int TAG_MD_REQ_ID = 262;
    private static final int TAG_MD_REQ_REJ_REASON = 281;
    private static final int TAG_TEXT = 58;

    private static final char MD_ENTRY_TYPE_BID = '0';
    private static final char MD_ENTRY_TYPE_OFFER = '1';
    private static final char MD_ENTRY_TYPE_TRADE = '2';
    /// FIX 4.4 `MDEntryType (269) = 'f'` — `TradingSessionStatus` row used
    /// inside an inline `35=W` snapshot to carry the instrument's current
    /// trading state when not `CONTINUOUS`. T-0035.
    private static final char MD_ENTRY_TYPE_TRADING_STATUS = 'f';

    private static final String MSG_TYPE_SNAPSHOT_FULL_REFRESH = "W";
    private static final String MSG_TYPE_INCREMENTAL_REFRESH = "X";
    private static final String MSG_TYPE_SECURITY_STATUS = "f";
    private static final String MSG_TYPE_TRADING_SESSION_STATUS = "h";
    private static final String MSG_TYPE_MARKET_DATA_REJECT = "Y";

    private static final String MINIMAL_DICT_XML =
            "<fix major=\"4\" minor=\"4\">"
                    + "<header></header>"
                    + "<messages></messages>"
                    + "<trailer></trailer>"
                    + "<components></components>"
                    + "<fields></fields>"
                    + "</fix>";


    /// Splice offset recorded by the most recent `encodeBody*` call, per
    /// `MdFixFormatPlugin.lastMdReqIdSpliceOffset()`. Reset to `-1` at the start of
    /// every `encodeBody*` call; set to the post-`35=<MsgType><SOH>` body-relative
    /// offset for message types that carry `MDReqID` (`35=X`, `35=W`); left at `-1`
    /// for `35=h` / `35=f` per `substrate-refactor-design.md §3.4`. Single-threaded
    /// (matching dispatch thread) — no volatile, no synchronization.
    private int lastMdReqIdSpliceOffset = -1;

    /// Creates the plugin. Invoked by the SPI `ServiceLoader`; the plugin
    /// holds no construction-time state beyond its zero-initialized fields.
    public Fix44StandardPlugin() {
    }

    @Override
    public PluginManifest manifest() {
        return new PluginManifest(
                FORMAT_ID, SCHEMA_VERSION, BEGIN_STRING,
                Optional.empty(), Optional.empty(), DEFAULT_MAX_BODY_BYTES);
    }

    @Override
    public InputStream dictionarySource() {
        final InputStream stream = getClass().getClassLoader().getResourceAsStream("FIX44.xml");
        if (stream != null) {
            return stream;
        }
        return new ByteArrayInputStream(MINIMAL_DICT_XML.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void start(final StartupContext ctx) {
        // No per-startup state.
    }

    @Override
    public void stop() {
        // No per-shutdown state.
    }

    @Override
    public int encodeIncrementalRefreshBody(
            final IncrementalRefreshEvent event, final byte[] buf, final int offset) {
        lastMdReqIdSpliceOffset = -1;
        int pos = FixTagWriter.writeStringField(buf, offset, TAG_MSG_TYPE, MSG_TYPE_INCREMENTAL_REFRESH);
        lastMdReqIdSpliceOffset = pos - offset;
        if (event.rptSeq() > 0L) {
            pos = FixTagWriter.writeLongField(buf, pos, TAG_RPT_SEQ, event.rptSeq());
        }
        pos = FixTagWriter.writeStringField(buf, pos, TAG_SYMBOL, event.symbol());

        final BookDelta delta = event.delta();
        final int count = delta.entryCount();
        pos = FixTagWriter.writeIntField(buf, pos, TAG_NO_MD_ENTRIES, count);
        for (int i = 0; i < count; i++) {
            final char entryType = delta.side(i) == 0 ? MD_ENTRY_TYPE_BID : MD_ENTRY_TYPE_OFFER;
            // FIX 4.4 requires MDUpdateAction (279) as the first field of each
            // NoMDEntries entry on MarketDataIncrementalRefresh.
            pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_UPDATE_ACTION,
                    (char) ('0' + delta.updateAction(i)));
            pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_ENTRY_TYPE, entryType);
            pos = FixTagWriter.writePriceField(buf, pos, TAG_MD_ENTRY_PX, delta.price(i));
            pos = FixTagWriter.writeLongField(buf, pos, TAG_MD_ENTRY_SIZE, delta.quantity(i));
        }
        return pos - offset;
    }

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

        final BookChanged depth = event.depth();
        final int bidCount = depth.bidLevelCount();
        final int askCount = depth.askLevelCount();
        // T-0035: append an extra `MDEntryType='f'` row when the
        // instrument is not in `CONTINUOUS` so MD subscribers see the
        // current trading state without needing a separate 35=f.
        final OptionalInt haltStatus = event.haltStatus();
        final boolean appendTradingStatus = haltStatus.isPresent();
        pos = FixTagWriter.writeIntField(buf, pos, TAG_NO_MD_ENTRIES,
                bidCount + askCount + (appendTradingStatus ? 1 : 0));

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
        if (appendTradingStatus) {
            pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_ENTRY_TYPE,
                    MD_ENTRY_TYPE_TRADING_STATUS);
            pos = FixTagWriter.writeIntField(buf, pos, TAG_SECURITY_TRADING_STATUS,
                    haltStatus.getAsInt());
        }
        return pos - offset;
    }

    @Override
    public int encodeTradePrintBody(
            final TradePrintEvent event, final byte[] buf, final int offset) {
        lastMdReqIdSpliceOffset = -1;
        int pos = FixTagWriter.writeStringField(buf, offset, TAG_MSG_TYPE, MSG_TYPE_INCREMENTAL_REFRESH);
        lastMdReqIdSpliceOffset = pos - offset;
        if (event.rptSeq() > 0L) {
            pos = FixTagWriter.writeLongField(buf, pos, TAG_RPT_SEQ, event.rptSeq());
        }
        pos = FixTagWriter.writeStringField(buf, pos, TAG_SYMBOL, event.symbol());
        pos = FixTagWriter.writeIntField(buf, pos, TAG_NO_MD_ENTRIES, 1);

        // T-0116: read price + quantity via the primitive SPI accessors so
        // allocation-free flyweights (the bridge's `TradeFlyweight`) avoid
        // constructing a `FillEvent` record per event on the matching
        // dispatch thread. Default impls on `TradePrintEvent` delegate to
        // `fill()` for legacy implementers (tests).
        pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_ENTRY_TYPE, MD_ENTRY_TYPE_TRADE);
        pos = FixTagWriter.writePriceField(buf, pos, TAG_MD_ENTRY_PX, event.price());
        pos = FixTagWriter.writeLongField(buf, pos, TAG_MD_ENTRY_SIZE, event.quantity());
        return pos - offset;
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
        pos = FixTagWriter.writeCharField(buf, pos, TAG_TRAD_SES_STATUS, event.tradSesStatus());
        return pos - offset;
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
        pos = FixTagWriter.writeCharField(outBuf, pos, TAG_MD_REQ_REJ_REASON,
                MdRejectReasonValues.toFix44(reason));
        final byte[] text = MdRejectReasonValues.textTokenBytes(reason);
        pos = FixTagWriter.writeBytesField(outBuf, pos, TAG_TEXT, text, 0, text.length);
        return pos - outOffset;
    }

}
