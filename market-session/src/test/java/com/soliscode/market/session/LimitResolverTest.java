/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Objects;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Principal;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `LimitResolver` — Feature 031 Phase 3 migration onto
/// `SystemConfigService`. The -1L "no limit" sentinel is preserved by
/// seeding the overlay directly via `applyReplayed` (which bypasses the
/// ingress validator that would reject non-positive values).
@Tag("unit")
class LimitResolverTest {

    @Test
    @DisplayName("should resolve from system config service")
    void shouldResolveFromSystemConfigService() {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        RiskConfig config = new RiskConfig(100L, 200L, 300L, 400L, 500L, 600L, 700L, 800L);
        seed(svc, config);
        LimitResolver resolver = new LimitResolver(svc);

        assertThat(resolver.resolve(LimitType.MAX_NET_LONG_POSITION, 1, 0, 0, 1))
                .isEqualTo(100L);
        assertThat(resolver.resolve(LimitType.MAX_ORDER_NOTIONAL, 1, 0, 0, 1))
                .isEqualTo(800L);
    }

    @Test
    @DisplayName("should return minus one when overlay seeded with minus one")
    void shouldReturnMinusOneWhenOverlaySeededWithMinusOne() {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        for (final LimitType type : LimitType.values()) {
            svc.applyReplayed(Objects.requireNonNull(RiskKeys.BY_LIMIT_TYPE.get(type)), -1L);
        }
        LimitResolver resolver = new LimitResolver(svc);
        assertThat(resolver.resolve(LimitType.MAX_NET_LONG_POSITION, 1, 0, 0, 1))
                .isEqualTo(-1L);
    }

    @Test
    @DisplayName("should return key default when overlay empty")
    void shouldReturnKeyDefaultWhenOverlayEmpty() {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        LimitResolver resolver = new LimitResolver(svc);
        // Overlay empty → fall through to the typed key's default
        // (positive values declared on RiskKeys).
        for (final LimitType type : LimitType.values()) {
            ConfigKey<Long> key = Objects.requireNonNull(RiskKeys.BY_LIMIT_TYPE.get(type));
            assertThat(resolver.resolve(type, 1, 0, 10, 100))
                    .isEqualTo(key.defaultValue());
        }
    }

    @Test
    @DisplayName("should return configured limit regardless of identity context")
    void shouldReturnConfiguredLimitRegardlessOfIdentityContext() {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        svc.applyReplayed(RiskKeys.MAX_ORDER_NOTIONAL, 5_000_000L);
        LimitResolver resolver = new LimitResolver(svc);

        assertThat(resolver.resolve(LimitType.MAX_ORDER_NOTIONAL, 1, 0, 10, 100))
                .isEqualTo(5_000_000L);
        assertThat(resolver.resolve(LimitType.MAX_ORDER_NOTIONAL, 2, 0, 20, 200))
                .isEqualTo(5_000_000L);
    }

    @Test
    @DisplayName("should see updated value after overlay set")
    void shouldSeeUpdatedValueAfterOverlaySet() {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        svc.applyReplayed(RiskKeys.MAX_ORDER_NOTIONAL, 1_000L);
        LimitResolver resolver = new LimitResolver(svc);

        assertThat(resolver.resolve(LimitType.MAX_ORDER_NOTIONAL, 1, 0, 0, 1))
                .isEqualTo(1_000L);

        svc.applyReplayed(RiskKeys.MAX_ORDER_NOTIONAL, 2_000L);
        assertThat(resolver.resolve(LimitType.MAX_ORDER_NOTIONAL, 1, 0, 0, 1))
                .isEqualTo(2_000L);
    }

    @Test
    @DisplayName("should return account override when account field is positive")
    void shouldReturnAccountOverrideWhenAccountFieldIsPositive() {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        svc.applyReplayed(RiskKeys.MAX_ORDER_NOTIONAL, 10_000_000L);

        InMemoryMembershipService mem = new InMemoryMembershipService();
        mem.applyFirmCreated(new Firm(1, "alpha", false, false, 0L, 0L), Principal.SYSTEM);
        mem.applyAccountCreated(new Account(
                7, 1, "BOOK-7", false,
                5_000_000L, // maxOrderNotional override
                0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);

        LimitResolver resolver = new LimitResolver(svc, mem);

        // Account override (5M) beats venue-wide key (10M).
        assertThat(resolver.resolve(LimitType.MAX_ORDER_NOTIONAL, 7, 0, 1, 100))
                .isEqualTo(5_000_000L);
    }

    @Test
    @DisplayName("should fall through to venue key when account override zero")
    void shouldFallThroughToVenueKeyWhenAccountOverrideZero() {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        svc.applyReplayed(RiskKeys.MAX_ORDER_NOTIONAL, 10_000_000L);

        InMemoryMembershipService mem = new InMemoryMembershipService();
        mem.applyFirmCreated(new Firm(1, "alpha", false, false, 0L, 0L), Principal.SYSTEM);
        mem.applyAccountCreated(new Account(
                8, 1, "BOOK-8", false,
                0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);

        LimitResolver resolver = new LimitResolver(svc, mem);

        // Account override is 0 → fall through to venue-wide.
        assertThat(resolver.resolve(LimitType.MAX_ORDER_NOTIONAL, 8, 0, 1, 100))
                .isEqualTo(10_000_000L);
    }

    @Test
    @DisplayName("should fall through to venue key when account closed")
    void shouldFallThroughToVenueKeyWhenAccountClosed() {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        svc.applyReplayed(RiskKeys.MAX_ORDER_NOTIONAL, 10_000_000L);

        InMemoryMembershipService mem = new InMemoryMembershipService();
        mem.applyFirmCreated(new Firm(1, "alpha", false, false, 0L, 0L), Principal.SYSTEM);
        mem.applyAccountCreated(new Account(
                9, 1, "BOOK-9", false,
                5_000_000L, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);
        mem.applyAccountClosed(mem.findAccount(9).orElseThrow().withClosed(1L),
                Principal.SYSTEM, "test close");

        LimitResolver resolver = new LimitResolver(svc, mem);

        // Closed accounts don't apply their overrides — fall through.
        assertThat(resolver.resolve(LimitType.MAX_ORDER_NOTIONAL, 9, 0, 1, 100))
                .isEqualTo(10_000_000L);
    }

    @Test
    @DisplayName("should fall through for firm scoped limit even with account override")
    void shouldFallThroughForFirmScopedLimitEvenWithAccountOverride() {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        svc.applyReplayed(RiskKeys.MAX_FIRM_OPEN_EXPOSURE, 50_000_000L);

        InMemoryMembershipService mem = new InMemoryMembershipService();
        mem.applyFirmCreated(new Firm(1, "alpha", false, false, 0L, 0L), Principal.SYSTEM);
        mem.applyAccountCreated(new Account(
                10, 1, "BOOK-10", false,
                // All fields set, but MAX_FIRM_OPEN_EXPOSURE is firm-scoped
                // and has no corresponding Account field.
                1, 2, 3, 4, 5, 6, 7, 0L, 0L),
                Principal.SYSTEM);

        LimitResolver resolver = new LimitResolver(svc, mem);

        // Firm-scoped limit always resolves to the venue-wide key.
        assertThat(resolver.resolve(LimitType.MAX_FIRM_OPEN_EXPOSURE, 10, 0, 1, 100))
                .isEqualTo(50_000_000L);
    }

    private static void seed(final InMemorySystemConfigService svc, final RiskConfig config) {
        for (final LimitType type : LimitType.values()) {
            svc.applyReplayed(Objects.requireNonNull(RiskKeys.BY_LIMIT_TYPE.get(type)),
                    config.limitFor(type));
        }
    }
}
