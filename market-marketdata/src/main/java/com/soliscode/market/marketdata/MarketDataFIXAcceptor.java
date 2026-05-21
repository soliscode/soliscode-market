package com.soliscode.market.marketdata;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.features.FeatureRejectText;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;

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
import quickfix.field.MDUpdateType;
import quickfix.field.MsgType;
import quickfix.field.NoRelatedSym;
import quickfix.field.SubscriptionRequestType;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.fix44.MarketDataRequestReject;

/// Manages the QuickFIX/J ThreadedSocketAcceptor lifecycle for the market data
/// FIX port. Handles `MarketDataRequest (35=V)` subscribe / unsubscribe and
/// delegates every per-FIX-subscriber path through the F-038 plugin bridge.
///
/// T-0110: the F-026 substrate (`IoDispatcher`, `IoThread`,
/// `SubscriptionRegistry`, `DeltaEncoder`, per-subscriber `SubscriberHandle`
/// state) was deleted; the bridge is now a constructor argument, not the
/// optional setter-pattern `enableFixMdPlugins(...)` that preceded it. The
/// acceptor's responsibilities are reduced to QFJ lifecycle + parsing
/// `35=V` + delegating subscribe / unsubscribe / disconnect to the bridge,
/// plus a periodic drain of the bridge's synthetic-initial-snapshot queue.
public class MarketDataFIXAcceptor implements Application {

    private static final Logger log = LoggerFactory.getLogger(MarketDataFIXAcceptor.class);

    /// Identifies a FIX session by its sender and target CompIDs.
    ///
    /// @param senderCompId the FIX SenderCompID
    /// @param targetCompId the FIX TargetCompID
    public record SessionEntry(String senderCompId, String targetCompId) {}

    private volatile @Nullable ThreadedSocketAcceptor acceptor;
    private final DepthCacheStore depthCacheStore;
    private final MdFixAcceptorBridge mdFixBridge;
    /// When false, all `MDUpdateType=1` requests are rejected.
    private final boolean incrementalEnabled;
    /// Per-session cap on concurrent active subscriptions. `null` means unlimited.
    private final @Nullable Integer maxSubscriptionsPerSession;
    /// Per-request cap on `NoRelatedSym` entries. `null` means unlimited.
    private final @Nullable Integer maxSymbolsPerRequest;
    private final int port;
    private final List<SessionEntry> sessions;
    private final MarketDataLeaseHolder leaseHolder;

    // Symbol → instrumentId mapping (populated on first subscribe).
    private final ConcurrentHashMap<String, Integer> symbolToInstrument =
            new ConcurrentHashMap<>();
    // Per-session subscription counter for the per-session limit check. Keyed
    // by "sessionId:symbol" so re-subscribes to the same symbol don't double-count.
    private final ConcurrentHashMap<String, SessionID> activeSubscriptions =
            new ConcurrentHashMap<>();

    // Snapshot-drain thread.
    private volatile @Nullable Thread snapshotThread;
    private volatile boolean running = true;

    /// Creates the acceptor. The F-038 bridge is mandatory — the legacy
    /// F-026 substrate fallback was removed in T-0110.
    ///
    /// @param depthCacheStoreArg          per-instrument depth cache
    /// @param mdFixBridgeArg              F-038 acceptor bridge (mandatory)
    /// @param incrementalEnabledArg       true to accept `MDUpdateType=1` subscriptions
    /// @param maxSubscriptionsPerSessionArg per-session subscription cap; null = unlimited
    /// @param maxSymbolsPerRequestArg     per-request `NoRelatedSym` cap; null = unlimited
    /// @param leaseHolderArg              lease holder gating snapshot delivery in Topology B/C
    /// @param portArg                     TCP port for the FIX acceptor
    /// @param sessionsArg                 configured FIX session identities
    public MarketDataFIXAcceptor(
            final DepthCacheStore depthCacheStoreArg,
            final MdFixAcceptorBridge mdFixBridgeArg,
            final boolean incrementalEnabledArg,
            final @Nullable Integer maxSubscriptionsPerSessionArg,
            final @Nullable Integer maxSymbolsPerRequestArg,
            final MarketDataLeaseHolder leaseHolderArg,
            final int portArg,
            final List<SessionEntry> sessionsArg) {
        this.depthCacheStore = Objects.requireNonNull(depthCacheStoreArg, "depthCacheStore");
        this.mdFixBridge = Objects.requireNonNull(mdFixBridgeArg, "mdFixBridge");
        this.incrementalEnabled = incrementalEnabledArg;
        this.maxSubscriptionsPerSession = maxSubscriptionsPerSessionArg;
        this.maxSymbolsPerRequest = maxSymbolsPerRequestArg;
        this.leaseHolder = leaseHolderArg;
        this.port = portArg;
        this.sessions = List.copyOf(sessionsArg);
    }

    /// Starts the FIX acceptor and snapshot delivery thread.
    public void start() {
        try {
            SessionSettings settings = buildSessionSettings();
            acceptor = new ThreadedSocketAcceptor(
                    this, new MemoryStoreFactory(),
                    settings, new DefaultMessageFactory());
            acceptor.start();
            log.info("MarketDataFIXAcceptor started on port {}", port);

            // Start snapshot delivery thread.
            snapshotThread = new Thread(this::snapshotDeliveryLoop,
                    "md-snapshot-delivery");
            snapshotThread.setDaemon(true);
            snapshotThread.start();
            // T-0113 wake-on-pending: bridge unparks the loop on each
            // subscribe-driven enqueue so the synthetic-initial-snapshot
            // drain no longer waits for the 1-second parkNanos tick.
            final Thread loopThread = snapshotThread;
            mdFixBridge.setPendingSnapshotWakeup(() -> LockSupport.unpark(loopThread));
        } catch (Exception e) {
            log.error("Failed to start MarketDataFIXAcceptor: {}",
                    e.getMessage(), e);
            throw new RuntimeException(
                    "MarketDataFIXAcceptor startup failed", e);
        }
    }

    /// Test reset: cancels any pending initial snapshots queued in the
    /// bridge. Subscribe state held in the broker / bridge is reset by
    /// the bridge itself; this acceptor only owns the per-session counter.
    public void drainPendingEvents() {
        mdFixBridge.drainPendingInitialSnapshots();
    }

    /// Synchronously drains pending initial snapshots queued in the
    /// bridge. For unit tests that do not call `start()` and therefore
    /// have no snapshot delivery thread running.
    void drainPendingInitialSnapshots() {
        mdFixBridge.drainPendingInitialSnapshots();
    }

    /// Clears all active market-data subscriptions. Used by test reset so
    /// that stale subscriptions from the previous test cannot receive
    /// snapshots during the next test's setup.
    public void clearSubscriptions() {
        // Bridge owns the actual subscription registry. The acceptor's
        // local `activeSubscriptions` map is just a per-session counter
        // for the rule-IMD-11 limit check; clearing it forgets the count
        // but does not unsubscribe anything else — callers that want a
        // full reset must also disconnect or drain the bridge.
        activeSubscriptions.clear();
    }

    /// Stops the snapshot delivery thread and FIX acceptor.
    public void stop() {
        running = false;
        if (snapshotThread != null) {
            snapshotThread.interrupt();
            snapshotThread = null;
        }
        ThreadedSocketAcceptor a = this.acceptor;
        if (a != null) {
            a.stop();
            this.acceptor = null;
            log.info("MarketDataFIXAcceptor stopped");
        }
    }

    // ------------------------------------------------------------------
    // Snapshot-delivery thread — just drains the bridge's synthetic queue.
    // ------------------------------------------------------------------

    /// T-0113: wake-on-pending replaces the previous 10-ms `Thread.sleep`
    /// poll. Wakeup sources:
    ///
    ///   - `MdFixAcceptorBridge.onSubscribe` invokes
    ///     `pendingSnapshotWakeup.run()` after each enqueue, which
    ///     translates to `LockSupport.unpark(snapshotThread)`. Pending
    ///     snapshots drain within a thread-wakeup round-trip instead of
    ///     up to 10 ms.
    ///   - `parkNanos(1_000_000_000L)` is the fallback heartbeat — every
    ///     1 s the loop wakes to re-check `leaseHolder.isHeld()` (lease
    ///     state can flip without an enqueue) and the `running` flag for
    ///     orderly shutdown.
    ///   - `stop()` flips `running = false` and `interrupt()`s the thread;
    ///     `LockSupport.park` unblocks on interrupt.
    private void snapshotDeliveryLoop() {
        while (running) {
            try {
                if (leaseHolder.isHeld()) {
                    mdFixBridge.drainPendingInitialSnapshots();
                }
                LockSupport.parkNanos(this, 1_000_000_000L);
            } catch (Exception e) {
                log.warn("Error in snapshot delivery loop", e);
            }
        }
    }

    // ------------------------------------------------------------------
    // FIX send helper
    // ------------------------------------------------------------------

    /// Hook for delivering a built FIX message to the named session. Default
    /// implementation routes through the QuickFIX/J global session table.
    /// Tests override this to capture outgoing messages without standing up
    /// a real acceptor + initiator pair.
    ///
    /// @param message the FIX message to send
    /// @param sessionId the target session
    /// @throws SessionNotFound if the session is not active
    protected void send(final Message message, final SessionID sessionId)
            throws SessionNotFound {
        Session.sendToTarget(message, sessionId);
    }

    private void sendRequestReject(final SessionID sessionId, final String mdReqId,
                                   final String reasonText) {
        sendRequestRejectFormat(sessionId, mdReqId,
                MDReqRejReason.UNKNOWN_SYMBOL, reasonText);
    }

    private void sendRequestRejectFormat(final SessionID sessionId, final String mdReqId,
                                         final char reasonCode, final String reasonText) {
        try {
            MarketDataRequestReject rej = new MarketDataRequestReject();
            rej.set(new MDReqID(mdReqId));
            rej.set(new MDReqRejReason(reasonCode));
            rej.set(new Text(reasonText));
            send(rej, sessionId);
        } catch (Exception e) {
            log.warn("Failed to send MarketDataRequestReject to {}",
                    sessionId, e);
        }
    }

    private void sendRequestRejectInt(final SessionID sessionId, final String mdReqId,
                                      final int reasonCode, final String reasonText) {
        try {
            MarketDataRequestReject rej = new MarketDataRequestReject();
            rej.set(new MDReqID(mdReqId));
            rej.setInt(MDReqRejReason.FIELD, reasonCode);
            rej.set(new Text(reasonText));
            send(rej, sessionId);
        } catch (Exception e) {
            log.warn("Failed to send MarketDataRequestReject to {}",
                    sessionId, e);
        }
    }

    private int countSubscriptionsForSession(final SessionID sessionId) {
        int n = 0;
        for (SessionID sid : activeSubscriptions.values()) {
            if (sid.equals(sessionId)) {
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------
    // QFJ Application callbacks
    // ------------------------------------------------------------------

    @Override
    public void onCreate(final SessionID sessionId) {
        log.info("Market data FIX session created: {}", sessionId);
    }

    @Override
    public void onLogon(final SessionID sessionId) {
        log.info("Market data FIX session logon: {}", sessionId);
    }

    @Override
    public void onLogout(final SessionID sessionId) {
        log.info("Market data FIX session logout: {}", sessionId);
        mdFixBridge.onSessionDisconnect(sessionId);
        // Drop this session's contribution to the per-session subscription counter.
        final String prefix = sessionId.toString() + ":";
        activeSubscriptions.keySet().removeIf(k -> k.startsWith(prefix));
    }

    @Override
    public void toAdmin(final Message message, final SessionID sessionId) {}

    @Override
    public void fromAdmin(final Message message, final SessionID sessionId)
            throws FieldNotFound, IncorrectDataFormat,
                   IncorrectTagValue, RejectLogon {
    }

    @Override
    public void toApp(final Message message, final SessionID sessionId)
            throws DoNotSend {
    }

    @Override
    public void fromApp(final Message message, final SessionID sessionId)
            throws FieldNotFound, IncorrectDataFormat,
                   IncorrectTagValue, UnsupportedMessageType {
        String msgType = message.getHeader().getString(MsgType.FIELD);
        if (MsgType.MARKET_DATA_REQUEST.equals(msgType)) {
            try {
                handleMarketDataRequest(message, sessionId);
            } catch (Exception e) {
                log.error("Error handling MarketDataRequest: {}",
                        e.getMessage(), e);
            }
        } else {
            throw new UnsupportedMessageType();
        }
    }

    /// Package-private for unit tests.
    void handleMarketDataRequest(final Message message, final SessionID sessionId)
            throws FieldNotFound {
        char subType = message.getChar(SubscriptionRequestType.FIELD);

        String mdReqId;
        try {
            mdReqId = message.getString(MDReqID.FIELD);
        } catch (FieldNotFound e) {
            mdReqId = "UNKNOWN";
        }

        if (maxSymbolsPerRequest != null) {
            int symbolCount;
            try {
                symbolCount = message.getInt(NoRelatedSym.FIELD);
            } catch (FieldNotFound e) {
                symbolCount = 1;
            }
            if (symbolCount > maxSymbolsPerRequest) {
                log.info("Market data request rejected (symbols per request): "
                        + "{} count={} limit={}", sessionId, symbolCount,
                        maxSymbolsPerRequest);
                sendRequestRejectInt(sessionId, mdReqId, /*reasonCode=*/99,
                        "Too many symbols in request");
                return;
            }
        }

        String symbol;
        try {
            symbol = message.getString(Symbol.FIELD);
        } catch (FieldNotFound e) {
            String raw = message.toString();
            int idx = raw.indexOf("55=");
            if (idx >= 0) {
                int end = raw.indexOf('\001', idx);
                symbol = raw.substring(idx + 3, end > idx ? end : raw.length());
            } else {
                log.warn("No Symbol found in MarketDataRequest");
                return;
            }
        }

        boolean incremental = false;
        try {
            incremental = message.getInt(MDUpdateType.FIELD) == 1;
        } catch (FieldNotFound e) {
            // field absent → snapshot
        }

        String subKey = sessionId.toString() + ":" + symbol;

        if (subType == SubscriptionRequestType.SNAPSHOT_UPDATES) {
            if (incremental && !incrementalEnabled) {
                log.info("Market data subscribe rejected (incremental disabled): "
                        + "{} symbol={}", sessionId, symbol);
                // T-0035: explicit catalog-driven path — `MDReqRejReason=99 (Other)`
                // plus canonical `FeatureRejectText` so the participant-facing
                // reject vocabulary matches Feature 034 across all 35=Y gates.
                sendRequestRejectInt(sessionId, mdReqId, /*reasonCode=*/99,
                        FeatureRejectText.forValue(MarketDataFeature.INCREMENTAL));
                return;
            }
            int instrumentId = resolveInstrumentId(symbol);
            if (instrumentId < 0) {
                log.info("Market data subscribe rejected (unknown symbol): "
                        + "{} symbol={}", sessionId, symbol);
                sendRequestReject(sessionId, mdReqId,
                        "Unknown symbol: " + symbol);
                return;
            }
            if (maxSubscriptionsPerSession != null
                    && !activeSubscriptions.containsKey(subKey)
                    && countSubscriptionsForSession(sessionId)
                            >= maxSubscriptionsPerSession) {
                log.info("Market data subscribe rejected (session limit): "
                        + "{} symbol={} limit={}", sessionId, symbol,
                        maxSubscriptionsPerSession);
                sendRequestRejectInt(sessionId, mdReqId, /*reasonCode=*/99,
                        "Subscription limit exceeded");
                return;
            }
            symbolToInstrument.put(symbol, instrumentId);

            final boolean ok = mdFixBridge.onSubscribe(sessionId, instrumentId,
                    MdFixAcceptorBridge.mdReqIdBytes(mdReqId));
            if (!ok) {
                log.info("Market data subscribe rejected (no dialect binding): "
                        + "{} symbol={}", sessionId, symbol);
                sendRequestRejectInt(sessionId, mdReqId, /*reasonCode=*/99,
                        "Dialect binding not resolved");
                return;
            }
            activeSubscriptions.put(subKey, sessionId);
            log.info("Market data subscribe: {} symbol={} incremental={}",
                    sessionId, symbol, incremental);
        } else if (subType == SubscriptionRequestType
                .DISABLE_PREVIOUS_SNAPSHOT_UPDATE_REQUEST) {
            final int instId = symbolToInstrument.getOrDefault(symbol, -1);
            if (instId >= 0) {
                mdFixBridge.onUnsubscribe(sessionId, instId);
            }
            activeSubscriptions.remove(subKey);
            log.info("Market data unsubscribe: {} symbol={}", sessionId,
                    symbol);
        }
    }

    /// Resolves a symbol to an instrument ID by scanning the
    /// `DepthCacheStore` for an entry whose symbol matches.
    /// Returns `-1` if no entry matches.
    private int resolveInstrumentId(final String symbol) {
        for (int id = 0; id < 1000; id++) {
            DepthCacheEntry entry = depthCacheStore.get(id);
            if (entry != null && symbol.equals(entry.symbol())) {
                return id;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------
    // Session settings
    // ------------------------------------------------------------------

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
                    "FIX.4.4", entry.senderCompId(),
                    entry.targetCompId());
            Dictionary sessionDict = new Dictionary();
            settings.set(sid, sessionDict);
        }
        return settings;
    }
}
