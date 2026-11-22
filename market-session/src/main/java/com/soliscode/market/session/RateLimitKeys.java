/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.ValidationResult;
import com.soliscode.market.api.Validator;

/// The throttle's runtime keys (Feature 027 Rule RL-19, Feature 039): the venue defaults, and one
/// key for each runtime-adjustable field of each configured session's override.
///
/// Each key's `defaultValue` is its boot value, so a RESET restores the booted configuration, as
/// `TestResetService` relies on. All keys are `LIVE` + `IMMEDIATE` and require `VENUE_OPERATOR`.
///
/// A per-session key is named `rate-limit.sessions.<sender>:<target>.<field>`, its CompIDs
/// escaped by [#escape], and typed `String`: its value is the field's value as text, or
/// [SessionOverrideField#INHERIT] for the venue default. The weights and the extension's settings
/// have no key: they are read at boot only.
public final class RateLimitKeys {

    /// The master switch.
    public static final String ENABLED_NAME = "rate-limit.enabled";
    /// Per-session token-bucket capacity.
    public static final String SESSION_CAPACITY_NAME = "rate-limit.session.capacity";
    /// Per-session token-bucket refill rate (tokens/second).
    public static final String SESSION_REFILL_NAME = "rate-limit.session.refill-per-second";
    /// The throttle action.
    public static final String ACTION_NAME = "rate-limit.session.action";
    /// The queue length bound.
    public static final String QUEUE_MAX_MESSAGES_NAME = "rate-limit.session.queue.max-messages";
    /// The queue wait bound.
    public static final String QUEUE_MAX_WAIT_MILLIS_NAME = "rate-limit.session.queue.max-wait-millis";
    /// Disconnection on sustained breach.
    public static final String DISCONNECT_ENABLED_NAME = "rate-limit.session.disconnect.enabled";
    /// The throttled messages allowed in the disconnection window.
    public static final String DISCONNECT_MAX_THROTTLED_NAME = "rate-limit.session.disconnect.max-throttled";
    /// The disconnection window.
    public static final String DISCONNECT_WINDOW_SECONDS_NAME = "rate-limit.session.disconnect.window-seconds";
    /// OTR breach threshold (fractional).
    public static final String OTR_MAX_RATIO_NAME = "rate-limit.otr.max-ratio";
    /// OTR breach action (MONITOR / REJECT).
    public static final String OTR_ACTION_NAME = "rate-limit.otr.action";
    /// Bucket-utilisation warning threshold (percent).
    public static final String WARNING_THRESHOLD_NAME = "rate-limit.warning-threshold-pct";
    /// The prefix of the per-session keys.
    public static final String SESSIONS_PREFIX = "rate-limit.sessions.";

    private final ConfigKey<Boolean> enabled;
    private final ConfigKey<Integer> sessionCapacity;
    private final ConfigKey<Integer> sessionRefillPerSecond;
    private final ConfigKey<RateLimitAction> action;
    private final ConfigKey<Integer> queueMaxMessages;
    private final ConfigKey<Integer> queueMaxWaitMillis;
    private final ConfigKey<Boolean> disconnectEnabled;
    private final ConfigKey<Integer> disconnectMaxThrottled;
    private final ConfigKey<Integer> disconnectWindowSeconds;
    private final ConfigKey<Double> otrMaxRatio;
    private final ConfigKey<RateLimitChecker.OtrAction> otrAction;
    private final ConfigKey<Double> warningThresholdPct;
    private final List<SessionKey> sessionKeys;

    /// Builds the keys, their defaults the boot values.
    ///
    /// @param boot the venue defaults at boot
    /// @param overrides the configured sessions' overrides, with their boot values
    public RateLimitKeys(final RateLimitSettings.Defaults boot, final SessionRateLimitOverrides overrides) {
        this.enabled = live(ENABLED_NAME, Boolean.class, boot.enabled(), Validator.alwaysValid());
        this.sessionCapacity = intKey(SESSION_CAPACITY_NAME, (int) boot.capacity());
        this.sessionRefillPerSecond = intKey(SESSION_REFILL_NAME, (int) boot.refillPerSecond());
        this.action = live(ACTION_NAME, RateLimitAction.class, boot.action(), Validator.alwaysValid());
        this.queueMaxMessages = intKey(QUEUE_MAX_MESSAGES_NAME, boot.queueMaxMessages());
        this.queueMaxWaitMillis = intKey(QUEUE_MAX_WAIT_MILLIS_NAME, (int) boot.queueMaxWaitMillis());
        this.disconnectEnabled = live(DISCONNECT_ENABLED_NAME, Boolean.class, boot.disconnectEnabled(),
                Validator.alwaysValid());
        this.disconnectMaxThrottled = intKey(DISCONNECT_MAX_THROTTLED_NAME, boot.disconnectMaxThrottled());
        this.disconnectWindowSeconds = intKey(DISCONNECT_WINDOW_SECONDS_NAME, boot.disconnectWindowSeconds());
        this.otrMaxRatio = live(OTR_MAX_RATIO_NAME, Double.class, boot.otrMaxRatio(),
                (v, snap) -> v == null || v <= 0.0
                        ? ValidationResult.reject("OUT_OF_RANGE", OTR_MAX_RATIO_NAME + " must be positive; got " + v)
                        : ValidationResult.OK);
        this.otrAction = live(OTR_ACTION_NAME, RateLimitChecker.OtrAction.class, boot.otrAction(),
                Validator.alwaysValid());
        this.warningThresholdPct = live(WARNING_THRESHOLD_NAME, Double.class, boot.warningThresholdPct(),
                (v, snap) -> {
                    String refusal = v == null ? WARNING_THRESHOLD_NAME + " is required"
                            : RateLimitRanges.warningThreshold(WARNING_THRESHOLD_NAME, v);
                    return refusal == null ? ValidationResult.OK : ValidationResult.reject("OUT_OF_RANGE", refusal);
                });
        List<SessionKey> perSession = new ArrayList<>();
        for (final SessionRateLimitOverrides.Entry e : overrides.entries()) {
            for (final SessionOverrideField field : SessionOverrideField.values()) {
                String name = sessionKeyName(e.senderCompId(), e.targetCompId(), field);
                perSession.add(new SessionKey(live(name, String.class, field.bootText(e.boot()),
                        sessionValidator(name, field)), field, e.override()));
            }
        }
        this.sessionKeys = Collections.unmodifiableList(perSession);
    }

    /// Returns the name of a session's key for a field.
    ///
    /// @param senderCompId the venue's CompID on the session
    /// @param targetCompId the client's CompID
    /// @param field the field
    /// @return the key's name
    public static String sessionKeyName(final String senderCompId, final String targetCompId,
                                        final SessionOverrideField field) {
        return SESSIONS_PREFIX + escape(senderCompId) + ":" + escape(targetCompId) + "." + field.suffix();
    }

    /// Escapes a CompID for a key name: a character other than a letter, a digit, `.`, `_` or `-`
    /// becomes `~` and its two hex digits (so a key name is safe in the admin API's URL path).
    ///
    /// @param compId the CompID
    /// @return the escaped CompID
    public static String escape(final String compId) {
        StringBuilder sb = new StringBuilder(compId.length());
        for (int i = 0; i < compId.length(); i++) {
            char c = compId.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('~').append(String.format("%02X", (int) c & 0xFF));
            }
        }
        return sb.toString();
    }

    /// Returns the master switch key.
    ///
    /// @return the key
    public ConfigKey<Boolean> enabled() {
        return enabled;
    }

    /// Returns the per-session token-bucket capacity config key.
    ///
    /// @return the per-session capacity key
    public ConfigKey<Integer> sessionCapacity() {
        return sessionCapacity;
    }

    /// Returns the per-session token-bucket refill-rate config key.
    ///
    /// @return the per-session refill-rate key
    public ConfigKey<Integer> sessionRefillPerSecond() {
        return sessionRefillPerSecond;
    }

    /// Returns the action key.
    ///
    /// @return the key
    public ConfigKey<RateLimitAction> action() {
        return action;
    }

    /// Returns the queue length bound key.
    ///
    /// @return the key
    public ConfigKey<Integer> queueMaxMessages() {
        return queueMaxMessages;
    }

    /// Returns the queue wait bound key.
    ///
    /// @return the key
    public ConfigKey<Integer> queueMaxWaitMillis() {
        return queueMaxWaitMillis;
    }

    /// Returns the disconnection switch key.
    ///
    /// @return the key
    public ConfigKey<Boolean> disconnectEnabled() {
        return disconnectEnabled;
    }

    /// Returns the disconnection limit key.
    ///
    /// @return the key
    public ConfigKey<Integer> disconnectMaxThrottled() {
        return disconnectMaxThrottled;
    }

    /// Returns the disconnection window key.
    ///
    /// @return the key
    public ConfigKey<Integer> disconnectWindowSeconds() {
        return disconnectWindowSeconds;
    }

    /// Returns the order-to-trade-ratio breach-threshold config key.
    ///
    /// @return the OTR breach-threshold key
    public ConfigKey<Double> otrMaxRatio() {
        return otrMaxRatio;
    }

    /// Returns the order-to-trade-ratio breach-action config key.
    ///
    /// @return the OTR breach-action key
    public ConfigKey<RateLimitChecker.OtrAction> otrAction() {
        return otrAction;
    }

    /// Returns the warning-threshold (percent of capacity) config key.
    ///
    /// @return the warning-threshold key
    public ConfigKey<Double> warningThresholdPct() {
        return warningThresholdPct;
    }

    /// Returns the per-session keys.
    ///
    /// @return the keys, in configuration order
    public List<SessionKey> sessionKeys() {
        return sessionKeys;
    }

    /// Returns all rate-limit config keys for catalog registration.
    ///
    /// @return all keys, in a stable order, for catalog registration
    public List<ConfigKey<?>> all() {
        List<ConfigKey<?>> all = new ArrayList<>(List.of(enabled, sessionCapacity, sessionRefillPerSecond, action,
                queueMaxMessages, queueMaxWaitMillis, disconnectEnabled, disconnectMaxThrottled,
                disconnectWindowSeconds, otrMaxRatio, otrAction, warningThresholdPct));
        for (final SessionKey k : sessionKeys) {
            all.add(k.key());
        }
        return all;
    }

    private static <T> ConfigKey<T> live(final String name, final Class<T> type, final T bootDefault,
                                         final Validator<T> validator) {
        return new ConfigKey<>(name, type, bootDefault, Mutability.LIVE, TakesEffect.IMMEDIATE, validator);
    }

    private static ConfigKey<Integer> intKey(final String name, final int bootDefault) {
        return live(name, Integer.class, bootDefault, (v, snap) -> {
            String refusal = v == null ? name + " is required" : RateLimitRanges.atLeastOne(name, v);
            return refusal == null ? ValidationResult.OK : ValidationResult.reject("OUT_OF_RANGE", refusal);
        });
    }

    private static Validator<String> sessionValidator(final String name, final SessionOverrideField field) {
        return (v, snap) -> {
            if (v == null) {
                return ValidationResult.reject("OUT_OF_RANGE", name + " is required");
            }
            try {
                field.parse(v);
                return ValidationResult.OK;
            } catch (final IllegalArgumentException e) {
                return ValidationResult.reject("OUT_OF_RANGE", name + ": " + e.getMessage());
            }
        };
    }

    /// One per-session key: the field it sets, on which session's override.
    ///
    /// @param key the key
    /// @param field the field
    /// @param override the session's override
    public record SessionKey(ConfigKey<String> key, SessionOverrideField field, SessionRateLimitOverride override) {
    }
}
