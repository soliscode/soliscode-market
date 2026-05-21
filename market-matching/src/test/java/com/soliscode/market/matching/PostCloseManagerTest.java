package com.soliscode.market.matching;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `PostCloseManager`: TRADE_AT_LAST accept/reject, NO_ENTRY reject.
/// Covers AC-MP-27, AC-MP-28.
@Tag("unit")
class PostCloseManagerTest {

    // AC-MP-28: reject in TRADE_AT_LAST when price does not match closing price
    @Test
    void should_rejectOrder_when_tradeAtLastAndPriceDoesNotMatchClosing() {
        ClosingPriceStore store = new ClosingPriceStore(10);
        store.set(1, 10000L);
        PostCloseManager manager = new PostCloseManager(PostCloseMode.TRADE_AT_LAST, store);

        MutableMatchingCommand order = new MutableMatchingCommand()
                .commandType(1).instrumentId(1).price(9900L).quantity(100L);

        assertThat(manager.validateOrder(order, 1)).isFalse();
    }

    // AC-MP-27: accept in TRADE_AT_LAST when price matches closing price
    @Test
    void should_acceptOrder_when_tradeAtLastAndPriceMatchesClosing() {
        ClosingPriceStore store = new ClosingPriceStore(10);
        store.set(1, 10000L);
        PostCloseManager manager = new PostCloseManager(PostCloseMode.TRADE_AT_LAST, store);

        MutableMatchingCommand order = new MutableMatchingCommand()
                .commandType(1).instrumentId(1).price(10000L).quantity(100L);

        assertThat(manager.validateOrder(order, 1)).isTrue();
    }

    @Test
    void should_rejectAll_when_noEntryMode() {
        ClosingPriceStore store = new ClosingPriceStore(10);
        PostCloseManager manager = new PostCloseManager(PostCloseMode.NO_ENTRY, store);

        MutableMatchingCommand order = new MutableMatchingCommand()
                .commandType(1).instrumentId(1).price(10000L).quantity(100L);

        assertThat(manager.validateOrder(order, 1)).isFalse();
    }

    @Test
    void should_rejectOrder_when_noClosingPriceRecorded() {
        ClosingPriceStore store = new ClosingPriceStore(10);
        // No closing price set for instrument 1
        PostCloseManager manager = new PostCloseManager(PostCloseMode.TRADE_AT_LAST, store);

        MutableMatchingCommand order = new MutableMatchingCommand()
                .commandType(1).instrumentId(1).price(10000L).quantity(100L);

        assertThat(manager.validateOrder(order, 1)).isFalse();
    }

    @Test
    void should_reportMode() {
        ClosingPriceStore store = new ClosingPriceStore(10);
        PostCloseManager manager = new PostCloseManager(PostCloseMode.TRADE_AT_LAST, store);
        assertThat(manager.mode()).isEqualTo(PostCloseMode.TRADE_AT_LAST);
    }

    @Test
    void should_rejectOrder_when_noEntryModeRegardlessOfPrice() {
        ClosingPriceStore store = new ClosingPriceStore(10);
        store.set(1, 10000L);
        PostCloseManager manager = new PostCloseManager(PostCloseMode.NO_ENTRY, store);

        MutableMatchingCommand order = new MutableMatchingCommand()
                .commandType(1).instrumentId(1).price(10000L).quantity(100L);

        assertThat(manager.validateOrder(order, 1)).isFalse();
    }
}
