/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class RequestDtoValidationTest {

    // ------------------------------------------------------------------
    // NewAccountRequest
    // ------------------------------------------------------------------

    @Test
    @DisplayName("account rejects non positive id")
    void accountRejectsNonPositiveId() {
        assertThatThrownBy(() -> new NewAccountRequest(0, 1, "ACC", 0, 0, 0, 0, 0, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("account id must be positive");
    }

    @Test
    @DisplayName("account rejects non positive firm id")
    void accountRejectsNonPositiveFirmId() {
        assertThatThrownBy(() -> new NewAccountRequest(1, 0, "ACC", 0, 0, 0, 0, 0, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("firmId must be positive");
    }

    @Test
    @DisplayName("account rejects blank name")
    void accountRejectsBlankName() {
        assertThatThrownBy(() -> new NewAccountRequest(1, 1, "  ", 0, 0, 0, 0, 0, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name must not be blank");
    }

    @Test
    @DisplayName("account of zeroes all overrides")
    void accountOfZeroesAllOverrides() {
        NewAccountRequest r = NewAccountRequest.of(5, 3, "ACC");
        assertThat(r.id()).isEqualTo(5);
        assertThat(r.firmId()).isEqualTo(3);
        assertThat(r.name()).isEqualTo("ACC");
        assertThat(r.maxOrderNotional()).isZero();
        assertThat(r.maxDailyNotional()).isZero();
    }

    // ------------------------------------------------------------------
    // NewSessionRequest
    // ------------------------------------------------------------------

    @Test
    @DisplayName("session rejects blank target comp id")
    void sessionRejectsBlankTargetCompId() {
        assertThatThrownBy(() -> new NewSessionRequest(
                " ", "ACCEPTOR", 1, SessionType.ORDER_ENTRY, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("targetCompId");
    }

    @Test
    @DisplayName("session rejects blank sender comp id")
    void sessionRejectsBlankSenderCompId() {
        assertThatThrownBy(() -> new NewSessionRequest(
                "CLIENT", "  ", 1, SessionType.ORDER_ENTRY, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("senderCompId");
    }

    @Test
    @DisplayName("session rejects non positive firm id")
    void sessionRejectsNonPositiveFirmId() {
        assertThatThrownBy(() -> new NewSessionRequest(
                "CLIENT", "ACCEPTOR", 0, SessionType.ORDER_ENTRY, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("firmId must be positive");
    }

    @Test
    @DisplayName("session null allowed instruments becomes empty set")
    void sessionNullAllowedInstrumentsBecomesEmptySet() {
        NewSessionRequest r = new NewSessionRequest(
                "CLIENT", "ACCEPTOR", 1, SessionType.ORDER_ENTRY, null, false);
        assertThat(r.allowedInstrumentIds()).isEmpty();
    }

    @Test
    @DisplayName("session allowed instruments is defensively copied")
    void sessionAllowedInstrumentsIsDefensivelyCopied() {
        Set<Integer> source = new HashSet<>(Set.of(1, 2, 3));
        NewSessionRequest r = new NewSessionRequest(
                "CLIENT", "ACCEPTOR", 1, SessionType.ORDER_ENTRY, source, true);
        source.add(99);
        assertThat(r.allowedInstrumentIds()).containsExactlyInAnyOrder(1, 2, 3);
        assertThat(r.cancelOnDisconnect()).isTrue();
    }

    // ------------------------------------------------------------------
    // NewFirmRequest
    // ------------------------------------------------------------------

    @Test
    @DisplayName("firm rejects non positive id")
    void firmRejectsNonPositiveId() {
        assertThatThrownBy(() -> new NewFirmRequest(0, "Firm", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("firm id must be positive");
    }

    @Test
    @DisplayName("firm rejects blank name")
    void firmRejectsBlankName() {
        assertThatThrownBy(() -> new NewFirmRequest(1, "  ", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name must not be blank");
    }

    @Test
    @DisplayName("firm valid fields succeed")
    void firmValidFieldsSucceed() {
        NewFirmRequest r = new NewFirmRequest(1, "Firm", true);
        assertThat(r.id()).isEqualTo(1);
        assertThat(r.smpEnabled()).isTrue();
    }

    // ------------------------------------------------------------------
    // NewInstrumentRequest
    // ------------------------------------------------------------------

    @Test
    @DisplayName("instrument group id or default null returns default")
    void instrumentGroupIdOrDefaultNullReturnsDefault() {
        NewInstrumentRequest r = new NewInstrumentRequest(
                1, "SYM", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER, 1L, 0L,
                false, null, 0, 0L, null);
        assertThat(r.groupIdOrDefault()).isEqualTo(InstrumentGroup.DEFAULT_GROUP_ID);
    }

    @Test
    @DisplayName("instrument group id or default non null returns value")
    void instrumentGroupIdOrDefaultNonNullReturnsValue() {
        NewInstrumentRequest r = new NewInstrumentRequest(
                1, "SYM", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER, 1L, 0L,
                false, null, 0, 0L, "G1");
        assertThat(r.groupIdOrDefault()).isEqualTo("G1");
    }
}
