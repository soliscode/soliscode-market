package com.soliscode.market.session;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MembershipService;

import quickfix.ConfigError;
import quickfix.DefaultMessageFactory;
import quickfix.Dictionary;
import quickfix.FileStoreFactory;
import quickfix.LogFactory;
import quickfix.MessageFactory;
import quickfix.ScreenLogFactory;
import quickfix.SessionID;
import quickfix.SessionSettings;
import quickfix.ThreadedSocketAcceptor;
import quickfix.mina.acceptor.DynamicAcceptorSessionProvider;

/// Manages the QuickFIX/J `ThreadedSocketAcceptor` lifecycle for the
/// dedicated drop-copy FIX port (port C).
///
/// Mirrors `OrderEntryFIXAcceptor` structurally — this is a pure
/// lifecycle wrapper. All FIX `quickfix.Application` callbacks are
/// handled by the shared `MarketAcceptor`, which differentiates
/// drop-copy sessions by `SessionRegistry.SessionType.DROP_COPY`
/// in `onLogon` and rejects application messages in `fromApp`.
///
/// Phase E.3 of `docs/implementation-gap-plan.md`. Industry
/// convention (CME, NYSE, NASDAQ, LSE, Eurex, ICE) is to serve drop-copy
/// sessions on a dedicated port for latency isolation, network segmentation,
/// and regulatory auditability.
///
/// Annotation-free; instantiated by `DropCopyConfiguration` in
/// market-app.
public class DropCopyFIXAcceptor {

    private static final Logger log = LoggerFactory.getLogger(DropCopyFIXAcceptor.class);

    private final MarketAcceptor marketAcceptor;
    private final int port;
    private final List<SessionConfig> sessions;
    private final @Nullable String storePath;
    /// Optional — when present, enables runtime session acceptance via a
    /// `MembershipAcceptorSessionProvider` installed on the bind address.
    /// Feature 031 Phase 4.2.
    private final @Nullable MembershipService membershipService;

    private volatile @Nullable ThreadedSocketAcceptor acceptor;

    /// Creates a drop-copy acceptor for the given port and sessions
    /// (no runtime-session support).
    ///
    /// @param marketAcceptorArg the shared FIX application callback handler
    /// @param portArg the TCP port to listen on
    /// @param sessionsArg the configured drop-copy session definitions
    /// @param storePathArg file-store directory for sequence number persistence; may be `null`
    public DropCopyFIXAcceptor(
            final MarketAcceptor marketAcceptorArg,
            final int portArg,
            final List<SessionConfig> sessionsArg,
            final @Nullable String storePathArg) {
        this(marketAcceptorArg, portArg, sessionsArg, storePathArg, null);
    }

    /// Creates a drop-copy acceptor with runtime-session support — logons
    /// for `(SenderCompID, TargetCompID)` pairs not in the static session
    /// list are accepted when
    /// `membershipService.findSession(sender, target)` returns a
    /// non-removed `Session`. Feature 031 Phase 4.2.
    ///
    /// @param marketAcceptorArg the shared FIX application callback handler
    /// @param portArg the TCP port to listen on
    /// @param sessionsArg the configured drop-copy session definitions
    /// @param storePathArg file-store directory for sequence number persistence; may be `null`
    /// @param membershipServiceArg the firm/account/session entity registry;
    ///        null to disable runtime-session acceptance
    public DropCopyFIXAcceptor(
            final MarketAcceptor marketAcceptorArg,
            final int portArg,
            final List<SessionConfig> sessionsArg,
            final @Nullable String storePathArg,
            final @Nullable MembershipService membershipServiceArg) {
        this.marketAcceptor = marketAcceptorArg;
        this.port = portArg;
        this.sessions = List.copyOf(sessionsArg);
        this.storePath = storePathArg;
        this.membershipService = membershipServiceArg;
    }

    /// Starts the QFJ acceptor on the configured drop-copy port.
    public void start() {
        if (sessions.isEmpty()) {
            log.info("DropCopyFIXAcceptor: no DROP_COPY sessions configured; skipping start");
            return;
        }
        try {
            SessionSettings settings = buildSessionSettings();
            // FileStore persists seqnums and sent messages so drop-copy clients
            // can reconnect after a blip and receive missed TCRs via standard
            // FIX ResendRequest/GapFill. See AC-DC-06.
            Files.createDirectories(Path.of(storePath));
            FileStoreFactory storeFactory = new FileStoreFactory(settings);
            MessageFactory messageFactory = new DefaultMessageFactory();
            acceptor = new ThreadedSocketAcceptor(
                    marketAcceptor,
                    storeFactory,
                    settings,
                    messageFactory);
            installMembershipProvider(settings, storeFactory, messageFactory);
            acceptor.start();
            log.info("DropCopyFIXAcceptor started on port {} with {} session(s), "
                            + "runtimeSessions={}",
                     port, sessions.size(), membershipService != null);
        } catch (Exception e) {
            log.error("Failed to start DropCopyFIXAcceptor: {}", e.getMessage(), e);
            throw new RuntimeException("DropCopyFIXAcceptor startup failed", e);
        }
    }

    /// Phase 4.2 — install a `MembershipAcceptorSessionProvider` for the
    /// acceptor's bind address. Mirrors `OrderEntryFIXAcceptor`; must be
    /// called BEFORE `acceptor.start()` so QFJ's `AcceptorIoHandler`
    /// captures the provider during MINA IoAcceptor construction.
    private void installMembershipProvider(final SessionSettings settings,
                                           final FileStoreFactory storeFactory,
                                           final MessageFactory messageFactory) {
        ThreadedSocketAcceptor a = this.acceptor;
        if (a == null || membershipService == null) {
            return;
        }
        SessionID template = new SessionID("FIX.4.4", "*", "*");
        LogFactory logFactory = new ScreenLogFactory(settings);
        DynamicAcceptorSessionProvider dynamic = new DynamicAcceptorSessionProvider(
                settings, template, marketAcceptor, storeFactory, logFactory, messageFactory);
        MembershipAcceptorSessionProvider gated = new MembershipAcceptorSessionProvider(
                membershipService, dynamic);
        SocketAddress bindAddress = new InetSocketAddress(port);
        a.setSessionProvider(bindAddress, gated);
        log.info("DropCopyFIXAcceptor installed membership session provider on {}",
                bindAddress);
    }

    /// Stops the QFJ acceptor and releases socket resources. Idempotent.
    public void stop() {
        ThreadedSocketAcceptor a = this.acceptor;
        if (a != null) {
            a.stop();
            this.acceptor = null;
            log.info("DropCopyFIXAcceptor stopped");
        }
    }

    /// Returns the configured TCP port for this acceptor.
    ///
    /// @return the port number
    public int port() {
        return port;
    }

    private SessionSettings buildSessionSettings() throws ConfigError {
        SessionSettings settings = new SessionSettings();

        Dictionary defaults = new Dictionary();
        defaults.setString("ConnectionType", "acceptor");
        defaults.setString("SocketAcceptPort", String.valueOf(port));
        defaults.setString("StartTime", "00:00:00");
        defaults.setString("EndTime", "00:00:00");
        defaults.setString("BeginString", "FIX.4.4");
        defaults.setString("UseDataDictionary", "N");
        // Drop-copy is a compliance channel: seqnums persist across reconnects
        // so clients can recover missed TradeCaptureReports via standard FIX
        // ResendRequest/GapFill. FileStore holds outbound messages during
        // disconnect windows (AC-DC-06).
        defaults.setString("ResetOnLogon", "N");
        defaults.setString("ResetOnDisconnect", "N");
        defaults.setString("ResetOnLogout", "N");
        defaults.setString("FileStorePath", storePath);
        // Allow rebind of ports lingering in TIME_WAIT after a previous
        // acceptor stop (see OrderEntryFIXAcceptor for rationale).
        defaults.setString("SocketReuseAddress", "Y");
        settings.set(defaults);

        for (SessionConfig session : sessions) {
            SessionID sessionId = new SessionID(
                    "FIX.4.4",
                    session.senderCompId(),
                    session.targetCompId());
            Dictionary sessionDict = new Dictionary();
            sessionDict.setString("HeartBtInt", String.valueOf(session.heartbeatInterval()));
            settings.set(sessionId, sessionDict);
            log.debug("Registered drop-copy FIX session: sender={} target={} heartbeat={}s",
                      session.senderCompId(), session.targetCompId(), session.heartbeatInterval());
        }

        if (membershipService != null) {
            SessionID templateId = new SessionID("FIX.4.4", "*", "*");
            Dictionary templateDict = new Dictionary();
            templateDict.setString("HeartBtInt", "30");
            settings.set(templateId, templateDict);
        }

        return settings;
    }

    /// FIX session configuration for a single drop copy subscriber.
    ///
    /// @param senderCompId the acceptor (server) CompID
    /// @param targetCompId the subscriber (client) CompID
    /// @param heartbeatInterval the FIX heartbeat interval in seconds
    public record SessionConfig(
            String senderCompId,
            String targetCompId,
            int heartbeatInterval
    ) {}
}
