package com.soliscode.market.marketdata.fixmd;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.marketdata.fixmd.MarketDataProfile.EntryTypePolicy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0216 — the requested `MDEntryType (269)` list decides what a subscription receives.
@Tag("unit")
class MdRequestedEntryTypesTest {

    private static final int BOOK = SubscriberSnapshot.CONTENT_BOOK;
    private static final int PRINTS = SubscriberSnapshot.CONTENT_TRADE_PRINTS;
    private static final int TRADE_IN_SNAPSHOT = SubscriberSnapshot.CONTENT_TRADE_IN_SNAPSHOT;

    @Test
    void bitFor_mapsThePublishedTypes_andFlagsTheRest() {
        assertThat(MdRequestedEntryTypes.bitFor((byte) '0')).isEqualTo(MdRequestedEntryTypes.BID);
        assertThat(MdRequestedEntryTypes.bitFor((byte) '1')).isEqualTo(MdRequestedEntryTypes.OFFER);
        assertThat(MdRequestedEntryTypes.bitFor((byte) '2')).isEqualTo(MdRequestedEntryTypes.TRADE);
        assertThat(MdRequestedEntryTypes.bitFor((byte) '4')).isEqualTo(MdRequestedEntryTypes.UNSUPPORTED);
    }

    @Test
    void honourRequest_acceptsOnlyListsOfPublishedTypes() {
        assertThat(MdRequestedEntryTypes.acceptable(EntryTypePolicy.HONOUR_REQUEST,
                MdRequestedEntryTypes.BID)).isTrue();
        assertThat(MdRequestedEntryTypes.acceptable(EntryTypePolicy.HONOUR_REQUEST,
                MdRequestedEntryTypes.TRADE)).isTrue();
        assertThat(MdRequestedEntryTypes.acceptable(EntryTypePolicy.HONOUR_REQUEST, 0)).isFalse();
        assertThat(MdRequestedEntryTypes.acceptable(EntryTypePolicy.HONOUR_REQUEST,
                MdRequestedEntryTypes.BOOK | MdRequestedEntryTypes.UNSUPPORTED)).isFalse();
    }

    @Test
    void ignoreRequest_acceptsAnything_andServesTheBookAndEveryPrint() {
        assertThat(MdRequestedEntryTypes.acceptable(EntryTypePolicy.IGNORE_REQUEST, 0)).isTrue();
        assertThat(MdRequestedEntryTypes.acceptable(EntryTypePolicy.IGNORE_REQUEST,
                MdRequestedEntryTypes.UNSUPPORTED)).isTrue();
        assertThat(MdRequestedEntryTypes.contentFor(EntryTypePolicy.IGNORE_REQUEST, false, MdRequestedEntryTypes.TRADE))
                .isEqualTo(SubscriberSnapshot.CONTENT_LEGACY);
    }

    @Test
    void honourRequest_bookOnly() {
        assertThat(MdRequestedEntryTypes.contentFor(EntryTypePolicy.HONOUR_REQUEST, true, MdRequestedEntryTypes.BID))
                .isEqualTo(BOOK);
        assertThat(MdRequestedEntryTypes.contentFor(EntryTypePolicy.HONOUR_REQUEST, false, MdRequestedEntryTypes.BOOK))
                .isEqualTo(BOOK);
    }

    @Test
    void honourRequest_tradesGoAsPrintsToIncremental_andInsideSnapshotsToFullRefresh() {
        final int bookAndTrade = MdRequestedEntryTypes.BOOK | MdRequestedEntryTypes.TRADE;
        assertThat(MdRequestedEntryTypes.contentFor(EntryTypePolicy.HONOUR_REQUEST, true, bookAndTrade))
                .isEqualTo(BOOK | PRINTS | TRADE_IN_SNAPSHOT);
        assertThat(MdRequestedEntryTypes.contentFor(EntryTypePolicy.HONOUR_REQUEST, false, bookAndTrade))
                .isEqualTo(BOOK | TRADE_IN_SNAPSHOT);
        assertThat(MdRequestedEntryTypes.contentFor(EntryTypePolicy.HONOUR_REQUEST, false, MdRequestedEntryTypes.TRADE))
                .isEqualTo(TRADE_IN_SNAPSHOT);
    }
}
