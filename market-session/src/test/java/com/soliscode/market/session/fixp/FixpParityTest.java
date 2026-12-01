/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import com.soliscode.market.session.MassCancelUnknownInstrument;
import com.soliscode.market.session.OrderEntryCoreFixture;
import com.soliscode.market.session.OrderEntryCoreFixture.RecordingRejects;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 TST-2 at unit level (design §10, §5.3; T-0433): the same request through FIX's
/// decoding and through the SBE views reaches the shared order-entry core with the same outcome:
/// the same commands, field for field, the same rejects with the same reasons and texts, the same
/// mass cancel reports. Each side runs on a fixture of its own, seeded alike.
@Tag("unit")
class FixpParityTest {

    private static final Consumer<OrderEntryCoreFixture> NOTHING = f -> { };
    private static final Consumer<OrderEntryCoreFixture> RESTING = f -> {
        f.seedOrder(900L, "O1", "AAPL", 100L);
        f.seedOrder(901L, "O2", "UST10Y", 50L);
    };

    private final UnsafeBuffer frame = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);

    private record Outcome(List<String> commands, List<String> rejects, List<String> reports) {
    }

    private static Outcome fix(final Consumer<OrderEntryCoreFixture> seed, final Kind kind, final SbeRequest r) {
        OrderEntryCoreFixture f = new OrderEntryCoreFixture();
        seed.accept(f);
        RecordingRejects rejects = new RecordingRejects();
        f.fix(switch (kind) {
            case NEW -> r.fixNewOrder();
            case CANCEL -> r.fixCancel();
            case REPLACE -> r.fixReplace();
            case MASS_CANCEL -> r.fixMassCancel();
        }, rejects);
        return new Outcome(f.commands(), rejects.rejects(), f.reports());
    }

    private Outcome sbe(final Consumer<OrderEntryCoreFixture> seed, final Kind kind, final SbeRequest r) {
        OrderEntryCoreFixture f = new OrderEntryCoreFixture();
        seed.accept(f);
        RecordingRejects rejects = new RecordingRejects();
        SbeRequestViews views = new SbeRequestViews();
        switch (kind) {
            case NEW -> {
                r.sbeOrder(frame, false);
                assertThat(views.wrap(SbeRequestViews.NEW_ORDER_SINGLE, frame, 0)).isEqualTo(SbeRequestViews.Wrap.OK);
                f.core().newOrder(views.order(), f.origin(), rejects);
            }
            case CANCEL -> {
                r.sbeCancel(frame);
                assertThat(views.wrap(SbeRequestViews.ORDER_CANCEL_REQUEST, frame, 0))
                        .isEqualTo(SbeRequestViews.Wrap.OK);
                f.core().cancel(views.cancel(), f.origin(), rejects);
            }
            case REPLACE -> {
                r.sbeOrder(frame, true);
                assertThat(views.wrap(SbeRequestViews.ORDER_CANCEL_REPLACE_REQUEST, frame, 0))
                        .isEqualTo(SbeRequestViews.Wrap.OK);
                f.core().cancelReplace(views.order(), f.origin(), rejects);
            }
            case MASS_CANCEL -> {
                r.sbeMassCancel(frame);
                assertThat(views.wrap(SbeRequestViews.ORDER_MASS_CANCEL_REQUEST, frame, 0))
                        .isEqualTo(SbeRequestViews.Wrap.OK);
                f.core().massCancel(views.massCancel(), f.origin(), rejects);
            }
        }
        return new Outcome(f.commands(), rejects.rejects(), f.reports());
    }

    enum Kind { NEW, CANCEL, REPLACE, MASS_CANCEL }

    private static Arguments of(final String name, final Consumer<OrderEntryCoreFixture> seed, final Kind kind,
            final SbeRequest request) {
        return Arguments.of(name, seed, kind, request);
    }

    private static SbeRequest request(final Consumer<SbeRequest> set) {
        SbeRequest r = new SbeRequest();
        set.accept(r);
        return r;
    }

    static Stream<Arguments> requests() {
        return Stream.of(
                of("a limit order", NOTHING, Kind.NEW, new SbeRequest()),
                of("an order with its account", NOTHING, Kind.NEW, request(r -> r.account = "ACCT1")),
                of("an unknown symbol", NOTHING, Kind.NEW, new SbeRequest().symbol("ZZZZ")),
                of("a market order", NOTHING, Kind.NEW, request(r -> {
                    r.ordType = '1';
                    r.price = SbeRequest.NONE;
                })),
                of("a market order with a price", NOTHING, Kind.NEW, request(r -> r.ordType = '1')),
                of("a stop limit", NOTHING, Kind.NEW, request(r -> {
                    r.ordType = '4';
                    r.stopPx = 9_000_000_000L;
                })),
                of("a stop without its price", NOTHING, Kind.NEW, request(r -> r.ordType = '3')),
                of("an iceberg", NOTHING, Kind.NEW, request(r -> r.maxFloor = 10)),
                of("a minimum quantity", NOTHING, Kind.NEW, request(r -> r.minQty = 20)),
                of("IOC and FOK", NOTHING, Kind.NEW, request(r -> r.timeInForce = '3')),
                of("good till a date", NOTHING, Kind.NEW, request(r -> {
                    r.timeInForce = '6';
                    r.expireDate = "20991231";
                })),
                of("good till a time", NOTHING, Kind.NEW, request(r -> {
                    r.timeInForce = '6';
                    r.expireTime = "20991231-15:00:00.000";
                })),
                of("good till a date without one", NOTHING, Kind.NEW, request(r -> r.timeInForce = '6')),
                of("a pegged order", NOTHING, Kind.NEW, request(r -> {
                    r.ordType = 'P';
                    r.price = SbeRequest.NONE;
                    r.pegPriceType = 1;
                    r.pegOffset = 1;
                    r.pegLimitPrice = 11_000_000_000L;
                })),
                of("an ExecInst the venue does not enable", NOTHING, Kind.NEW, request(r -> r.execInst = "G")),
                of("two ExecInst values", NOTHING, Kind.NEW, request(r -> r.execInst = "GS")),
                of("by SecurityID", NOTHING, Kind.NEW, request(r -> {
                    r.symbol = "";
                    r.securityId = "91282CJL6";
                    r.securityIdSource = '1';
                })),
                of("a SecurityID of another instrument", NOTHING, Kind.NEW, request(r -> {
                    r.securityId = "91282CJL6";
                    r.securityIdSource = '1';
                })),
                of("an unsupported SecurityIDSource", NOTHING, Kind.NEW, request(r -> {
                    r.symbol = "";
                    r.securityId = "91282CJL6";
                    r.securityIdSource = 'Z';
                })),
                of("a sell", NOTHING, Kind.NEW, request(r -> r.side = '2')),
                of("a side the venue does not take", NOTHING, Kind.NEW, request(r -> r.side = '5')),
                of("HandlInst manual", NOTHING, Kind.NEW, request(r -> r.handlInst = '3')),
                of("no quantity", NOTHING, Kind.NEW, request(r -> r.orderQty = 0)),
                of("a duplicate ClOrdID", RESTING, Kind.NEW, new SbeRequest().clOrdId("O1")),
                of("a cancel", RESTING, Kind.CANCEL, request(r -> r.origClOrdId = "O1")),
                of("a cancel of an unknown order", RESTING, Kind.CANCEL, request(r -> r.origClOrdId = "NOPE")),
                of("a cancel naming another symbol", RESTING, Kind.CANCEL, request(r -> {
                    r.origClOrdId = "O1";
                    r.symbol = "UST10Y";
                })),
                of("a cancel by SecurityID", RESTING, Kind.CANCEL, request(r -> {
                    r.origClOrdId = "O2";
                    r.symbol = "";
                    r.securityId = "91282CJL6";
                    r.securityIdSource = '1';
                })),
                of("a replace", RESTING, Kind.REPLACE, request(r -> {
                    r.origClOrdId = "O1";
                    r.clOrdId = "O1-R";
                    r.price = 10_500_000_000L;
                })),
                of("a replace of an unknown order", RESTING, Kind.REPLACE, request(r -> r.origClOrdId = "NOPE")),
                of("a replace changing the side", RESTING, Kind.REPLACE, request(r -> {
                    r.origClOrdId = "O1";
                    r.clOrdId = "O1-R";
                    r.side = '2';
                })),
                of("a mass cancel of everything", RESTING, Kind.MASS_CANCEL, request(r -> r.symbol = "")),
                of("a mass cancel of one instrument", RESTING, Kind.MASS_CANCEL, request(r -> {
                    r.massCancelRequestType = '1';
                    r.symbol = "UST10Y";
                })),
                of("a mass cancel of one instrument naming none", RESTING, Kind.MASS_CANCEL, request(r -> {
                    r.massCancelRequestType = '1';
                    r.symbol = "";
                })),
                of("a mass cancel of everything in one instrument", RESTING, Kind.MASS_CANCEL,
                        request(r -> r.symbol = "UST10Y")),
                of("a mass cancel of an unknown instrument", RESTING, Kind.MASS_CANCEL,
                        request(r -> r.symbol = "ZZZZ")),
                of("a mass cancel of a conflicting instrument", RESTING, Kind.MASS_CANCEL, request(r -> {
                    r.symbol = "AAPL";
                    r.securityId = "91282CJL6";
                    r.securityIdSource = '1';
                })),
                of("a mass cancel of a badly named instrument", RESTING, Kind.MASS_CANCEL, request(r -> {
                    r.symbol = "";
                    r.securityId = "91282CJL6";
                })),
                of("a mass cancel of a scope the venue does not take", RESTING, Kind.MASS_CANCEL,
                        request(r -> r.massCancelRequestType = '3')));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("requests")
    @DisplayName("APP-2, APP-3: FIX and FIXP reach the core with the same outcome")
    void sameOutcome(final String name, final Consumer<OrderEntryCoreFixture> seed, final Kind kind,
            final SbeRequest request) {
        Outcome fix = fix(seed, kind, request);
        Outcome sbe = sbe(seed, kind, request);

        assertThat(sbe).as(name).isEqualTo(fix);
        // T-0487: a mass cancel is always answered, as every other request is
        assertThat(fix.commands().size() + fix.rejects().size() + fix.reports().size()).as("an outcome").isPositive();
    }

    @ParameterizedTest
    @EnumSource(MassCancelUnknownInstrument.class)
    @DisplayName("T-0487: on FIXP, ACCEPT accepts only a mass cancel that names no instrument the venue knows, and "
            + "neither setting cancels anything")
    void theUnknownInstrumentSetting(final MassCancelUnknownInstrument setting) {
        boolean accept = setting == MassCancelUnknownInstrument.ACCEPT;
        for (final char type : new char[] {'1', '7'}) {
            String rejected = "mass cancel C1 " + type + " 0 - 1 ";
            String unknown = accept ? "mass cancel C1 " + type + " " + type + " 0 - " : rejected;
            check(setting, type, "ZZZZ", "", unknown);
            check(setting, type, "", "000000000", unknown);
            check(setting, type, "ZZZZ", "000000000", unknown);
            check(setting, type, "AAPL", "000000000", rejected);
            check(setting, type, "AAPL", "91282CJL6", rejected);
            check(setting, type, "ZZZZ", "91282CJL6", rejected);
        }
    }

    private void check(final MassCancelUnknownInstrument setting, final char type, final String symbol,
            final String securityId, final String expected) {
        OrderEntryCoreFixture f = new OrderEntryCoreFixture();
        RESTING.accept(f);
        f.unknownInstrument(setting);
        request(r -> {
            r.massCancelRequestType = type;
            r.symbol = symbol;
            r.securityId = securityId;
            r.securityIdSource = securityId.isEmpty() ? (char) 0 : '1';
        }).sbeMassCancel(frame);
        SbeRequestViews views = new SbeRequestViews();
        assertThat(views.wrap(SbeRequestViews.ORDER_MASS_CANCEL_REQUEST, frame, 0)).isEqualTo(SbeRequestViews.Wrap.OK);
        RecordingRejects rejects = new RecordingRejects();
        f.core().massCancel(views.massCancel(), f.origin(), rejects);

        assertThat(f.reports()).as("%s %s %s", type, symbol, securityId).singleElement().asString()
                .startsWith(expected);
        assertThat(f.commands()).isEmpty();
        assertThat(rejects.rejects()).isEmpty();
    }

    @Test
    @DisplayName("design §5.3: a Side or TimeInForce that is not a digit reaches the validation and is rejected "
            + "(FIX's decoder misreads it)")
    void nonDigitValues() {
        assertThat(sbe(NOTHING, Kind.NEW, request(r -> r.side = 'X')).rejects())
                .containsExactly("order 11 Unsupported Side value");
        assertThat(sbe(NOTHING, Kind.NEW, request(r -> r.timeInForce = 'Q')).rejects())
                .containsExactly("order 11 Unsupported TimeInForce");
        // a Side of '0' is present: the validation refuses its value, as FIX's does
        assertThat(sbe(NOTHING, Kind.NEW, request(r -> r.side = '0')).rejects())
                .containsExactly("order 11 Unsupported Side value");
        // a control byte is not the digit it equals in value
        assertThat(sbe(NOTHING, Kind.NEW, request(r -> r.side = (char) 1)).rejects())
                .containsExactly("order 11 Unsupported Side value");
        assertThat(sbe(NOTHING, Kind.NEW, request(r -> r.ordType = (char) 2)).rejects()).hasSize(1);
        assertThat(SbeRequestViews.code((byte) 0x80)).isEqualTo(SbeRequestViews.INVALID_CODE);
    }

    @Test
    @DisplayName("a command the venue cannot queue is rejected alike, its context removed")
    void venueBusy() {
        Outcome[] outcomes = new Outcome[2];
        for (int i = 0; i < 2; i++) {
            OrderEntryCoreFixture f = new OrderEntryCoreFixture();
            f.failDispatch(true);
            RecordingRejects rejects = new RecordingRejects();
            SbeRequest r = new SbeRequest();
            if (i == 0) {
                f.fix(r.fixNewOrder(), rejects);
            } else {
                SbeRequestViews views = new SbeRequestViews();
                r.sbeOrder(frame, false);
                views.wrap(SbeRequestViews.NEW_ORDER_SINGLE, frame, 0);
                f.core().newOrder(views.order(), f.origin(), rejects);
            }
            assertThat(f.knows("C1")).isFalse();
            outcomes[i] = new Outcome(f.commands(), rejects.rejects(), f.reports());
        }
        assertThat(outcomes[1]).isEqualTo(outcomes[0]);
        assertThat(outcomes[0].rejects()).singleElement().asString().contains("Venue busy");
    }
}
