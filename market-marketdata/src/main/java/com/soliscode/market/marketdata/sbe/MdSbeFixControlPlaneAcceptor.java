package com.soliscode.market.marketdata.sbe;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.spi.MdSbeChannelAccess;

import quickfix.Application;
import quickfix.ConfigError;
import quickfix.DefaultMessageFactory;
import quickfix.Dictionary;
import quickfix.DoNotSend;
import quickfix.FieldNotFound;
import quickfix.IncorrectDataFormat;
import quickfix.IncorrectTagValue;
import quickfix.MemoryStoreFactory;
import quickfix.Message;
import quickfix.RejectLogon;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionNotFound;
import quickfix.SessionSettings;
import quickfix.ThreadedSocketAcceptor;
import quickfix.UnsupportedMessageType;
import quickfix.field.MDReqID;
import quickfix.field.MDReqRejReason;
import quickfix.field.MsgType;
import quickfix.field.SubscriptionRequestType;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.fix44.MarketDataRequestReject;

/// QuickFIX/J acceptor for the F-037 SBE market-data control plane (T-0101).
///
/// Listens on a dedicated FIX port and routes inbound `35=V`
/// MarketDataRequest messages into {@link FixControlPlane}. Replies to
/// every request with a `35=Y` MarketDataRequestReject — accept and
/// reject share the same message type per `design.md §6`. Subscribers
/// distinguish accept from reject by the presence of the F-037 custom
/// tag 10000.
///
/// **Reply format.**
///
/// On acceptance, the reply carries:
/// * `MDReqID` (262) — echoed from the request.
/// * Custom tag `10000` — common transport kind (e.g.,
///   `AERON_MULTICAST`).
/// * Custom tags `10001/10002/10003` — channel names of `live-a`,
///   `live-b`, `snapshot` channels respectively. (Phase 1: emits the
///   channel name; full endpoint strings land when
///   {@code MdSbeChannelBinding} gains an `endpoint()` accessor.)
/// * Custom tag `10004` — venue-wide retransmission port from
///   properties.
///
/// On rejection, the reply carries:
/// * `MDReqID` (262) — echoed from the request.
/// * `MDReqRejReason` (281) — value from
///   {@link FixControlPlane.SubscribeRejection#mdReqRejReason()}.
/// * `Text` (58) — human-readable reason from `SubscribeRejection`.
///
/// **Symbol resolution.** Inbound requests carry `Symbol` (tag 55);
/// `FixControlPlane.requestSubscribe` takes `int instrumentId`. The
/// acceptor reuses F-026's pattern: scan `DepthCacheStore` for an entry
/// whose `symbol()` matches.
///
/// **Threading.** QFJ acceptor is multi-threaded
/// ({@link ThreadedSocketAcceptor}); each session has its own callback
/// thread. The handler delegates to `FixControlPlane`, whose internal
/// state is `ConcurrentHashMap`-backed and safe under concurrent
/// access. The Session.sendToTarget reply goes back on the same QFJ
/// session thread.
public class MdSbeFixControlPlaneAcceptor implements Application {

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

    /// Channel name the F-037 default plugin uses for the primary live
    /// channel. Mapped to {@link #TAG_LIVE_A}.
    public static final String CHANNEL_LIVE_A = "live-a";
    /// Channel name for the redundant `B` live feed. Mapped to
    /// {@link #TAG_LIVE_B}.
    public static final String CHANNEL_LIVE_B = "live-b";
    /// Channel name for the snapshot channel. Mapped to
    /// {@link #TAG_SNAPSHOT}.
    public static final String CHANNEL_SNAPSHOT = "snapshot";

    private static final Logger log =
            LoggerFactory.getLogger(MdSbeFixControlPlaneAcceptor.class);

    /// Identifies a configured FIX session pair.
    ///
    /// @param senderCompId acceptor (venue) SenderCompID
    /// @param targetCompId client TargetCompID
    public record SessionEntry(String senderCompId, String targetCompId) { }

    private final FixControlPlane controlPlane;
    private final DepthCacheStore depthCacheStore;
    private final int port;
    private final int retransmissionPort;
    private final List<SessionEntry> sessions;

    private final AtomicReference<@Nullable ThreadedSocketAcceptor> acceptor =
            new AtomicReference<>(null);

    /// Constructs the acceptor.
    ///
    /// @param controlPlaneArg the F-037 control plane
    /// @param depthCacheStoreArg symbol resolution backing store
    /// @param portArg TCP listen port
    /// @param retransmissionPortArg venue-wide retransmission port advertised
    ///                               in accept replies (tag 10004)
    /// @param sessionsArg configured FIX session identities
    public MdSbeFixControlPlaneAcceptor(
            final FixControlPlane controlPlaneArg,
            final DepthCacheStore depthCacheStoreArg,
            final int portArg,
            final int retransmissionPortArg,
            final List<SessionEntry> sessionsArg) {
        this.controlPlane = controlPlaneArg;
        this.depthCacheStore = depthCacheStoreArg;
        this.port = portArg;
        this.retransmissionPort = retransmissionPortArg;
        this.sessions = List.copyOf(sessionsArg);
    }

    /// Starts the QFJ acceptor. Idempotent — a subsequent call before
    /// {@link #stop()} is a no-op.
    public void start() {
        if (acceptor.get() != null) {
            return;
        }
        try {
            SessionSettings settings = buildSessionSettings();
            ThreadedSocketAcceptor a = new ThreadedSocketAcceptor(
                    this, new MemoryStoreFactory(),
                    settings, new DefaultMessageFactory());
            a.start();
            acceptor.set(a);
            log.info("MdSbeFixControlPlaneAcceptor started on port {}", port);
        } catch (ConfigError | RuntimeException e) {
            log.error("Failed to start MdSbeFixControlPlaneAcceptor: {}",
                    e.getMessage(), e);
            throw new IllegalStateException(
                    "MdSbeFixControlPlaneAcceptor startup failed", e);
        }
    }

    /// Stops the QFJ acceptor. Idempotent.
    public void stop() {
        ThreadedSocketAcceptor a = acceptor.getAndSet(null);
        if (a != null) {
            a.stop();
            log.info("MdSbeFixControlPlaneAcceptor stopped");
        }
    }

    // ------------------------------------------------------------------
    // QFJ Application callbacks
    // ------------------------------------------------------------------

    @Override
    public void onCreate(final SessionID sessionId) {
        log.info("SBE control-plane FIX session created: {}", sessionId);
    }

    @Override
    public void onLogon(final SessionID sessionId) {
        log.info("SBE control-plane FIX session logon: {}", sessionId);
    }

    @Override
    public void onLogout(final SessionID sessionId) {
        log.info("SBE control-plane FIX session logout: {}", sessionId);
        // FixControlPlane retains the subscription map keyed by sessionId
        // string; logout doesn't tear it down explicitly. Re-logon with the
        // same SessionID re-uses the existing entries. A follow-up task can
        // add an explicit reaper if subscription state needs to be bounded.
    }

    @Override
    public void toAdmin(final Message message, final SessionID sessionId) { }

    @Override
    public void fromAdmin(final Message message, final SessionID sessionId)
            throws FieldNotFound, IncorrectDataFormat,
                   IncorrectTagValue, RejectLogon { }

    @Override
    public void toApp(final Message message, final SessionID sessionId)
            throws DoNotSend { }

    @Override
    public void fromApp(final Message message, final SessionID sessionId)
            throws FieldNotFound, IncorrectDataFormat,
                   IncorrectTagValue, UnsupportedMessageType {
        String msgType = message.getHeader().getString(MsgType.FIELD);
        if (MsgType.MARKET_DATA_REQUEST.equals(msgType)) {
            try {
                handleMarketDataRequest(message, sessionId);
            } catch (RuntimeException e) {
                log.error("Error handling SBE MD control-plane request: {}",
                        e.getMessage(), e);
            }
        } else {
            throw new UnsupportedMessageType();
        }
    }

    /// Handles a `35=V` MarketDataRequest. Package-private so unit tests
    /// can drive the handler directly without standing up a QFJ acceptor.
    ///
    /// @param message the inbound `35=V`
    /// @param sessionId the originating FIX session
    /// @throws FieldNotFound if `SubscriptionRequestType` (263) is absent
    void handleMarketDataRequest(final Message message, final SessionID sessionId)
            throws FieldNotFound {
        char subType = message.getChar(SubscriptionRequestType.FIELD);
        String mdReqId = readStringOrDefault(message, MDReqID.FIELD, "UNKNOWN");
        String symbol = readSymbol(message);

        if (subType == SubscriptionRequestType.SNAPSHOT_UPDATES) {
            handleSubscribe(sessionId, mdReqId, symbol);
        } else if (subType == SubscriptionRequestType
                .DISABLE_PREVIOUS_SNAPSHOT_UPDATE_REQUEST) {
            handleUnsubscribe(sessionId, mdReqId, symbol);
        } else {
            log.info("SBE control plane: ignoring SubscriptionRequestType={} "
                            + "(only 1/2 supported)", subType);
            sendReject(sessionId, mdReqId, MDReqRejReason.UNSUPPORTED_SUBSCRIPTIONREQUESTTYPE,
                    "Unsupported SubscriptionRequestType");
        }
    }

    private void handleSubscribe(final SessionID sessionId, final String mdReqId,
                                  final @Nullable String symbol) {
        if (symbol == null || symbol.isEmpty()) {
            log.info("SBE control plane reject (missing symbol): {}", sessionId);
            sendReject(sessionId, mdReqId, MDReqRejReason.UNKNOWN_SYMBOL,
                    "Symbol (tag 55) absent");
            return;
        }
        int instrumentId = resolveInstrumentId(symbol);
        if (instrumentId < 0) {
            log.info("SBE control plane reject (unknown symbol): {} symbol={}",
                    sessionId, symbol);
            sendReject(sessionId, mdReqId, MDReqRejReason.UNKNOWN_SYMBOL,
                    "Unknown symbol: " + symbol);
            return;
        }
        FixControlPlane.SubscribeOutcome outcome =
                controlPlane.requestSubscribe(sessionId.toString(), instrumentId);
        if (outcome instanceof FixControlPlane.SubscribeRejection rejection) {
            int reasonCode = rejection.mdReqRejReason();
            String reasonText = rejection.reasonText() != null
                    ? rejection.reasonText() : "Subscribe rejected";
            log.info("SBE control plane reject: {} symbol={} reason={} text={}",
                    sessionId, symbol, reasonCode, reasonText);
            sendRejectInt(sessionId, mdReqId, reasonCode, reasonText);
            return;
        }
        FixControlPlane.SubscribeAcceptance accept =
                (FixControlPlane.SubscribeAcceptance) outcome;
        log.info("SBE control plane accept: {} symbol={} channels={}",
                sessionId, symbol, accept.channels().size());
        sendAccept(sessionId, mdReqId, accept.channels());
    }

    private void handleUnsubscribe(final SessionID sessionId, final String mdReqId,
                                    final @Nullable String symbol) {
        if (symbol == null || symbol.isEmpty()) {
            sendReject(sessionId, mdReqId, MDReqRejReason.UNKNOWN_SYMBOL,
                    "Symbol (tag 55) absent");
            return;
        }
        int instrumentId = resolveInstrumentId(symbol);
        if (instrumentId < 0) {
            sendReject(sessionId, mdReqId, MDReqRejReason.UNKNOWN_SYMBOL,
                    "Unknown symbol: " + symbol);
            return;
        }
        controlPlane.requestUnsubscribe(sessionId.toString(), instrumentId);
        log.info("SBE control plane unsubscribe: {} symbol={}",
                sessionId, symbol);
        // Echo a minimal `35=Y` acknowledgement carrying just the MDReqID
        // so subscribers can match the unsubscribe request with its reply.
        // No reject reason; presence of the message + matching MDReqID is
        // the acknowledgement.
        sendUnsubscribeAck(sessionId, mdReqId);
    }

    /// Phase 1 reply: emits the channel names as the values for the
    /// `live-a` / `live-b` / `snapshot` tags. When
    /// `MdSbeChannelBinding` gains an `endpoint()` accessor and the
    /// control plane threads it through `MdSbeChannelAccess.transportDetails`,
    /// the acceptor will emit endpoint strings here instead.
    private void sendAccept(final SessionID sessionId, final String mdReqId,
                             final List<MdSbeChannelAccess> channels) {
        try {
            MarketDataRequestReject reply = new MarketDataRequestReject();
            reply.set(new MDReqID(mdReqId));
            String transportKind = pickTransportKind(channels);
            if (transportKind != null) {
                reply.setString(TAG_TRANSPORT_KIND, transportKind);
            }
            String liveA = endpointFor(channels, CHANNEL_LIVE_A);
            String liveB = endpointFor(channels, CHANNEL_LIVE_B);
            String snapshot = endpointFor(channels, CHANNEL_SNAPSHOT);
            if (liveA != null) {
                reply.setString(TAG_LIVE_A, liveA);
            }
            if (liveB != null) {
                reply.setString(TAG_LIVE_B, liveB);
            }
            if (snapshot != null) {
                reply.setString(TAG_SNAPSHOT, snapshot);
            }
            if (retransmissionPort > 0) {
                reply.setInt(TAG_RETRANSMISSION_PORT, retransmissionPort);
            }
            send(reply, sessionId);
        } catch (RuntimeException e) {
            log.warn("Failed to send SBE control-plane accept to {}",
                    sessionId, e);
        }
    }

    private void sendReject(final SessionID sessionId, final String mdReqId,
                             final char reasonCode, final String reasonText) {
        try {
            MarketDataRequestReject rej = new MarketDataRequestReject();
            rej.set(new MDReqID(mdReqId));
            rej.set(new MDReqRejReason(reasonCode));
            rej.set(new Text(reasonText));
            send(rej, sessionId);
        } catch (RuntimeException e) {
            log.warn("Failed to send SBE control-plane reject to {}",
                    sessionId, e);
        }
    }

    /// Reject with a non-char numeric reason code (e.g.,
    /// {@link FixControlPlane#MDREQ_REJ_REASON_NO_CHANNEL} = 99, which
    /// is outside the FIX 4.4 single-char dictionary).
    private void sendRejectInt(final SessionID sessionId, final String mdReqId,
                                final int reasonCode, final String reasonText) {
        try {
            MarketDataRequestReject rej = new MarketDataRequestReject();
            rej.set(new MDReqID(mdReqId));
            rej.setInt(MDReqRejReason.FIELD, reasonCode);
            rej.set(new Text(reasonText));
            send(rej, sessionId);
        } catch (RuntimeException e) {
            log.warn("Failed to send SBE control-plane reject to {}",
                    sessionId, e);
        }
    }

    private void sendUnsubscribeAck(final SessionID sessionId, final String mdReqId) {
        try {
            MarketDataRequestReject reply = new MarketDataRequestReject();
            reply.set(new MDReqID(mdReqId));
            send(reply, sessionId);
        } catch (RuntimeException e) {
            log.warn("Failed to send SBE control-plane unsubscribe ack to {}",
                    sessionId, e);
        }
    }

    /// Hook for sending a built FIX message. Default implementation routes
    /// through the QFJ global session table. Tests override this to
    /// capture outgoing messages without standing up a real acceptor.
    ///
    /// @param message the FIX message to send
    /// @param sessionId the destination session
    protected void send(final Message message, final SessionID sessionId) {
        try {
            Session.sendToTarget(message, sessionId);
        } catch (SessionNotFound e) {
            log.warn("SBE control-plane send to {}: session not found", sessionId);
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private int resolveInstrumentId(final String symbol) {
        // Reuses F-026's MarketDataFIXAcceptor pattern (DepthCacheStore scan).
        // Operators get identical symbol resolution behavior on both ports.
        for (int id : depthCacheStore.instrumentIds()) {
            DepthCacheEntry entry = depthCacheStore.get(id);
            if (entry != null && symbol.equals(entry.symbol())) {
                return id;
            }
        }
        return -1;
    }

    private static @Nullable String readSymbol(final Message message) {
        try {
            return message.getString(Symbol.FIELD);
        } catch (FieldNotFound e) {
            // Fall through — parse raw message for tag 55. The F-026
            // acceptor uses the same trick when UseDataDictionary=N
            // skips repeating-group decoding.
        }
        String raw = message.toString();
        int idx = raw.indexOf("55=");
        if (idx < 0) {
            return null;
        }
        int end = raw.indexOf('\001', idx);
        return raw.substring(idx + 3, end > idx ? end : raw.length());
    }

    private static String readStringOrDefault(final Message message, final int tag,
                                                final String fallback) {
        try {
            return message.getString(tag);
        } catch (FieldNotFound e) {
            return fallback;
        }
    }

    private static @Nullable String pickTransportKind(final List<MdSbeChannelAccess> channels) {
        for (MdSbeChannelAccess c : channels) {
            if (c.transportKind() != null) {
                return c.transportKind().name();
            }
        }
        return null;
    }

    private static @Nullable String endpointFor(final List<MdSbeChannelAccess> channels,
                                                  final String channelName) {
        for (MdSbeChannelAccess c : channels) {
            if (channelName.equals(c.channelName())) {
                if (!c.transportDetails().isEmpty()) {
                    return c.transportDetails().get(0);
                }
                // Phase 1: emit the channel name itself when no endpoint
                // details have been populated by the plugin.
                return c.channelName();
            }
        }
        return null;
    }

    private SessionSettings buildSessionSettings() throws ConfigError {
        SessionSettings settings = new SessionSettings();
        Dictionary defaults = new Dictionary();
        defaults.setString("ConnectionType", "acceptor");
        defaults.setString("SocketAcceptPort", String.valueOf(port));
        defaults.setString("StartTime", "00:00:00");
        defaults.setString("EndTime", "00:00:00");
        defaults.setString("HeartBtInt", "30");
        defaults.setString("BeginString", "FIX.4.4");
        defaults.setString("UseDataDictionary", "N");
        defaults.setString("ResetOnLogon", "Y");
        defaults.setString("SocketReuseAddress", "Y");
        settings.set(defaults);
        for (SessionEntry entry : sessions) {
            SessionID sid = new SessionID(
                    "FIX.4.4", entry.senderCompId(), entry.targetCompId());
            settings.set(sid, new Dictionary());
        }
        return settings;
    }
}
