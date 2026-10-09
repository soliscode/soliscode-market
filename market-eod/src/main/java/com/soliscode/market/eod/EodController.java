package com.soliscode.market.eod;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.EodEventSource;
import com.soliscode.market.api.InjectionResult;
import com.soliscode.market.api.SequencerInjectionPort;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;

/// Top-level orchestrator for an EOD run.
///
/// Monitors the event log for MarketStateChangedEvent(CLOSED) (scheduled-close mode)
/// or fires at the configured wall-clock time (administrative-cut mode). Calls
/// SequencerInjectionPort.inject() to inject EOD_CUT, then delegates to EodProcessor.
///
/// Thread safety: single-threaded; runs on a dedicated EOD controller thread managed
/// by market-app.
public class EodController implements VenueClockAware {

    private static final Logger log = LoggerFactory.getLogger(EodController.class);

    private final SequencerInjectionPort injectionPort;
    private final EodProcessor eodProcessor;
    // wired for future replay/recovery; eodProcessor owns the live read path
    @SuppressWarnings({ "UnusedVariable", "unused" })
    private final EodEventSource eventSource;
    @SuppressWarnings({ "UnusedVariable", "unused" }) // wired for future schedule/timeout config; not yet consumed
    private final EodControllerConfig config;
    private final Runnable nextDayInitCallback;

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Creates a new EOD controller.
    ///
    /// @param injectionPortArg port for injecting EOD_CUT into the sequencer
    /// @param eodProcessorArg processor that accumulates events and writes settlement files
    /// @param eventSourceArg event source for replay and recovery
    /// @param configArg controller configuration (trigger mode, cut time, shard, output dir)
    /// @param nextDayInitCallbackArg callback for next-day initialization (e.g.
    ///     EodResetScheduler::runEndOfDayReset), invoked after EOD settlement completes
    public EodController(
            final SequencerInjectionPort injectionPortArg,
            final EodProcessor eodProcessorArg,
            final EodEventSource eventSourceArg,
            final EodControllerConfig configArg,
            final Runnable nextDayInitCallbackArg) {
        this.injectionPort = injectionPortArg;
        this.eodProcessor = eodProcessorArg;
        this.eventSource = eventSourceArg;
        this.config = configArg;
        this.nextDayInitCallback = nextDayInitCallbackArg;
    }

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    /// Called when a CLOSED event is detected for one or more instruments.
    /// Encodes and injects the EOD_CUT command, calls `eodProcessor.run()`, then
    /// calls `runNextDayInit()` after successful processor completion.
    ///
    /// @param instrumentId the instrument that triggered the close event
    public void runScheduledClose(final int instrumentId) {
        log.info("EOD_SCHEDULED_CLOSE: instrumentId={}", instrumentId);
        LocalDate businessDate = LocalDate.ofInstant(venueClock.instant(), ZoneOffset.UTC);
        long cutSeqNo = injectEodCut(businessDate);
        if (cutSeqNo < 0) {
            log.error("Failed to inject EOD_CUT — aborting EOD run");
            return;
        }
        eodProcessor.run(cutSeqNo, businessDate);
        runNextDayInit(businessDate);
    }

    /// Called by market-app's EodResetScheduler or by the operator admin API at the configured
    /// cut time. Same injection and delegation flow; does not call `runNextDayInit()` for 24/7 markets.
    ///
    /// @param businessDate the business date for the administrative cut
    public void runAdminCut(final LocalDate businessDate) {
        log.info("EOD_ADMIN_CUT: businessDate={}", businessDate);
        long cutSeqNo = injectEodCut(businessDate);
        if (cutSeqNo < 0) {
            log.error("Failed to inject EOD_CUT — aborting EOD run");
            return;
        }
        eodProcessor.run(cutSeqNo, businessDate);
        // No runNextDayInit for 24/7 markets
    }

    /// Executes the next-day initialization sequence for scheduled-close markets.
    /// Blocks until all six steps complete before returning.
    ///
    /// Steps: (1) DailyVolumeStore reset, (2) GTD expiry scan, (3) GTC re-validation,
    /// (4) stop list scan, (5) TradingState to PRE_OPEN, (6) OpenOrderTracker re-initialization.
    ///
    /// @param businessDate the business date that just completed
    public void runNextDayInit(final LocalDate businessDate) {
        log.info("EOD_NEXT_DAY_INIT: businessDate={}", businessDate.plusDays(1));
        nextDayInitCallback.run();
    }

    /// Checks for an incomplete EOD run on startup and recovers.
    public void recoverOnStartup() {
        log.info("EOD_RECOVERY: checking for incomplete EOD run");
        // Phase 1: check for missing EOD_CUT in command log; re-inject if absent
        // Phase 2: check settlement file and watermark; resume accumulation pass if needed
        // Both phases are implemented by market-app using the topology-specific event sources.
    }

    private long injectEodCut(final LocalDate businessDate) {
        // Step 1: Inject CANCEL_ALL_DAY to cancel all DAY orders before the cut
        ByteBuffer cancelFrame = ByteBuffer.allocate(72);
        cancelFrame.put(0, (byte) 11); // commandType = CANCEL_ALL_DAY
        cancelFrame.position(0);

        InjectionResult cancelResult = injectionPort.inject(cancelFrame);
        if (cancelResult.status() != InjectionResult.STATUS_OK) {
            log.error("CANCEL_ALL_DAY injection failed: status={}", cancelResult.status());
            return -1L;
        }
        log.info("CANCEL_ALL_DAY injected: seqNo={}", cancelResult.sequenceNumber());

        // Step 2: Inject EOD_CUT
        ByteBuffer frame = ByteBuffer.allocate(72);
        frame.put(0, (byte) 9);  // commandType = EOD_CUT
        long businessDateEncoded = businessDate.getYear() * 10000L
            + businessDate.getMonthValue() * 100L
            + businessDate.getDayOfMonth();
        frame.putLong(8, businessDateEncoded);   // orderId field carries businessDate
        frame.putLong(16, System.nanoTime());    // price field carries cut timestamp
        frame.position(0);

        InjectionResult result = injectionPort.inject(frame);
        if (result.status() != InjectionResult.STATUS_OK) {
            log.error("EOD_CUT injection failed: status={}", result.status());
            return -1L;
        }
        log.info("EOD_CUT injected: seqNo={} businessDate={}", result.sequenceNumber(), businessDate);
        return result.sequenceNumber();
    }

    /// Configuration record for `EodController`.
    ///
    /// @param triggerMode whether EOD fires on scheduled close or admin command
    /// @param adminCutTime wall-clock cut time in HH:MM format
    /// @param shardId the matching shard this controller manages
    /// @param outputDir directory for settlement and watermark files
    public record EodControllerConfig(
        TriggerMode triggerMode,
        String adminCutTime,
        int shardId,
        Path outputDir
    ) {
        /// EOD trigger modes.
        public enum TriggerMode {
            /// Fires EOD when the market reaches its configured close time.
            SCHEDULED_CLOSE,
            /// Fires EOD on an explicit admin command.
            ADMIN_CUT
        }
    }
}
