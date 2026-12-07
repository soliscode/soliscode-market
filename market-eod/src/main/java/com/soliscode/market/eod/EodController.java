/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;
import java.util.Map;
import java.util.TreeMap;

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

    private static final Logger LOG = LoggerFactory.getLogger(EodController.class);

    private final EodCutLocator cuts;
    private final EodProcessor eodProcessor;
    /// T-0307: the markers of the processor's other sources (the RFQ trades), by source index.
    private final Map<Integer, EodCutLocator> sourceCuts = new TreeMap<>();

    /// Creates the controller.
    ///
    /// @param cutsArg finds each date's marker in the event source
    /// @param eodProcessorArg reads a date's events and writes its settlement file
    public EodController(final EodCutLocator cutsArg, final EodProcessor eodProcessorArg) {
        this.cuts = cutsArg;
        this.eodProcessor = eodProcessorArg;
    }

    /// T-0307 (ADR 049): finds the markers of one of the processor's other sources ([EodProcessor#addSource]).
    ///
    /// @param source the source's index
    /// @param locator finds each date's marker in that source
    public void addSourceCuts(final int source, final EodCutLocator locator) {
        sourceCuts.put(source, locator);
    }

    /// Settles `businessDate` up to its `EOD_CUT` marker.
    ///
    /// @param businessDate the business date
    /// @throws IllegalStateException if the date's marker is not in the event source in time; the
    ///         run then fails and can be started again
    public void settle(final LocalDate businessDate) {
        long[] cutSeqNos = new long[eodProcessor.sourceCount()];
        cutSeqNos[0] = cutOf(0, cuts, businessDate);
        for (final Map.Entry<Integer, EodCutLocator> other : sourceCuts.entrySet()) {
            cutSeqNos[other.getKey()] = cutOf(other.getKey(), other.getValue(), businessDate);
        }
        eodProcessor.run(cutSeqNos, businessDate);
    }

    /// T-0523 (ADR 061, section 3): whether a business date has its settlement file.
    ///
    /// @param businessDate the date
    /// @return `true` if it is settled
    public boolean isSettled(final LocalDate businessDate) {
        return eodProcessor.isSettled(businessDate);
    }

    private long cutOf(final int source, final EodCutLocator locator, final LocalDate businessDate) {
        long cut = eodProcessor.committedCut(source, businessDate);
        if (cut < 0) {
            long after = eodProcessor.positionBefore(source, businessDate);
            cut = locator.awaitCut(businessDate, after);
            if (cut < 0) {
                throw new IllegalStateException("no EOD_CUT marker for " + businessDate
                        + " reached the settlement events of source " + source + " in time");
            }
            LOG.info("EOD_CUT: businessDate={} source={} ends at position {}", businessDate, source, cut);
        }
        return cut;
    }
}
