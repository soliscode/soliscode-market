package com.soliscode.market.marketdata.fixmd.plugins.fix44standard;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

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
/// same numeric formatting (raw fixed-point prices, no decimal point) as the
/// pre-migration F-026 wire output. Verified by `Fix44StandardPluginWireParityTest`
/// against the original F-026 encoders.
///
/// **FIX body shape (per F-026):**
///   - `83=<RptSeq>` (when `rptSeq > 0`)
///   - `55=<Symbol>` — string symbol; never SecurityID
///   - `268=<NoMDEntries>` — bid count + ask count combined
///   - per bid: `269=0 | 270=<rawFixedPointPrice> | 271=<qty>`
///   - per ask: `269=1 | 270=<rawFixedPointPrice> | 271=<qty>`
///
/// Trade and security-status bodies use the analogous structure. `MsgType (35)`
/// is **not** emitted by the body encoders; it's inserted by [#frameForSession]
/// in the standard FIX header position (after `9=BodyLength`).
public final class Fix44StandardPlugin implements MdFixFormatPlugin {

    /// Canonical `formatId` for this plugin.
    public static final String FORMAT_ID = "fix.4.4.standard";

    /// SPI schema version implemented by this plugin.
    public static final int SCHEMA_VERSION = 1;

    private static final String BEGIN_STRING = "FIX.4.4";
    private static final int DEFAULT_MAX_BODY_BYTES = 8 * 1024;

    private static final DateTimeFormatter SENDING_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);
    private static final byte[] BEGIN_STRING_BYTES = BEGIN_STRING.getBytes(StandardCharsets.US_ASCII);

    // FIX tag numbers (FIX 4.4)
    private static final int TAG_BODY_LENGTH = 9;
    private static final int TAG_MSG_TYPE = 35;
    private static final int TAG_MSG_SEQ_NUM = 34;
    private static final int TAG_SENDER_COMP_ID = 49;
    private static final int TAG_TARGET_COMP_ID = 56;
    private static final int TAG_SENDING_TIME = 52;
    private static final int TAG_RPT_SEQ = 83;
    private static final int TAG_SYMBOL = 55;
    private static final int TAG_NO_MD_ENTRIES = 268;
    private static final int TAG_MD_ENTRY_TYPE = 269;
    private static final int TAG_MD_ENTRY_PX = 270;
    private static final int TAG_MD_ENTRY_SIZE = 271;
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

    private final ConcurrentHashMap<String, AtomicInteger> seqNumBySession = new ConcurrentHashMap<>();

    /// Splice offset recorded by the most recent `encodeBody*` call, per
    /// `MdFixFormatPlugin.lastMdReqIdSpliceOffset()`. Reset to `-1` at the start of
    /// every `encodeBody*` call; set to the post-`35=<MsgType><SOH>` body-relative
    /// offset for message types that carry `MDReqID` (`35=X`, `35=W`); left at `-1`
    /// for `35=h` / `35=f` per `substrate-refactor-design.md §3.4`. Single-threaded
    /// (matching dispatch thread) — no volatile, no synchronization.
    private int lastMdReqIdSpliceOffset = -1;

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
        seqNumBySession.clear();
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
            pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_ENTRY_TYPE, entryType);
            pos = FixTagWriter.writeRawLongField(buf, pos, TAG_MD_ENTRY_PX, delta.price(i));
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
            pos = FixTagWriter.writeRawLongField(buf, pos, TAG_MD_ENTRY_PX, depth.bidPrice(i));
            pos = FixTagWriter.writeLongField(buf, pos, TAG_MD_ENTRY_SIZE, depth.bidQuantity(i));
        }
        for (int i = 0; i < askCount; i++) {
            pos = FixTagWriter.writeCharField(buf, pos, TAG_MD_ENTRY_TYPE, MD_ENTRY_TYPE_OFFER);
            pos = FixTagWriter.writeRawLongField(buf, pos, TAG_MD_ENTRY_PX, depth.askPrice(i));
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
        pos = FixTagWriter.writeRawLongField(buf, pos, TAG_MD_ENTRY_PX, event.price());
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
    public int frameForSession(
            final byte[] bodyBuf, final int bodyOffset, final int bodyLength,
            final Session session, final byte[] outBuf, final int outOffset) {
        if (bodyLength == 0) {
            return 0;
        }
        // Body encoders emit `35=<MsgType><SOH>` as the first field. Find the
        // end of that prefix (first SOH) so we can position 49/56/34/52 after
        // MsgType per the FIX 4.4 standard-header order.
        final int msgTypeEnd = findFirstSoh(bodyBuf, bodyOffset, bodyLength);
        if (msgTypeEnd < 0) {
            throw new IllegalStateException(
                    "Body does not start with a SOH-terminated MsgType field");
        }
        final int msgTypeLength = msgTypeEnd - bodyOffset + 1;        // includes trailing SOH
        final int remainingBodyLength = bodyLength - msgTypeLength;

        final int seqNum = nextSeqNum(session);
        final String sendingTime = SENDING_TIME_FMT.format(Instant.now());

        // Compose everything that goes between `9=BodyLength` and `10=CheckSum`
        // (the FIX "body length" is measured over this entire stretch).
        final byte[] scratch = new byte[bodyLength + 256];
        int sPos = 0;
        System.arraycopy(bodyBuf, bodyOffset, scratch, sPos, msgTypeLength);
        sPos += msgTypeLength;
        sPos = FixTagWriter.writeStringField(scratch, sPos, TAG_SENDER_COMP_ID, session.senderCompId());
        sPos = FixTagWriter.writeStringField(scratch, sPos, TAG_TARGET_COMP_ID, session.targetCompId());
        sPos = FixTagWriter.writeIntField(scratch, sPos, TAG_MSG_SEQ_NUM, seqNum);
        sPos = FixTagWriter.writeStringField(scratch, sPos, TAG_SENDING_TIME, sendingTime);
        System.arraycopy(bodyBuf, bodyOffset + msgTypeLength, scratch, sPos, remainingBodyLength);
        sPos += remainingBodyLength;
        final int postBodyLenLength = sPos;

        int pos = FixTagWriter.writeBytesField(outBuf, outOffset, 8,
                BEGIN_STRING_BYTES, 0, BEGIN_STRING_BYTES.length);
        pos = FixTagWriter.writeIntField(outBuf, pos, TAG_BODY_LENGTH, postBodyLenLength);
        System.arraycopy(scratch, 0, outBuf, pos, postBodyLenLength);
        pos += postBodyLenLength;

        final int checksum = computeChecksum(outBuf, outOffset, pos - outOffset);
        outBuf[pos++] = '1';
        outBuf[pos++] = '0';
        outBuf[pos++] = '=';
        outBuf[pos++] = (byte) ('0' + (checksum / 100) % 10);
        outBuf[pos++] = (byte) ('0' + (checksum / 10) % 10);
        outBuf[pos++] = (byte) ('0' + checksum % 10);
        outBuf[pos++] = FixTagWriter.SOH;
        return pos - outOffset;
    }

    private static int findFirstSoh(final byte[] buf, final int offset, final int length) {
        final int end = offset + length;
        for (int i = offset; i < end; i++) {
            if (buf[i] == FixTagWriter.SOH) {
                return i;
            }
        }
        return -1;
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

    /// Returns the per-session next `MsgSeqNum`. Test-only inspection helper.
    ///
    /// @param targetCompId the target CompID
    /// @return the next sequence number that would be assigned
    public int peekNextSeqNum(final String targetCompId) {
        final AtomicInteger counter = seqNumBySession.get(targetCompId);
        return counter == null ? 1 : counter.get() + 1;
    }

    private int nextSeqNum(final Session session) {
        return seqNumBySession
                .computeIfAbsent(session.targetCompId(), k -> new AtomicInteger())
                .incrementAndGet();
    }

    private static int computeChecksum(final byte[] buf, final int offset, final int length) {
        int sum = 0;
        final int end = offset + length;
        for (int i = offset; i < end; i++) {
            sum += buf[i] & 0xFF;
        }
        return sum & 0xFF;
    }
}
