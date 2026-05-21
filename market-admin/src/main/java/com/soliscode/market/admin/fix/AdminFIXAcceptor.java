package com.soliscode.market.admin.fix;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.admin.AdminProperties;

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
import quickfix.SessionID;
import quickfix.SessionSettings;
import quickfix.ThreadedSocketAcceptor;
import quickfix.UnsupportedMessageType;
import quickfix.field.MsgType;
import quickfix.field.SenderCompID;
import quickfix.field.TargetCompID;

/// Manages the QuickFIX/J ThreadedSocketAcceptor lifecycle for the admin FIX port.
///
/// Validates Logon CompIDs via AdminCompIdValidator. No Spring annotations;
/// instantiated by AdminConfiguration in market-app.
public class AdminFIXAcceptor implements Application {

    private static final Logger log = LoggerFactory.getLogger(AdminFIXAcceptor.class);

    private volatile @Nullable ThreadedSocketAcceptor acceptor;    // null before start()
    private final AdminFIXHandler handler;
    private final AdminCompIdValidator compIdValidator;
    private final AdminProperties properties;

    /// Creates the FIX acceptor with the given handler and validator.
    ///
    /// @param handlerArg processes cracked FIX messages
    /// @param compIdValidatorArg validates Logon CompID pairs
    /// @param propertiesArg admin configuration properties
    public AdminFIXAcceptor(
            final AdminFIXHandler handlerArg,
            final AdminCompIdValidator compIdValidatorArg,
            final AdminProperties propertiesArg) {
        this.handler = handlerArg;
        this.compIdValidator = compIdValidatorArg;
        this.properties = propertiesArg;
    }

    /// Creates and starts the QFJ ThreadedSocketAcceptor on market.admin.fix.port.
    /// Called by AdminConfiguration @Bean with initMethod.
    public void start() {
        try {
            SessionSettings settings = buildSessionSettings();
            acceptor = new ThreadedSocketAcceptor(this, new MemoryStoreFactory(),
                                                   settings, new DefaultMessageFactory());
            acceptor.start();
            log.info("AdminFIXAcceptor started on port {}", properties.fix().port());
        } catch (Exception e) {
            log.error("Failed to start AdminFIXAcceptor: {}", e.getMessage(), e);
            throw new RuntimeException("AdminFIXAcceptor startup failed", e);
        }
    }

    /// Stops the QFJ acceptor and releases socket resources. Idempotent.
    /// Called by AdminConfiguration @Bean with destroyMethod.
    public void stop() {
        ThreadedSocketAcceptor a = this.acceptor;
        if (a != null) {
            a.stop();
            this.acceptor = null;
            log.info("AdminFIXAcceptor stopped");
        }
    }

    @Override
    public void onCreate(final SessionID sessionId) {
        log.info("Admin FIX session created: {}", sessionId);
    }

    @Override
    public void onLogon(final SessionID sessionId) {
        log.info("Admin FIX session logon: {}", sessionId);
    }

    @Override
    public void onLogout(final SessionID sessionId) {
        log.info("Admin FIX session logout: {}", sessionId);
    }

    @Override
    public void toAdmin(final Message message, final SessionID sessionId) { /* no-op */ }

    @Override
    public void fromAdmin(final Message message, final SessionID sessionId)
            throws FieldNotFound, IncorrectDataFormat, IncorrectTagValue, RejectLogon {
        // Validate Logon CompIDs
        if (message.getHeader().getString(MsgType.FIELD).equals("A")) {
            String senderCompId = message.getHeader().getString(SenderCompID.FIELD);
            String targetCompId = message.getHeader().getString(TargetCompID.FIELD);
            if (!compIdValidator.isAuthorized(senderCompId, targetCompId)) {
                log.warn("Rejected unauthorized admin FIX Logon: sender={} target={}",
                         senderCompId, targetCompId);
                throw new RejectLogon("Unauthorized CompID: " + senderCompId);
            }
        }
    }

    @Override
    public void toApp(final Message message, final SessionID sessionId) throws DoNotSend { /* no-op */ }

    @Override
    public void fromApp(final Message message, final SessionID sessionId)
            throws FieldNotFound, IncorrectDataFormat, IncorrectTagValue, UnsupportedMessageType {
        handler.crack(message, sessionId);
    }

    private SessionSettings buildSessionSettings() throws ConfigError {
        SessionSettings settings = new SessionSettings();
        Dictionary defaults = new Dictionary();
        defaults.setString("ConnectionType", "acceptor");
        defaults.setString("SocketAcceptPort", String.valueOf(properties.fix().port()));
        defaults.setString("StartTime", "00:00:00");
        defaults.setString("EndTime", "00:00:00");
        defaults.setString("HeartBtInt", "30");
        defaults.setString("BeginString", "FIX.4.4");
        settings.set(defaults);
        return settings;
    }
}
