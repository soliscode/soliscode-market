package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;
import com.soliscode.market.test.time.VenueTestClock;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0230 — a good-till-date order expires when the venue clock reaches its expiry, and the
/// participant is told `Expired`. The tests move the venue clock ([VenueTestClock]); none waits
/// in real time. The venue's zone is UTC and its test clock starts on 2026-01-05.
///
/// Before T-0230 a good-till-date order never expired: the expiry monitor was not running, no
/// order was registered with it, and the expiry time was not taken from the order.
class GtdExpirySystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String TODAY = "20260105";

    @Autowired
    private ConfigurableApplicationContext venue;

    @Autowired
    private GtdExpiryMonitor monitor;

    @AfterEach
    void putTheClockBack() {
        VenueTestClock.reset(venue);
    }

    @Test
    void anOrderWithAnExpireDate_expiresAtTheEndOfThatDay() {
        String id = id();
        artioOrderEntryClient.send(gtd(id, '1', "10", "80").expireDate(TODAY).build(), id);
        assertThat(artioOrderEntryClient.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        // Half a second before midnight on the expire date.
        VenueTestClock.setTime(Instant.parse("2026-01-05T23:59:59.500Z"), venue);

        FixView expired = artioOrderEntryClient.awaitExecReportWithType(id, 'C', TIMEOUT);
        assertThat(expired.getChar(FixTags.ORD_STATUS)).as("OrdStatus").isEqualTo('C');
        assertThat(new BigDecimal(expired.getString(FixTags.LEAVES_QTY))).isEqualByComparingTo("0");
        assertThat(new BigDecimal(expired.getString(FixTags.CUM_QTY))).isEqualByComparingTo("0");
    }

    @Test
    void anOrderWithAnExpireTime_expiresAtThatTime_keepingWhatItFilled() {
        ArtioFixTestClient seller = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String id = id();
        artioOrderEntryClient.send(gtd(id, '1', "100", "81").expireTime("20260105-18:00:00").build(), id);
        artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        String sellId = id();
        seller.send(ArtioNewOrderSingleBuilder.create().clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("40").price("81").build(), sellId);
        artioOrderEntryClient.awaitExecReportWithType(id, 'F', TIMEOUT);

        VenueTestClock.setTime(Instant.parse("2026-01-05T17:59:59.500Z"), venue);

        FixView expired = artioOrderEntryClient.awaitExecReportWithType(id, 'C', TIMEOUT);
        assertThat(expired.getChar(FixTags.ORD_STATUS)).isEqualTo('C');
        assertThat(new BigDecimal(expired.getString(FixTags.LEAVES_QTY))).isEqualByComparingTo("0");
        assertThat(new BigDecimal(expired.getString(FixTags.CUM_QTY))).as("the earlier fill stands")
                .isEqualByComparingTo("40");
    }

    @Test
    void anOrderWhoseExpiryIsNotInTheFuture_orThatNamesNone_isRejected() {
        String past = id();
        artioOrderEntryClient.send(gtd(past, '1', "10", "80").expireDate("20260104").build(), past);
        FixView rejected = artioOrderEntryClient.awaitExecReport(past, TIMEOUT);
        assertThat(rejected.getChar(FixTags.EXEC_TYPE)).isEqualTo('8');
        assertThat(rejected.getString(FixTags.TEXT)).contains("GTD expiry is in the past");

        String none = id();
        artioOrderEntryClient.send(gtd(none, '1', "10", "80").build(), none);
        assertThat(artioOrderEntryClient.awaitExecReport(none, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .as("a good-till-date order must say when it expires").isEqualTo('8');
    }

    @Test
    void anOrderCancelledBeforeItsExpiry_isNotExpiredLater() {
        String id = id();
        artioOrderEntryClient.send(gtd(id, '1', "10", "80").expireDate(TODAY).build(), id);
        artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        awaitRegistered(1);
        String cancelId = id();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(id).symbol("AAPL").side('1').build(), cancelId);
        assertThat(artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('4');

        awaitRegistered(0);
        VenueTestClock.setTime(Instant.parse("2026-01-06T00:00:01Z"), venue);
        LockSupport.parkNanos(Duration.ofMillis(600).toNanos());

        assertThat(artioOrderEntryClient.capturedMessages())
                .as("no expiry report for an order that was already cancelled")
                .noneMatch(m -> m.isSetField(FixTags.EXEC_TYPE) && m.getChar(FixTags.EXEC_TYPE) == 'C');
    }

    private void awaitRegistered(final int count) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (monitor.pendingCount() != count) {
            assertThat(System.nanoTime()).as("orders registered for expiry: %d", monitor.pendingCount())
                    .isLessThan(deadline);
            LockSupport.parkNanos(5_000_000L);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /// A good-till-date (`TimeInForce=6`) limit order for AAPL.
    private static ArtioNewOrderSingleBuilder gtd(final String clOrdId, final char side, final String qty,
            final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side(side).orderType('2').timeInForce('6')
                .quantity(qty).price(price);
    }
}
