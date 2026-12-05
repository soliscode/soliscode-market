/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.SessionProtocol;

/// `market.sessions.*` FIX session policies (T-0145 — formerly the
/// `MarketProperties.Sessions` nested record). The nested
/// [SessionConfig] record is also referenced by
/// [FirmsProperties.Firm] for firm-nested session lists.
///
/// @param heartbeatPolicy heartbeat negotiation policy
/// @param seqNumResetPolicy sequence number reset policy
/// @param doubleLogonPolicy duplicate logon policy
/// @param minHeartbeatInterval minimum heartbeat interval
/// @param maxAuthFailures failed order-entry or drop-copy Logons, within the window, that lock the
///        SenderCompID out; 0 or less means the default, 5 (T-0280)
/// @param authFailureWindowSeconds how long after a SenderCompID's first failed Logon the later
///        ones count with it; 0 or less means the default, 60
/// @param authLockoutSeconds how long a lockout lasts; 0 or less means the default, 300
/// @param acceptorCompId default acceptor CompID
/// @param list infrastructure session list
/// @param gtcCarryOver Feature 029 / ADR-019. When `true` (default),
///        GTC orders survive the EOD `CANCEL_ALL_DAY` boundary and
///        are re-validated at next-day PRE_OPEN. When `false`, GTC
///        is treated equivalently to DAY and cancelled at EOD cut.
///        The `true` default matches FIX 4.4 GTC semantics and
///        industry convention (NYSE/Nasdaq/LSE). Pre-existing F-029
///        tests authored against the prior `false` default need an
///        explicit `gtc-carry-over: false` profile override.
@ConfigurationProperties(prefix = "market.sessions")
public record SessionsProperties(
        HeartbeatPolicy heartbeatPolicy,
        SeqNumResetPolicy seqNumResetPolicy,
        DoubleLogonPolicy doubleLogonPolicy,
        int minHeartbeatInterval,
        int maxAuthFailures,
        int authFailureWindowSeconds,
        int authLockoutSeconds,
        String acceptorCompId,
        List<SessionConfig> list,
        @Nullable Boolean gtcCarryOver
) {
    /// The default of `max-auth-failures`.
    public static final int DEFAULT_MAX_AUTH_FAILURES = 5;
    /// The default of `auth-failure-window-seconds`.
    public static final int DEFAULT_AUTH_FAILURE_WINDOW_SECONDS = 60;
    /// The default of `auth-lockout-seconds`.
    public static final int DEFAULT_AUTH_LOCKOUT_SECONDS = 300;

    /// Canonical constructor — `@ConstructorBinding` is required
    /// because the record declares an additional convenience
    /// constructor below; without it Spring's record binding
    /// silently produces null under mixed CLI+YAML sources. See
    /// `feedback_record_constructor_binding.md`.
    @ConstructorBinding
    public SessionsProperties {
        maxAuthFailures = maxAuthFailures > 0 ? maxAuthFailures : DEFAULT_MAX_AUTH_FAILURES;
        authFailureWindowSeconds = authFailureWindowSeconds > 0
                ? authFailureWindowSeconds : DEFAULT_AUTH_FAILURE_WINDOW_SECONDS;
        authLockoutSeconds = authLockoutSeconds > 0 ? authLockoutSeconds : DEFAULT_AUTH_LOCKOUT_SECONDS;
    }


    /// Pre-Feature-035 convenience constructor that defaults
    /// `gtcCarryOver` to null (interpreted as the new default
    /// `true` per [#gtcCarryOverOrDefault()]). Preserves
    /// source compatibility with existing call sites.
    ///
    /// @param heartbeatPolicyArg         heartbeat policy
    /// @param seqNumResetPolicyArg       sequence-number reset policy
    /// @param doubleLogonPolicyArg       double-logon policy
    /// @param minHeartbeatIntervalArg    minimum heartbeat interval (seconds)
    /// @param maxAuthFailuresArg         max auth failures before lockout
    /// @param authFailureWindowSecondsArg auth-failure sliding window (seconds)
    /// @param authLockoutSecondsArg      lockout duration (seconds)
    /// @param acceptorCompIdArg          venue acceptor CompID
    /// @param listArg                    per-session configurations
    public SessionsProperties(final HeartbeatPolicy heartbeatPolicyArg,
                              final SeqNumResetPolicy seqNumResetPolicyArg,
                              final DoubleLogonPolicy doubleLogonPolicyArg,
                              final int minHeartbeatIntervalArg,
                              final int maxAuthFailuresArg,
                              final int authFailureWindowSecondsArg,
                              final int authLockoutSecondsArg,
                              final String acceptorCompIdArg,
                              final List<SessionConfig> listArg) {
        this(heartbeatPolicyArg, seqNumResetPolicyArg, doubleLogonPolicyArg,
                minHeartbeatIntervalArg, maxAuthFailuresArg,
                authFailureWindowSecondsArg, authLockoutSecondsArg,
                acceptorCompIdArg, listArg, null);
    }

    /// Returns the resolved `gtcCarryOver` flag, defaulting to
    /// `true` when null (ADR-019).
    ///
    /// @return resolved gtc-carry-over policy
    public boolean gtcCarryOverOrDefault() {
        return gtcCarryOver == null ? true : gtcCarryOver;
    }

    /// Heartbeat interval negotiation policy.
    public enum HeartbeatPolicy {
        /// Server value wins.
        SERVER_WINS,
        /// Client value wins.
        CLIENT_WINS
    }

    /// Sequence number reset policy at logon.
    public enum SeqNumResetPolicy {
        /// Continue from last known.
        CONTINUE,
        /// Reset on every logon.
        RESET_ON_LOGON,
        /// Honor the ResetSeqNumFlag in Logon.
        HONOR_RESET_FLAG
    }

    /// Policy for duplicate logon from the same CompID.
    public enum DoubleLogonPolicy {
        /// Force logout the existing session.
        FORCE_LOGOUT_OLD,
        /// Reject the new logon.
        REJECT_NEW
    }

    /// Session configuration for a single FIX session (used in both
    /// firm-nested and infrastructure session lists).
    ///
    /// @param senderCompId acceptor CompID (sender side)
    /// @param targetCompId initiator CompID (target side)
    /// @param heartbeatInterval heartbeat interval in seconds
    /// @param cancelOnDisconnect whether to cancel orders on disconnect
    /// @param allowedInstruments comma-separated allowed instrument IDs
    /// @param sessionType session type (ORDER_ENTRY, MARKET_DATA, DROP_COPY)
    /// @param conflationIntervalMillis T-0259: for a market-data session, its own conflation
    ///        interval (0 = every update), in place of the venue's
    ///        `market.market-data.profile.conflation-interval-millis`; null = the venue's
    /// @param marketDataSlot T-0266: for a market-data session of a venue whose market-data layer
    ///        is scaled out (`market.market-data.slots.*`), the slot that serves it: its process
    ///        refuses the session's logon on any other slot; null = none assigned
    /// @param rfqRole T-0301 (Feature 011 Rule RF-PR): what the session may do in RFQ, `REQUESTER`,
    ///        `DEALER` or `BOTH`; null = `BOTH`
    /// @param rfqCancelOnDisconnect T-0303 (Feature 011 Rule DC-2): whether the session's RFQ quotes are
    ///        withdrawn when it disconnects; null = `true`
    /// @param rateLimit T-0375 (Feature 027 Rule RL-3): the session's overrides of the throttle's venue
    ///        defaults; null = none
    /// @param protocol T-0439 (Feature 042 Rule SET-1): the wire protocol the session logs on with, `FIX`
    ///        on the order-entry FIX port or `FIXP` on the binary port (`market.order-entry.fixp.port`);
    ///        null = `FIX`
    /// @param gateway T-0522 (ADR 057, section 5): the gateway that serves the session, the producer id
    ///        of that gateway on a matching cluster; null = 1. It never changes for a client CompID: an
    ///        operator who edits it between deploys moves the session, and keeps that rule.
    public record SessionConfig(
            @Nullable String senderCompId,
            String targetCompId,
            int heartbeatInterval,
            boolean cancelOnDisconnect,
            @Nullable String allowedInstruments,
            @Nullable String sessionType,
            @Nullable Long conflationIntervalMillis,
            @Nullable Integer marketDataSlot,
            @Nullable RfqRole rfqRole,
            @Nullable Boolean rfqCancelOnDisconnect,
            @Nullable SessionRateLimitProperties rateLimit,
            @Nullable SessionProtocol protocol,
            @Nullable Integer gateway
    ) {
        /// Canonical constructor — `@ConstructorBinding` is required because the record has a
        /// convenience constructor (see `PropertiesBindingTest`).
        @ConstructorBinding
        public SessionConfig { }

        /// Pre-T-0522 convenience constructor (served by gateway 1).
        ///
        /// @param senderCompIdArg acceptor CompID (sender side)
        /// @param targetCompIdArg initiator CompID (target side)
        /// @param heartbeatIntervalArg heartbeat interval in seconds
        /// @param cancelOnDisconnectArg whether to cancel orders on disconnect
        /// @param allowedInstrumentsArg comma-separated allowed instrument IDs
        /// @param sessionTypeArg session type (ORDER_ENTRY, MARKET_DATA, DROP_COPY)
        /// @param conflationIntervalMillisArg the session's conflation interval, or null
        /// @param marketDataSlotArg the session's market-data slot, or null
        /// @param rfqRoleArg the session's RFQ role, or null
        /// @param rfqCancelOnDisconnectArg whether its RFQ quotes are withdrawn on disconnect, or null
        /// @param rateLimitArg the session's throttle overrides, or null
        /// @param protocolArg the session's wire protocol, or null
        public SessionConfig(final @Nullable String senderCompIdArg, final String targetCompIdArg,
                final int heartbeatIntervalArg, final boolean cancelOnDisconnectArg,
                final @Nullable String allowedInstrumentsArg, final @Nullable String sessionTypeArg,
                final @Nullable Long conflationIntervalMillisArg, final @Nullable Integer marketDataSlotArg,
                final @Nullable RfqRole rfqRoleArg, final @Nullable Boolean rfqCancelOnDisconnectArg,
                final @Nullable SessionRateLimitProperties rateLimitArg, final @Nullable SessionProtocol protocolArg) {
            this(senderCompIdArg, targetCompIdArg, heartbeatIntervalArg, cancelOnDisconnectArg,
                    allowedInstrumentsArg, sessionTypeArg, conflationIntervalMillisArg, marketDataSlotArg, rfqRoleArg,
                    rfqCancelOnDisconnectArg, rateLimitArg, protocolArg, null);
        }

        /// Pre-T-0439 convenience constructor (a FIX session).
        ///
        /// @param senderCompIdArg acceptor CompID (sender side)
        /// @param targetCompIdArg initiator CompID (target side)
        /// @param heartbeatIntervalArg heartbeat interval in seconds
        /// @param cancelOnDisconnectArg whether to cancel orders on disconnect
        /// @param allowedInstrumentsArg comma-separated allowed instrument IDs
        /// @param sessionTypeArg session type (ORDER_ENTRY, MARKET_DATA, DROP_COPY)
        /// @param conflationIntervalMillisArg the session's conflation interval, or null
        /// @param marketDataSlotArg the session's market-data slot, or null
        /// @param rfqRoleArg the session's RFQ role, or null
        /// @param rfqCancelOnDisconnectArg whether its RFQ quotes are withdrawn on disconnect, or null
        /// @param rateLimitArg the session's throttle overrides, or null
        public SessionConfig(final @Nullable String senderCompIdArg, final String targetCompIdArg,
                final int heartbeatIntervalArg, final boolean cancelOnDisconnectArg,
                final @Nullable String allowedInstrumentsArg, final @Nullable String sessionTypeArg,
                final @Nullable Long conflationIntervalMillisArg, final @Nullable Integer marketDataSlotArg,
                final @Nullable RfqRole rfqRoleArg, final @Nullable Boolean rfqCancelOnDisconnectArg,
                final @Nullable SessionRateLimitProperties rateLimitArg) {
            this(senderCompIdArg, targetCompIdArg, heartbeatIntervalArg, cancelOnDisconnectArg,
                    allowedInstrumentsArg, sessionTypeArg, conflationIntervalMillisArg, marketDataSlotArg, rfqRoleArg,
                    rfqCancelOnDisconnectArg, rateLimitArg, null);
        }

        /// Pre-T-0375 convenience constructor (no throttle override).
        ///
        /// @param senderCompIdArg acceptor CompID (sender side)
        /// @param targetCompIdArg initiator CompID (target side)
        /// @param heartbeatIntervalArg heartbeat interval in seconds
        /// @param cancelOnDisconnectArg whether to cancel orders on disconnect
        /// @param allowedInstrumentsArg comma-separated allowed instrument IDs
        /// @param sessionTypeArg session type (ORDER_ENTRY, MARKET_DATA, DROP_COPY)
        /// @param conflationIntervalMillisArg the session's conflation interval, or null
        /// @param marketDataSlotArg the session's market-data slot, or null
        /// @param rfqRoleArg the session's RFQ role, or null
        /// @param rfqCancelOnDisconnectArg whether its RFQ quotes are withdrawn on disconnect, or null
        public SessionConfig(final @Nullable String senderCompIdArg, final String targetCompIdArg,
                final int heartbeatIntervalArg, final boolean cancelOnDisconnectArg,
                final @Nullable String allowedInstrumentsArg, final @Nullable String sessionTypeArg,
                final @Nullable Long conflationIntervalMillisArg, final @Nullable Integer marketDataSlotArg,
                final @Nullable RfqRole rfqRoleArg, final @Nullable Boolean rfqCancelOnDisconnectArg) {
            this(senderCompIdArg, targetCompIdArg, heartbeatIntervalArg, cancelOnDisconnectArg,
                    allowedInstrumentsArg, sessionTypeArg, conflationIntervalMillisArg, marketDataSlotArg, rfqRoleArg,
                    rfqCancelOnDisconnectArg, null);
        }

        /// Pre-T-0259 convenience constructor (no conflation setting).
        ///
        /// @param senderCompIdArg acceptor CompID (sender side)
        /// @param targetCompIdArg initiator CompID (target side)
        /// @param heartbeatIntervalArg heartbeat interval in seconds
        /// @param cancelOnDisconnectArg whether to cancel orders on disconnect
        /// @param allowedInstrumentsArg comma-separated allowed instrument IDs
        /// @param sessionTypeArg session type (ORDER_ENTRY, MARKET_DATA, DROP_COPY)
        public SessionConfig(final @Nullable String senderCompIdArg, final String targetCompIdArg,
                final int heartbeatIntervalArg, final boolean cancelOnDisconnectArg,
                final @Nullable String allowedInstrumentsArg, final @Nullable String sessionTypeArg) {
            this(senderCompIdArg, targetCompIdArg, heartbeatIntervalArg, cancelOnDisconnectArg,
                    allowedInstrumentsArg, sessionTypeArg, null, null);
        }

        /// Pre-T-0266 convenience constructor (no market-data slot).
        ///
        /// @param senderCompIdArg acceptor CompID (sender side)
        /// @param targetCompIdArg initiator CompID (target side)
        /// @param heartbeatIntervalArg heartbeat interval in seconds
        /// @param cancelOnDisconnectArg whether to cancel orders on disconnect
        /// @param allowedInstrumentsArg comma-separated allowed instrument IDs
        /// @param sessionTypeArg session type (ORDER_ENTRY, MARKET_DATA, DROP_COPY)
        /// @param conflationIntervalMillisArg the session's conflation interval, or null
        public SessionConfig(final @Nullable String senderCompIdArg, final String targetCompIdArg,
                final int heartbeatIntervalArg, final boolean cancelOnDisconnectArg,
                final @Nullable String allowedInstrumentsArg, final @Nullable String sessionTypeArg,
                final @Nullable Long conflationIntervalMillisArg) {
            this(senderCompIdArg, targetCompIdArg, heartbeatIntervalArg, cancelOnDisconnectArg,
                    allowedInstrumentsArg, sessionTypeArg, conflationIntervalMillisArg, null);
        }

        /// Pre-T-0301 convenience constructor (the RFQ role `BOTH`).
        ///
        /// @param senderCompIdArg acceptor CompID (sender side)
        /// @param targetCompIdArg initiator CompID (target side)
        /// @param heartbeatIntervalArg heartbeat interval in seconds
        /// @param cancelOnDisconnectArg whether to cancel orders on disconnect
        /// @param allowedInstrumentsArg comma-separated allowed instrument IDs
        /// @param sessionTypeArg session type (ORDER_ENTRY, MARKET_DATA, DROP_COPY)
        /// @param conflationIntervalMillisArg the session's conflation interval, or null
        /// @param marketDataSlotArg the session's market-data slot, or null
        public SessionConfig(final @Nullable String senderCompIdArg, final String targetCompIdArg,
                final int heartbeatIntervalArg, final boolean cancelOnDisconnectArg,
                final @Nullable String allowedInstrumentsArg, final @Nullable String sessionTypeArg,
                final @Nullable Long conflationIntervalMillisArg, final @Nullable Integer marketDataSlotArg) {
            this(senderCompIdArg, targetCompIdArg, heartbeatIntervalArg, cancelOnDisconnectArg,
                    allowedInstrumentsArg, sessionTypeArg, conflationIntervalMillisArg, marketDataSlotArg, null);
        }

        /// Pre-T-0303 convenience constructor (RFQ quotes withdrawn on disconnect).
        ///
        /// @param senderCompIdArg acceptor CompID (sender side)
        /// @param targetCompIdArg initiator CompID (target side)
        /// @param heartbeatIntervalArg heartbeat interval in seconds
        /// @param cancelOnDisconnectArg whether to cancel orders on disconnect
        /// @param allowedInstrumentsArg comma-separated allowed instrument IDs
        /// @param sessionTypeArg session type (ORDER_ENTRY, MARKET_DATA, DROP_COPY)
        /// @param conflationIntervalMillisArg the session's conflation interval, or null
        /// @param marketDataSlotArg the session's market-data slot, or null
        /// @param rfqRoleArg the session's RFQ role, or null
        public SessionConfig(final @Nullable String senderCompIdArg, final String targetCompIdArg,
                final int heartbeatIntervalArg, final boolean cancelOnDisconnectArg,
                final @Nullable String allowedInstrumentsArg, final @Nullable String sessionTypeArg,
                final @Nullable Long conflationIntervalMillisArg, final @Nullable Integer marketDataSlotArg,
                final @Nullable RfqRole rfqRoleArg) {
            this(senderCompIdArg, targetCompIdArg, heartbeatIntervalArg, cancelOnDisconnectArg,
                    allowedInstrumentsArg, sessionTypeArg, conflationIntervalMillisArg, marketDataSlotArg, rfqRoleArg,
                    null);
        }

        /// T-0303: whether the session's RFQ quotes are withdrawn when it disconnects; `true` when not
        /// set.
        ///
        /// @return the flag
        public boolean rfqCancelOnDisconnectOrDefault() {
            return rfqCancelOnDisconnect == null || rfqCancelOnDisconnect;
        }

        /// T-0439: the session's protocol, `FIX` when not set.
        ///
        /// @return the protocol
        public SessionProtocol protocolOrDefault() {
            return protocol != null ? protocol : SessionProtocol.FIX;
        }

        /// The gateway that serves the session, 1 when not set (T-0522).
        ///
        /// @return the gateway
        public int gatewayOrDefault() {
            return gateway != null && gateway > 0 ? gateway : 1;
        }

        /// The session's RFQ role, `BOTH` when not set.
        ///
        /// @return the RFQ role
        public RfqRole rfqRoleOrDefault() {
            return rfqRole != null ? rfqRole : RfqRole.BOTH;
        }
    }
}
