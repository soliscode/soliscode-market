/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.RejectCause;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OePriceType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0482 (Feature 040 §6.4): the conversion of an order's prices by its `PriceType (423)`, at the
/// edges the translator's tests do not reach: the stop alone, a premium on both prices, the peg
/// checks of a replace.
@Tag("unit")
class OrderPriceTypesTest {

    private final OrderPriceTypes types = new OrderPriceTypes();

    @Test
    @DisplayName("a premium applies to the limit and the stop alike")
    void aPremiumAppliesToBothPrices() {
        OeNewOrderView a = order(OePriceType.PREMIUM, "5", PriceScale.parse("0.5"), PriceScale.parse("0.25"));
        assertThat(types.convert(a, PriceBasis.PERCENT_OF_PAR, "UST", false)).isFalse();
        assertThat(types.price()).isEqualTo(PriceScale.parse("100.5"));
        assertThat(types.stopPx()).isEqualTo(PriceScale.parse("100.25"));
    }

    @Test
    @DisplayName("a stop that a discount leaves without a price is refused, with no limit price")
    void aStopLeftWithoutAPriceIsRefused() {
        OeNewOrderView a = order(OePriceType.DISCOUNT, "4", -1L, PriceScale.parse("100"));
        assertThat(types.convert(a, PriceBasis.PERCENT_OF_PAR, "UST", false)).isTrue();
        assertThat(types.refusal()).isEqualTo("Discount 100 gives a price of 0");
        assertThat(types.cause()).isEqualTo(RejectCause.VALIDATION_FAILED);
        OeNewOrderView negative = order(OePriceType.PREMIUM, "5", PriceScale.parse("1"), -PriceScale.UNIT);
        assertThat(types.convert(negative, PriceBasis.PERCENT_OF_PAR, "UST", false)).isTrue();
        assertThat(types.refusal()).startsWith("PriceType (423) 5 needs a premium of 0 or more");
    }

    @Test
    @DisplayName("an order pegged now, or one that names a PegPriceType, takes no discount")
    void aPeggedOrderTakesNoDiscount() {
        OeNewOrderView a = order(OePriceType.DISCOUNT, "4", PriceScale.parse("0.5"), -1L);
        assertThat(types.convert(a, PriceBasis.PERCENT_OF_PAR, "UST", true)).isTrue();
        assertThat(types.refusal()).isEqualTo("PriceType (423) 4 is not supported on a pegged order");
        assertThat(types.cause()).isEqualTo(RejectCause.UNSUPPORTED_PRICE_TYPE);
        when(a.hasPegPriceType()).thenReturn(true);
        assertThat(types.convert(a, PriceBasis.PERCENT_OF_PAR, "UST", false)).isTrue();
        OeNewOrderView percentage = order(OePriceType.PERCENTAGE, "1", PriceScale.parse("99.5"), -1L);
        assertThat(types.convert(percentage, PriceBasis.PERCENT_OF_PAR, "UST", true)).as("as sent").isFalse();
        assertThat(types.price()).isEqualTo(PriceScale.parse("99.5"));
    }

    @Test
    @DisplayName("a value that is not one or two digits is refused without being named")
    void anUnreadableValueIsNotNamed() {
        for (final String raw : new String[] {"", "123", "a", "1a"}) {
            assertThat(types.convert(order(OePriceType.UNKNOWN, raw, 1L, -1L), PriceBasis.PER_UNIT, "AAPL", false))
                    .isTrue();
            assertThat(types.refusal()).as(raw).isEqualTo("Invalid PriceType (423)");
        }
        assertThat(types.convert(order(OePriceType.UNKNOWN, "07", 1L, -1L), PriceBasis.PER_UNIT, "AAPL", false))
                .isTrue();
        assertThat(types.refusal()).isEqualTo("Unsupported PriceType (423) value 07");
    }

    @Test
    @DisplayName("without the field the prices pass as sent and nothing is refused")
    void withoutTheFieldThePricesPassAsSent() {
        OeNewOrderView a = mock(OeNewOrderView.class);
        when(a.hasPrice()).thenReturn(true);
        when(a.price()).thenReturn(7L);
        assertThat(types.convert(a, PriceBasis.PERCENT_OF_PAR, "UST", true)).isFalse();
        assertThat(types.price()).isEqualTo(7L);
        assertThat(types.stopPx()).isZero();
    }

    /// An order with a type, a limit price and a stop price; a negative price of -1 is absent.
    private static OeNewOrderView order(final OePriceType type, final String raw, final long price, final long stop) {
        OeNewOrderView a = mock(OeNewOrderView.class);
        when(a.hasPriceType()).thenReturn(true);
        when(a.priceType()).thenReturn(type);
        when(a.rawPriceType()).thenReturn(raw);
        when(a.orderType()).thenReturn(OeOrdType.LIMIT);
        when(a.hasPrice()).thenReturn(price != -1L);
        when(a.price()).thenReturn(price != -1L ? price : 0L);
        when(a.hasStopPx()).thenReturn(stop != -1L);
        when(a.stopPx()).thenReturn(stop != -1L ? stop : 0L);
        return a;
    }
}
