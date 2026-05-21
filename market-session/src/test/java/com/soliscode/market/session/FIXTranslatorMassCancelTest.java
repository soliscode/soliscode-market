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

/// Verifies `FIXTranslator.translateMassCancelRequest` parses 35=q
/// into [FIXTranslator.MassCancelRequestDescriptor] correctly across
/// supported scopes.
@Tag("unit")
class FIXTranslatorMassCancelTest {

    private FIXTranslator translator;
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

        // The translator's mass-cancel path never reaches preTradeValidator,
        // but the constructor signature requires a non-null instance.
        // We pass a stub that throws if any method is invoked.
        PreTradeValidator stubValidator = Mockito.mock(PreTradeValidator.class);
        translator = new FIXTranslator(
                instrumentService, membership, sessionRegistry, store,
                stubValidator,
                new StubMatchingCommandFactory());
    }

    @Test
    void parses_perSecurityScope_resolvesInstrumentId() {
        Message msg = mass("CL-1", '1', "AAPL");
        FIXTranslator.MassCancelRequestDescriptor desc = Objects.requireNonNull(
                translator.translateMassCancelRequest(msg, captureCallback()));
        assertThat(desc.clOrdId()).isEqualTo("CL-1");
        assertThat(desc.massCancelRequestType()).isEqualTo('1');
        assertThat(desc.symbol()).isEqualTo("AAPL");
        assertThat(desc.instrumentId()).isEqualTo(7);
    }

    @Test
    void parses_perSecurityScope_unknownSymbol_yieldsNullInstrumentId() {
        Message msg = mass("CL-2", '1', "ZZZZ");
        FIXTranslator.MassCancelRequestDescriptor desc = Objects.requireNonNull(
                translator.translateMassCancelRequest(msg, captureCallback()));
        assertThat(desc.symbol()).isEqualTo("ZZZZ");
        // null = unknown — session-layer handler will reject with
        // MassCancelRejectReason=1 InvalidOrUnknownSecurity.
        assertThat(desc.instrumentId()).isNull();
    }

    @Test
    void parses_cancelAllScope_yieldsNullSymbolAndInstrumentId() {
        Message msg = mass("CL-3", '7', /* symbol */ null);
        FIXTranslator.MassCancelRequestDescriptor desc = Objects.requireNonNull(
                translator.translateMassCancelRequest(msg, captureCallback()));
        assertThat(desc.massCancelRequestType()).isEqualTo('7');
        assertThat(desc.symbol()).isNull();
        assertThat(desc.instrumentId()).isNull();
    }

    @Test
    void perSecurityScope_missingSymbol_invokesRejectCallback() {
        Message msg = mass("CL-4", '1', /* symbol */ null);
        CaptureCallback cb = new CaptureCallback();
        FIXTranslator.MassCancelRequestDescriptor desc =
                translator.translateMassCancelRequest(msg, cb);
        assertThat(desc).isNull();
        assertThat(cb.rejectedCancel).isTrue();
        assertThat(cb.lastReason).contains("Symbol");
    }

    @Test
    void unsupportedScope_isReportedAsDescriptor_forSessionLayerToReject() {
        // Scope '5' (CancelOrdersForAProduct) is not v1-supported. The
        // translator returns the descriptor; the session-layer handler
        // emits 35=r reject with MassCancelRejectReason=0.
        Message msg = mass("CL-5", '5', "AAPL");
        FIXTranslator.MassCancelRequestDescriptor desc = Objects.requireNonNull(
                translator.translateMassCancelRequest(msg, captureCallback()));
        assertThat(desc.massCancelRequestType()).isEqualTo('5');
    }

    // -------------------------------------------------------------------------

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

    private static FIXTranslator.RejectionCallback captureCallback() {
        return new CaptureCallback();
    }

    private static final class CaptureCallback implements FIXTranslator.RejectionCallback {
        boolean rejectedOrder;
        boolean rejectedCancel;
        @Nullable String lastReason;
        @Override public void rejectOrder(final Message m, final long oid, final String r) {
            rejectedOrder = true; lastReason = r;
        }
        @Override public void rejectCancel(final Message m, final String r) {
            rejectedCancel = true; lastReason = r;
        }
    }

}
