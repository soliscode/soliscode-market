/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.fixoe.OeSessionDialects;

import uk.co.real_logic.artio.session.CompositeKey;

/// T-0182 (Feature 040 §6.2): refuses a start-up in which a participant with open orders has been
/// moved to another FIX version. It has no session in the new version before its first Logon there, so
/// the reports made until then could be lost (until #492).
///
/// A participant fails if it has an open order and a saved session in another version, and none in its
/// current one. One with no session at all passes: it is new, or the store was emptied. So does one now
/// configured for FIXP, whose reports do not go to a FIX session.
final class MovedParticipantCheck {

    /// How many of a participant's order ids are logged.
    static final int LISTED = 20;

    private static final Logger LOG = LoggerFactory.getLogger(MovedParticipantCheck.class);

    private MovedParticipantCheck() {
    }

    /// Makes the check, and logs each participant that fails with its order ids.
    ///
    /// @param openOrders each participant's open orders, by its CompID
    /// @param saved the keys of the sessions the order-entry engine knows
    /// @param venueCompId the venue's CompID on its order-entry sessions
    /// @param dialects the participants' current dialects
    /// @param fixp whether a CompID is configured for FIXP
    /// @throws IllegalStateException if any participant fails (start-up fails)
    static void require(final SortedMap<String, SortedSet<Long>> openOrders, final Collection<CompositeKey> saved,
            final String venueCompId, final OeSessionDialects dialects, final Predicate<String> fixp) {
        List<String> problems = new ArrayList<>();
        for (final Map.Entry<String, SortedSet<Long>> entry : openOrders.entrySet()) {
            String compId = entry.getKey();
            SortedSet<String> versions = new TreeSet<>();
            for (final CompositeKey key : saved) {
                if (venueCompId.equals(key.localCompId()) && compId.equals(key.remoteCompId())) {
                    versions.add(dialects.setup().versionOf(key));
                }
            }
            String current = dialects.currentDialect(compId).beginString();
            if (versions.isEmpty() || versions.contains(current) || fixp.test(compId)) {
                continue;
            }
            SortedSet<Long> orderIds = entry.getValue();
            log(compId, orderIds);
            String old = versions.getFirst();
            problems.add("Start-up refused. " + compId + " has " + orderIds.size() + " open order(s) and a saved "
                    + old + " order-entry session, but none for " + current + ". Reports made before its first Logon"
                    + " could be lost. Change its dialect, or the default dialect, back to " + old + " and restart."
                    + " Before moving it again, close its orders and wait until the venue has reported that they are"
                    + " closed.");
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException(String.join("\n", problems));
        }
    }

    private static void log(final String compId, final SortedSet<Long> orderIds) {
        String listed = orderIds.stream().limit(LISTED).map(String::valueOf).collect(Collectors.joining(", "));
        int more = orderIds.size() - LISTED;
        LOG.error("Move check: {} has {} open order(s). Order ids: {}.{}", compId, orderIds.size(), listed,
                more > 0 ? " " + more + " more not listed." : "");
    }
}
