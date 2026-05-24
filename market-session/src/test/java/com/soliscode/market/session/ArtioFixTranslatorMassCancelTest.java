package com.soliscode.market.session;

import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.market.api.InMemoryInstrumentService;
import com.soliscode.market.api.InMemoryMembershipService;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;

import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.MassCancelRequestType;
import quickfix.field.MsgType;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of [FIXTranslatorMassCancelTest] exercising [ArtioFixTranslator].
@Tag("unit")
class ArtioFixTranslatorMassCancelTest {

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
            final Message msg, final ArtioFixTranslator.RejectionCallback cb) {
        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(msg);
        return translator.translateMassCancelRequest(f.buffer(), f.offset(), f.length(), cb);
    }

    @Test
    void parses_perSecurityScope_resolvesInstrumentId() {
        Message msg = mass("CL-1", '1', "AAPL");
        ArtioFixTranslator.MassCancelRequestDescriptor desc = Objects.requireNonNull(
                call(msg, captureCallback()));
        assertThat(desc.clOrdId()).isEqualTo("CL-1");
        assertThat(desc.massCancelRequestType()).isEqualTo('1');
        assertThat(desc.symbol()).isEqualTo("AAPL");
        assertThat(desc.instrumentId()).isEqualTo(7);
    }

    @Test
    void parses_perSecurityScope_unknownSymbol_yieldsNullInstrumentId() {
        Message msg = mass("CL-2", '1', "ZZZZ");
        ArtioFixTranslator.MassCancelRequestDescriptor desc = Objects.requireNonNull(
                call(msg, captureCallback()));
        assertThat(desc.symbol()).isEqualTo("ZZZZ");
        assertThat(desc.instrumentId()).isNull();
    }

    @Test
    void parses_cancelAllScope_yieldsNullSymbolAndInstrumentId() {
        Message msg = mass("CL-3", '7', null);
        ArtioFixTranslator.MassCancelRequestDescriptor desc = Objects.requireNonNull(
                call(msg, captureCallback()));
        assertThat(desc.massCancelRequestType()).isEqualTo('7');
        assertThat(desc.symbol()).isNull();
        assertThat(desc.instrumentId()).isNull();
    }

    @Test
    void perSecurityScope_missingSymbol_invokesRejectCallback() {
        Message msg = mass("CL-4", '1', null);
        CaptureCallback cb = new CaptureCallback();
        ArtioFixTranslator.MassCancelRequestDescriptor desc = call(msg, cb);
        assertThat(desc).isNull();
        assertThat(cb.rejectedCancel).isTrue();
        assertThat(cb.lastReason).contains("Symbol");
    }

    @Test
    void unsupportedScope_isReportedAsDescriptor_forSessionLayerToReject() {
        Message msg = mass("CL-5", '5', "AAPL");
        ArtioFixTranslator.MassCancelRequestDescriptor desc = Objects.requireNonNull(
                call(msg, captureCallback()));
        assertThat(desc.massCancelRequestType()).isEqualTo('5');
    }

    private static Message mass(final String clOrdId, final char type, final @Nullable String symbol) {
        Message m = new Message();
        m.getHeader().setField(new MsgType("q"));
        m.setString(ClOrdID.FIELD, clOrdId);
        m.setChar(MassCancelRequestType.FIELD, type);
        if (symbol != null) {
            m.setString(Symbol.FIELD, symbol);
        }
        return m;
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
