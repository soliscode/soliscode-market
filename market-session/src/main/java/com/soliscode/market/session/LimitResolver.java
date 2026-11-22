/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.SystemConfigService;

/// Evaluates the precedence chain and returns the effective limit for a given
/// limit type and context.
///
/// Precedence (highest to lowest):
///
///   - Account-level override (from `MembershipService.findAccount(accountId)`
///     — active when the matching `Account` field is positive)
///   - Participant-level config (reserved; unused in Phase 3b)
///   - Firm-level config (reserved; `Firm` currently has no risk fields)
///   - Per-instrument config (reserved)
///   - Global default (from `SystemConfigService`)
///
/// Returns `-1L` when no limit is configured at any level (check disabled).
/// Returns `0L` when the effective level explicitly configures zero
/// (check disabled for that scope).
/// Returns a positive value when a limit is active.
///
/// **Phase 3b-deferred integration:** `MembershipService` is an optional
/// dependency — when null, the resolver skips the account-level lookup and
/// falls straight through to the venue-wide default. Production wiring
/// always supplies the service; several tests construct a resolver with
/// just a `SystemConfigService` via the 1-arg constructor.
///
/// Thread safety: `SystemConfigService.get` is thread-safe
/// (`ConcurrentHashMap` overlay); `MembershipService.findAccount` is a
/// lock-free concurrent-map lookup. Called on the session thread
/// (steps 23-26 of `PreTradeValidator`).
public final class LimitResolver {

    private static final Logger LOG = LoggerFactory.getLogger(LimitResolver.class);

    private final SystemConfigService systemConfigService;
    private final @Nullable MembershipService membershipService;

    /// Back-compat constructor — no per-account override lookup.
    /// Production wiring prefers the 2-arg form below.
    ///
    /// @param systemConfigServiceArg the typed-key service
    public LimitResolver(final SystemConfigService systemConfigServiceArg) {
        this(systemConfigServiceArg, null);
    }

    /// Constructs a resolver backed by a `SystemConfigService` and optional
    /// `MembershipService` for per-account overrides.
    ///
    /// Registers change listeners for all typed `RiskKeys` so updates
    /// are logged at INFO level.
    ///
    /// @param systemConfigServiceArg the typed-key service
    /// @param membershipServiceArg   optional; when present, account-level
    ///                            overrides take precedence over venue-wide keys
    public LimitResolver(final SystemConfigService systemConfigServiceArg,
                         final @Nullable MembershipService membershipServiceArg) {
        this.systemConfigService = systemConfigServiceArg;
        this.membershipService = membershipServiceArg;
        for (final LimitType type : LimitType.values()) {
            ConfigKey<Long> key = RiskKeys.BY_LIMIT_TYPE.get(type);
            if (key == null) {
                continue;
            }
            systemConfigServiceArg.onChange(key, (k, oldV, newV, src) ->
                    LOG.info("Risk limit changed: {}  {} -> {}",
                            k.name(), oldV, newV));
        }
    }

    /// Resolves the effective limit for the given type and identity context.
    ///
    /// @param type the limit type to resolve
    /// @param accountId the account identifier (0 = no account)
    /// @param participantId unused in v1 (reserved for participant-level overrides)
    /// @param firmId the firm identifier (0 = no firm)
    /// @param instrumentId the instrument identifier
    ///
    /// @return the effective limit; -1 = not configured (skip check); 0 = explicitly disabled;
    ///         positive = apply this limit
    @SuppressWarnings("unused")
    public long resolve(final LimitType type, final int accountId, final int participantId,
                        final int firmId, final int instrumentId) {
        // Level 1: Per-account override (Phase 3b deferred).
        if (accountId > 0 && membershipService != null) {
            long accountOverride = accountOverride(type, accountId);
            if (accountOverride > 0L) {
                return accountOverride;
            }
        }

        // Levels 2–4 (participant, firm, per-instrument) not yet wired.

        // Level 5: Global default from SystemConfigService.
        ConfigKey<Long> key = RiskKeys.BY_LIMIT_TYPE.get(type);
        if (key == null) {
            return -1L;
        }
        return systemConfigService.get(key);
    }

    /// Looks up the account-level override for the given limit type.
    /// Returns the raw field value — the caller treats non-positive as
    /// "no override, fall through." Returns 0 when the account isn't
    /// present, letting the caller fall through to venue-wide keys.
    ///
    /// `MAX_FIRM_OPEN_EXPOSURE` is firm-scoped by semantics; the `Account`
    /// record does not carry a field for it, so this method returns 0 and
    /// the caller uses the venue-wide key.
    private long accountOverride(final LimitType type, final int accountId) {
        if (membershipService == null) {
            return 0L;
        }
        Account account = membershipService.findAccount(accountId).orElse(null);
        if (account == null || account.closed()) {
            return 0L;
        }
        return switch (type) {
            case MAX_ORDER_NOTIONAL     -> account.maxOrderNotional();
            case MAX_OPEN_EXPOSURE      -> account.maxOpenExposure();
            case MAX_NET_LONG_POSITION  -> account.maxNetLongPosition();
            case MAX_NET_SHORT_POSITION -> account.maxNetShortPosition();
            case MAX_GROSS_POSITION     -> account.maxGrossPosition();
            case MAX_DAILY_QTY          -> account.maxDailyQty();
            case MAX_DAILY_NOTIONAL     -> account.maxDailyNotional();
            case MAX_FIRM_OPEN_EXPOSURE -> 0L; // firm-scoped, no per-account field
        };
    }
}
