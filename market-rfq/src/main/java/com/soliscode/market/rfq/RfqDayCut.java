/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;

/// ADR 065 (T-0310, section 6): the day's cut waits for the selections under way at it. A cut applied while
/// selections are under way is held; its marker (and the marker of every cut applied while it was held) is
/// journaled when the last of them has ended, and the selections that entered while it was held are then
/// asked, in the order they entered.
///
/// Thread safety: the RFQ consumer thread only.
final class RfqDayCut {

    private boolean held;
    private long date;
    private int waiting;
    private final List<Long> later = new ArrayList<>();
    private final List<RfqProcessor> deferred = new ArrayList<>();

    /// Whether a cut is held.
    ///
    /// @return `true` while held
    boolean held() {
        return held;
    }

    /// A cut applied: held while `underWay` selections are under way, else its marker written now; one
    /// applied while another is held is written after it.
    ///
    /// @param cutDate the business date
    /// @param underWay the selections under way at it
    /// @param marker writes a cut's marker
    void apply(final long cutDate, final int underWay, final LongConsumer marker) {
        if (held) {
            later.add(cutDate);
        } else if (underWay == 0) {
            marker.accept(cutDate);
        } else {
            held = true;
            date = cutDate;
            waiting = underWay;
        }
    }

    /// A selection that entered while the cut is held waits for its marker to be asked.
    ///
    /// @param processor its RFQ
    void defer(final RfqProcessor processor) {
        deferred.add(processor);
    }

    /// The selections waiting for the marker are forgotten (they end with their RFQs).
    void forgetDeferred() {
        deferred.clear();
    }

    /// A selection under way at the held cut ended; the last writes the markers.
    ///
    /// @param marker writes a cut's marker
    /// @return the selections to ask now, in the order they entered; empty until the last has ended
    List<RfqProcessor> selectionEnded(final LongConsumer marker) {
        if (--waiting > 0) {
            return List.of();
        }
        held = false;
        marker.accept(date);
        for (final long cut : later) {
            marker.accept(cut);
        }
        later.clear();
        List<RfqProcessor> ask = List.copyOf(deferred);
        deferred.clear();
        return ask;
    }

    /// ADR 065 (T-0310): the cut held, its date, the selections it waits for, the later cuts and the RFQs
    /// deferred; the tests' replay check compares it.
    @Override
    public String toString() {
        StringBuilder rfqs = new StringBuilder();
        for (final RfqProcessor p : deferred) {
            rfqs.append(p.rfqId()).append(' ');
        }
        return "held=" + held + " date=" + date + " waiting=" + waiting + " later=" + later + " deferred=" + rfqs;
    }
}
