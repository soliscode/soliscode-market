package com.soliscode.market.eod;

import java.time.LocalDate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Settles a business date for the end-of-day run (Feature 029 Rules EOD-2 and EOD-4 to EOD-6).
///
/// T-0247: the run has had the matching layer emit an `EOD_CUT` marker for the date, after its
/// Day-order cancel. The date's events are those after the cut of the date before it, up to that
/// marker ([EodCutLocator]): trading may go on meanwhile, and what it does after the marker is
/// the next date's. A date whose cut is already recorded (a run that stopped after recording it)
/// is settled up to that cut again, whatever markers came since.
///
/// Thread safety: called by the end-of-day run, which serialises its runs.
public class EodController {

    private static final Logger log = LoggerFactory.getLogger(EodController.class);

    private final EodCutLocator cuts;
    private final EodProcessor eodProcessor;

    /// Creates the controller.
    ///
    /// @param cutsArg finds each date's marker in the event source
    /// @param eodProcessorArg reads a date's events and writes its settlement file
    public EodController(final EodCutLocator cutsArg, final EodProcessor eodProcessorArg) {
        this.cuts = cutsArg;
        this.eodProcessor = eodProcessorArg;
    }

    /// Settles `businessDate` up to its `EOD_CUT` marker.
    ///
    /// @param businessDate the business date
    /// @throws IllegalStateException if the date's marker is not in the event source in time; the
    ///         run then fails and can be started again
    public void settle(final LocalDate businessDate) {
        long cut = eodProcessor.committedCut(businessDate);
        if (cut < 0) {
            long after = eodProcessor.positionBefore(businessDate);
            cut = cuts.awaitCut(businessDate, after);
            if (cut < 0) {
                throw new IllegalStateException("no EOD_CUT marker for " + businessDate
                        + " reached the settlement events in time");
            }
            log.info("EOD_CUT: businessDate={} ends at position {}", businessDate, cut);
        }
        eodProcessor.run(cut, businessDate);
    }
}
