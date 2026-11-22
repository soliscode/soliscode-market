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
import com.soliscode.market.api.RfqDisclosure;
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

/// T-0313: `rfqAnonymizationStrategy` and `rfqAnonymizationMinDealers` on `POST` and
/// `PATCH /admin/instruments`, an unknown model and the service's check answered with 400.
@Tag("unit")
class AdminInstrumentRfqDisclosureTest {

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
        body.put("reason", "disclosure");
        return body;
    }

    private InstrumentConfigOverrides overrides() {
        return instruments.findInstrument(1).orElseThrow().configOverrides();
    }

    @SuppressWarnings("unchecked")
    private static String reason(final ResponseEntity<?> response) {
        return String.valueOf(((Map<String, Object>) response.getBody()).get("reason"));
    }

    @SuppressWarnings("unchecked")
    private static String code(final ResponseEntity<?> response) {
        return String.valueOf(((Map<String, Object>) response.getBody()).get("code"));
    }

    @Test
    void postSetsTheModelAndTheMinimum() {
        ObjectNode body = createBody();
        body.put("rfqAnonymizationStrategy", "POST_TRADE");
        body.put("rfqAnonymizationMinDealers", 3);
        assertThat(controller.createInstrument(body, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqDisclosure()).isEqualTo(RfqDisclosure.POST_TRADE);
        assertThat(overrides().rfqAnonymousMinDealers()).isEqualTo(3);
    }

    @Test
    void postWithoutThemLeavesThemToTheGroup() {
        ObjectNode body = createBody();
        body.putNull("rfqAnonymizationStrategy");
        assertThat(controller.createInstrument(body, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides()).isEqualTo(InstrumentConfigOverrides.NONE);
    }

    @Test
    void postRefusesAnUnknownModelWith400() {
        ObjectNode body = createBody();
        body.put("rfqAnonymizationStrategy", "SECRET");
        ResponseEntity<?> response = controller.createInstrument(body, request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(code(response)).isEqualTo("INVALID");
        assertThat(reason(response)).isEqualTo(
                "unknown rfqAnonymizationStrategy: SECRET (FULL_DISCLOSURE, ANONYMOUS or POST_TRADE)");
        assertThat(instruments.findInstrument(1)).isEmpty();
    }

    @Test
    void postRefusesAMinimumTheCheckRefusesWith400NamingTheInstrument() {
        ObjectNode body = createBody();
        body.put("rfqAnonymizationMinDealers", 11);
        ResponseEntity<?> response = controller.createInstrument(body, request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reason(response)).isEqualTo(
                "Instrument 1 (UST10Y): rfq anonymization min-dealers 11 is above market.rfq.max-dealers (10)");
        assertThat(instruments.findInstrument(1)).isEmpty();
    }

    @Test
    void patchKeepsClearsAndSetsEachField() {
        ObjectNode body = createBody();
        body.put("rfqAnonymizationStrategy", "FULL_DISCLOSURE");
        body.put("rfqAnonymizationMinDealers", 2);
        controller.createInstrument(body, request);

        ObjectNode set = patch();
        set.put("rfqAnonymizationMinDealers", 4);
        assertThat(controller.updateInstrument(1, set, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqDisclosure()).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
        assertThat(overrides().rfqAnonymousMinDealers()).isEqualTo(4);

        ObjectNode model = patch();
        model.put("rfqAnonymizationStrategy", "ANONYMOUS");
        assertThat(controller.updateInstrument(1, model, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqDisclosure()).isEqualTo(RfqDisclosure.ANONYMOUS);

        ObjectNode clear = patch();
        clear.putNull("rfqAnonymizationStrategy");
        clear.putNull("rfqAnonymizationMinDealers");
        assertThat(controller.updateInstrument(1, clear, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides()).isEqualTo(InstrumentConfigOverrides.NONE);
    }

    @Test
    void patchRefusesAnUnknownModelAndWhatTheCheckRefusesWith400() {
        ObjectNode body = createBody();
        body.put("rfqAnonymizationStrategy", "FULL_DISCLOSURE");
        body.put("rfqAnonymizationMinDealers", 2);
        assertThat(controller.createInstrument(body, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        ObjectNode window = patch();
        window.put("rfqQuoteWindowType", "FIRST_RESPONSE");
        assertThat(controller.updateInstrument(1, window, request).getStatusCode()).isEqualTo(HttpStatus.OK);

        ObjectNode unknown = patch();
        unknown.put("rfqAnonymizationStrategy", "anonymous");
        ResponseEntity<?> response = controller.updateInstrument(1, unknown, request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(code(response)).isEqualTo("INVALID");

        ObjectNode w4 = patch();
        w4.put("rfqAnonymizationStrategy", "ANONYMOUS");
        assertThat(reason(controller.updateInstrument(1, w4, request))).isEqualTo(
                "Instrument 1 (UST10Y): rfq anonymization min-dealers 2 for an ANONYMOUS model with a "
                        + "FIRST_RESPONSE window: Rule W-4 allows one dealer");

        ObjectNode zero = patch();
        zero.put("rfqAnonymizationMinDealers", 0);
        assertThat(reason(controller.updateInstrument(1, zero, request)))
                .isEqualTo("rfqAnonymizationMinDealers must be 1 or more: 0");
        assertThat(overrides().rfqDisclosure()).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
        assertThat(overrides().rfqAnonymousMinDealers()).isEqualTo(2);
    }
}
