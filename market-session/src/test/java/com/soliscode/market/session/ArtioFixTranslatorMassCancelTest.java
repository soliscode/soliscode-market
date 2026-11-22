/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.OrderMassCancelRequestEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of `FIXTranslatorMassCancelTest` exercising [ArtioFixTranslator]
/// — Artio-native message construction (T-0131 closure, zero-QFJ).
@Tag("unit")
class ArtioFixTranslatorMassCancelTest {

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");

    private ArtioFixTranslator translator;
    private InMemoryInstrumentService instrumentService;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(7, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER, 0, 0,
                        false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        InMemoryMembershipService membership = new InMemoryMembershipService();
        SessionRegistry sessionRegistry = new SessionRegistry();
        OrderContextStore store = new OrderContextStore();

        PreTradeValidator stubValidator = Mockito.mock(PreTradeValidator.class);
        translator = new ArtioFixTranslator(
                instrumentService, membership, sessionRegistry, store,
                stubValidator,
                new ArtioStubMatchingCommandFactory());
    }

    private ArtioFixTranslator.MassCancelRequestDescriptor call(
            final OrderMassCancelRequestEncoder enc, final ArtioFixTranslator.RejectionCallback cb) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateMassCancelRequest(f.buffer(), f.offset(), f.length(), cb);
    }

    @Test
    @DisplayName("parses per security scope resolves instrument id")
    void parsesPerSecurityScopeResolvesInstrumentId() {
        OrderMassCancelRequestEncoder enc = mass("CL-1", '1', "AAPL");
        ArtioFixTranslator.MassCancelRequestDescriptor desc = Objects.requireNonNull(
                call(enc, captureCallback()));
        assertThat(desc.clOrdId()).isEqualTo("CL-1");
        assertThat(desc.massCancelRequestType()).isEqualTo('1');
        assertThat(desc.symbol()).isEqualTo("AAPL");
        assertThat(desc.instrumentId()).isEqualTo(7);
    }

    @Test
    @DisplayName("parses per security scope unknown symbol yields null instrument id")
    void parsesPerSecurityScopeUnknownSymbolYieldsNullInstrumentId() {
        OrderMassCancelRequestEncoder enc = mass("CL-2", '1', "ZZZZ");
        ArtioFixTranslator.MassCancelRequestDescriptor desc = Objects.requireNonNull(
                call(enc, captureCallback()));
        assertThat(desc.symbol()).isEqualTo("ZZZZ");
        assertThat(desc.instrumentId()).isNull();
    }

    @Test
    @DisplayName("parses cancel all scope yields null symbol and instrument id")
    void parsesCancelAllScopeYieldsNullSymbolAndInstrumentId() {
        OrderMassCancelRequestEncoder enc = mass("CL-3", '7', null);
        ArtioFixTranslator.MassCancelRequestDescriptor desc = Objects.requireNonNull(
                call(enc, captureCallback()));
        assertThat(desc.massCancelRequestType()).isEqualTo('7');
        assertThat(desc.symbol()).isNull();
        assertThat(desc.instrumentId()).isNull();
    }

    @Test
    @DisplayName("per security scope missing symbol invokes reject callback")
    void perSecurityScopeMissingSymbolInvokesRejectCallback() {
        OrderMassCancelRequestEncoder enc = mass("CL-4", '1', null);
        CaptureCallback cb = new CaptureCallback();
        ArtioFixTranslator.MassCancelRequestDescriptor desc = call(enc, cb);
        assertThat(desc).isNull();
        assertThat(cb.rejectedCancel).isTrue();
        assertThat(cb.lastReason).contains("Symbol");
    }

    @Test
    @DisplayName("unsupported scope is reported as descriptor for session layer to reject")
    void unsupportedScopeIsReportedAsDescriptorForSessionLayerToReject() {
        OrderMassCancelRequestEncoder enc = mass("CL-5", '5', "AAPL");
        ArtioFixTranslator.MassCancelRequestDescriptor desc = Objects.requireNonNull(
                call(enc, captureCallback()));
        assertThat(desc.massCancelRequestType()).isEqualTo('5');
    }

    private static OrderMassCancelRequestEncoder mass(final String clOrdId, final char type,
                                                       final @Nullable String symbol) {
        OrderMassCancelRequestEncoder enc = new OrderMassCancelRequestEncoder();
        enc.clOrdID(clOrdId);
        enc.massCancelRequestType(type);
        if (symbol != null) {
            enc.instrument().symbol(symbol);
        }
        // TransactTime is required by the strict encoder even though the
        // translator under test doesn't read it; stamp a placeholder so
        // the encode-validation pass succeeds (T-0136 pattern).
        enc.transactTime(TS.format(LocalDateTime.now(ZoneOffset.UTC))
                .getBytes(StandardCharsets.US_ASCII));
        return enc;
    }

    private static ArtioFixTranslator.RejectionCallback captureCallback() {
        return new CaptureCallback();
    }

    private static final class CaptureCallback implements ArtioFixTranslator.RejectionCallback {
        boolean rejectedOrder;
        boolean rejectedCancel;
        @Nullable String lastReason;
        @Override public void rejectOrder(final long oid, final String r) {
            rejectedOrder = true; lastReason = r;
        }
        @Override public void rejectCancel(final String r) {
            rejectedCancel = true; lastReason = r;
        }
    }
}
