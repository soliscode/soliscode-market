/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Locale;

import org.jspecify.annotations.Nullable;

/// The fields of a session's throttle override that are runtime-adjustable (Feature 027 Rule
/// RL-19), each with its key suffix, how its text value is parsed and range-checked, and how it is
/// applied to a [SessionRateLimitOverride].
///
/// A per-session key's value is the field's value as text, or [#INHERIT] for the venue default.
public enum SessionOverrideField {
    /// `enabled`.
    ENABLED("enabled") {
        @Override
        Object parseValue(final String text) {
            return parseBoolean(text);
        }

        @Override
        void apply(final SessionRateLimitOverride o, final @Nullable Object v) {
            o.setEnabled((Boolean) v);
        }

        @Override
        @Nullable Object boot(final SessionRateLimitOverride.Values b) {
            return b.enabled();
        }
    },
    /// `capacity`.
    CAPACITY("capacity") {
        @Override
        Object parseValue(final String text) {
            return parsePositiveInt(text);
        }

        @Override
        void apply(final SessionRateLimitOverride o, final @Nullable Object v) {
            o.setCapacity((Integer) v);
        }

        @Override
        @Nullable Object boot(final SessionRateLimitOverride.Values b) {
            return b.capacity();
        }
    },
    /// `refill-per-second`.
    REFILL_PER_SECOND("refill-per-second") {
        @Override
        Object parseValue(final String text) {
            return parsePositiveInt(text);
        }

        @Override
        void apply(final SessionRateLimitOverride o, final @Nullable Object v) {
            o.setRefillPerSecond((Integer) v);
        }

        @Override
        @Nullable Object boot(final SessionRateLimitOverride.Values b) {
            return b.refillPerSecond();
        }
    },
    /// `action`.
    ACTION("action") {
        @Override
        Object parseValue(final String text) {
            try {
                return RateLimitAction.valueOf(text.trim().toUpperCase(Locale.ROOT));
            } catch (final IllegalArgumentException e) {
                throw new IllegalArgumentException("must be REJECT, DROP or QUEUE; got " + text, e);
            }
        }

        @Override
        void apply(final SessionRateLimitOverride o, final @Nullable Object v) {
            o.setAction((RateLimitAction) v);
        }

        @Override
        @Nullable Object boot(final SessionRateLimitOverride.Values b) {
            return b.action();
        }
    },
    /// `queue.max-messages`.
    QUEUE_MAX_MESSAGES("queue.max-messages") {
        @Override
        Object parseValue(final String text) {
            return parsePositiveInt(text);
        }

        @Override
        void apply(final SessionRateLimitOverride o, final @Nullable Object v) {
            o.setQueueMaxMessages((Integer) v);
        }

        @Override
        @Nullable Object boot(final SessionRateLimitOverride.Values b) {
            return b.queueMaxMessages();
        }
    },
    /// `queue.max-wait-millis`.
    QUEUE_MAX_WAIT_MILLIS("queue.max-wait-millis") {
        @Override
        Object parseValue(final String text) {
            return (long) parsePositiveInt(text);
        }

        @Override
        void apply(final SessionRateLimitOverride o, final @Nullable Object v) {
            o.setQueueMaxWaitMillis((Long) v);
        }

        @Override
        @Nullable Object boot(final SessionRateLimitOverride.Values b) {
            return b.queueMaxWaitMillis();
        }
    },
    /// `disconnect.enabled`.
    DISCONNECT_ENABLED("disconnect.enabled") {
        @Override
        Object parseValue(final String text) {
            return parseBoolean(text);
        }

        @Override
        void apply(final SessionRateLimitOverride o, final @Nullable Object v) {
            o.setDisconnectEnabled((Boolean) v);
        }

        @Override
        @Nullable Object boot(final SessionRateLimitOverride.Values b) {
            return b.disconnectEnabled();
        }
    },
    /// `disconnect.max-throttled`.
    DISCONNECT_MAX_THROTTLED("disconnect.max-throttled") {
        @Override
        Object parseValue(final String text) {
            return parsePositiveInt(text);
        }

        @Override
        void apply(final SessionRateLimitOverride o, final @Nullable Object v) {
            o.setDisconnectMaxThrottled((Integer) v);
        }

        @Override
        @Nullable Object boot(final SessionRateLimitOverride.Values b) {
            return b.disconnectMaxThrottled();
        }
    },
    /// `disconnect.window-seconds`.
    DISCONNECT_WINDOW_SECONDS("disconnect.window-seconds") {
        @Override
        Object parseValue(final String text) {
            return parsePositiveInt(text);
        }

        @Override
        void apply(final SessionRateLimitOverride o, final @Nullable Object v) {
            o.setDisconnectWindowSeconds((Integer) v);
        }

        @Override
        @Nullable Object boot(final SessionRateLimitOverride.Values b) {
            return b.disconnectWindowSeconds();
        }
    },
    /// `warning-threshold-pct`.
    WARNING_THRESHOLD_PCT("warning-threshold-pct") {
        @Override
        Object parseValue(final String text) {
            double v;
            try {
                v = Double.parseDouble(text.trim());
            } catch (final NumberFormatException e) {
                throw new IllegalArgumentException("must be a number; got " + text, e);
            }
            String refusal = RateLimitRanges.warningThreshold("value", v);
            if (refusal != null) {
                throw new IllegalArgumentException(refusal);
            }
            return v;
        }

        @Override
        void apply(final SessionRateLimitOverride o, final @Nullable Object v) {
            o.setWarningThresholdPct((Double) v);
        }

        @Override
        @Nullable Object boot(final SessionRateLimitOverride.Values b) {
            return b.warningThresholdPct();
        }
    };

    /// The value of a per-session key that makes the session use the venue default.
    public static final String INHERIT = "inherit";

    private final String suffix;

    SessionOverrideField(final String suffixArg) {
        this.suffix = suffixArg;
    }

    /// Returns the field's name, as in `market.sessions.list[].rate-limit.<name>`.
    ///
    /// @return the name
    public String suffix() {
        return suffix;
    }

    /// Parses a key's text value: `null` for [#INHERIT], else the field's typed value.
    ///
    /// @param text the value
    /// @return the typed value, or `null` to inherit
    /// @throws IllegalArgumentException if the value is not one the field accepts
    public @Nullable Object parse(final String text) {
        if (INHERIT.equalsIgnoreCase(text.trim())) {
            return null;
        }
        return parseValue(text);
    }

    /// Returns the text of a field's boot value: the value, or [#INHERIT].
    ///
    /// @param boot the boot values
    /// @return the text
    public String bootText(final SessionRateLimitOverride.Values boot) {
        Object v = boot(boot);
        return v != null ? String.valueOf(v) : INHERIT;
    }

    /// Sets the field on an override.
    ///
    /// @param override the override
    /// @param text the key's text value
    public void applyText(final SessionRateLimitOverride override, final String text) {
        apply(override, parse(text));
    }

    abstract Object parseValue(String text);

    abstract void apply(SessionRateLimitOverride override, @Nullable Object value);

    abstract @Nullable Object boot(SessionRateLimitOverride.Values boot);

    private static Boolean parseBoolean(final String text) {
        String t = text.trim();
        if ("true".equalsIgnoreCase(t)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(t)) {
            return Boolean.FALSE;
        }
        throw new IllegalArgumentException("must be true, false or " + INHERIT + "; got " + text);
    }

    private static int parsePositiveInt(final String text) {
        int v;
        try {
            v = Integer.parseInt(text.trim());
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("must be an integer of at least 1, or " + INHERIT + "; got " + text,
                    e);
        }
        String refusal = RateLimitRanges.atLeastOne("value", v);
        if (refusal != null) {
            throw new IllegalArgumentException(refusal);
        }
        return v;
    }
}
