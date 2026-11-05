package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqRiskCheck;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0308 (Feature 011 Rule RK): both sides of an RFQ trade meet the limits an order meets, on the
/// instrument's notional basis, with trades in flight counted; a kill switch or suspension comes
/// first, the requester's side before the dealer's.
@Tag("unit")
class RfqPreTradeRiskTest {

    private static final int INSTRUMENT = 100;
    private static final int BOND = 200;
    private static final int REQUESTER = 3;
    private static final int DEALER = 0x10000001;
    private static final int DEALER_SESSION = 50;
    private static final int REQUESTER_FIRM = 1;
    private static final int DEALER_FIRM = 2;
    private static final int REQUESTER_ACCOUNT = 7;
    private static final int DEALER_ACCOUNT = 8;
    private static final int BUY = 0;
    private static final long PRICE = 1_000_000_000L;
    private static final long QTY = 100L;

    private final InMemorySystemConfigService config = new InMemorySystemConfigService();
    private final InMemoryMembershipService membership = new InMemoryMembershipService();
    private final KillSwitchRegistry killSwitch = new KillSwitchRegistry();
    private final PositionStore positions = new PositionStore();
    private final DailyVolumeStore dailyVolume = new DailyVolumeStore();
    private final RfqTradesInFlight inFlight = new RfqTradesInFlight();

    RfqPreTradeRiskTest() {
        membership.applyFirmCreated(new Firm(REQUESTER_FIRM, "alpha", false, false, 0L, 0L), Principal.SYSTEM);
        membership.applyFirmCreated(new Firm(DEALER_FIRM, "beta", false, false, 0L, 0L), Principal.SYSTEM);
    }

    private void account(final int id, final int firm, final long maxNotional, final long maxNetLong,
                         final long maxNetShort, final long maxDailyQty) {
        membership.applyAccountCreated(new Account(id, firm, "BOOK-" + id, false, maxNotional, 0L, maxNetLong,
                maxNetShort, 0L, maxDailyQty, 0L, 0L, 0L), Principal.SYSTEM);
    }

    private void suspend(final int firmId, final String name) {
        membership.applyFirmSuspended(new Firm(firmId, name, false, true, 0L, 1L), Principal.SYSTEM, "test");
    }

    private RfqPreTradeRisk risk() {
        return risk(new LimitResolver(config, membership));
    }

    private RfqPreTradeRisk risk(final @Nullable LimitResolver limits) {
        RfqPreTradeRisk r = new RfqPreTradeRisk(killSwitch, membership, limits, positions, dailyVolume, inFlight,
                dealer -> dealer == DEALER ? DEALER_FIRM : 0,
                dealer -> dealer == DEALER ? DEALER_SESSION : RfqPreTradeRisk.NO_SESSION);
        r.setNotionalBasisLookup(new EffectiveConfigLookup() {
            @Override
            public <T> @Nullable T effectiveValue(final int instrumentId, final GroupableField<T> field) {
                return null;
            }

            @Override
            public NotionalBasis notionalBasis(final int instrumentId) {
                return instrumentId == BOND ? new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 1_000L)
                        : NotionalBasis.DEFAULT;
            }
        });
        return r;
    }

    private int check(final RfqPreTradeRisk r, final int instrumentId, final long qty) {
        return r.check(instrumentId, REQUESTER, REQUESTER_FIRM, REQUESTER_ACCOUNT, BUY, DEALER, DEALER_ACCOUNT, PRICE,
                qty);
    }

    private static long notional(final long qty) {
        return NotionalBasis.DEFAULT.notional(qty, PRICE);
    }

    @Test
    void aTradeWithinEveryLimit_passes() {
        config.applyReplayed(RiskKeys.MAX_ORDER_NOTIONAL, notional(QTY) * 2);
        RfqPreTradeRisk r = risk();

        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.PASS);
        assertThat(r.refusal()).isEmpty();
    }

    @Test
    void aTradeOverTheRequestersNotional_isTheRequestersLimit_withTheOrdersText() {
        account(REQUESTER_ACCOUNT, REQUESTER_FIRM, notional(QTY) - 1, 0L, 0L, 0L);
        RfqPreTradeRisk r = risk();

        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.REQUESTER_LIMIT);
        assertThat(r.refusal()).isEqualTo(PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
    }

    @Test
    void aTradeOverTheDealersNotional_isTheDealersLimit_withTheDealersText() {
        account(DEALER_ACCOUNT, DEALER_FIRM, notional(QTY) - 1, 0L, 0L, 0L);
        RfqPreTradeRisk r = risk();

        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.DEALER_LIMIT);
        assertThat(r.refusal()).isEqualTo(RfqRiskCheck.DEALER_LIMIT_TEXT);
    }

    @Test
    void positions_areCheckedOnTheSideEachTakes() {
        account(REQUESTER_ACCOUNT, REQUESTER_FIRM, 0L, 0L, QTY - 1, 0L);
        account(DEALER_ACCOUNT, DEALER_FIRM, 0L, QTY - 1, 0L, 0L);
        RfqPreTradeRisk r = risk();

        // The requester buys (its net-short limit is irrelevant); the dealer sells, within its net long.
        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.PASS);

        positions.onFill(DEALER_ACCOUNT, INSTRUMENT, 0, QTY);
        positions.onFill(DEALER_ACCOUNT, INSTRUMENT, 0, QTY);
        // A sell takes the dealer's net from +200 to +100: still over its net long of 99, but going down.
        assertThat(r.check(INSTRUMENT, REQUESTER, REQUESTER_FIRM, REQUESTER_ACCOUNT, 1 /* the requester sells */,
                DEALER, DEALER_ACCOUNT, PRICE, QTY)).isEqualTo(RfqRiskCheck.REQUESTER_LIMIT);
        assertThat(r.refusal()).isEqualTo(PreTradeValidator.POSITION_LIMIT_EXCEEDED);
    }

    @Test
    void theDealersPosition_overItsLimit_isTheDealersLimit() {
        account(DEALER_ACCOUNT, DEALER_FIRM, 0L, 0L, QTY - 1, 0L);
        RfqPreTradeRisk r = risk();

        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.DEALER_LIMIT);
    }

    @Test
    void dailyVolume_overTheRequestersLimit_isRefused() {
        account(REQUESTER_ACCOUNT, REQUESTER_FIRM, 0L, 0L, 0L, QTY + 10);
        dailyVolume.onFill(REQUESTER_ACCOUNT, INSTRUMENT, 20L, notional(20L));
        RfqPreTradeRisk r = risk();

        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.REQUESTER_LIMIT);
        assertThat(r.refusal()).isEqualTo(PreTradeValidator.DAILY_VOLUME_EXCEEDED);
    }

    @Test
    void aTradeInFlight_countsBeforeItIsInTheStores_andOnceAfter() {
        account(REQUESTER_ACCOUNT, REQUESTER_FIRM, 0L, QTY + QTY / 2, 0L, 0L);
        RfqPreTradeRisk r = risk();
        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.PASS);

        // Executed, not yet counted in the stores: the next is refused on it.
        r.executing(1L, INSTRUMENT, REQUESTER_ACCOUNT, BUY, DEALER_ACCOUNT, PRICE, QTY);
        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.REQUESTER_LIMIT);

        // Counted in the stores and not yet settled: counted twice, which only errs toward refusal.
        positions.onFill(REQUESTER_ACCOUNT, INSTRUMENT, BUY, QTY);
        assertThat(check(r, INSTRUMENT, QTY / 4)).isEqualTo(RfqRiskCheck.REQUESTER_LIMIT);

        // Settled: counted once, in the stores.
        r.settled(1L);
        assertThat(inFlight.size()).isZero();
        assertThat(check(r, INSTRUMENT, QTY / 4)).isEqualTo(RfqRiskCheck.PASS);
        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.REQUESTER_LIMIT);
    }

    @Test
    void aTradeSettledBetweenTheTwoReads_stillCounts_becauseTheTallyIsReadFirst() {
        account(REQUESTER_ACCOUNT, REQUESTER_FIRM, 0L, QTY + QTY / 2, 0L, 0L);
        RfqPreTradeRisk r = risk();
        r.executing(1L, INSTRUMENT, REQUESTER_ACCOUNT, BUY, DEALER_ACCOUNT, PRICE, QTY);
        // The poller counts the trade and settles it after the tally is read, before the stores are.
        r.betweenReads(() -> {
            if (inFlight.size() > 0) {
                positions.onFill(REQUESTER_ACCOUNT, INSTRUMENT, BUY, QTY);
                r.settled(1L);
            }
        });

        // Read the other way round, the trade would be in neither and this would pass.
        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.REQUESTER_LIMIT);
    }

    @Test
    void theNotional_followsTheInstrumentsBasisAndMultiplier() {
        long bondNotional = new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 1_000L).notional(QTY, PRICE);
        assertThat(bondNotional).isNotEqualTo(notional(QTY));
        account(REQUESTER_ACCOUNT, REQUESTER_FIRM, bondNotional, 0L, 0L, 0L);
        RfqPreTradeRisk r = risk();

        assertThat(check(r, BOND, QTY)).isEqualTo(RfqRiskCheck.PASS);
        membership.applyAccountUpdated(membership.findAccount(REQUESTER_ACCOUNT).orElseThrow(),
                new Account(REQUESTER_ACCOUNT, REQUESTER_FIRM, "BOOK-7", false, bondNotional - 1, 0L, 0L, 0L, 0L,
                        0L, 0L, 0L, 0L), Principal.SYSTEM);
        assertThat(check(r, BOND, QTY)).isEqualTo(RfqRiskCheck.REQUESTER_LIMIT);
    }

    @Test
    void aKillSwitchOnTheRequester_atEachLevel_blocksIt_beforeAnyLimit() {
        account(REQUESTER_ACCOUNT, REQUESTER_FIRM, 1L, 0L, 0L, 0L);
        RfqPreTradeRisk r = risk();

        killSwitch.blockSession(REQUESTER);
        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.REQUESTER_BLOCKED);
        assertThat(r.refusal()).isEqualTo("Kill switch active");
        killSwitch.unblockSession(REQUESTER);

        killSwitch.blockFirm(REQUESTER_FIRM);
        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.REQUESTER_BLOCKED);
        killSwitch.unblockFirm(REQUESTER_FIRM);

        killSwitch.blockAccount(REQUESTER_ACCOUNT);
        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.REQUESTER_BLOCKED);
    }

    @Test
    void aSuspendedRequesterFirm_isBlocked() {
        suspend(REQUESTER_FIRM, "alpha");
        RfqPreTradeRisk r = risk();

        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.REQUESTER_BLOCKED);
        assertThat(r.refusal()).isEqualTo("Firm suspended");
    }

    @Test
    void aDealerKilledOrSuspended_isTheDealerBlocked_atEachLevel() {
        RfqPreTradeRisk r = risk();

        killSwitch.blockSession(DEALER_SESSION);
        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.DEALER_BLOCKED);
        assertThat(r.refusal()).isEqualTo(RfqRiskCheck.DEALER_BLOCKED_TEXT);
        assertThat(r.dealerBlocked(DEALER, DEALER_ACCOUNT)).isTrue();
        killSwitch.unblockSession(DEALER_SESSION);

        killSwitch.blockAccount(DEALER_ACCOUNT);
        assertThat(r.dealerBlocked(DEALER, DEALER_ACCOUNT)).isTrue();
        assertThat(r.dealerBlocked(DEALER, 0)).isFalse();
        killSwitch.unblockAccount(DEALER_ACCOUNT);

        suspend(DEALER_FIRM, "beta");
        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.DEALER_BLOCKED);
    }

    @Test
    void theRequestersLimit_isToldBeforeABlockedDealer() {
        account(REQUESTER_ACCOUNT, REQUESTER_FIRM, notional(QTY) - 1, 0L, 0L, 0L);
        killSwitch.blockFirm(DEALER_FIRM);
        RfqPreTradeRisk r = risk();

        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.REQUESTER_LIMIT);
        assertThat(r.refusal()).isEqualTo(PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
    }

    @Test
    void theDealersPosition_isCheckedOnTheSideItTakes() {
        // The requester sells; the dealer buys, so its net-long limit applies.
        account(DEALER_ACCOUNT, DEALER_FIRM, 0L, QTY - 1, 0L, 0L);
        RfqPreTradeRisk r = risk();

        assertThat(r.check(INSTRUMENT, REQUESTER, REQUESTER_FIRM, REQUESTER_ACCOUNT, 1, DEALER, DEALER_ACCOUNT,
                PRICE, QTY)).isEqualTo(RfqRiskCheck.DEALER_LIMIT);
        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.PASS);
    }

    @Test
    void withoutLimits_onlyTheKillSwitchAndSuspensionApply() {
        account(REQUESTER_ACCOUNT, REQUESTER_FIRM, 1L, 0L, 0L, 0L);
        RfqPreTradeRisk r = risk(null);

        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.PASS);
        killSwitch.blockFirm(DEALER_FIRM);
        assertThat(check(r, INSTRUMENT, QTY)).isEqualTo(RfqRiskCheck.DEALER_BLOCKED);
    }
}
