/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0355 (Feature 011 Rule RF-LS, design "Lists", "Timing and limits"): the list settings and the
/// order-entry engine's buffers, read and checked at start-up.
@Tag("unit")
class RfqListConfigTest {

    private static StandardEnvironment env(final Map<String, Object> values) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", values));
        return environment;
    }

    private static List<String> listErrors(final Map<String, Object> values, final List<String> warnings) {
        List<String> errors = new ArrayList<>();
        RfqListConfig.validateLists(env(values), 120, errors, warnings);
        return errors;
    }

    private static List<String> bufferErrors(final Map<String, Object> values) {
        List<String> errors = new ArrayList<>();
        RfqListConfig.validateBuffers(env(values), errors);
        return errors;
    }

    @Test
    @DisplayName("the defaults are read when nothing is set, and pass every check")
    void theDefaultsAreReadWhenNothingIsSetAndPassEveryCheck() {
        RfqListConfig config = RfqListConfig.from(env(Map.of()));
        assertThat(config).isEqualTo(RfqListConfig.DEFAULTS);
        assertThat(config.maxLines()).isEqualTo(50);
        assertThat(config.rejectWholeList()).isFalse();
        assertThat(config.wholeListInvitation()).isFalse();
        assertThat(config.perLineListId()).isTrue();
        assertThat(config.quoteWindowSeconds()).as("unset").isZero();
        assertThat(config.selectionTimeoutSeconds()).as("unset").isEqualTo(-1);
        List<String> warnings = new ArrayList<>();
        assertThat(listErrors(Map.of(), warnings)).isEmpty();
        assertThat(warnings).isEmpty();
        assertThat(bufferErrors(Map.of())).isEmpty();
    }

    @Test
    @DisplayName("each setting is read")
    void eachSettingIsRead() {
        RfqListConfig config = RfqListConfig.from(env(Map.of(
                "market.rfq.list.max-lines", "20", "market.rfq.list.reject-mode", "whole_list",
                "market.rfq.list.invitation", "WHOLE_LIST", "market.rfq.list.per-line-list-id", "NONE",
                "market.rfq.list.quote-window-seconds", "60", "market.rfq.list.selection-timeout-seconds", "0",
                "market.artio.engine.receiver-buffer-size", "65536",
                "market.artio.engine.session-buffer-size", "32768")));
        assertThat(config).isEqualTo(new RfqListConfig(20, true, true, false, 60, 0, 65_536, 32_768));
    }

    @Test
    @DisplayName("a setting outside its values is refused, naming it")
    void aSettingOutsideItsValuesIsRefusedNamingIt() {
        List<String> warnings = new ArrayList<>();
        assertThat(listErrors(Map.of("market.rfq.list.max-lines", "0"), warnings))
                .singleElement().asString().contains("market.rfq.list.max-lines=0").contains("1 to 300");
        assertThat(listErrors(Map.of("market.rfq.list.max-lines", "301"), warnings)).isNotEmpty();
        assertThat(listErrors(Map.of("market.rfq.list.reject-mode", "SOME"), warnings))
                .singleElement().asString().contains("market.rfq.list.reject-mode").contains("INVALID_LINES");
        assertThat(listErrors(Map.of("market.rfq.list.invitation", "EACH"), warnings)).isNotEmpty();
        assertThat(listErrors(Map.of("market.rfq.list.per-line-list-id", "644"), warnings)).isNotEmpty();
        assertThat(listErrors(Map.of("market.rfq.list.quote-window-seconds", "121"), warnings))
                .as("above max-timer-seconds").singleElement().asString().contains("1 to 120");
        assertThat(listErrors(Map.of("market.rfq.list.quote-window-seconds", "0"), warnings)).isNotEmpty();
        assertThat(listErrors(Map.of("market.rfq.list.selection-timeout-seconds", "-1"), warnings)).isNotEmpty();
        assertThat(listErrors(Map.of("market.rfq.list.max-lines", "x"), warnings))
                .singleElement().asString().contains("is not an integer");
    }

    @Test
    @DisplayName("a whole-list invitation that would not fit the session buffer is refused, naming the buffer")
    void aWholeListInvitationThatWouldNotFitTheSessionBufferIsRefusedNamingTheBuffer() {
        List<String> warnings = new ArrayList<>();
        assertThat(listErrors(Map.of("market.rfq.list.invitation", "WHOLE_LIST"), warnings))
                .as("50 lines of 352 bytes in 16 KB less 2 KB")
                .singleElement().asString().contains("market.artio.engine.session-buffer-size").contains("40 lines");
        assertThat(listErrors(Map.of("market.rfq.list.invitation", "WHOLE_LIST", "market.rfq.list.max-lines", "40"),
                warnings)).as("40 lines fit").isEmpty();
        assertThat(listErrors(Map.of("market.rfq.list.invitation", "WHOLE_LIST", "market.rfq.list.max-lines", "300",
                "market.artio.engine.session-buffer-size", "131072",
                "market.artio.engine.receiver-buffer-size", "131072"), warnings)).isEmpty();
        assertThat(listErrors(Map.of("market.rfq.list.max-lines", "300"), new ArrayList<>()))
                .as("PER_LINE: only the whole-list reject, 160 bytes a line, which 300 lines do not fit in 16 KB")
                .singleElement().asString().contains("QuoteRequestReject");
    }

    @Test
    @DisplayName("a receiver buffer too small for max-lines lines is warned of")
    void aReceiverBufferTooSmallForMaxLinesLinesIsWarnedOf() {
        List<String> warnings = new ArrayList<>();
        listErrors(Map.of("market.rfq.list.max-lines", "60", "market.artio.engine.session-buffer-size", "16384"),
                warnings);
        assertThat(warnings).singleElement().asString().contains("market.artio.engine.receiver-buffer-size")
                .contains("stalls");
    }

    @Test
    @DisplayName("a list selection timeout is not warned of against the negotiation timeout")
    void aListSelectionTimeoutIsNotWarnedOfAgainstTheNegotiationTimeout() {
        // T-0357: the selection timer is suspended while a counter is outstanding, so no hazard is named.
        List<String> warnings = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        RfqListConfig.validateLists(env(Map.of("market.rfq.list.selection-timeout-seconds", "5")), 120, errors,
                warnings);
        assertThat(errors).isEmpty();
        assertThat(warnings).isEmpty();
    }

    @Test
    @DisplayName("the buffers are refused outside their range, and a receiver below the session")
    void theBuffersAreRefusedOutsideTheirRangeAndAReceiverBelowTheSession() {
        assertThat(bufferErrors(Map.of("market.artio.engine.receiver-buffer-size", "1024"))).isNotEmpty();
        assertThat(bufferErrors(Map.of("market.artio.engine.session-buffer-size", "2000000"))).isNotEmpty();
        assertThat(bufferErrors(Map.of("market.artio.engine.session-buffer-size", "65536")))
                .singleElement().asString().contains("is below market.artio.engine.session-buffer-size");
        assertThat(bufferErrors(Map.of("market.artio.engine.session-buffer-size", "65536",
                "market.artio.engine.receiver-buffer-size", "65536"))).isEmpty();
    }
}
