/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

import com.soliscode.market.session.RateLimitAction;
import com.soliscode.market.session.RateLimitChecker.OtrAction;
import com.soliscode.market.session.RateLimitSettings;
import com.soliscode.market.session.SessionRateLimitContextFactory;

/// `market.rate-limit.*` rate limiting settings (Feature 027). Every setting left out takes its
/// documented default (Feature 027, "Configuration"); the `market.rate-limit.firm.*` keys are
/// retired and refused at boot (Rule RL-4, `MarketConfigValidator`).
///
/// @param enabled the master switch (Rule RL-11), runtime-adjustable
/// @param session the per-session throttle's venue defaults
/// @param weights message type weights
/// @param warningThresholdPct warning threshold percentage; 0 or absent means no warning
/// @param otr order-to-trade ratio settings
@ConfigurationProperties(prefix = "market.rate-limit")
public record RateLimitProperties(
        boolean enabled,
        @Nullable Session session,
        @Nullable Weights weights,
        @Nullable Double warningThresholdPct,
        @Nullable Otr otr
) {
    /// A block left out: every setting at its default.
    private static final Session NO_SESSION = new Session(null, null, null, null, null, null);
    private static final Queue NO_QUEUE = new Queue(null, null);
    private static final Disconnect NO_DISCONNECT = new Disconnect(null, null, null);
    private static final Extension NO_EXTENSION = new Extension(null, null);
    private static final Otr NO_OTR = new Otr(0, null, null);

    /// The venue defaults of the per-session throttle.
    ///
    /// @param capacity bucket capacity; default 100
    /// @param refillPerSecond refill rate per second; default 50
    /// @param action what happens to an over-limit message; default `REJECT`
    /// @param queue the queue's bounds (action `QUEUE`)
    /// @param disconnect disconnection on sustained breach
    /// @param extension the FIX 5.0 SP2 throttle extension
    public record Session(
            @Nullable Integer capacity,
            @Nullable Integer refillPerSecond,
            @Nullable RateLimitAction action,
            @Nullable Queue queue,
            @Nullable Disconnect disconnect,
            @Nullable Extension extension
    ) {}

    /// The queue's bounds (Rule RL-14).
    ///
    /// @param maxMessages the most messages queued; default 100
    /// @param maxWaitMillis the longest a message waits; default 1000
    public record Queue(@Nullable Integer maxMessages, @Nullable Integer maxWaitMillis) {}

    /// Disconnection on sustained breach (Rule RL-18).
    ///
    /// @param enabled whether it is on; default `false`
    /// @param maxThrottled the throttled messages allowed in the window; default 100
    /// @param windowSeconds the rolling window; default 10
    public record Disconnect(@Nullable Boolean enabled, @Nullable Integer maxThrottled,
                             @Nullable Integer windowSeconds) {}

    /// The FIX 5.0 SP2 throttle extension (Rules TX-1, TX-2), read at boot only. No dialect
    /// supports it until T-0182, so it has no effect yet (Rule TX-8).
    ///
    /// @param enabled whether it is on; default `false`
    /// @param notifyOnLogon whether the limits are announced at logon; default `true`
    public record Extension(@Nullable Boolean enabled, @Nullable Boolean notifyOnLogon) {}

    /// Message type weight factors for rate limiting (Rule RL-2). A weight left out takes its
    /// type's default, whether or not the others are given: 0 for the cancel types (35=F, 35=q,
    /// 35=Z), 1 for the others. 0 makes that message type free.
    ///
    /// @param newOrder new order weight
    /// @param cancel cancel weight
    /// @param cancelReplace cancel-replace weight
    /// @param massCancel mass cancel weight
    /// @param quoteRequest quote request weight
    /// @param quote quote weight
    /// @param quoteResponse quote response weight
    /// @param quoteCancel quote cancel weight
    public record Weights(
            Double newOrder,
            Double cancel,
            Double cancelReplace,
            Double massCancel,
            Double quoteRequest,
            Double quote,
            Double quoteResponse,
            Double quoteCancel
    ) {
        /// The weight of a message type left out, but for the cancel types.
        public static final double DEFAULT_WEIGHT = 1.0;
        /// The weight of a cancel type left out.
        public static final double DEFAULT_CANCEL_WEIGHT = 0.0;

        /// Applies the defaults.
        public Weights {
            newOrder = orDefault(newOrder, DEFAULT_WEIGHT);
            cancel = orDefault(cancel, DEFAULT_CANCEL_WEIGHT);
            cancelReplace = orDefault(cancelReplace, DEFAULT_WEIGHT);
            massCancel = orDefault(massCancel, DEFAULT_CANCEL_WEIGHT);
            quoteRequest = orDefault(quoteRequest, DEFAULT_WEIGHT);
            quote = orDefault(quote, DEFAULT_WEIGHT);
            quoteResponse = orDefault(quoteResponse, DEFAULT_WEIGHT);
            quoteCancel = orDefault(quoteCancel, DEFAULT_CANCEL_WEIGHT);
        }

        private static Double orDefault(final @Nullable Double weight, final double fallback) {
            return weight != null ? weight : fallback;
        }
    }

    /// Order-to-trade ratio monitoring settings.
    ///
    /// @param windowSeconds monitoring window in seconds; 0 or less means the default, 60, whether or
    ///                      not the block's other settings are given (T-0280)
    /// @param maxRatio max allowed ratio
    /// @param action action when ratio exceeded
    public record Otr(
            int windowSeconds,
            @Nullable Double maxRatio,
            @Nullable OtrAction action
    ) {
        /// The default of `window-seconds`.
        public static final int DEFAULT_WINDOW_SECONDS = 60;

        /// Applies the default.
        public Otr {
            windowSeconds = windowSeconds > 0 ? windowSeconds : DEFAULT_WINDOW_SECONDS;
        }
    }

    /// Returns the venue defaults' boot values, every setting left out at its default.
    ///
    /// @return the boot values
    public RateLimitSettings.Defaults defaults() {
        RateLimitSettings.Defaults d = RateLimitSettings.Defaults.standard(enabled);
        Session s = orElse(session, NO_SESSION);
        Queue q = orElse(s.queue(), NO_QUEUE);
        Disconnect dc = orElse(s.disconnect(), NO_DISCONNECT);
        Otr o = orElse(otr, NO_OTR);
        return new RateLimitSettings.Defaults(enabled,
                or(s.capacity(), (int) d.capacity()),
                or(s.refillPerSecond(), (int) d.refillPerSecond()),
                orElse(s.action(), d.action()),
                or(q.maxMessages(), d.queueMaxMessages()),
                or(q.maxWaitMillis(), (int) d.queueMaxWaitMillis()),
                orElse(dc.enabled(), d.disconnectEnabled()),
                or(dc.maxThrottled(), d.disconnectMaxThrottled()),
                or(dc.windowSeconds(), d.disconnectWindowSeconds()),
                orElse(warningThresholdPct, d.warningThresholdPct()),
                orElse(o.maxRatio(), d.otrMaxRatio()),
                orElse(o.action(), d.otrAction()));
    }

    /// Returns the venue defaults of the extension's settings.
    ///
    /// @return the defaults
    public SessionRateLimitContextFactory.ExtensionDefaults extensionDefaults() {
        Extension e = orElse(orElse(session, NO_SESSION).extension(), NO_EXTENSION);
        SessionRateLimitContextFactory.ExtensionDefaults std =
                SessionRateLimitContextFactory.ExtensionDefaults.STANDARD;
        return new SessionRateLimitContextFactory.ExtensionDefaults(
                orElse(e.enabled(), std.enabled()), orElse(e.notifyOnLogon(), std.notifyOnLogon()));
    }

    /// Returns the OTR window, seconds.
    ///
    /// @return the window
    public int otrWindowSeconds() {
        return otr != null ? otr.windowSeconds() : Otr.DEFAULT_WINDOW_SECONDS;
    }

    /// Returns whether OTR monitoring is on: `otr.max-ratio` is set (Rule RL-11).
    ///
    /// @return whether it is
    public boolean otrEnabled() {
        return otr != null && otr.maxRatio() != null;
    }

    private static int or(final @Nullable Integer v, final int fallback) {
        return v != null ? v : fallback;
    }

    private static <T> T orElse(final @Nullable T v, final T fallback) {
        return v != null ? v : fallback;
    }
}
