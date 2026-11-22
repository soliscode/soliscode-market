/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.session.TradeReportIdGenerator;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/// T-0307 (ADR 049 §6): start-up refuses a TrdSubType below -1, and takes -1 (left off) and values of 0
/// and more.
@Tag("unit")
class DropCopySettingsTest {

    private static void build(final int orderBook, final int rfq) {
        new DropCopyConfiguration().artioTradeCaptureReportBuilder(new TradeReportIdGenerator(1L),
                mock(InstrumentService.class), new DefaultListableBeanFactory().getBeanProvider(TradingSessions.class),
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
}
