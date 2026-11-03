package com.soliscode.market.rfq;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.RfqSessionState;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0311 (RQ-11, Feature 011 design "Dealer selection"): which dealers an RFQ invites, and the
/// refusals for want of them: named firms, ask-all, the requester's own firm, relationships, the
/// bounds, the firm-by-firm fill of the capacity, sessions with no firm, and Rule W-4.
@Tag("unit")
class RfqDealerSelectionTest {

    private static final long RFQ_ID = 10L;
    private static final int REQUESTER = 1;
    private static final int REQUESTER_FIRM = 1;
    private static final int INSTRUMENT = 42;

    // Dealer ids, by firm: firm 2 has two sessions, firm 3 and 4 one each; 50 and 51 have no firm.
    private static final int D2A = 20;
    private static final int D2B = 21;
    private static final int D3 = 30;
    private static final int D4 = 40;
    private static final int OWN = 11;
    private static final int LONE_1 = 50;
    private static final int LONE_2 = 51;

    private RfqEngineTestSupport.CapturingRfqEventPublisher publisher;
    private QuoteWindowManager windowManager;
    private TestPolicy policy;
    private Set<Integer> offline;

    @BeforeEach
    void setUp() {
        publisher = new RfqEngineTestSupport.CapturingRfqEventPublisher();
        QuoteWindowStrategy neverClose = mock(QuoteWindowStrategy.class);
        when(neverClose.onRfqOpened(anyLong(), anyInt(), anyLong())).thenReturn(Long.MAX_VALUE);
        windowManager = new QuoteWindowManager(neverClose, mock(RfqTimerCommandPublisher.class), 300);
        policy = new TestPolicy();
        policy.firms.put(D2A, 2);
        policy.firms.put(D2B, 2);
        policy.firms.put(D3, 3);
        policy.firms.put(D4, 4);
        policy.firms.put(OWN, REQUESTER_FIRM);
        policy.dealerFirms.addAll(List.of(1, 2, 3, 4));
        offline = new HashSet<>();
    }

    private RfqProcessor open(final int capacity, final int[] list, final int... named) {
        RfqProcessor processor = new RfqProcessor(capacity, new QuoteTypeEnforcer(false, 1));
        RfqEngineTestSupport.TestRfqCommand request =
            RfqEngineTestSupport.TestRfqCommand.quoteRequest(RFQ_ID, REQUESTER, INSTRUMENT, 0, 1_000L);
        request.firmId = REQUESTER_FIRM;
        request.namedDealers = named;
        DealerRouter router = new DealerRouter(Map.of(), list);
        processor.open(request, router, d -> !offline.contains(d), new int[0], policy, windowManager, publisher);
        return processor;
    }

    private RfqProcessor open(final int[] list, final int... named) {
        return open(8, list, named);
    }

    private List<Integer> invited() {
        return publisher.eventsByMethod("Invitation").stream()
            .map(RfqEngineTestSupport.CapturedEvent::targetSessionId).toList();
    }

    private void assertRefused(final RfqProcessor processor, final int reason, final String text) {
        assertThat(processor.state()).isEqualTo(RfqSessionState.CANCELLED);
        assertThat(invited()).isEmpty();
        assertThat(publisher.eventsByMethod("RequestRejected")).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(reason);
            assertThat(e.text()).isEqualTo(text);
        });
    }

    @Test
    void aRequestNamingFirms_invitesTheirSessionsOnly_everySessionOfAFirm() {
        open(new int[] {D2A, D2B, D3, D4}, 2, 4);

        assertThat(invited()).containsExactlyInAnyOrder(D2A, D2B, D4);
    }

    @Test
    void askingAll_invitesEveryListedDealer_butTheRequestersOwnFirm() {
        open(new int[] {OWN, D2A, D2B, D3, D4});

        assertThat(invited()).containsExactlyInAnyOrder(D2A, D2B, D3, D4);
    }

    @Test
    void namingMoreFirmsThanTheMaximum_isRefused8() {
        policy.max = 2;

        RfqProcessor processor = open(new int[] {D2A, D3, D4}, 2, 3, 4);

        assertRefused(processor, 8, "More dealers named (3) than this instrument's maximum (2)");
    }

    @Test
    void theMaximum_doesNotLimitAskingAll() {
        policy.max = 1;

        open(new int[] {D2A, D3, D4});

        assertThat(invited()).containsExactlyInAnyOrder(D2A, D3, D4);
    }

    @Test
    void namingTheRequestersOwnFirm_isRefused6() {
        assertRefused(open(new int[] {OWN, D3}, REQUESTER_FIRM), 6, "Dealer firm 1 may not be asked");
    }

    @Test
    void namingAFirmThatIsNoDealer_isRefused6() {
        assertRefused(open(new int[] {D3}, 9), 6, "Dealer firm 9 may not be asked");
    }

    @Test
    void namingAFirmWithNoDealerOnTheInstrumentsList_isRefused6() {
        assertRefused(open(new int[] {D2A, D3}, 4), 6, "Dealer firm 4 may not be asked");
    }

    @Test
    void namingAFirmOutsideTheRequestersRelationships_isRefused6_withTheSameText() {
        policy.relationships.put(REQUESTER_FIRM, Set.of(2));

        assertRefused(open(new int[] {D2A, D3}, 2, 3), 6, "Dealer firm 3 may not be asked");
    }

    @Test
    void askingAll_underRelationships_invitesOnlyTheRelatedFirms_andNoSessionWithoutAFirm() {
        policy.relationships.put(REQUESTER_FIRM, Set.of(2, 4));

        open(new int[] {D2A, D2B, D3, D4, LONE_1});

        assertThat(invited()).containsExactlyInAnyOrder(D2A, D2B, D4);
    }

    @Test
    void belowTheMinimum_byNamingTooFew_isRefused8() {
        policy.min = 3;

        assertRefused(open(new int[] {D2A, D2B, D3, D4}, 2, 3), 8,
            "Fewer dealers than this instrument's minimum (3): 2 can be asked");
    }

    @Test
    void belowTheMinimum_becauseNamedFirmsAreLoggedOff_isRefused8_aFirmOfTwoSessionsCountingOnce() {
        policy.min = 3;
        offline.add(D4);

        assertRefused(open(new int[] {D2A, D2B, D3, D4}, 2, 3, 4), 8,
            "Fewer dealers than this instrument's minimum (3): 2 can be asked");
    }

    @Test
    void aNamedFirmLoggedOff_isLeftOut_whenTheOthersMeetTheMinimum() {
        offline.add(D4);

        open(new int[] {D2A, D3, D4}, 2, 3, 4);

        assertThat(invited()).containsExactlyInAnyOrder(D2A, D3);
    }

    @Test
    void theCapacity_isFilledFirmByFirm_soEveryNamedFirmIsInvited() {
        policy.min = 2;
        int[] list = {60, 61, 62, 63, D3};
        for (int d = 60; d <= 63; d++) {
            policy.firms.put(d, 6);
        }
        policy.dealerFirms.add(6);

        open(4, list, 6, 3);

        assertThat(invited()).hasSize(4).contains(D3);
    }

    @Test
    void sessionsWithNoFirm_eachCountAsADealerOfTheirOwn() {
        policy.min = 2;

        open(new int[] {LONE_1, LONE_2});

        assertThat(invited()).containsExactlyInAnyOrder(LONE_1, LONE_2);
    }

    @Test
    void underFirstResponse_oneFirmOfTwoSessions_isTaken() {
        policy.singleDealer = true;

        open(new int[] {D2A, D2B});

        assertThat(invited()).containsExactlyInAnyOrder(D2A, D2B);
    }

    @Test
    void underFirstResponse_twoFirms_areRefused99() {
        policy.singleDealer = true;

        assertRefused(open(new int[] {D2A, D3}), 99, "FIRST_RESPONSE window type requires a single-dealer RFQ");
    }

    @Test
    void noDealerList_underReject_isRefused_evenWhenTheRequestNamesDealers() {
        RfqProcessor processor = new RfqProcessor(8, new QuoteTypeEnforcer(false, 1));
        RfqEngineTestSupport.TestRfqCommand request =
            RfqEngineTestSupport.TestRfqCommand.quoteRequest(RFQ_ID, REQUESTER, INSTRUMENT, 0, 1_000L);
        request.namedDealers = new int[] {2};
        processor.open(request, new DealerRouter(i -> DealerRouter.NO_DEALER_LIST), d -> true, new int[0], policy,
            windowManager, publisher);

        assertRefused(processor, 8, "No dealer list for this instrument");
    }

    @Test
    void underEveryDealer_aNamedFirmLoggedOn_isInvited() {
        RfqProcessor processor = new RfqProcessor(8, new QuoteTypeEnforcer(false, 1));
        RfqEngineTestSupport.TestRfqCommand request =
            RfqEngineTestSupport.TestRfqCommand.quoteRequest(RFQ_ID, REQUESTER, INSTRUMENT, 0, 1_000L);
        request.firmId = REQUESTER_FIRM;
        request.namedDealers = new int[] {3};
        processor.open(request, new DealerRouter(i -> DealerRouter.EVERY_DEALER), d -> true,
            new int[] {D2A, D3, D4}, policy, windowManager, publisher);

        assertThat(invited()).containsExactly(D3);
    }

    /// A policy set by each test.
    private static final class TestPolicy implements DealerPolicy {
        private final Map<Integer, Integer> firms = new HashMap<>();
        private final Set<Integer> dealerFirms = new HashSet<>();
        private final Map<Integer, Set<Integer>> relationships = new HashMap<>();
        private int min = 1;
        private int max = 64;
        private boolean singleDealer;

        @Override
        public int firmOf(final int dealerId) {
            return firms.getOrDefault(dealerId, NO_FIRM);
        }

        @Override
        public boolean isDealerFirm(final int firmId) {
            return dealerFirms.contains(firmId);
        }

        @Override
        public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) {
            Set<Integer> allowed = relationships.get(requesterFirmId);
            return allowed == null || allowed.contains(dealerFirmId);
        }

        @Override
        public int minDealers(final int instrumentId) {
            return min;
        }

        @Override
        public int maxDealers(final int instrumentId) {
            return max;
        }

        @Override
        public boolean singleDealerWindow(final int instrumentId) {
            return singleDealer;
        }
    }
}
