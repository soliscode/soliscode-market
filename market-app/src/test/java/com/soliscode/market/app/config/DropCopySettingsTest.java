/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import com.soliscode.market.api.InstrumentService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/// T-0307 (ADR 049 §6): start-up refuses a TrdSubType below -1, and takes -1 (left off) and values of 0
/// and more.
@Tag("unit")
class DropCopySettingsTest {

    private static void build(final int orderBook, final int rfq) {
        new DropCopyConfiguration().artioTradeCaptureReportBuilder(mock(InstrumentService.class),
                new DefaultListableBeanFactory().getBeanProvider(TradingSessions.class),
                orderBook, rfq);
    }

    @Test
    @DisplayName("a trd sub type below minus 1 is refused")
    void aTrdSubTypeBelowMinus1IsRefused() {
        assertThatThrownBy(() -> build(-2, 2)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.drop-copy.trd-sub-type");
        assertThatThrownBy(() -> build(1, -5)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("minus 1 and zero and more are taken")
    void minus1AndZeroAndMoreAreTaken() {
        assertThatCode(() -> build(-1, 0)).doesNotThrowAnyException();
        assertThatCode(() -> build(1, 2)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("T-0606: the window and recovery settings are checked")
    void theWindowAndRecoverySettingsAreChecked() {
        assertThat(properties(2, "current-date", "subscription").serviceSettings().defaultSubscription()).isTrue();
        assertThat(properties(3, "none", "subscription").serviceSettings().defaultSubscription()).isFalse();
        assertThatThrownBy(() -> properties(1, "current-date", "subscription").serviceSettings())
                .hasMessageContaining("replay-days");
        assertThatThrownBy(() -> properties(2, "always", "subscription").serviceSettings())
                .hasMessageContaining("default-subscription");
        assertThatThrownBy(() -> properties(2, "current-date", "sequence").serviceSettings())
                .hasMessageContaining("T-0611");
    }

    @Test
    @DisplayName("T-0606: the drop-copy role's partition serves at least one firm, never firm 0")
    void thePartitionsFirms() {
        assertThat(DropCopyRoleConfiguration.firms(withFirms(List.of(5, 6)))).containsExactlyInAnyOrder(5, 6);
        assertThatThrownBy(() -> DropCopyRoleConfiguration.firms(withFirms(null))).hasMessageContaining("firms");
        assertThatThrownBy(() -> DropCopyRoleConfiguration.firms(withFirms(List.of())))
                .hasMessageContaining("firms");
        assertThatThrownBy(() -> DropCopyRoleConfiguration.firms(withFirms(List.of(5, 0))))
                .hasMessageContaining("firm 0");
    }

    private static DropCopyProperties properties(final int days, final String subscription, final String recovery) {
        return new DropCopyProperties(true, 0, days, Duration.ofSeconds(1), Duration.ofMinutes(1),
                subscription, recovery, 0, null);
    }

    private static DropCopyProperties withFirms(final @Nullable List<Integer> firms) {
        return new DropCopyProperties(true, 0, 2, Duration.ofSeconds(1), Duration.ofMinutes(1),
                "current-date", "subscription", 1, firms);
    }
}
