/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.RiskKeys;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0289: over the FIX wire, an instrument priced as a percent of par counts its notional as a
/// bond does: $1,000,000 face at 99 is $990,000, not $99,000,000. Checked against
/// `risk.max-order-notional` and `risk.max-daily-notional`.
///
/// Runs against the shared `topology-a` context. MSFT (tick 1.00) is switched to PERCENT_OF_PAR
/// for the test through the instrument service (`UPDATE_INSTRUMENT`), and the limits are set
/// through the typed config service; `@AfterEach` puts both back.
class PercentOfParNotionalSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final long DOLLAR = 10_000L;
    private static final int MSFT = 2;
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR", "RISK_ADMIN"), "test:notional");

    @Autowired
    private InstrumentService instrumentService;
    @Autowired
    private SystemConfigService config;
    @Autowired
    private DailyVolumeStore dailyVolumeStore;

    @BeforeEach
    void percentOfPar() throws Exception {
        basis(FieldOverride.set(PriceBasis.PERCENT_OF_PAR));
        config.set(RiskKeys.MAX_DAILY_QTY, 100_000_000L, ADMIN, "notional test").get(5, TimeUnit.SECONDS);
        config.set(RiskKeys.MAX_NET_LONG_POSITION, 100_000_000L, ADMIN, "notional test").get(5, TimeUnit.SECONDS);
        config.set(RiskKeys.MAX_GROSS_POSITION, 100_000_000L, ADMIN, "notional test").get(5, TimeUnit.SECONDS);
    }

    @AfterEach
    void putBack() throws Exception {
        basis(FieldOverride.clear());
        for (final ConfigKey<Long> key : List.of(RiskKeys.MAX_ORDER_NOTIONAL, RiskKeys.MAX_DAILY_NOTIONAL,
                RiskKeys.MAX_DAILY_QTY, RiskKeys.MAX_NET_LONG_POSITION, RiskKeys.MAX_GROSS_POSITION)) {
            config.reset(key, ADMIN, "notional test done").get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("one million face at 99 is 990 thousand within a one million order cap and a face above it is refused")
    void oneMillionFaceAt99Is990ThousandWithinAOneMillionOrderCapAndAFaceAboveItIsRefused() throws Exception {
        config.set(RiskKeys.MAX_ORDER_NOTIONAL, 1_000_000 * DOLLAR, ADMIN, "cap").get(5, TimeUnit.SECONDS);

        FixView accepted = order("1000000", "99");
        assertThat(accepted.getChar(FixTags.EXEC_TYPE)).as("$990,000, under the $1m cap (per unit: $99m)")
                .isEqualTo('0');

        FixView refused = order("1020000", "99");
        assertThat(refused.getString(FixTags.ORD_STATUS)).isEqualTo("8");
        assertThat(refused.getString(FixTags.TEXT)).as("$1,009,800").isEqualTo("Order notional exceeds maximum");
    }

    @Test
    @DisplayName("the days fills count at percent of par against the daily notional")
    void theDaysFillsCountAtPercentOfParAgainstTheDailyNotional() throws Exception {
        ArtioFixTestClient seller = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String sellId = uniqueId();
        seller.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("MSFT").side('2').orderType('2')
                .quantity("500000").price("99").build(), sellId);
        seller.awaitExecReport(sellId, TIMEOUT);
        FixView buy = order("500000", "99");
        assertThat(buy.getString(FixTags.ORD_STATUS)).as("the buy is accepted and fills").isNotEqualTo("8");

        // Both fills are on account 0: 2 × $495,000.
        long dayNotional = awaitDayNotional(990_000 * DOLLAR);
        assertThat(dayNotional).as("$990,000 (per unit it would be $99,000,000)").isEqualTo(990_000 * DOLLAR);

        config.set(RiskKeys.MAX_DAILY_NOTIONAL, 1_400_000 * DOLLAR, ADMIN, "daily cap").get(5, TimeUnit.SECONDS);
        FixView refused = order("500000", "99");
        assertThat(refused.getString(FixTags.TEXT)).as("$990k + $495k > $1.4m")
                .isEqualTo("Daily volume limit exceeded");
        FixView accepted = order("400000", "99");
        assertThat(accepted.getChar(FixTags.EXEC_TYPE)).as("$990k + $396k <= $1.4m").isEqualTo('0');
    }

    private void basis(final FieldOverride<PriceBasis> basis) throws Exception {
        instrumentService.updateInstrument(MSFT, new InstrumentUpdate(
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                basis, FieldOverride.keep()), ADMIN, "notional test").get(5, TimeUnit.SECONDS);
    }

    private FixView order(final String quantity, final String price) {
        String id = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id).symbol("MSFT").side('1').orderType('2')
                .quantity(quantity).price(price).build(), id);
        return artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
    }

    /// The day's notional for MSFT across accounts, once it reaches `expected` (fills are counted on
    /// the response-poller thread, after the execution reports go out).
    private long awaitDayNotional(final long expected) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        long total;
        do {
            AtomicLong sum = new AtomicLong();
            dailyVolumeStore.forEach((key, record) -> sum.addAndGet(record.dailyCumNotional()));
            total = sum.get();
            if (total >= expected) {
                return total;
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        } while (System.nanoTime() < deadline);
        return total;
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 12);
    }
}
