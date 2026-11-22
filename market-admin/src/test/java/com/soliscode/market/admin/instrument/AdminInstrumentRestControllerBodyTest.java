/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.instrument;

import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.admin.AdminApiKeyFilter;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.NewInstrumentRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InMemoryInstrumentService;

import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/// T-0428: how `POST /admin/instruments` and `PATCH /admin/instruments/{id}` read their bodies: the
/// request each field becomes, and the 400 that names the first field refused.
@Tag("unit")
class AdminInstrumentRestControllerBodyTest {

    @SuppressWarnings("NullAway")
    private InMemoryInstrumentService instrumentService;
    @SuppressWarnings("NullAway")
    private AdminInstrumentRestController controller;
    @SuppressWarnings("NullAway")
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        instrumentService = Mockito.spy(new InMemoryInstrumentService());
        controller = new AdminInstrumentRestController(instrumentService, 1_000L);
        request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getAttribute(AdminApiKeyFilter.REQUEST_ATTRIBUTE))
                .thenReturn(new Principal("test-op", Set.of("VENUE_OPERATOR"), "test"));
    }

    private static ObjectNode createBody() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("symbol", "AAPL");
        body.put("tick", "0.01");
        body.put("lotSize", 1L);
        body.put("tradingMode", "ORDER");
        body.put("reason", "listing");
        return body;
    }

    private static ObjectNode updateBody() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", "tune");
        return body;
    }

    @SuppressWarnings("unchecked")
    private static void assertRefused(final ResponseEntity<?> response, final String code, final String reason) {
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat((Map<String, Object>) response.getBody()).containsEntry("code", code)
                .containsEntry("reason", reason);
    }

    private NewInstrumentRequest created() {
        ArgumentCaptor<NewInstrumentRequest> captor = ArgumentCaptor.forClass(NewInstrumentRequest.class);
        verify(instrumentService).createInstrument(captor.capture(), any(), anyString());
        return captor.getValue();
    }

    private InstrumentUpdate updated() {
        ArgumentCaptor<InstrumentUpdate> captor = ArgumentCaptor.forClass(InstrumentUpdate.class);
        verify(instrumentService).updateInstrument(anyInt(), captor.capture(), any(), anyString());
        return captor.getValue();
    }

    private void listOne() {
        assertThat(controller.createInstrument(createBody(), request).getStatusCode().value()).isEqualTo(200);
        Mockito.clearInvocations(instrumentService);
    }

    // ------------------------------------------------------------------
    // create
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a create body's optional fields reach the request, and absent ones default")
    void aCreateBodysOptionalFieldsReachTheRequest() {
        ObjectNode body = createBody();
        body.put("lowestPrice", "1.5");
        body.put("highestPrice", "200");
        body.put("maxOrderSize", 500L);
        body.put("priceBandEnabled", true);
        body.put("priceBandReference", "LAST");
        body.put("priceBandWidthBps", 250);
        body.put("groupId", "G1");
        body.putObject("reference").put("securityIdSource", "ISIN").put("securityId", "US0378331005");

        assertThat(controller.createInstrument(body, request).getStatusCode().value()).isEqualTo(200);

        NewInstrumentRequest req = created();
        assertThat(req.id()).isEqualTo(1);
        assertThat(req.symbol()).isEqualTo("AAPL");
        assertThat(req.tradingMode()).isEqualTo(TradingMode.ORDER);
        assertThat(req.minPrice()).isEqualTo(1_500_000_000L);
        assertThat(req.maxPrice()).isEqualTo(200_000_000_000L);
        assertThat(req.maxOrderSize()).isEqualTo(500L);
        assertThat(req.minQty()).isZero();
        assertThat(req.priceBandEnabled()).isTrue();
        assertThat(req.priceBandReference()).isEqualTo("LAST");
        assertThat(req.priceBandWidthBps()).isEqualTo(250);
        assertThat(req.groupId()).isEqualTo("G1");
        assertThat(req.reference()).isNotNull();
        assertThat(java.util.Objects.requireNonNull(req.reference()).securityIdSource())
                .isEqualTo(SecurityIdSource.ISIN);
        assertThat(req.configOverrides()).isNull();
    }

    @Test
    @DisplayName("a minimal create body leaves the band off, the prices 0 and no reference")
    void aMinimalCreateBodyLeavesTheDefaults() {
        assertThat(controller.createInstrument(createBody(), request).getStatusCode().value()).isEqualTo(200);

        NewInstrumentRequest req = created();
        assertThat(req.minPrice()).isZero();
        assertThat(req.maxPrice()).isZero();
        assertThat(req.priceBandEnabled()).isFalse();
        assertThat(req.priceBandWidthBps()).isZero();
        assertThat(req.reference()).isNull();
    }

    @Test
    @DisplayName("a create body is refused for the first field missing or invalid")
    void aCreateBodyIsRefusedForTheFirstBadField() {
        ObjectNode noSymbol = createBody();
        noSymbol.remove("symbol");
        assertRefused(controller.createInstrument(noSymbol, request), "MISSING_FIELD", "id and symbol are required");

        ObjectNode noLot = createBody();
        noLot.remove("lotSize");
        assertRefused(controller.createInstrument(noLot, request), "MISSING_FIELD", "tick and lotSize are required");

        ObjectNode retired = createBody();
        retired.put("minPrice", 100L);
        retired.put("tradingMode", "NOT_A_MODE");
        assertRefused(controller.createInstrument(retired, request), "INVALID",
                "minPrice was retired by T-0290 (ADR 046): give lowestPrice as a decimal string instead, "
                        + "e.g. \"lowestPrice\": \"0.01\"");

        ObjectNode numericTick = createBody();
        numericTick.put("tick", 1);
        assertRefused(controller.createInstrument(numericTick, request), "INVALID",
                "tick must be a decimal string, e.g. \"0.01\"");

        ObjectNode badMode = createBody();
        badMode.put("tradingMode", "NOT_A_MODE");
        assertRefused(controller.createInstrument(badMode, request), "INVALID", "unknown tradingMode: NOT_A_MODE");

        ObjectNode badReference = createBody();
        badReference.put("reference", "not-an-object");
        assertRefused(controller.createInstrument(badReference, request), "INVALID", "reference must be an object");

        verify(instrumentService, never()).createInstrument(any(), any(), anyString());
    }

    // ------------------------------------------------------------------
    // update
    // ------------------------------------------------------------------

    @Test
    @DisplayName("an update's session types skip nulls, and null clears them")
    void anUpdatesSessionTypesSkipNullsAndNullClearsThem() {
        listOne();
        ObjectNode body = updateBody();
        ArrayNode modes = body.putArray("sessionTypeEligibility");
        modes.add("RFQ");
        modes.addNull();
        modes.add("ORDER");

        assertThat(controller.updateInstrument(1, body, request).getStatusCode().value()).isEqualTo(200);

        InstrumentUpdate update = updated();
        assertThat(update.sessionTypeEligibility().isSet()).isTrue();
        assertThat(update.sessionTypeEligibility().value())
                .containsExactlyInAnyOrder(TradingMode.RFQ, TradingMode.ORDER);
        assertThat(update.rfqDealers().isKeep()).isTrue();

        Mockito.clearInvocations(instrumentService);
        ObjectNode clear = updateBody();
        clear.putNull("sessionTypeEligibility");
        assertThat(controller.updateInstrument(1, clear, request).getStatusCode().value()).isEqualTo(200);
        assertThat(updated().sessionTypeEligibility().isClear()).isTrue();
    }

    @Test
    @DisplayName("an update naming an unknown session type is refused and nothing changes")
    void anUnknownSessionTypeIsRefused() {
        listOne();
        ObjectNode body = updateBody();
        body.putArray("sessionTypeEligibility").add("ORDER").add("PHONE");

        assertRefused(controller.updateInstrument(1, body, request), "INVALID", "unknown sessionType: PHONE");
        verify(instrumentService, never()).updateInstrument(anyInt(), any(), any(), anyString());
    }

    @Test
    @DisplayName("an update's RFQ dealers skip nulls, and null clears them")
    void anUpdatesRfqDealersSkipNullsAndNullClearsThem() {
        listOne();
        ObjectNode body = updateBody();
        body.putArray("rfqDealers").add("DLR1").addNull().add("DLR2");

        assertThat(controller.updateInstrument(1, body, request).getStatusCode().value()).isEqualTo(200);
        InstrumentUpdate update = updated();
        assertThat(update.rfqDealers().isSet()).isTrue();
        assertThat(update.rfqDealers().value()).containsExactlyInAnyOrder("DLR1", "DLR2");

        Mockito.clearInvocations(instrumentService);
        ObjectNode clear = updateBody();
        clear.putNull("rfqDealers");
        assertThat(controller.updateInstrument(1, clear, request).getStatusCode().value()).isEqualTo(200);
        assertThat(updated().rfqDealers().isClear()).isTrue();
    }

    @Test
    @DisplayName("an update's enum fields are refused by name, the first in the order checked")
    void anUpdatesEnumFieldsAreRefusedByName() {
        listOne();
        ObjectNode both = updateBody();
        both.put("rfqQuoteWindowType", "SOMETIMES");
        both.put("priceBasis", "PER_GRAM");
        assertRefused(controller.updateInstrument(1, both, request), "INVALID",
                "unknown priceBasis: PER_GRAM (PER_UNIT or PERCENT_OF_PAR)");

        ObjectNode windowType = updateBody();
        windowType.put("rfqQuoteWindowType", "SOMETIMES");
        assertRefused(controller.updateInstrument(1, windowType, request), "INVALID",
                "unknown rfqQuoteWindowType: SOMETIMES");

        ObjectNode presentation = updateBody();
        presentation.put("rfqQuotePresentation", "LOUD");
        assertRefused(controller.updateInstrument(1, presentation, request), "INVALID",
                "unknown rfqQuotePresentation: LOUD (LIVE or SEALED)");

        ObjectNode mode = updateBody();
        mode.put("tradingMode", "NOT_A_MODE");
        assertRefused(controller.updateInstrument(1, mode, request), "INVALID", "unknown tradingMode: NOT_A_MODE");

        ObjectNode reference = updateBody();
        reference.put("reference", 7);
        assertRefused(controller.updateInstrument(1, reference, request), "INVALID", "reference must be an object");

        verify(instrumentService, never()).updateInstrument(anyInt(), any(), any(), anyString());
    }

    @Test
    @DisplayName("an update's risk limits and price band reach the update")
    void anUpdatesRiskLimitsAndPriceBandReachTheUpdate() {
        listOne();
        ObjectNode body = updateBody();
        body.putObject("riskLimits").put("maxOrderNotional", 1_000L).put("maxOrderRate", 5);
        body.put("priceBandEnabled", false);
        body.put("priceBandWidthBps", 75);
        body.put("tradingMode", "RFQ");

        assertThat(controller.updateInstrument(1, body, request).getStatusCode().value()).isEqualTo(200);

        InstrumentUpdate update = updated();
        assertThat(update.priceBandEnabled()).isFalse();
        assertThat(update.priceBandWidthBps()).isEqualTo(75);
        assertThat(update.tradingMode()).isEqualTo(TradingMode.RFQ);
        assertThat(update.riskLimits().isSet()).isTrue();
        assertThat(java.util.Objects.requireNonNull(update.riskLimits().value()).maxOrderNotional())
                .isEqualTo(1_000L);
        assertThat(java.util.Objects.requireNonNull(update.riskLimits().value()).maxDailyNotional()).isNull();
        assertThat(java.util.Objects.requireNonNull(update.riskLimits().value()).maxOrderRate()).isEqualTo(5);
    }
}
