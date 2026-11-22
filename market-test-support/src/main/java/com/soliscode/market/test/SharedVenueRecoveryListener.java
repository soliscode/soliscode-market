/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;

/// T-0381 — replaces a shared Topology-A venue that stopped taking logons.
///
/// [TopologyASystemTest] keeps a failed rebuild of its shared clients against a context. After
/// the class, this listener marks that context dirty, so Spring closes it and the next class
/// that uses the same configuration boots a new venue instead of inheriting the broken one. On
/// 2026-11-10 a venue left in that state by a suspended machine made every later class of its
/// fork wait 20 s per test for a logon, for 15 minutes, until the fork was killed.
///
/// Registered on [TopologyASystemTest] with `@TestExecutionListeners` (merged with Spring's
/// defaults), so every subclass has it.
public final class SharedVenueRecoveryListener extends AbstractTestExecutionListener {

    private static final Logger LOG = LoggerFactory.getLogger(SharedVenueRecoveryListener.class);

    /// Creates the listener. Called by Spring's TestContext framework.
    public SharedVenueRecoveryListener() {
    }

    @Override
    public void afterTestClass(final TestContext testContext) {
        if (!testContext.hasApplicationContext()) {
            return;
        }
        if (TopologyASystemTest.takeFailedVenue(testContext.getApplicationContext().getEnvironment())) {
            LOG.warn("The shared clients could not be built against the Topology-A venue during {}; "
                    + "replacing its context "
                    + "before the next class (T-0381)", testContext.getTestClass().getName());
            testContext.markApplicationContextDirty(DirtiesContext.HierarchyMode.EXHAUSTIVE);
        }
    }
}
