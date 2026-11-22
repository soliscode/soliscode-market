/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.instrument;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.admin.AdminApiKeyFilter;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.refdata.RfqDealerBoundsCheck;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0311: `rfqDealersPerRequestMin` and `-Max` on `POST` and `PATCH /admin/instruments`, and the
/// service's check on them answered with 400.
@Tag("unit")
class AdminInstrumentRfqDealerBoundsTest {

    @SuppressWarnings("NullAway")
    private InMemoryInstrumentService instruments;
    @SuppressWarnings("NullAway")
    private AdminInstrumentRestController controller;
    @SuppressWarnings("NullAway")
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        instruments = new InMemoryInstrumentService();
        InMemoryInstrumentGroupService groups = new InMemoryInstrumentGroupService();
        InstrumentEffectiveConfigResolver.VenueDefaultsLookup venue =
                new InstrumentEffectiveConfigResolver.VenueDefaultsLookup() {
                    @Override public @Nullable String tradingScheduleJson() { return null; }
                    @Override public Duration rfqQuoteWindow() { return Duration.ofSeconds(15); }
                    @Override public Set<String> rfqDealers() { return Set.of(); }
                    @Override public @Nullable String priceBandJson() { return null; }
                    @Override public RiskLimitsConfig riskLimits() { return RiskLimitsConfig.EMPTY; }
                    @Override public Set<TradingMode> sessionTypeEligibility() {
                        return Set.of(TradingMode.values());
                    }
                    @Override public RfqWindowType rfqQuoteWindowType() { return RfqWindowType.TIMER; }
                    @Override public int rfqMinDealers() { return 1; }
                    @Override public int rfqDealersPerRequestMax() { return 8; }
                };
        instruments.setRfqDealerBoundsCheck(
                new RfqDealerBoundsCheck(instruments::allInstruments, groups.catalog(), venue, 10));
        controller = new AdminInstrumentRestController(instruments, 1000L);
        request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getAttribute(AdminApiKeyFilter.REQUEST_ATTRIBUTE))
                .thenReturn(new Principal("test-op", Set.of("VENUE_OPERATOR"), "test"));
    }

    private static ObjectNode createBody() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("symbol", "UST10Y");
        body.put("tick", "0.01");
        body.put("lotSize", 1L);
        body.put("tradingMode", "RFQ");
        body.put("reason", "listing");
        return body;
    }

    private static ObjectNode patch() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", "bounds");
        return body;
    }

    private InstrumentConfigOverrides overrides() {
        return instruments.findInstrument(1).orElseThrow().configOverrides();
    }

    @SuppressWarnings("unchecked")
    private static String reason(final ResponseEntity<?> response) {
        return String.valueOf(((Map<String, Object>) response.getBody()).get("reason"));
    }

    @Test
    void postSetsTheBounds() {
        ObjectNode body = createBody();
        body.put("rfqDealersPerRequestMin", 2);
        body.put("rfqDealersPerRequestMax", 5);
        assertThat(controller.createInstrument(body, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqDealersPerRequestMin()).isEqualTo(2);
        assertThat(overrides().rfqDealersPerRequestMax()).isEqualTo(5);
    }

    @Test
    void postWithoutTheBoundsLeavesThemToTheGroup() {
        assertThat(controller.createInstrument(createBody(), request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides()).isEqualTo(InstrumentConfigOverrides.NONE);
    }

    @Test
    void postRefusesBoundsTheCheckRefusesWith400NamingTheInstrument() {
        ObjectNode body = createBody();
        body.put("rfqDealersPerRequestMin", 9);
        ResponseEntity<?> response = controller.createInstrument(body, request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reason(response))
                .isEqualTo("Instrument 1 (UST10Y): rfq dealers-per-request min 9 is above its max 8");
        assertThat(instruments.findInstrument(1)).isEmpty();
    }

    @Test
    void patchKeepsClearsAndSetsEachBound() {
        ObjectNode body = createBody();
        body.put("rfqDealersPerRequestMin", 2);
        body.put("rfqDealersPerRequestMax", 5);
        controller.createInstrument(body, request);

        ObjectNode set = patch();
        set.put("rfqDealersPerRequestMax", 6);
        assertThat(controller.updateInstrument(1, set, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqDealersPerRequestMin()).isEqualTo(2);
        assertThat(overrides().rfqDealersPerRequestMax()).isEqualTo(6);

        ObjectNode clear = patch();
        clear.putNull("rfqDealersPerRequestMin");
        assertThat(controller.updateInstrument(1, clear, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqDealersPerRequestMin()).isNull();
        assertThat(overrides().rfqDealersPerRequestMax()).isEqualTo(6);
    }

    @Test
    void patchRefusesBoundsTheCheckRefusesWith400() {
        controller.createInstrument(createBody(), request);
        ObjectNode tooMany = patch();
        tooMany.put("rfqDealersPerRequestMax", 11);
        ResponseEntity<?> response = controller.updateInstrument(1, tooMany, request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reason(response)).isEqualTo(
                "Instrument 1 (UST10Y): rfq dealers-per-request max 11 is above market.rfq.max-dealers (10)");

        ObjectNode w4 = patch();
        w4.put("rfqQuoteWindowType", "FIRST_RESPONSE");
        w4.put("rfqDealersPerRequestMin", 2);
        assertThat(reason(controller.updateInstrument(1, w4, request)))
                .contains("with a FIRST_RESPONSE window: Rule W-4 allows one dealer");

        ObjectNode zero = patch();
        zero.put("rfqDealersPerRequestMin", 0);
        assertThat(reason(controller.updateInstrument(1, zero, request)))
                .isEqualTo("rfqDealersPerRequestMin must be 1 or more: 0");
        assertThat(overrides()).isEqualTo(InstrumentConfigOverrides.NONE);
    }
}
