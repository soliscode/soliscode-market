/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.OrderMassCancelRequestEncoder;
import com.soliscode.market.session.fixoe.SafeOePluginProxy;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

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

    private MassCancelRequestDescriptor call(final OrderMassCancelRequestEncoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateMassCancelRequest(f.buffer(), f.offset(), f.length(), null);
    }

    @Test
    @DisplayName("parses per security scope resolves instrument id")
    void parsesPerSecurityScopeResolvesInstrumentId() {
        OrderMassCancelRequestEncoder enc = mass("CL-1", '1', "AAPL");
        MassCancelRequestDescriptor desc = call(enc);
        assertThat(desc.clOrdId()).isEqualTo("CL-1");
        assertThat(desc.type().value()).isEqualTo('1');
        assertThat(desc.symbol()).isEqualTo("AAPL");
        assertThat(desc.instrumentId()).isEqualTo(7);
    }

    @Test
    @DisplayName("parses per security scope unknown symbol yields null instrument id")
    void parsesPerSecurityScopeUnknownSymbolYieldsNullInstrumentId() {
        OrderMassCancelRequestEncoder enc = mass("CL-2", '1', "ZZZZ");
        MassCancelRequestDescriptor desc = call(enc);
        assertThat(desc.symbol()).isEqualTo("ZZZZ");
        assertThat(desc.instrumentId()).isNull();
    }

    @Test
    @DisplayName("parses cancel all scope yields null symbol and instrument id")
    void parsesCancelAllScopeYieldsNullSymbolAndInstrumentId() {
        OrderMassCancelRequestEncoder enc = mass("CL-3", '7', null);
        MassCancelRequestDescriptor desc = call(enc);
        assertThat(desc.type().value()).isEqualTo('7');
        assertThat(desc.symbol()).isNull();
        assertThat(desc.instrumentId()).isNull();
    }

    @Test
    @DisplayName("per security scope with no instrument names none, for the core to refuse")
    void perSecurityScopeWithNoInstrumentNamesNone() {
        MassCancelRequestDescriptor desc = call(mass("CL-4", '1', null));
        assertThat(desc.instrument()).isEqualTo(MassCancelInstrument.NONE);
        assertThat(desc.failed()).isFalse();
    }

    @Test
    @DisplayName("T-0487: one that cannot be decoded, or whose view fails, is given back as failed")
    void oneThatCannotBeReadIsGivenBackAsFailed() {
        OeFixFormatPlugin dialect = Mockito.mock(OeFixFormatPlugin.class);
        Mockito.when(dialect.manifest()).thenReturn(new Fix44OeStandardPlugin().manifest());
        translator.dialect(dialect); // it decodes nothing
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(mass("CL-6", '7', null));
        assertThat(translator.translateMassCancelRequest(f.buffer(), f.offset(), f.length(), "SCANNED"))
                .isEqualTo(MassCancelRequestDescriptor.failed("SCANNED", OeMassCancelRequestType.MISSING));
        assertThat(translator.translateMassCancelRequest(f.buffer(), f.offset(), f.length(), null).clOrdId())
                .isEmpty();
        for (final int length : new int[] {1024, 1025}) { // the answer must fit
            assertThat(translator.translateMassCancelRequest(f.buffer(), f.offset(), f.length(), "S".repeat(length))
                    .clOrdId()).isEqualTo("S".repeat(1024));
        }

        OeMassCancelView view = Mockito.mock(OeMassCancelView.class);
        Mockito.when(view.clOrdId()).thenReturn("CL-7");
        Mockito.when(view.massCancelRequestType()).thenReturn(OeMassCancelRequestType.of("7"));
        Mockito.when(view.side()).thenThrow(new IllegalStateException("a plugin's fault"));
        assertThat(translator.massCancel(view))
                .isEqualTo(MassCancelRequestDescriptor.failed("CL-7", OeMassCancelRequestType.of("7")));
    }

    @Test
    @DisplayName("T-0487: a view that gives no ClOrdID object has failed, and is not a request with an empty one")
    void aViewThatGivesNoClOrdIdObjectHasFailed() {
        OeMassCancelView view = Mockito.mock(OeMassCancelView.class); // its ClOrdID is null
        Mockito.when(view.massCancelRequestType()).thenReturn(OeMassCancelRequestType.of("7"));
        Mockito.when(view.side()).thenReturn(OeMassCancelSide.ABSENT);
        Mockito.when(view.symbol()).thenReturn("");
        Mockito.when(view.securityId()).thenReturn("");
        Mockito.when(view.securityIdSource()).thenReturn("");
        assertThat(translator.massCancel(view))
                .isEqualTo(MassCancelRequestDescriptor.failed("", OeMassCancelRequestType.MISSING));

        Mockito.when(view.clOrdId()).thenReturn("");
        assertThat(translator.massCancel(view).failed()).as("an empty one is read").isFalse();
    }

    @Test
    @DisplayName("T-0487: a FIX view that fails before it gives a ClOrdID has failed with the scan's, up to 1,024 "
            + "characters; one that gave its own keeps it")
    void aFixViewThatFailsHasTheScansClOrdIdUntilItGivesItsOwn() {
        OeMassCancelView view = Mockito.mock(OeMassCancelView.class);
        OeFixFormatPlugin dialect = Mockito.mock(OeFixFormatPlugin.class);
        Mockito.when(dialect.manifest()).thenReturn(new Fix44OeStandardPlugin().manifest());
        Mockito.when(dialect.decodeApplicationMessage(Mockito.anyLong(), Mockito.any(), Mockito.anyInt(),
                Mockito.anyInt(), Mockito.any())).thenAnswer(call -> {
                    call.<OeRequestSink>getArgument(4).onMassCancel(view);
                    return true;
                });
        translator.dialect(dialect);
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(mass("CL-8", '7', null));

        Mockito.when(view.clOrdId()).thenReturn(null).thenThrow(new IllegalStateException("a plugin's fault"))
                .thenReturn(null).thenReturn("OWN").thenReturn("");
        for (final String[] scannedAndExpected : new String[][] {{"SCANNED", "SCANNED"}, {"SCANNED", "SCANNED"},
            {"S".repeat(1025), "S".repeat(1024)}, {"SCANNED", "OWN"}, {"SCANNED", ""}}) {
            // its type is null, so one that gives a ClOrdID fails too
            assertThat(translator.translateMassCancelRequest(f.buffer(), f.offset(), f.length(),
                    scannedAndExpected[0])).isEqualTo(MassCancelRequestDescriptor.failed(scannedAndExpected[1],
                            OeMassCancelRequestType.MISSING));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("T-0487: an Error from a FIX view is a failed view, with the ClOrdID and type it had given, also "
            + "through the plugins' proxy, and no earlier callback's request is used")
    void anErrorFromAFixViewIsAFailedView(final boolean proxied) {
        OeMassCancelRequestType all = OeMassCancelRequestType.of("7");
        LinkageError fault = new LinkageError("a plugin's fault");
        OeMassCancelView noId = Mockito.mock(OeMassCancelView.class);
        Mockito.when(noId.clOrdId()).thenThrow(fault);
        OeMassCancelView noType = Mockito.mock(OeMassCancelView.class);
        Mockito.when(noType.clOrdId()).thenReturn("OWN");
        Mockito.when(noType.massCancelRequestType()).thenThrow(fault);
        OeMassCancelView noSide = Mockito.mock(OeMassCancelView.class);
        Mockito.when(noSide.clOrdId()).thenReturn("OWN");
        Mockito.when(noSide.massCancelRequestType()).thenReturn(all);
        Mockito.when(noSide.side()).thenThrow(fault);
        OeMassCancelView whole = Mockito.mock(OeMassCancelView.class);
        Mockito.when(whole.clOrdId()).thenReturn("WHOLE");
        Mockito.when(whole.massCancelRequestType()).thenReturn(all);
        Mockito.when(whole.side()).thenReturn(OeMassCancelSide.ABSENT);
        Mockito.when(whole.symbol()).thenReturn("");
        Mockito.when(whole.securityId()).thenReturn("");
        Mockito.when(whole.securityIdSource()).thenReturn("");

        assertThat(translated(proxied, noId)).isEqualTo(
                MassCancelRequestDescriptor.failed("SCANNED", OeMassCancelRequestType.MISSING));
        assertThat(translated(proxied, noType)).isEqualTo(
                MassCancelRequestDescriptor.failed("OWN", OeMassCancelRequestType.MISSING));
        assertThat(translated(proxied, noSide)).isEqualTo(MassCancelRequestDescriptor.failed("OWN", all));
        assertThat(translated(proxied, whole, noSide)).isEqualTo(MassCancelRequestDescriptor.failed("OWN", all));
        assertThat(translated(proxied, noSide, whole).failed()).as("the last callback's").isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("T-0487: when decoding fails after a whole view, the request has failed, with the ClOrdID and type "
            + "the view gave, and is never carried out")
    void whenDecodingFailsAfterAWholeViewItsClOrdIdAndTypeAreKept(final boolean proxied) {
        OeMassCancelView view = Mockito.mock(OeMassCancelView.class);
        Mockito.when(view.clOrdId()).thenReturn("OWN");
        Mockito.when(view.massCancelRequestType()).thenReturn(OeMassCancelRequestType.of("7"));
        Mockito.when(view.side()).thenReturn(OeMassCancelSide.ABSENT);
        Mockito.when(view.securityId()).thenReturn("");
        Mockito.when(view.securityIdSource()).thenReturn("");
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(mass("CL-10", '7', null));
        for (final boolean throwing : new boolean[] {true, false}) {
            OeFixFormatPlugin dialect = Mockito.mock(OeFixFormatPlugin.class);
            Mockito.when(dialect.manifest()).thenReturn(new Fix44OeStandardPlugin().manifest());
            Mockito.when(dialect.decodeApplicationMessage(Mockito.anyLong(), Mockito.any(), Mockito.anyInt(),
                    Mockito.anyInt(), Mockito.any())).thenAnswer(call -> {
                        call.<OeRequestSink>getArgument(4).onMassCancel(view);
                        if (throwing) {
                            throw new IllegalStateException("a plugin's fault");
                        }
                        return false;
                    }).thenReturn(false);
            translator.dialect(proxied ? new SafeOePluginProxy(dialect) : dialect);
            assertThat(translator.translateMassCancelRequest(f.buffer(), f.offset(), f.length(), "SCANNED"))
                    .isEqualTo(MassCancelRequestDescriptor.failed("OWN", OeMassCancelRequestType.of("7")));
            assertThat(translator.translateMassCancelRequest(f.buffer(), f.offset(), f.length(), "NEXT"))
                    .as("nothing is kept for the next request")
                    .isEqualTo(MassCancelRequestDescriptor.failed("NEXT", OeMassCancelRequestType.MISSING));
        }
    }

    /// Translates a request whose plugin gives these views in turn, and hides their failures but when
    /// there is only one.
    private MassCancelRequestDescriptor translated(final boolean proxied, final OeMassCancelView... views) {
        OeFixFormatPlugin dialect = Mockito.mock(OeFixFormatPlugin.class);
        Mockito.when(dialect.manifest()).thenReturn(new Fix44OeStandardPlugin().manifest());
        Mockito.when(dialect.decodeApplicationMessage(Mockito.anyLong(), Mockito.any(), Mockito.anyInt(),
                Mockito.anyInt(), Mockito.any())).thenAnswer(call -> {
                    for (final OeMassCancelView view : views) {
                        try {
                            call.<OeRequestSink>getArgument(4).onMassCancel(view);
                        } catch (final LinkageError e) {
                            if (views.length == 1) {
                                throw e;
                            }
                        }
                    }
                    return true;
                });
        translator.dialect(proxied ? new SafeOePluginProxy(dialect) : dialect);
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(mass("CL-9", '7', null));
        return translator.translateMassCancelRequest(f.buffer(), f.offset(), f.length(), "SCANNED");
    }

    @Test
    @DisplayName("unsupported scope is reported as descriptor for session layer to reject")
    void unsupportedScopeIsReportedAsDescriptorForSessionLayerToReject() {
        OrderMassCancelRequestEncoder enc = mass("CL-5", '5', "AAPL");
        MassCancelRequestDescriptor desc = call(enc);
        assertThat(desc.type().value()).isEqualTo('5');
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
}
