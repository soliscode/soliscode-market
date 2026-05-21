package com.soliscode.market.session;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;

import org.apache.mina.core.filterchain.DefaultIoFilterChainBuilder;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MembershipService;

import quickfix.ConfigError;
import quickfix.DefaultMessageFactory;
import quickfix.Dictionary;
import quickfix.LogFactory;
import quickfix.MemoryStoreFactory;
import quickfix.MessageFactory;
import quickfix.ScreenLogFactory;
import quickfix.SessionID;
import quickfix.SessionSettings;
import quickfix.ThreadedSocketAcceptor;
import quickfix.mina.acceptor.DynamicAcceptorSessionProvider;

/// Manages the QuickFIX/J `ThreadedSocketAcceptor` lifecycle for the order-entry FIX port.
///
/// This class is a pure lifecycle wrapper — all FIX `quickfix.Application` callbacks
/// are handled by the injected `MarketAcceptor`. Each configured session is registered
/// as a QFJ session template in `SessionSettings`.
///
/// Annotation-free; instantiated by SessionConfiguration in market-app.
public class OrderEntryFIXAcceptor {

    private static final Logger log = LoggerFactory.getLogger(OrderEntryFIXAcceptor.class);

    private final MarketAcceptor marketAcceptor;
    private final int port;
    private final List<SessionConfig> sessions;
    private final PasswordAuthenticator passwordAuthenticator;
    private final boolean forceLogoutOldEnabled;
    /// Optional — when present, enables runtime session acceptance via a
    /// `MembershipAcceptorSessionProvider` installed on every bound address.
    /// Feature 031 Phase 4.2.
    private final @Nullable MembershipService membershipService;

    // null before start()
    private volatile @Nullable ThreadedSocketAcceptor acceptor;

    /// Creates an acceptor for the given port and session list (no
    /// runtime-session support).
    ///
    /// @param marketAcceptorArg the QFJ application callback handler
    /// @param portArg the TCP port to bind
    /// @param sessionsArg the FIX session configurations
    /// @param passwordAuthenticatorArg verifies Logon passwords
    /// @param forceLogoutOldEnabledArg enables force-logout of
    ///        duplicate sessions
    public OrderEntryFIXAcceptor(
            final MarketAcceptor marketAcceptorArg,
            final int portArg,
            final List<SessionConfig> sessionsArg,
            final PasswordAuthenticator passwordAuthenticatorArg,
            final boolean forceLogoutOldEnabledArg) {
        this(marketAcceptorArg, portArg, sessionsArg, passwordAuthenticatorArg,
                forceLogoutOldEnabledArg, null);
    }

    /// Creates an acceptor with runtime-session support — logons for
    /// `TargetCompID` values not in the static session list are accepted
    /// when `membershipService.findSession(targetCompId)` returns a
    /// non-removed `Session`. Feature 031 Phase 4.2.
    ///
    /// @param marketAcceptorArg the QFJ application callback handler
    /// @param portArg the TCP port to bind
    /// @param sessionsArg the FIX session configurations
    /// @param passwordAuthenticatorArg verifies Logon passwords
    /// @param forceLogoutOldEnabledArg enables force-logout of
    ///        duplicate sessions
    /// @param membershipServiceArg the firm/account/session entity registry;
    ///        null to disable runtime-session acceptance
    public OrderEntryFIXAcceptor(
            final MarketAcceptor marketAcceptorArg,
            final int portArg,
            final List<SessionConfig> sessionsArg,
            final PasswordAuthenticator passwordAuthenticatorArg,
            final boolean forceLogoutOldEnabledArg,
            final @Nullable MembershipService membershipServiceArg) {
        this.marketAcceptor = marketAcceptorArg;
        this.port = portArg;
        this.sessions = List.copyOf(sessionsArg);
        this.passwordAuthenticator = passwordAuthenticatorArg;
        this.forceLogoutOldEnabled = forceLogoutOldEnabledArg;
        this.membershipService = membershipServiceArg;
    }

    /// Creates and starts the QFJ ThreadedSocketAcceptor on the configured order-entry port.
    /// Called by SessionConfiguration @Bean with initMethod.
    public void start() {
        try {
            SessionSettings settings = buildSessionSettings();
            MemoryStoreFactory storeFactory = new MemoryStoreFactory();
            MessageFactory messageFactory = new DefaultMessageFactory();
            acceptor = new ThreadedSocketAcceptor(
                    marketAcceptor,
                    storeFactory,
                    settings,
                    messageFactory);
            if (forceLogoutOldEnabled) {
                DefaultIoFilterChainBuilder chainBuilder = new DefaultIoFilterChainBuilder();
                chainBuilder.addLast("forceLogoutOld",
                        new ForceLogoutIoFilter(passwordAuthenticator, marketAcceptor));
                acceptor.setIoFilterChainBuilder(chainBuilder);
            }
            // Phase 4.2 — install the membership session provider BEFORE
            // start() so QFJ's AcceptorIoHandler captures it via the
            // `sessionProviders.computeIfAbsent(address, ...)` path during
            // MINA IoAcceptor construction. Calling setSessionProvider after
            // start() is a no-op for already-built handlers.
            installMembershipProvider(settings, storeFactory, messageFactory);
            acceptor.start();
            log.info("OrderEntryFIXAcceptor started on port {} with {} session(s), "
                            + "forceLogoutOld={}, runtimeSessions={}",
                     port, sessions.size(), forceLogoutOldEnabled,
                     membershipService != null);
        } catch (Exception e) {
            log.error("Failed to start OrderEntryFIXAcceptor: {}", e.getMessage(), e);
            throw new RuntimeException("OrderEntryFIXAcceptor startup failed", e);
        }
    }

    /// Phase 4.2 — install a `MembershipAcceptorSessionProvider` for the
    /// acceptor's bind address. QFJ consults this for inbound logons with a
    /// `SessionID` not pre-registered in `SessionSettings`, letting
    /// runtime-added sessions connect without restart.
    ///
    /// Must be called BEFORE `acceptor.start()` — `AcceptorIoHandler`
    /// captures the provider during MINA IoAcceptor construction and then
    /// holds it immutably.
    private void installMembershipProvider(final SessionSettings settings,
                                           final MemoryStoreFactory storeFactory,
                                           final MessageFactory messageFactory) {
        ThreadedSocketAcceptor a = this.acceptor;
        if (a == null || membershipService == null) {
            return;
        }
        // Wildcard template — the DynamicAcceptorSessionProvider clones the
        // defaults from this SessionID when building new sessions.
        SessionID template = new SessionID("FIX.4.4", "*", "*");
        LogFactory logFactory = new ScreenLogFactory(settings);
        DynamicAcceptorSessionProvider dynamic = new DynamicAcceptorSessionProvider(
                settings, template, marketAcceptor, storeFactory, logFactory, messageFactory);
        MembershipAcceptorSessionProvider gated = new MembershipAcceptorSessionProvider(
                membershipService, dynamic);

        // The acceptor binds to a wildcard InetSocketAddress(port) by default
        // when no SocketAcceptAddress is configured. That's the key the
        // provider map uses.
        SocketAddress bindAddress = new InetSocketAddress(port);
        a.setSessionProvider(bindAddress, gated);
        log.info("OrderEntryFIXAcceptor installed membership session provider on {}",
                bindAddress);
    }

    /// Stops the QFJ acceptor and releases socket resources. Idempotent.
    /// Called by SessionConfiguration @Bean with destroyMethod.
    public void stop() {
        ThreadedSocketAcceptor a = this.acceptor;
        if (a != null) {
            a.stop();
            this.acceptor = null;
            log.info("OrderEntryFIXAcceptor stopped");
        }
    }

    private SessionSettings buildSessionSettings() throws ConfigError {
        SessionSettings settings = new SessionSettings();

        /// Default dictionary — shared by all sessions
        Dictionary defaults = new Dictionary();
        defaults.setString("ConnectionType", "acceptor");
        defaults.setString("SocketAcceptPort", String.valueOf(port));
        defaults.setString("StartTime", "00:00:00");
        defaults.setString("EndTime", "00:00:00");
        defaults.setString("BeginString", "FIX.4.4");
        defaults.setString("UseDataDictionary", "N");
        defaults.setString("ResetOnLogon", "Y");
        // Allow rebind of ports lingering in TIME_WAIT after a previous
        // acceptor stop — avoids spurious "Address already in use" bind
        // failures when Spring tears down one context and starts the next
        // (@DirtiesContext in the test harness, rolling restarts in prod).
        defaults.setString("SocketReuseAddress", "Y");
        // T-0037: TCP_NODELAY explicitly on. QFJ's default is "true"
        // but set it anyway to insulate against version differences and
        // make the intent visible. Even on loopback, Nagle-equivalent
        // batching can interact with Mina's outbound write queue.
        defaults.setString("SocketTcpNoDelay", "Y");
        settings.set(defaults);

        // Per-session dictionaries
        for (SessionConfig session : sessions) {
            SessionID sessionId = new SessionID(
                    "FIX.4.4",
                    session.senderCompId(),
                    session.targetCompId());
            Dictionary sessionDict = new Dictionary();
            sessionDict.setString("HeartBtInt", String.valueOf(session.heartbeatInterval()));
            settings.set(sessionId, sessionDict);
            log.debug("Registered FIX session: sender={} target={} heartbeat={}s",
                      session.senderCompId(), session.targetCompId(), session.heartbeatInterval());
        }

        // Phase 4.2 — wildcard template entry consulted by
        // `DynamicAcceptorSessionProvider` when it builds a Session for a
        // runtime-added SessionID. The dictionary supplies default
        // HeartBtInt; the rest (BeginString, ConnectionType etc.) comes
        // from the shared `defaults` dictionary set above.
        if (membershipService != null) {
            SessionID templateId = new SessionID("FIX.4.4", "*", "*");
            Dictionary templateDict = new Dictionary();
            templateDict.setString("HeartBtInt", "30");
            settings.set(templateId, templateDict);
        }

        return settings;
    }

    /// Configuration for a single FIX session registered with the acceptor.
    /// Mirrors the fields from `MarketProperties.SessionConfig` that are needed
    /// for QFJ session setup.
    ///
    /// @param senderCompId the acceptor (server) CompID
    /// @param targetCompId the participant (client) CompID
    /// @param heartbeatInterval the FIX heartbeat interval in seconds
    public record SessionConfig(
            String senderCompId,
            String targetCompId,
            int heartbeatInterval
    ) {}
}
