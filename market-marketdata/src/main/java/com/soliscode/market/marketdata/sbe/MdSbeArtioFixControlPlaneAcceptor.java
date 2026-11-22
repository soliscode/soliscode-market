/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.RealTime;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.fixmd.ArtioFrameSender;
import com.soliscode.market.marketdata.fixmd.MdArtioFixFramer;
import com.soliscode.market.marketdata.fixmd.MdRequestInstruments;
import com.soliscode.market.marketdata.spi.MdSbeChannelAccess;

import io.aeron.Publication;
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

/// T-0122 — Artio-backed acceptor for the F-037 SBE market-data control
/// plane.
///
/// Replaces the QFJ {@code MdSbeFixControlPlaneAcceptor} that used a
/// {@code ThreadedSocketAcceptor}. Under Artio the engine + library own
/// the wire-level concerns: the engine binds the control-plane TCP port
/// and the library invokes [#onMessage] for each application message. The
/// acceptor's job is to decode the inbound `35=V MarketDataRequest`, ask
/// {@link FixControlPlane} for the subscribe/unsubscribe outcome and then
/// frame a `35=Y MarketDataRequestReject` reply via
/// {@link MdArtioFixFramer} and send it via {@link Session#trySend}.
///
/// **Reply shapes** (same as the legacy QFJ acceptor — operators see no
/// wire-level change):
///
/// * Accept — `35=Y` carrying `MDReqID (262)`, transport tag `10000`,
///   channel tags `10001/10002/10003`, and `10004` for the venue
///   retransmission port.
/// * Reject — `35=Y` carrying `MDReqID (262)`, `MDReqRejReason (281)` and
///   `Text (58)`.
/// * Unsubscribe ack — `35=Y` carrying just `MDReqID (262)`.
///
/// **Symbol resolution.** Inbound requests carry `Symbol (55)`;
/// `FixControlPlane.requestSubscribe` takes `int instrumentId`. The
/// acceptor looks the symbol up in `DepthCacheStore`'s symbol index (T-0341; it used to scan every
/// entry). Feature 041 RD-4 (T-0294): an entry may name its instrument by
/// `SecurityID (48)` and `SecurityIDSource (22)` instead of, or as well as, `Symbol`; the pair is
/// looked up in the venue's [InstrumentService] and the instrument's symbol is used.
///
/// **Session-key compatibility.** {@link FixControlPlane} keys
/// subscriptions by an opaque session-id string and
/// {@code MembershipServiceEntitlements} parses that string as
/// `BeginString:SenderCompID->TargetCompID` (QuickFIX/J's `SessionID`
/// shape). The Artio acceptor builds the same string from the
/// {@code Session.compositeKey()} so the entitlement adapter and existing
/// FixControlPlane unit tests keep working unchanged.
///
/// **Threading.** All callbacks fire on the FixLibrary poll thread; the
/// shared {@link OtfParser}, {@link RequestParserAcceptor},
/// {@link MdArtioFixFramer} and `bodyBuffer` are owned by that single
/// thread.
public class MdSbeArtioFixControlPlaneAcceptor implements SessionHandler {

    /// Custom FIX tag carrying the common transport kind (one of
    /// {@code MdSbeTransportKind}'s enum names).
    public static final int TAG_TRANSPORT_KIND = 10000;
    /// Custom FIX tag carrying the `live-a` channel descriptor.
    public static final int TAG_LIVE_A = 10001;
    /// Custom FIX tag carrying the `live-b` channel descriptor.
    public static final int TAG_LIVE_B = 10002;
    /// Custom FIX tag carrying the `snapshot` channel descriptor.
    public static final int TAG_SNAPSHOT = 10003;
    /// Custom FIX tag carrying the venue-wide retransmission port.
    public static final int TAG_RETRANSMISSION_PORT = 10004;

    /// Channel name of the venue's own plugin's live channel, which carries the A feed and,
    /// when configured, the B feed (T-0232). Its first endpoint maps to {@link #TAG_LIVE_A}, its
    /// second to {@link #TAG_LIVE_B}.
    public static final String CHANNEL_LIVE = "live";
    /// Channel name a plugin may use for the primary live channel. Mapped to {@link #TAG_LIVE_A}.
    public static final String CHANNEL_LIVE_A = "live-a";
    /// Channel name for the redundant `B` live feed. Mapped to
    /// {@link #TAG_LIVE_B}.
    public static final String CHANNEL_LIVE_B = "live-b";
    /// Channel name for the snapshot channel. Mapped to
    /// {@link #TAG_SNAPSHOT}.
    public static final String CHANNEL_SNAPSHOT = "snapshot";

    private static final Logger LOG =
            LoggerFactory.getLogger(MdSbeArtioFixControlPlaneAcceptor.class);

    private static final byte SOH = 0x01;
    private static final long MSG_TYPE_MARKET_DATA_REQUEST = 'V';
    private static final long MSG_TYPE_MARKET_DATA_REQUEST_REJECT = 'Y';

    /// FIX `MDReqRejReason` value (char `'0'`) — UnknownSymbol.
    private static final int REJ_UNKNOWN_SYMBOL = 0;
    /// FIX `MDReqRejReason` value (char `'4'`) — Unsupported
    /// SubscriptionRequestType.
    private static final int REJ_UNSUPPORTED_SUBSCRIPTION_REQUEST_TYPE = 4;

    /// FIX `MDReqRejReason` value (char `'2'`) — insufficient bandwidth, the nearest FIX 4.4
    /// value for a limit (as on the FIX market-data feed).
    private static final int REJ_LIMIT_EXCEEDED = 2;
    /// `Symbol (55)` on an accept reply to a request that named several symbols (T-0232).
    private static final int TAG_SYMBOL_REPLY = 55;

    private static final byte[] MSG_TYPE_REPLY_PREFIX =
            "35=Y".getBytes(StandardCharsets.US_ASCII);
    private static final int MSG_TYPE_PREFIX_LEN = MSG_TYPE_REPLY_PREFIX.length + 1;

    private final FixControlPlane controlPlane;
    private final DepthCacheStore depthCacheStore;
    private final int retransmissionPort;
    /// Feature 041 RD-4: where a request's `SecurityID` is looked up, or `null` (none is known).
    private final @Nullable InstrumentService instrumentService;

    private final OtfParser parser;
    private final RequestParserAcceptor parserAcceptor;
    private final MdArtioFixFramer framer;
    /// T-0259: sends through the lock of the session's library publication.
    private final ArtioFrameSender sender;
    private final byte[] bodyBuffer;
    private final int bodyCapacity;

    /// Constructs the acceptor.
    ///
    /// @param controlPlaneArg the F-037 control plane
    /// @param depthCacheStoreArg symbol resolution backing store
    /// @param retransmissionPortArg venue-wide retransmission port advertised
    ///                               in accept replies (tag 10004); zero
    ///                               omits the tag
    public MdSbeArtioFixControlPlaneAcceptor(
            final FixControlPlane controlPlaneArg,
            final DepthCacheStore depthCacheStoreArg,
            final int retransmissionPortArg) {
        this(controlPlaneArg, depthCacheStoreArg, retransmissionPortArg, (session, frame, messageType) -> {
            throw new IllegalStateException("no ArtioFrameSender: construct with one to send replies");
        });
    }

    /// Constructs the acceptor with the sender its replies go through (T-0259).
    ///
    /// @param controlPlaneArg the F-037 control plane
    /// @param depthCacheStoreArg symbol resolution backing store
    /// @param retransmissionPortArg venue-wide retransmission port advertised
    ///                               in accept replies (tag 10004); zero
    ///                               omits the tag
    /// @param senderArg sends a framed reply, serialised with every other send on the session's
    ///                  publication
    public MdSbeArtioFixControlPlaneAcceptor(
            final FixControlPlane controlPlaneArg,
            final DepthCacheStore depthCacheStoreArg,
            final int retransmissionPortArg,
            final ArtioFrameSender senderArg) {
        this(controlPlaneArg, depthCacheStoreArg, retransmissionPortArg, senderArg, null);
    }

    /// Constructs the acceptor with the sender its replies go through and the instruments a
    /// request may name by `SecurityID` (Feature 041 RD-4).
    ///
    /// @param controlPlaneArg the F-037 control plane
    /// @param depthCacheStoreArg symbol resolution backing store
    /// @param retransmissionPortArg venue-wide retransmission port advertised
    ///                               in accept replies (tag 10004); zero
    ///                               omits the tag
    /// @param senderArg sends a framed reply, serialised with every other send on the session's
    ///                  publication
    /// @param instrumentServiceArg where a `SecurityID (48)` is looked up, or `null`: a request
    ///                             naming one is then refused as an unknown instrument
    public MdSbeArtioFixControlPlaneAcceptor(
            final FixControlPlane controlPlaneArg,
            final DepthCacheStore depthCacheStoreArg,
            final int retransmissionPortArg,
            final ArtioFrameSender senderArg,
            final @Nullable InstrumentService instrumentServiceArg) {
        this.instrumentService = instrumentServiceArg;
        this.sender = Objects.requireNonNull(senderArg, "sender");
        this.controlPlane = Objects.requireNonNull(controlPlaneArg, "controlPlane");
        this.depthCacheStore = Objects.requireNonNull(depthCacheStoreArg, "depthCacheStore");
        this.retransmissionPort = retransmissionPortArg;
        this.parserAcceptor = new RequestParserAcceptor();
        this.parser = new OtfParser(parserAcceptor, new LongDictionary());
        this.bodyCapacity = 1024;
        this.bodyBuffer = new byte[bodyCapacity];
        this.framer = new MdArtioFixFramer(2048);
    }

    // ------------------------------------------------------------------
    // SessionHandler callbacks
    // ------------------------------------------------------------------

    @Override
    public Action onMessage(final DirectBuffer buffer, final int offset, final int length,
                            final int libraryId, final Session session,
                            final int sequenceIndex, final long messageType,
                            final long timestampInNs, final long position,
                            final OnMessageInfo messageInfo) {
        if (messageType != MSG_TYPE_MARKET_DATA_REQUEST) {
            return Action.CONTINUE;
        }
        parserAcceptor.reset();
        parser.onMessage(buffer, offset, length);
        try {
            if (parserAcceptor.instruments().namesSecurityId()) {
                handleSecurityIdRequest(session);
                return Action.CONTINUE;
            }
            if (parserAcceptor.symbolCount() > 1 || parserAcceptor.symbolOverflow()) {
                // T-0232: a request naming several symbols is served for all of them.
                handleMultiSymbolRequest(session,
                        parserAcceptor.symbolOverflow() ? null : parserAcceptor.symbols(),
                        parserAcceptor.mdReqIdBuffer(), parserAcceptor.mdReqIdLength(),
                        parserAcceptor.subscriptionRequestType());
                return Action.CONTINUE;
            }
            handleMarketDataRequest(session,
                    parserAcceptor.symbolBuffer(), parserAcceptor.symbolLength(),
                    parserAcceptor.mdReqIdBuffer(), parserAcceptor.mdReqIdLength(),
                    parserAcceptor.subscriptionRequestType());
        } catch (final RuntimeException e) {
            LOG.error("Error handling SBE MD control-plane request: {}",
                    e.getMessage(), e);
        }
        return Action.CONTINUE;
    }

    @Override
    public void onTimeout(final int libraryId, final Session session) {
        LOG.debug("SBE control-plane session timeout: libraryId={} session={}",
                libraryId, session.id());
    }

    @Override
    public void onSlowStatus(final int libraryId, final Session session,
                              final boolean hasBecomeSlow) {
        LOG.debug("SBE control-plane session slow-status change: libraryId={} session={} slow={}",
                libraryId, session.id(), hasBecomeSlow);
    }

    @Override
    public Action onDisconnect(final int libraryId, final Session session,
                                final DisconnectReason reason) {
        // FixControlPlane retains the subscription map keyed by sessionId
        // string; logout/disconnect doesn't tear it down explicitly. A
        // re-logon with the same CompID pair re-uses the existing entries
        // (parity with the legacy QFJ acceptor's onLogout behaviour).
        LOG.info("SBE control-plane session disconnect: libraryId={} session={} reason={}",
                libraryId, session.id(), reason);
        return Action.CONTINUE;
    }

    @Override
    public void onSessionStart(final Session session) {
        LOG.info("SBE control-plane session start: id={} compId={}/{}",
                session.id(), session.compositeKey().localCompId(),
                session.compositeKey().remoteCompId());
    }

    // ------------------------------------------------------------------
    // Request handling — package-private for unit tests
    // ------------------------------------------------------------------

    /// Handles a decoded `35=V MarketDataRequest`. Package-private so unit
    /// tests can drive the handler directly without standing up an Artio
    /// engine + library.
    ///
    /// @param session     the originating Artio session
    /// @param symbol      `Symbol (55)` bytes (US-ASCII)
    /// @param symbolLen   valid bytes in `symbol`
    /// @param mdReqId     `MDReqID (262)` bytes (US-ASCII)
    /// @param mdReqIdLen  valid bytes in `mdReqId`
    /// @param subType     `SubscriptionRequestType (263)` byte
    void handleMarketDataRequest(final Session session,
                                  final byte[] symbol, final int symbolLen,
                                  final byte[] mdReqId, final int mdReqIdLen,
                                  final byte subType) {
        if (mdReqIdLen == 0) {
            LOG.warn("SBE control plane: discarding 35=V with no MDReqID, session={}",
                    session.id());
            return;
        }
        if (subType == (byte) '1') {
            handleSubscribe(session, symbol, symbolLen, mdReqId, mdReqIdLen);
        } else if (subType == (byte) '2') {
            handleUnsubscribe(session, symbol, symbolLen, mdReqId, mdReqIdLen);
        } else {
            LOG.info("SBE control plane: ignoring SubscriptionRequestType=0x{} session={}",
                    Integer.toHexString(subType & 0xFF), session.id());
            sendReject(session, mdReqId, mdReqIdLen,
                    REJ_UNSUPPORTED_SUBSCRIPTION_REQUEST_TYPE,
                    "Unsupported SubscriptionRequestType");
        }
    }

    /// T-0232 — handles a `35=V` naming more than one symbol. The request is one unit: it is
    /// served for every symbol or rejected whole with one reject. (Each `Symbol (55)` used to
    /// overwrite the one before, so only the last was served.)
    ///
    ///   - Subscribe: every symbol must be known, entitled and have a channel. Then each is
    ///     subscribed and answered with its own accept reply, which carries the request's
    ///     `MDReqID` and the instrument's `Symbol (55)` ahead of the channel tags; instruments
    ///     may be on different channels.
    ///   - Unsubscribe: every symbol must be known; all are unsubscribed, with one ack.
    ///
    /// Package-private for unit tests.
    ///
    /// @param session    the originating Artio session
    /// @param symbols    the request's symbols in request order, or `null` if it named more than
    ///                   the acceptor reads from one request
    /// @param mdReqId    `MDReqID (262)` bytes (US-ASCII)
    /// @param mdReqIdLen valid bytes in `mdReqId`
    /// @param subType    `SubscriptionRequestType (263)` byte
    void handleMultiSymbolRequest(final Session session, final String @Nullable [] symbols,
                                   final byte[] mdReqId, final int mdReqIdLen, final byte subType) {
        if (mdReqIdLen == 0) {
            LOG.warn("SBE control plane: discarding 35=V with no MDReqID, session={}", session.id());
            return;
        }
        if (symbols == null) {
            LOG.info("SBE control plane reject (more than {} symbols): session={}",
                    RequestParserAcceptor.MAX_SYMBOLS, session.id());
            sendReject(session, mdReqId, mdReqIdLen, REJ_LIMIT_EXCEEDED, "Too many symbols in request");
            return;
        }
        if (subType != (byte) '1' && subType != (byte) '2') {
            sendReject(session, mdReqId, mdReqIdLen, REJ_UNSUPPORTED_SUBSCRIPTION_REQUEST_TYPE,
                    "Unsupported SubscriptionRequestType");
            return;
        }
        final Map<String, Integer> instruments = resolveSymbols(session, symbols, mdReqId, mdReqIdLen);
        if (instruments == null) {
            return;
        }
        final String sessionKey = sessionKey(session);
        if (subType == (byte) '2') {
            for (final int instrumentId : instruments.values()) {
                controlPlane.requestUnsubscribe(sessionKey, instrumentId);
            }
            LOG.info("SBE control plane unsubscribe: session={} symbols={}", session.id(), instruments.keySet());
            sendUnsubscribeAck(session, mdReqId, mdReqIdLen);
            return;
        }
        subscribeAll(session, sessionKey, instruments, mdReqId, mdReqIdLen);
    }

    /// Resolves every symbol of a multi-symbol request to its instrument, in request order, or
    /// rejects the request whole on the first unknown symbol and returns `null`.
    private @Nullable Map<String, Integer> resolveSymbols(final Session session, final String[] symbols,
                                                          final byte[] mdReqId, final int mdReqIdLen) {
        final Map<String, Integer> instruments = new LinkedHashMap<>();
        for (final String symbol : symbols) {
            final int instrumentId = resolveInstrumentId(symbol);
            if (instrumentId < 0) {
                LOG.info("SBE control plane reject (unknown symbol): session={} symbol={}", session.id(), symbol);
                sendReject(session, mdReqId, mdReqIdLen, REJ_UNKNOWN_SYMBOL, "Unknown symbol: " + symbol);
                return null;
            }
            instruments.put(symbol, instrumentId);
        }
        return instruments;
    }

    /// Subscribes every instrument of a multi-symbol request, or none: the first refusal
    /// rejects the request whole.
    private void subscribeAll(final Session session, final String sessionKey,
                              final Map<String, Integer> instruments,
                              final byte[] mdReqId, final int mdReqIdLen) {
        for (final Map.Entry<String, Integer> instrument : instruments.entrySet()) {
            final FixControlPlane.SubscribeRejection rejection =
                    controlPlane.checkSubscribe(sessionKey, instrument.getValue());
            if (rejection != null) {
                final String text = rejection.reasonText() != null ? rejection.reasonText() : "Subscribe rejected";
                LOG.info("SBE control plane reject: session={} symbol={} reason={} text={}",
                        session.id(), instrument.getKey(), rejection.mdReqRejReason(), text);
                sendReject(session, mdReqId, mdReqIdLen, rejection.mdReqRejReason(), text);
                return;
            }
        }
        for (final Map.Entry<String, Integer> instrument : instruments.entrySet()) {
            final FixControlPlane.SubscribeOutcome outcome =
                    controlPlane.requestSubscribe(sessionKey, instrument.getValue());
            if (outcome instanceof FixControlPlane.SubscribeAcceptance accept) {
                sendAccept(session, mdReqId, mdReqIdLen, accept.channels(), instrument.getKey());
            }
        }
        LOG.info("SBE control plane accept: session={} symbols={}", session.id(), instruments.keySet());
    }

    /// Feature 041 RD-4 — a `35=V` naming an instrument by `SecurityID (48)` and
    /// `SecurityIDSource (22)`. Each entry is resolved to its instrument's symbol, and the request
    /// is then served as one naming those symbols. An unknown pair, or a pair and a `Symbol`
    /// naming different instruments, is rejected with `MDReqRejReason=0` (unknown symbol); a
    /// `SecurityID` without its source, or the reverse, with no reason code.
    private void handleSecurityIdRequest(final Session session) {
        final MdRequestInstruments entries = parserAcceptor.instruments();
        final byte[] mdReqId = parserAcceptor.mdReqIdBuffer();
        final int mdReqIdLen = parserAcceptor.mdReqIdLength();
        final byte subType = parserAcceptor.subscriptionRequestType();
        if (mdReqIdLen == 0) {
            LOG.warn("SBE control plane: discarding 35=V with no MDReqID, session={}", session.id());
            return;
        }
        if (entries.overflow()) {
            handleMultiSymbolRequest(session, null, mdReqId, mdReqIdLen, subType);
            return;
        }
        if (!entries.resolve(instrumentService)) {
            LOG.info("SBE control plane reject (instrument): session={} text={}", session.id(), entries.refusal());
            sendReject(session, mdReqId, mdReqIdLen,
                    entries.refusalUnknownInstrument() ? REJ_UNKNOWN_SYMBOL : -1, entries.refusal());
            return;
        }
        final String[] symbols = entries.resolvedSymbols();
        if (symbols.length == 1) {
            final byte[] symbol = symbols[0].getBytes(StandardCharsets.US_ASCII);
            handleMarketDataRequest(session, symbol, symbol.length, mdReqId, mdReqIdLen, subType);
        } else {
            handleMultiSymbolRequest(session, symbols, mdReqId, mdReqIdLen, subType);
        }
    }

    private void handleSubscribe(final Session session,
                                  final byte[] symbolAscii, final int symbolLen,
                                  final byte[] mdReqId, final int mdReqIdLen) {
        if (symbolLen == 0) {
            LOG.info("SBE control plane reject (missing symbol): session={}", session.id());
            sendReject(session, mdReqId, mdReqIdLen, REJ_UNKNOWN_SYMBOL,
                    "Symbol (tag 55) absent");
            return;
        }
        final String symbol = new String(symbolAscii, 0, symbolLen, StandardCharsets.US_ASCII);
        final int instrumentId = resolveInstrumentId(symbol);
        if (instrumentId < 0) {
            LOG.info("SBE control plane reject (unknown symbol): session={} symbol={}",
                    session.id(), symbol);
            sendReject(session, mdReqId, mdReqIdLen, REJ_UNKNOWN_SYMBOL,
                    "Unknown symbol: " + symbol);
            return;
        }
        final String sessionKey = sessionKey(session);
        final FixControlPlane.SubscribeOutcome outcome =
                controlPlane.requestSubscribe(sessionKey, instrumentId);
        if (outcome instanceof FixControlPlane.SubscribeRejection rejection) {
            final int reasonCode = rejection.mdReqRejReason();
            final String reasonText = rejection.reasonText() != null
                    ? rejection.reasonText() : "Subscribe rejected";
            LOG.info("SBE control plane reject: session={} symbol={} reason={} text={}",
                    session.id(), symbol, reasonCode, reasonText);
            sendReject(session, mdReqId, mdReqIdLen, reasonCode, reasonText);
            return;
        }
        final FixControlPlane.SubscribeAcceptance accept =
                (FixControlPlane.SubscribeAcceptance) outcome;
        LOG.info("SBE control plane accept: session={} symbol={} channels={}",
                session.id(), symbol, accept.channels().size());
        sendAccept(session, mdReqId, mdReqIdLen, accept.channels(), null);
    }

    private void handleUnsubscribe(final Session session,
                                    final byte[] symbolAscii, final int symbolLen,
                                    final byte[] mdReqId, final int mdReqIdLen) {
        if (symbolLen == 0) {
            sendReject(session, mdReqId, mdReqIdLen, REJ_UNKNOWN_SYMBOL,
                    "Symbol (tag 55) absent");
            return;
        }
        final String symbol = new String(symbolAscii, 0, symbolLen, StandardCharsets.US_ASCII);
        final int instrumentId = resolveInstrumentId(symbol);
        if (instrumentId < 0) {
            sendReject(session, mdReqId, mdReqIdLen, REJ_UNKNOWN_SYMBOL,
                    "Unknown symbol: " + symbol);
            return;
        }
        controlPlane.requestUnsubscribe(sessionKey(session), instrumentId);
        LOG.info("SBE control plane unsubscribe: session={} symbol={}",
                session.id(), symbol);
        sendUnsubscribeAck(session, mdReqId, mdReqIdLen);
    }

    // ------------------------------------------------------------------
    // Reply builders
    // ------------------------------------------------------------------

    private void sendAccept(final Session session, final byte[] mdReqId, final int mdReqIdLen,
                             final List<MdSbeChannelAccess> channels, final @Nullable String symbol) {
        int pos = writeReplyPrefix();
        if (symbol != null) {
            // T-0232: one reply per instrument of a multi-symbol request; this says which.
            pos = writeStringField(pos, TAG_SYMBOL_REPLY, symbol);
        }
        final String transportKind = pickTransportKind(channels);
        if (transportKind != null) {
            pos = writeStringField(pos, TAG_TRANSPORT_KIND, transportKind);
        }
        // T-0232: the venue's own plugin has one `live` channel carrying the A feed and, when
        // configured, the B feed; its endpoints are A then B. A plugin may instead name them
        // `live-a` and `live-b`.
        String liveA = endpointFor(channels, CHANNEL_LIVE_A);
        if (liveA == null) {
            liveA = endpointAt(channels, CHANNEL_LIVE, 0);
        }
        if (liveA != null) {
            pos = writeStringField(pos, TAG_LIVE_A, liveA);
        }
        String liveB = endpointFor(channels, CHANNEL_LIVE_B);
        if (liveB == null) {
            liveB = endpointAt(channels, CHANNEL_LIVE, 1);
        }
        if (liveB != null) {
            pos = writeStringField(pos, TAG_LIVE_B, liveB);
        }
        final String snapshot = endpointFor(channels, CHANNEL_SNAPSHOT);
        if (snapshot != null) {
            pos = writeStringField(pos, TAG_SNAPSHOT, snapshot);
        }
        if (retransmissionPort > 0) {
            pos = writeIntField(pos, TAG_RETRANSMISSION_PORT, retransmissionPort);
        }
        send(session, mdReqId, mdReqIdLen, pos);
    }

    private void sendReject(final Session session, final byte[] mdReqId, final int mdReqIdLen,
                             final int reasonCode, final String reasonText) {
        int pos = writeReplyPrefix();
        if (reasonCode >= 0) {
            // T-0217: a negative code means no FIX 4.4 MDReqRejReason fits; 281 is optional.
            pos = writeIntField(pos, 281, reasonCode);
        }
        pos = writeStringField(pos, 58, reasonText);
        send(session, mdReqId, mdReqIdLen, pos);
    }

    private void sendUnsubscribeAck(final Session session, final byte[] mdReqId, final int mdReqIdLen) {
        final int pos = writeReplyPrefix();
        send(session, mdReqId, mdReqIdLen, pos);
    }

    private int writeReplyPrefix() {
        System.arraycopy(MSG_TYPE_REPLY_PREFIX, 0, bodyBuffer, 0, MSG_TYPE_REPLY_PREFIX.length);
        bodyBuffer[MSG_TYPE_REPLY_PREFIX.length] = SOH;
        return MSG_TYPE_PREFIX_LEN;
    }

    private int writeStringField(final int posIn, final int tag, final String value) {
        final byte[] valueBytes = value.getBytes(StandardCharsets.US_ASCII);
        final int needed = tagWidth(tag) + 1 + valueBytes.length + 1;
        if (posIn + needed > bodyCapacity) {
            throw new IllegalStateException(
                    "SBE control-plane reply overflow at tag " + tag);
        }
        int pos = posIn;
        pos = writeTagPrefix(pos, tag);
        System.arraycopy(valueBytes, 0, bodyBuffer, pos, valueBytes.length);
        pos += valueBytes.length;
        bodyBuffer[pos++] = SOH;
        return pos;
    }

    private int writeIntField(final int posIn, final int tag, final int value) {
        final int width = intWidth(value);
        final int needed = tagWidth(tag) + 1 + width + 1;
        if (posIn + needed > bodyCapacity) {
            throw new IllegalStateException(
                    "SBE control-plane reply overflow at tag " + tag);
        }
        int pos = posIn;
        pos = writeTagPrefix(pos, tag);
        pos = writeIntAscii(pos, value);
        bodyBuffer[pos++] = SOH;
        return pos;
    }

    private int writeTagPrefix(final int posIn, final int tag) {
        int pos = writeIntAscii(posIn, tag);
        bodyBuffer[pos++] = '=';
        return pos;
    }

    private int writeIntAscii(final int posIn, final int value) {
        if (value == 0) {
            bodyBuffer[posIn] = '0';
            return posIn + 1;
        }
        int v = value;
        if (v < 0) {
            bodyBuffer[posIn] = '-';
            v = -v;
        }
        final int width = intWidth(value);
        int p = posIn + width - 1;
        while (v > 0) {
            bodyBuffer[p--] = (byte) ('0' + v % 10);
            v /= 10;
        }
        return posIn + width;
    }

    private static int tagWidth(final int tag) {
        return intWidth(tag);
    }

    private static int intWidth(final int value) {
        if (value < 0) {
            return 1 + intWidth(-value);
        }
        int width = 1;
        for (int v = value; v >= 10; v /= 10) {
            width++;
        }
        return width;
    }

    /// Frames the assembled body and sends it through the [ArtioFrameSender].
    /// Overridable hook so unit tests can capture the framed wire bytes
    /// without a real Artio session.
    ///
    /// @param session    the destination session
    /// @param mdReqId    the subscriber's `MDReqID` bytes
    /// @param mdReqIdLen valid bytes in `mdReqId`
    /// @param bodyLen    the assembled body length in {@link #bodyBuffer}
    protected void send(final Session session, final byte[] mdReqId, final int mdReqIdLen,
                         final int bodyLen) {
        if (!session.isActive()) {
            LOG.debug("SBE control-plane send skipped (session inactive): session={}",
                    session.id());
            return;
        }
        final byte[] senderCompIdBytes = session.compositeKey().localCompId()
                .getBytes(StandardCharsets.US_ASCII);
        final byte[] targetCompIdBytes = session.compositeKey().remoteCompId()
                .getBytes(StandardCharsets.US_ASCII);
        // T-0259: the sequence number is taken, the frame built and the reply sent under the lock
        // of the session's publication.
        final long position = sender.sendNextInSequence(session, new ArtioFrameSender.SequencedFrame() {
            @Override
            public void frame(final int seqNum) {
                framer.frame(
                        bodyBuffer, 0, bodyLen,
                        mdReqId, 0, mdReqIdLen, MSG_TYPE_PREFIX_LEN,
                        senderCompIdBytes, 0, senderCompIdBytes.length,
                        targetCompIdBytes, 0, targetCompIdBytes.length,
                        seqNum, RealTime.millis());
            }

            @Override
            public DirectBuffer buffer() {
                return framer.buffer();
            }

            @Override
            public int offset() {
                return framer.frameOffset();
            }

            @Override
            public int length() {
                return framer.frameLength();
            }
        }, MSG_TYPE_MARKET_DATA_REQUEST_REJECT);
        if (position < 0L) {
            final boolean isBackPressure = position == Publication.BACK_PRESSURED
                    || position == Publication.ADMIN_ACTION;
            LOG.warn("SBE control-plane trySend failed (position={}{}): session={}",
                    position, isBackPressure ? ", back-pressured" : "", session.id());
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /// Builds the QuickFIX/J-style session-id string consumed by
    /// {@link FixControlPlane.Entitlements} via
    /// {@code MembershipServiceEntitlements.parseSessionId}.
    static String sessionKey(final Session session) {
        return "FIX.4.4:" + session.compositeKey().localCompId() + "->"
                + session.compositeKey().remoteCompId();
    }

    private int resolveInstrumentId(final String symbol) {
        return depthCacheStore.instrumentIdOf(symbol);
    }

    private static @Nullable String pickTransportKind(final List<MdSbeChannelAccess> channels) {
        for (final MdSbeChannelAccess c : channels) {
            if (c.transportKind() != null) {
                return c.transportKind().name();
            }
        }
        return null;
    }

    private static @Nullable String endpointFor(final List<MdSbeChannelAccess> channels,
                                                  final String channelName) {
        for (final MdSbeChannelAccess c : channels) {
            if (channelName.equals(c.channelName())) {
                if (!c.transportDetails().isEmpty()) {
                    return c.transportDetails().get(0);
                }
                return c.channelName();
            }
        }
        return null;
    }

    /// The `index`-th endpoint of the channel named `channelName`, or `null`.
    private static @Nullable String endpointAt(final List<MdSbeChannelAccess> channels,
                                                 final String channelName, final int index) {
        for (final MdSbeChannelAccess c : channels) {
            if (channelName.equals(c.channelName()) && c.transportDetails().size() > index) {
                return c.transportDetails().get(index);
            }
        }
        return null;
    }

    /// Visible for tests — exposes the accumulated `35=V` field state from
    /// the most recent parse.
    RequestParserAcceptor parserAcceptor() {
        return parserAcceptor;
    }

    /// Visible for tests — snapshot of the assembled reply body bytes.
    /// Used by `MdSbeArtioFixControlPlaneAcceptorTest` to inspect the
    /// pre-framed body of the most recently constructed reply without
    /// driving the Artio framer + Session.trySend collaborators.
    ///
    /// @param bodyLen the body length recorded by the reply builders
    /// @return a defensive copy of `bodyBuffer[0..bodyLen]`
    protected byte[] bodyBufferRange(final int bodyLen) {
        final byte[] copy = new byte[bodyLen];
        System.arraycopy(bodyBuffer, 0, copy, 0, bodyLen);
        return copy;
    }

    // ------------------------------------------------------------------
    // OTF acceptor — collects the four `35=V` fields we care about
    // ------------------------------------------------------------------

    /// Accumulates the fields from one inbound `35=V` into pre-sized
    /// reusable buffers. The handler resets state between messages.
    static final class RequestParserAcceptor implements OtfMessageAcceptor {

        /// T-0232: the most symbols read from one request; a request naming more is rejected.
        static final int MAX_SYMBOLS = 256;

        private static final int FIELD_BUFFER_SIZE = 64;
        private static final int TAG_SYMBOL = 55;
        private static final int TAG_MD_REQ_ID = 262;
        private static final int TAG_SUBSCRIPTION_REQUEST_TYPE = 263;

        private final byte[] symbolBuffer = new byte[FIELD_BUFFER_SIZE];
        private final byte[] mdReqIdBuffer = new byte[FIELD_BUFFER_SIZE];
        /// T-0232: every `Symbol (55)` of the request, `FIELD_BUFFER_SIZE` bytes apart.
        private final byte[] symbolsBuffer = new byte[MAX_SYMBOLS * FIELD_BUFFER_SIZE];
        private final int[] symbolLengths = new int[MAX_SYMBOLS];
        private int symbolCount;
        private boolean symbolOverflow;
        private int symbolLength;
        private int mdReqIdLength;
        private byte subscriptionRequestType;
        /// Feature 041 RD-4: the request's entries, by Symbol and by SecurityID.
        private final MdRequestInstruments instruments = new MdRequestInstruments();

        RequestParserAcceptor() { }

        /// The request's entries, by `Symbol` and by `SecurityID` (Feature 041 RD-4).
        MdRequestInstruments instruments() {
            return instruments;
        }

        void reset() {
            instruments.reset();
            symbolLength = 0;
            symbolCount = 0;
            symbolOverflow = false;
            mdReqIdLength = 0;
            subscriptionRequestType = 0;
        }

        byte[] symbolBuffer() {
            return symbolBuffer;
        }

        int symbolLength() {
            return symbolLength;
        }

        /// How many `Symbol (55)` values the request carried, up to [#MAX_SYMBOLS] (T-0232).
        int symbolCount() {
            return symbolCount;
        }

        /// Whether the request named more than [#MAX_SYMBOLS] symbols (T-0232).
        boolean symbolOverflow() {
            return symbolOverflow;
        }

        /// The request's symbols in request order (T-0232). Allocates.
        String[] symbols() {
            String[] out = new String[symbolCount];
            for (int i = 0; i < symbolCount; i++) {
                out[i] = new String(symbolsBuffer, i * FIELD_BUFFER_SIZE, symbolLengths[i],
                        StandardCharsets.US_ASCII);
            }
            return out;
        }

        byte[] mdReqIdBuffer() {
            return mdReqIdBuffer;
        }

        int mdReqIdLength() {
            return mdReqIdLength;
        }

        byte subscriptionRequestType() {
            return subscriptionRequestType;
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
            switch (tag) {
                case TAG_SYMBOL -> {
                    final int copy = Math.min(length, symbolBuffer.length);
                    buffer.getBytes(symbolBuffer, offset, copy);
                    symbolLength = copy;
                    if (symbolCount < MAX_SYMBOLS) {
                        buffer.getBytes(offset, symbolsBuffer, symbolCount * FIELD_BUFFER_SIZE, copy);
                        symbolLengths[symbolCount++] = copy;
                    } else {
                        symbolOverflow = true;
                    }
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
                default -> {
                    // ignored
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
    }
}
