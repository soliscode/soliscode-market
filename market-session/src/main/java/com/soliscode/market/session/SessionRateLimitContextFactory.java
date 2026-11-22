/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Creates each session's [SessionRateLimitContext] at logon (Feature 027): its effective
/// settings from the venue defaults and its override, a full bucket, an empty queue and breach
/// count, whatever the master switch says (Rule RL-11), and an order-to-trade monitor when OTR
/// monitoring is on (`otr.max-ratio` set).
///
/// Thread safety: [#create] is called on the session layer's poller thread; the shared state it
/// reads is thread-safe.
public final class SessionRateLimitContextFactory {

    private static final Logger LOG = LoggerFactory.getLogger(SessionRateLimitContextFactory.class);

    private final RateLimitSettings settings;
    private final RateLimitChecker checker;
    private final SessionRateLimitOverrides overrides;
    private final MessageWeightTable weights;
    private final int otrWindowSeconds;
    private final boolean otrEnabled;
    private final boolean extensionEnabledDefault;
    private final boolean extensionNotifyOnLogonDefault;

    /// Creates a factory.
    ///
    /// @param settingsArg the venue settings
    /// @param checkerArg the throttle's decisions (its weights are the sessions')
    /// @param overridesArg the configured sessions' overrides
    /// @param otrWindowSecondsArg the OTR rolling window, seconds
    /// @param otrEnabledArg whether OTR monitoring is on
    /// @param extension the venue defaults of the extension's settings
    public SessionRateLimitContextFactory(final RateLimitSettings settingsArg,
                                          final RateLimitChecker checkerArg,
                                          final SessionRateLimitOverrides overridesArg,
                                          final int otrWindowSecondsArg,
                                          final boolean otrEnabledArg,
                                          final ExtensionDefaults extension) {
        this.settings = settingsArg;
        this.checker = checkerArg;
        this.overrides = overridesArg;
        this.weights = checkerArg.weightTable();
        this.otrWindowSeconds = otrWindowSecondsArg;
        this.otrEnabled = otrEnabledArg;
        this.extensionEnabledDefault = extension.enabled();
        this.extensionNotifyOnLogonDefault = extension.notifyOnLogon();
    }

    /// Returns the venue settings.
    ///
    /// @return the settings
    public RateLimitSettings settings() {
        return settings;
    }

    /// Returns the throttle's decisions.
    ///
    /// @return the checker
    public RateLimitChecker checker() {
        return checker;
    }

    /// Returns the configured sessions' overrides.
    ///
    /// @return the overrides
    public SessionRateLimitOverrides overrides() {
        return overrides;
    }

    /// Creates the state of a session that has just logged on.
    ///
    /// @param senderCompId the venue's CompID on the session
    /// @param targetCompId the client's CompID
    /// @param sessionKey the session's key, for logs and metrics
    /// @return the state
    public SessionRateLimitContext create(final String senderCompId, final String targetCompId,
                                          final String sessionKey) {
        SessionRateLimitOverride override = overrides.find(senderCompId, targetCompId);
        SessionThrottleSettings effective = new SessionThrottleSettings(settings,
                override != null ? override : SessionRateLimitOverride.inheritAll(),
                extensionEnabledDefault, extensionNotifyOnLogonDefault);
        OrderToTradeMonitor otr = otrEnabled ? new OrderToTradeMonitor(otrWindowSeconds) : null;
        return new SessionRateLimitContext(sessionKey, effective, otr);
    }

    /// Logs a WARN for the venue default, and each configured session, whose effective capacity is
    /// below the largest message weight: such a message can never be accepted (Feature 027,
    /// "Edge Cases"). Called at boot and after each runtime change of a capacity.
    ///
    /// @return how many WARNs were logged
    public int warnIfCapacityBelowWeights() {
        double maxWeight = weights.maxWeight();
        int warned = 0;
        if (settings.sessionCapacity() < maxWeight) {
            LOG.warn("market.rate-limit.session.capacity {} is below the largest message weight {}: "
                    + "such a message is never accepted", settings.sessionCapacity(), maxWeight);
            warned++;
        }
        for (final SessionRateLimitOverrides.Entry e : overrides.entries()) {
            @Nullable Integer capacity = e.override().capacity();
            if (capacity != null && capacity < maxWeight) {
                LOG.warn("Session {}->{} rate-limit capacity {} is below the largest message weight {}: "
                        + "such a message is never accepted", e.senderCompId(), e.targetCompId(), capacity,
                        maxWeight);
                warned++;
            }
        }
        return warned;
    }

    /// The venue defaults of the throttle extension's settings (Rule TX-1, TX-2).
    ///
    /// @param enabled `market.rate-limit.session.extension.enabled`
    /// @param notifyOnLogon `market.rate-limit.session.extension.notify-on-logon`
    public record ExtensionDefaults(boolean enabled, boolean notifyOnLogon) {
        /// The documented defaults: off, and announced at logon.
        public static final ExtensionDefaults STANDARD = new ExtensionDefaults(false, true);
    }
}
