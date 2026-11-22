/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.marketdata.fixmd.MdRequestInstruments;
import com.soliscode.market.marketdata.fixmd.MdRequestedEntryTypes;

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
/// **Feature 041 (T-0294).** A request may name an instrument by `SecurityID (48)` and
/// `SecurityIDSource (22)` instead of, or as well as, `Symbol (55)` (RD-4): the pair is resolved
/// through the venue's [InstrumentService] to the instrument's symbol before dispatch, and an
/// unknown, mismatched or half pair is refused through
/// [MdRequestReceiver#onInstrumentRefused]. `SecurityListRequest (35=x)` and
/// `SecurityDefinitionRequest (35=c)` are answered by an [MdInstrumentDiscoveryResponder]
/// (RD-6) when one is wired.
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

    /// T-0175 — `MsgType (35) = BW` (FIX 5.0 `ApplicationMessageRequest`) packed
    /// little-endian: `'B' | ('W' << 8)` = `0x5742`. The FIXT.1.1 REPLAY-recovery
    /// carrier (`MarketDataProfile.ReplayRequestCarrier.APPLICATION_MESSAGE_REQUEST`),
    /// the 5.0-native counterpart of the FIX 4.x `35=V` range carrier.
    private static final long MSG_TYPE_APPLICATION_MESSAGE_REQUEST = 'B' | ('W' << 8);

    private final MdRequestReceiver receiver;
    private final OtfParser parser;
    private final MdRequestOtfAcceptor acceptor;
    /// T-0034 / ADR-034: per-message `ApplVerID (1128)` validator (Rule DIC-4),
    /// or `null` when the F-038 plugin subsystem is not wired (no FIXT.1.1
    /// negotiation, so no per-message version to validate).
    private final @Nullable MdApplVerIdValidator applVerIdValidator;
    /// T-0266: where the session's open requests are recorded, or `null` (no session state).
    private final @Nullable MdSessionStates states;
    /// T-0266: the requests of a session restored from its recorded state, made again when it starts.
    private List<byte[]> pendingReplay;
    /// Feature 041 RD-4: where a request's `SecurityID` is looked up, or `null` (none is known).
    private final @Nullable InstrumentService instrumentService;
    /// Feature 041 RD-6: answers 35=x / 35=c, or `null` (they are ignored, as before).
    private final @Nullable MdInstrumentDiscoveryResponder discovery;

    /// Creates the session handler without per-message `ApplVerID` validation.
    ///
    /// @param receiverArg dispatch target for decoded subscribe / unsubscribe
    public MdArtioSessionHandler(final MdRequestReceiver receiverArg) {
        this(receiverArg, null);
    }

    /// Creates the session handler.
    ///
    /// @param receiverArg          dispatch target for decoded subscribe / unsubscribe
    /// @param applVerIdValidatorArg T-0034 per-message `ApplVerID (1128)`
    ///                             validator (DIC-4), or `null` to skip the check
    public MdArtioSessionHandler(final MdRequestReceiver receiverArg,
                                 final @Nullable MdApplVerIdValidator applVerIdValidatorArg) {
        this(receiverArg, applVerIdValidatorArg, null, List.of());
    }

    /// T-0266: creates the session handler of a market-data process whose sessions survive it: the
    /// session's subscriptions are recorded in `statesArg`, and those of a session restored from
    /// its recorded state are made again when it starts.
    ///
    /// @param receiverArg          dispatch target for decoded subscribe / unsubscribe
    /// @param applVerIdValidatorArg per-message `ApplVerID (1128)` validator, or `null`
    /// @param statesArg            where the session's open requests are recorded, or `null`
    /// @param replayArg            the restored session's requests, made again at its start
    public MdArtioSessionHandler(final MdRequestReceiver receiverArg,
                                 final @Nullable MdApplVerIdValidator applVerIdValidatorArg,
                                 final @Nullable MdSessionStates statesArg, final List<byte[]> replayArg) {
        this(receiverArg, applVerIdValidatorArg, statesArg, replayArg, null, null);
    }

    /// Feature 041 (T-0294): creates the session handler with the venue's instruments, by which a
    /// request may name an instrument by `SecurityID`, and its instrument discovery.
    ///
    /// @param receiverArg          dispatch target for decoded subscribe / unsubscribe
    /// @param applVerIdValidatorArg per-message `ApplVerID (1128)` validator, or `null`
    /// @param statesArg            where the session's open requests are recorded, or `null`
    /// @param replayArg            the restored session's requests, made again at its start
    /// @param instrumentServiceArg where a `SecurityID (48)` is looked up, or `null`: a request
    ///                             naming one is then refused as an unknown instrument
    /// @param discoveryArg         answers 35=x and 35=c, or `null` to ignore them
    public MdArtioSessionHandler(final MdRequestReceiver receiverArg,
                                 final @Nullable MdApplVerIdValidator applVerIdValidatorArg,
                                 final @Nullable MdSessionStates statesArg, final List<byte[]> replayArg,
                                 final @Nullable InstrumentService instrumentServiceArg,
                                 final @Nullable MdInstrumentDiscoveryResponder discoveryArg) {
        this.instrumentService = instrumentServiceArg;
        this.discovery = discoveryArg;
        this.receiver = Objects.requireNonNull(receiverArg, "receiver");
        this.applVerIdValidator = applVerIdValidatorArg;
        this.states = statesArg;
        this.pendingReplay = List.copyOf(replayArg);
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
        if (MdInstrumentDiscoveryResponder.handles(messageType)) {
            final MdInstrumentDiscoveryResponder responder = discovery;
            if (responder != null) {
                responder.onMessage(messageType, buffer, offset, length, session);
            }
            return Action.CONTINUE;
        }
        final boolean marketDataRequest = messageType == MSG_TYPE_MARKET_DATA_REQUEST;
        final boolean applicationMessageRequest = messageType == MSG_TYPE_APPLICATION_MESSAGE_REQUEST;
        if (!marketDataRequest && !applicationMessageRequest) {
            return Action.CONTINUE;
        }
        acceptor.reset();
        parser.onMessage(buffer, offset, length);
        // T-0034 / ADR-034 (Rule DIC-4): validate any per-message ApplVerID
        // (1128) override before dispatching. An unsupported version is rejected
        // (35=3 / SessionRejectReason=18) and the message is dropped.
        if (applVerIdValidator != null
                && !applVerIdValidator.validate(
                        session, acceptor.applVerIdBuffer(), acceptor.applVerIdLength())) {
            return Action.CONTINUE;
        }
        if (applicationMessageRequest) {
            // T-0175: FIX 5.0 35=BW REPLAY carrier (FIXT.1.1 sessions).
            dispatchApplicationMessageRequest(session);
        } else {
            record(session, buffer, offset, length);
            dispatch(session);
        }
        return Action.CONTINUE;
    }

    /// T-0266: records a subscription made or cancelled, for the session's next process.
    private void record(final Session session, final DirectBuffer buffer, final int offset, final int length) {
        MdSessionStates recorder = states;
        if (recorder == null || acceptor.mdReqIdLength() == 0) {
            return;
        }
        String compId = session.compositeKey().remoteCompId();
        String mdReqId = new String(acceptor.mdReqIdBuffer(), 0, acceptor.mdReqIdLength(), StandardCharsets.US_ASCII);
        byte subType = acceptor.subscriptionRequestType();
        if (subType == (byte) '1' && !acceptor.hasReplayRange()) {
            byte[] message = new byte[length];
            buffer.getBytes(offset, message);
            recorder.requested(compId, mdReqId, message);
        } else if (subType == (byte) '2') {
            recorder.cancelled(compId, mdReqId);
        }
    }

    /// T-0266: makes a restored session's recorded requests again, as if it had just sent them:
    /// each is answered as a new subscription is (a snapshot first).
    private void replayRecorded(final Session session) {
        List<byte[]> replay = pendingReplay;
        pendingReplay = List.of();
        if (replay.isEmpty()) {
            return;
        }
        LOG.info("MD Artio session {}: making its {} recorded requests again", session.compositeKey().remoteCompId(),
                replay.size());
        for (final byte[] message : replay) {
            acceptor.reset();
            parser.onMessage(new UnsafeBuffer(message), 0, message.length);
            dispatch(session);
        }
    }

    /// T-0175 / T-0177 — dispatches a decoded `35=BW ApplicationMessageRequest`
    /// as a REPLAY-recovery request. Per strict FIX 5.0 SP2 application
    /// sequencing (ADR-035) the instrument rides as `RefApplID (1355)` inside the
    /// `NoApplIDs (1351)` group (the application-stream id = the Symbol), the
    /// `RptSeq` range as `ApplBegSeqNum (1182)` / `ApplEndSeqNum (1183)`, and the
    /// request correlation as `ApplReqID (1346)` (echoed on the `35=BX` ack).
    /// Routed through the carrier-agnostic
    /// [MdRequestReceiver#onApplicationMessageRequest]; a missing `RefApplID` or
    /// absent range is dropped (the latter is malformed for a retransmission).
    private void dispatchApplicationMessageRequest(final Session session) {
        if (acceptor.refApplIdLength() == 0 || !acceptor.hasReplayRange()) {
            LOG.warn("Discarding 35=BW with missing RefApplID/range: session={} refApplIdLen={} range=[{}, {}]",
                    session.id(), acceptor.refApplIdLength(), acceptor.applBegSeqNo(), acceptor.applEndSeqNo());
            return;
        }
        receiver.onApplicationMessageRequest(session,
                acceptor.refApplIdBuffer(), acceptor.refApplIdLength(),
                acceptor.applReqIdBuffer(), acceptor.applReqIdLength(),
                acceptor.applBegSeqNo(), acceptor.applEndSeqNo());
    }

    private void dispatch(final Session session) {
        if (acceptor.instruments().namesSecurityId() && acceptor.mdReqIdLength() > 0
                && !resolveSecurityIds(session)) {
            return;
        }
        if (acceptor.symbolLength() == 0 || acceptor.mdReqIdLength() == 0) {
            LOG.warn("Discarding 35=V with missing Symbol/MDReqID: session={} symbolLen={} mdReqIdLen={}",
                    session.id(), acceptor.symbolLength(), acceptor.mdReqIdLength());
            return;
        }
        // T-0231: a request may name several symbols; it is served for all of them.
        if (acceptor.symbolCount() > 1 || acceptor.symbolOverflow()) {
            dispatchMultiSymbol(session);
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
                        acceptor.isIncremental(), acceptor.noRelatedSym(), acceptor.entryTypes());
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

    /// Feature 041 RD-4 — resolves the entries of a request that names an instrument by
    /// `SecurityID` to their instruments' symbols, which then stand in the acceptor for the
    /// request's own. A request the venue cannot resolve is refused.
    ///
    /// @return `true` to dispatch the request; `false` if it was refused
    private boolean resolveSecurityIds(final Session session) {
        final MdRequestInstruments entries = acceptor.instruments();
        if (entries.overflow()) {
            acceptor.useSymbols(null);
            return true;
        }
        if (!entries.resolve(instrumentService)) {
            LOG.info("MD request rejected (instrument): session={} text={}", session.id(), entries.refusal());
            receiver.onInstrumentRefused(session, acceptor.mdReqIdBuffer(), acceptor.mdReqIdLength(),
                    entries.refusalUnknownInstrument(), entries.refusal());
            return false;
        }
        acceptor.useSymbols(entries.resolvedSymbols());
        return true;
    }

    /// T-0231 — a `35=V` naming more than one symbol. (Before T-0231 each `Symbol (55)` in the
    /// group overwrote the one before, and only the last was subscribed.)
    private void dispatchMultiSymbol(final Session session) {
        if (acceptor.symbolOverflow()) {
            LOG.info("MD request rejected: more than {} symbols: session={}",
                    MdRequestOtfAcceptor.MAX_SYMBOLS, session.id());
            receiver.onUnservableRequest(session, acceptor.mdReqIdBuffer(), acceptor.mdReqIdLength(),
                    true, "Too many symbols in request");
            return;
        }
        final String[] symbols = acceptor.symbols();
        final byte subType = acceptor.subscriptionRequestType();
        if (subType == (byte) '1') {
            if (acceptor.hasReplayRange()) {
                // A range of RptSeq values belongs to one instrument's sequence.
                LOG.info("MD replay request rejected: {} symbols: session={}", symbols.length, session.id());
                receiver.onUnservableRequest(session, acceptor.mdReqIdBuffer(), acceptor.mdReqIdLength(),
                        false, "A replay request names one instrument");
            } else {
                receiver.onSubscribeAll(session, symbols,
                        acceptor.mdReqIdBuffer(), acceptor.mdReqIdLength(),
                        acceptor.isIncremental(), acceptor.noRelatedSym(), acceptor.entryTypes());
            }
        } else if (subType == (byte) '2') {
            receiver.onUnsubscribeAll(session, symbols, acceptor.mdReqIdBuffer(), acceptor.mdReqIdLength());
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
        replayRecorded(session);
    }

    /// OTF acceptor that accumulates the `35=V` fields we care about into
    /// pre-sized byte buffers; reset between messages.
    ///
    /// **Package-private** for direct test inspection.
    static final class MdRequestOtfAcceptor implements OtfMessageAcceptor {

        /// T-0231: the most symbols read from one request. A request naming more is rejected;
        /// `market.market-data.max-symbols-per-request` sets a lower limit.
        static final int MAX_SYMBOLS = 256;

        // 64 bytes is comfortably over FIX 4.4 Symbol max (typically ≤ 16
        // chars) and well over typical MDReqID identifiers.
        private static final int FIELD_BUFFER_SIZE = 64;
        private static final int TAG_SYMBOL = 55;
        private static final int TAG_NO_RELATED_SYM = 146;
        private static final int TAG_MD_REQ_ID = 262;
        private static final int TAG_SUBSCRIPTION_REQUEST_TYPE = 263;
        private static final int TAG_MD_UPDATE_TYPE = 265;
        /// `MDEntryType (269)`: in a `35=V` it occurs only inside `NoMDEntryTypes (267)`.
        private static final int TAG_MD_ENTRY_TYPE = 269;
        // T-0169 REPLAY range fields (FIX 5.0 application-sequencing tags
        // back-ported into the 4.4 dictionary).
        private static final int TAG_APPL_BEG_SEQ_NO = 1182;
        private static final int TAG_APPL_END_SEQ_NO = 1183;
        // T-0034 / ADR-034: per-message ApplVerID override (FIXT.1.1 header
        // field; validated against the session's bound version per Rule DIC-4).
        private static final int TAG_APPL_VER_ID = 1128;
        // T-0175: FIX 5.0 ApplicationMessageRequest (35=BW) correlation id,
        // echoed on the 35=BX ApplicationMessageRequestAck.
        private static final int TAG_APPL_REQ_ID = 1346;
        // T-0177: RefApplID(1355) — the application-stream id (= Symbol) inside
        // the 35=BW NoApplIDs(1351) group; the instrument key for strict FIX 5.0
        // SP2 application sequencing (ADR-035).
        private static final int TAG_REF_APPL_ID = 1355;

        private final byte[] symbolBuffer = new byte[FIELD_BUFFER_SIZE];
        /// T-0231: every `Symbol (55)` of the request, `FIELD_BUFFER_SIZE` bytes apart.
        private final byte[] symbolsBuffer = new byte[MAX_SYMBOLS * FIELD_BUFFER_SIZE];
        private final int[] symbolLengths = new int[MAX_SYMBOLS];
        private int symbolCount;
        private boolean symbolOverflow;
        private final byte[] mdReqIdBuffer = new byte[FIELD_BUFFER_SIZE];
        private final byte[] applVerIdBuffer = new byte[FIELD_BUFFER_SIZE];
        private final byte[] applReqIdBuffer = new byte[FIELD_BUFFER_SIZE];
        private final byte[] refApplIdBuffer = new byte[FIELD_BUFFER_SIZE];
        private int symbolLength;
        private int mdReqIdLength;
        private int applVerIdLength;
        private int applReqIdLength;
        private int refApplIdLength;
        private byte subscriptionRequestType;
        private boolean incremental;
        private int entryTypes;
        private int noRelatedSym;
        private long applBegSeqNo;
        private long applEndSeqNo;
        /// Feature 041 RD-4: the request's entries, by Symbol and by SecurityID.
        private final MdRequestInstruments instruments = new MdRequestInstruments();

        MdRequestOtfAcceptor() { }

        /// The request's entries, by `Symbol` and by `SecurityID` (Feature 041 RD-4).
        MdRequestInstruments instruments() {
            return instruments;
        }

        /// Feature 041 RD-4: replaces the request's symbols with those its entries resolved to.
        ///
        /// @param resolved the symbols in request order, or `null` if the request had more
        ///                 entries than are read, which marks it as naming too many symbols
        void useSymbols(final String @Nullable [] resolved) {
            if (resolved == null) {
                symbolOverflow = true;
                return;
            }
            symbolCount = 0;
            symbolLength = 0;
            for (final String symbol : resolved) {
                final byte[] bytes = symbol.getBytes(StandardCharsets.US_ASCII);
                final int copy = Math.min(bytes.length, FIELD_BUFFER_SIZE);
                System.arraycopy(bytes, 0, symbolBuffer, 0, copy);
                symbolLength = copy;
                if (symbolCount < MAX_SYMBOLS) {
                    System.arraycopy(bytes, 0, symbolsBuffer, symbolCount * FIELD_BUFFER_SIZE, copy);
                    symbolLengths[symbolCount++] = copy;
                } else {
                    symbolOverflow = true;
                }
            }
        }

        /// Clears the accumulated field state. Called by
        /// [MdArtioSessionHandler#onMessage] before each parse.
        void reset() {
            instruments.reset();
            symbolLength = 0;
            symbolCount = 0;
            symbolOverflow = false;
            mdReqIdLength = 0;
            applVerIdLength = 0;
            applReqIdLength = 0;
            refApplIdLength = 0;
            subscriptionRequestType = 0;
            incremental = false;
            entryTypes = 0;
            noRelatedSym = 0;
            applBegSeqNo = 0L;
            applEndSeqNo = 0L;
        }

        /// The last `Symbol (55)` of the request (the only one, in a single-symbol request).
        byte[] symbolBuffer() { return symbolBuffer; }
        int symbolLength() { return symbolLength; }

        /// How many `Symbol (55)` values the request carried, up to [#MAX_SYMBOLS] (T-0231).
        int symbolCount() { return symbolCount; }

        /// Whether the request named more than [#MAX_SYMBOLS] symbols (T-0231).
        boolean symbolOverflow() { return symbolOverflow; }

        /// The request's symbols in request order (T-0231). Allocates; used only for a request
        /// that names more than one.
        String[] symbols() {
            String[] out = new String[symbolCount];
            for (int i = 0; i < symbolCount; i++) {
                out[i] = new String(symbolsBuffer, i * FIELD_BUFFER_SIZE, symbolLengths[i],
                        StandardCharsets.US_ASCII);
            }
            return out;
        }

        byte[] mdReqIdBuffer() { return mdReqIdBuffer; }
        int mdReqIdLength() { return mdReqIdLength; }
        byte[] applVerIdBuffer() { return applVerIdBuffer; }
        int applVerIdLength() { return applVerIdLength; }
        byte[] applReqIdBuffer() { return applReqIdBuffer; }
        int applReqIdLength() { return applReqIdLength; }
        byte[] refApplIdBuffer() { return refApplIdBuffer; }
        int refApplIdLength() { return refApplIdLength; }
        byte subscriptionRequestType() { return subscriptionRequestType; }
        boolean isIncremental() { return incremental; }

        /// The request's `MDEntryType (269)` list as a `MdRequestedEntryTypes` bit set (T-0216).
        int entryTypes() { return entryTypes; }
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
            instruments.onField(tag, buffer, offset, length);
            if (!onIdField(tag, buffer, offset, length)) {
                onValueField(tag, buffer, offset, length);
            }
            // Any other tag is ignored. Plugin-dialect tags (10000+) flow through to the plugin
            // SPI's `parseDialectMdReqExtensions(...)` in a future step.
            return MessageControl.CONTINUE;
        }

        /// Copies an identifier field (`Symbol`, `MDReqID`, `ApplVerID`, `ApplReqID`,
        /// `RefApplID`) into its buffer.
        ///
        /// @return whether the tag was one of them
        private boolean onIdField(final int tag, final AsciiBuffer buffer, final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> onSymbol(buffer, offset, length);
                case TAG_MD_REQ_ID -> mdReqIdLength = copy(buffer, offset, length, mdReqIdBuffer);
                case TAG_APPL_VER_ID -> applVerIdLength = copy(buffer, offset, length, applVerIdBuffer);
                case TAG_APPL_REQ_ID -> applReqIdLength = copy(buffer, offset, length, applReqIdBuffer);
                case TAG_REF_APPL_ID -> refApplIdLength = copy(buffer, offset, length, refApplIdBuffer);
                default -> {
                    return false;
                }
            }
            return true;
        }

        /// Reads a value field: the request type, update type, entry types, symbol count and the
        /// replay range.
        private void onValueField(final int tag, final AsciiBuffer buffer, final int offset, final int length) {
            switch (tag) {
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
                case TAG_MD_ENTRY_TYPE -> entryTypes |= entryTypeBit(buffer, offset, length);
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
                    // Not a field the request is read for.
                }
            }
        }

        private void onSymbol(final AsciiBuffer buffer, final int offset, final int length) {
            final int copy = copy(buffer, offset, length, symbolBuffer);
            symbolLength = copy;
            if (symbolCount < MAX_SYMBOLS) {
                buffer.getBytes(offset, symbolsBuffer, symbolCount * FIELD_BUFFER_SIZE, copy);
                symbolLengths[symbolCount++] = copy;
            } else {
                symbolOverflow = true;
            }
        }

        /// Copies a field's value into `target`, truncated to its size.
        ///
        /// @return the bytes copied
        private static int copy(final AsciiBuffer buffer, final int offset, final int length, final byte[] target) {
            final int copy = Math.min(length, target.length);
            buffer.getBytes(target, offset, copy);
            return copy;
        }

        /// A multi-character `MDEntryType` is not one of the venue's entry types.
        private static int entryTypeBit(final AsciiBuffer buffer, final int offset, final int length) {
            return length == 1
                    ? MdRequestedEntryTypes.bitFor(buffer.getByte(offset))
                    : MdRequestedEntryTypes.UNSUPPORTED;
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
