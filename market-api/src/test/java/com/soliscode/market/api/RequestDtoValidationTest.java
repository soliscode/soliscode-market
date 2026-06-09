package com.soliscode.market.api;

import java.util.HashSet;
import java.util.Set;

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
    void account_rejectsNonPositiveId() {
        assertThatThrownBy(() -> new NewAccountRequest(0, 1, "ACC", 0, 0, 0, 0, 0, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("account id must be positive");
    }

    @Test
    void account_rejectsNonPositiveFirmId() {
        assertThatThrownBy(() -> new NewAccountRequest(1, 0, "ACC", 0, 0, 0, 0, 0, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("firmId must be positive");
    }

    @Test
    void account_rejectsBlankName() {
        assertThatThrownBy(() -> new NewAccountRequest(1, 1, "  ", 0, 0, 0, 0, 0, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name must not be blank");
    }

    @Test
    void account_of_zeroesAllOverrides() {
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
    void session_rejectsBlankTargetCompId() {
        assertThatThrownBy(() -> new NewSessionRequest(
                " ", "ACCEPTOR", 1, SessionType.ORDER_ENTRY, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("targetCompId");
    }

    @Test
    void session_rejectsBlankSenderCompId() {
        assertThatThrownBy(() -> new NewSessionRequest(
                "CLIENT", "  ", 1, SessionType.ORDER_ENTRY, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("senderCompId");
    }

    @Test
    void session_rejectsNonPositiveFirmId() {
        assertThatThrownBy(() -> new NewSessionRequest(
                "CLIENT", "ACCEPTOR", 0, SessionType.ORDER_ENTRY, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("firmId must be positive");
    }

    @Test
    void session_nullAllowedInstruments_becomesEmptySet() {
        NewSessionRequest r = new NewSessionRequest(
                "CLIENT", "ACCEPTOR", 1, SessionType.ORDER_ENTRY, null, false);
        assertThat(r.allowedInstrumentIds()).isEmpty();
    }

    @Test
    void session_allowedInstruments_isDefensivelyCopied() {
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
    void firm_rejectsNonPositiveId() {
        assertThatThrownBy(() -> new NewFirmRequest(0, "Firm", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("firm id must be positive");
    }

    @Test
    void firm_rejectsBlankName() {
        assertThatThrownBy(() -> new NewFirmRequest(1, "  ", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name must not be blank");
    }

    @Test
    void firm_validFields_succeed() {
        NewFirmRequest r = new NewFirmRequest(1, "Firm", true);
        assertThat(r.id()).isEqualTo(1);
        assertThat(r.smpEnabled()).isTrue();
    }

    // ------------------------------------------------------------------
    // NewInstrumentRequest
    // ------------------------------------------------------------------

    @Test
    void instrument_groupIdOrDefault_nullReturnsDefault() {
        NewInstrumentRequest r = new NewInstrumentRequest(
                1, "SYM", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER, 1L, 0L,
                false, null, 0, 0L, null);
        assertThat(r.groupIdOrDefault()).isEqualTo(InstrumentGroup.DEFAULT_GROUP_ID);
    }

    @Test
    void instrument_groupIdOrDefault_nonNullReturnsValue() {
        NewInstrumentRequest r = new NewInstrumentRequest(
                1, "SYM", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER, 1L, 0L,
                false, null, 0, 0L, "G1");
        assertThat(r.groupIdOrDefault()).isEqualTo("G1");
    }
}
