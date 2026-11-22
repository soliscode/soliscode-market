/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.fixp;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

/// Feature 042 PERF-2 (design §11, T-0450) on Topology A: session and matching in one process over the
/// in-process transport, no persistence; FIXP's message stores on the heap. Topology B's run is
/// [FixpVsFixLatencyTopologyBIT], a class of its own so that each venue has its fork's machine to
/// itself.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "fixp-perf"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class FixpVsFixLatencyIT extends FixpVsFixHarness {

    FixpVsFixLatencyIT() {
        super("A");
    }
}
