package com.soliscode.market.app.config;

import java.util.Objects;

import org.agrona.DirectBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.ValidationError;
import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.fields.AsciiFieldFlyweight;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.otf.MessageControl;
import uk.co.real_logic.artio.otf.OtfMessageAcceptor;
import uk.co.real_logic.artio.otf.OtfParser;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.AsciiBuffer;

/// T-0121 — Artio [SessionHandler] for the market-data acceptor.
///
/// Decodes `35=V MarketDataRequest` via Artio's
/// [OtfParser] and dispatches the decoded subscribe / unsubscribe through
/// the injected [MdRequestReceiver]. The OTF walk is the ADR 032 contract
/// (see the `ArtioPluginInboundOtfTest`) — no
/// per-message codegen needed.
///
/// **Allocation note.** A single shared [OtfParser] +
/// [MdRequestOtfAcceptor] are reused across every inbound message; the
/// only per-message allocations are the symbol / mdReqId byte copies that
/// the acceptor maintains, themselves reused across calls.
///
/// **Threading.** All callbacks fire on the [uk.co.real_logic.artio.library.FixLibrary]
/// poll thread. The receiver must be thread-compatible (single writer).
///
/// Step 1 of T-0121: this handler emits the dispatch via the
/// [MdRequestReceiver] contract; the bridge wire-through to
/// [com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge] lands in
/// Step 3 once the bridge is rewired against Artio types.
public final class MdArtioSessionHandler implements SessionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(MdArtioSessionHandler.class);

    /// `MsgType (35) = V` encoded as Artio's `long messageType`. Artio
    /// packs the MsgType ASCII bytes little-endian into a `long`; a
    /// single-character `V` is just `0x56`.
    private static final long MSG_TYPE_MARKET_DATA_REQUEST = 'V';

    private final MdRequestReceiver receiver;
    private final OtfParser parser;
    private final MdRequestOtfAcceptor acceptor;

    /// Creates the session handler.
    ///
    /// @param receiverArg dispatch target for decoded subscribe / unsubscribe
    public MdArtioSessionHandler(final MdRequestReceiver receiverArg) {
        this.receiver = Objects.requireNonNull(receiverArg, "receiver");
        this.acceptor = new MdRequestOtfAcceptor();
        this.parser = new OtfParser(acceptor, new LongDictionary());
    }

    /// Visible for testing — the OTF acceptor holds the most recently
    /// decoded `35=V` field state.
    ///
    /// @return the OTF acceptor
    MdRequestOtfAcceptor acceptor() {
        return acceptor;
    }

    @Override
    public Action onMessage(final DirectBuffer buffer, final int offset, final int length,
                            final int libraryId, final Session session,
                            final int sequenceIndex, final long messageType,
                            final long timestampInNs, final long position,
                            final OnMessageInfo messageInfo) {
        if (messageType != MSG_TYPE_MARKET_DATA_REQUEST) {
            return Action.CONTINUE;
        }
        acceptor.reset();
        parser.onMessage(buffer, offset, length);
        dispatch(session);
        return Action.CONTINUE;
    }

    private void dispatch(final Session session) {
        if (acceptor.symbolLength() == 0 || acceptor.mdReqIdLength() == 0) {
            LOG.warn("Discarding 35=V with missing Symbol/MDReqID: session={} symbolLen={} mdReqIdLen={}",
                    session.id(), acceptor.symbolLength(), acceptor.mdReqIdLength());
            return;
        }
        final byte subType = acceptor.subscriptionRequestType();
        if (subType == (byte) '1') {
            // T-0169: a SubscriptionRequestType=1 carrying an
            // ApplBegSeqNo(1182)/ApplEndSeqNo(1183) range is a REPLAY recovery
            // request (not a fresh subscribe) — the FIX 4.x carrier. (The
            // FIXT.1.1 / FIX 5.0 35=BW carrier is recognised once 5.0 codecs
            // land under T-0034; it would surface here as a distinct messageType.)
            if (acceptor.hasReplayRange()) {
                receiver.onReplayRequest(session,
                        acceptor.symbolBuffer(), acceptor.symbolLength(),
                        acceptor.mdReqIdBuffer(), acceptor.mdReqIdLength(),
                        acceptor.applBegSeqNo(), acceptor.applEndSeqNo());
            } else {
                receiver.onSubscribe(session,
                        acceptor.symbolBuffer(), acceptor.symbolLength(),
                        acceptor.mdReqIdBuffer(), acceptor.mdReqIdLength(),
                        acceptor.isIncremental(), acceptor.noRelatedSym());
            }
        } else if (subType == (byte) '2') {
            receiver.onUnsubscribe(session,
                    acceptor.symbolBuffer(), acceptor.symbolLength(),
                    acceptor.mdReqIdBuffer(), acceptor.mdReqIdLength());
        } else {
            LOG.warn("Discarding 35=V with unsupported SubscriptionRequestType=0x{}: session={}",
                    Integer.toHexString(subType & 0xFF), session.id());
        }
    }

    @Override
    public void onTimeout(final int libraryId, final Session session) {
        LOG.debug("MD Artio session timeout: libraryId={} session={}", libraryId, session.id());
    }

    @Override
    public void onSlowStatus(final int libraryId, final Session session, final boolean hasBecomeSlow) {
        LOG.debug("MD Artio session slow-status change: libraryId={} session={} slow={}",
                libraryId, session.id(), hasBecomeSlow);
    }

    @Override
    public Action onDisconnect(final int libraryId, final Session session,
                                final DisconnectReason reason) {
        LOG.info("MD Artio session disconnect: libraryId={} session={} reason={}",
                libraryId, session.id(), reason);
        receiver.onSessionDisconnect(session);
        return Action.CONTINUE;
    }

    @Override
    public void onSessionStart(final Session session) {
        LOG.info("MD Artio session start: id={} compId={}/{}",
                session.id(), session.compositeKey().localCompId(),
                session.compositeKey().remoteCompId());
    }

    /// OTF acceptor that accumulates the `35=V` fields we care about into
    /// pre-sized byte buffers; reset between messages.
    ///
    /// **Package-private** for direct test inspection.
    static final class MdRequestOtfAcceptor implements OtfMessageAcceptor {

        // 64 bytes is comfortably over FIX 4.4 Symbol max (typically ≤ 16
        // chars) and well over typical MDReqID identifiers.
        private static final int FIELD_BUFFER_SIZE = 64;
        private static final int TAG_SYMBOL = 55;
        private static final int TAG_NO_RELATED_SYM = 146;
        private static final int TAG_MD_REQ_ID = 262;
        private static final int TAG_SUBSCRIPTION_REQUEST_TYPE = 263;
        private static final int TAG_MD_UPDATE_TYPE = 265;
        // T-0169 REPLAY range fields (FIX 5.0 application-sequencing tags
        // back-ported into the 4.4 dictionary).
        private static final int TAG_APPL_BEG_SEQ_NO = 1182;
        private static final int TAG_APPL_END_SEQ_NO = 1183;

        private final byte[] symbolBuffer = new byte[FIELD_BUFFER_SIZE];
        private final byte[] mdReqIdBuffer = new byte[FIELD_BUFFER_SIZE];
        private int symbolLength;
        private int mdReqIdLength;
        private byte subscriptionRequestType;
        private boolean incremental;
        private int noRelatedSym;
        private long applBegSeqNo;
        private long applEndSeqNo;

        MdRequestOtfAcceptor() { }

        /// Clears the accumulated field state. Called by
        /// [MdArtioSessionHandler#onMessage] before each parse.
        void reset() {
            symbolLength = 0;
            mdReqIdLength = 0;
            subscriptionRequestType = 0;
            incremental = false;
            noRelatedSym = 0;
            applBegSeqNo = 0L;
            applEndSeqNo = 0L;
        }

        byte[] symbolBuffer() { return symbolBuffer; }
        int symbolLength() { return symbolLength; }
        byte[] mdReqIdBuffer() { return mdReqIdBuffer; }
        int mdReqIdLength() { return mdReqIdLength; }
        byte subscriptionRequestType() { return subscriptionRequestType; }
        boolean isIncremental() { return incremental; }
        int noRelatedSym() { return noRelatedSym; }
        long applBegSeqNo() { return applBegSeqNo; }
        long applEndSeqNo() { return applEndSeqNo; }

        /// True when both REPLAY range fields are present and form a valid
        /// range (`ApplBegSeqNo >= 1` and `ApplEndSeqNo >= ApplBegSeqNo`).
        boolean hasReplayRange() {
            return applBegSeqNo >= 1L && applEndSeqNo >= applBegSeqNo;
        }

        @Override
        public MessageControl onNext() {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onComplete() {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> {
                    final int copy = Math.min(length, symbolBuffer.length);
                    buffer.getBytes(symbolBuffer, offset, copy);
                    symbolLength = copy;
                }
                case TAG_MD_REQ_ID -> {
                    final int copy = Math.min(length, mdReqIdBuffer.length);
                    buffer.getBytes(mdReqIdBuffer, offset, copy);
                    mdReqIdLength = copy;
                }
                case TAG_SUBSCRIPTION_REQUEST_TYPE -> {
                    if (length > 0) {
                        subscriptionRequestType = buffer.getByte(offset);
                    }
                }
                case TAG_MD_UPDATE_TYPE -> {
                    if (length > 0 && buffer.getByte(offset) == (byte) '1') {
                        incremental = true;
                    }
                }
                case TAG_NO_RELATED_SYM -> {
                    if (length > 0) {
                        noRelatedSym = parseAsciiInt(buffer, offset, length);
                    }
                }
                case TAG_APPL_BEG_SEQ_NO -> {
                    if (length > 0) {
                        applBegSeqNo = parseAsciiLong(buffer, offset, length);
                    }
                }
                case TAG_APPL_END_SEQ_NO -> {
                    if (length > 0) {
                        applEndSeqNo = parseAsciiLong(buffer, offset, length);
                    }
                }
                default -> {
                    // Unknown / non-relevant tag — ignored. Plugin-dialect
                    // tags (10000+) flow through to the plugin SPI's
                    // `parseDialectMdReqExtensions(...)` in a future step.
                }
            }
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupHeader(final int tag, final int numInGroup) {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupBegin(final int tag, final int numInGroup, final int index) {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupEnd(final int tag, final int numInGroup, final int index) {
            return MessageControl.CONTINUE;
        }

        @Override
        public boolean onError(final ValidationError error, final long messageType,
                                final int tagNumber, final AsciiFieldFlyweight value) {
            return false;
        }

        private static int parseAsciiInt(final AsciiBuffer buf, final int offset, final int length) {
            int result = 0;
            for (int i = 0; i < length; i++) {
                final byte b = buf.getByte(offset + i);
                if (b < (byte) '0' || b > (byte) '9') {
                    return result;
                }
                result = result * 10 + (b - (byte) '0');
            }
            return result;
        }

        private static long parseAsciiLong(final AsciiBuffer buf, final int offset, final int length) {
            long result = 0L;
            for (int i = 0; i < length; i++) {
                final byte b = buf.getByte(offset + i);
                if (b < (byte) '0' || b > (byte) '9') {
                    return result;
                }
                result = result * 10L + (b - (byte) '0');
            }
            return result;
        }
    }
}
