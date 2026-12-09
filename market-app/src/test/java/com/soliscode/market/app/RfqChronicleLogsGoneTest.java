/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0617 (ADR 067, section 7): RFQ's Chronicle logs and the gateway's copy of RFQ's output are gone from the code:
/// none of the classes that kept or read them loads.
@Tag("unit")
class RfqChronicleLogsGoneTest {

    /// The classes section 7 removes.
    private static final List<String> GONE = List.of(
            "com.soliscode.market.app.config.RfqOutputCopier",
            "com.soliscode.market.app.config.RfqStores",
            "com.soliscode.market.transport.chronicle.ChronicleRfqCommandLog",
            "com.soliscode.market.api.RfqCommandLog",
            "com.soliscode.market.transport.chronicle.ChronicleRfqEventJournal",
            "com.soliscode.market.audit.RfqJournalSource",
            "com.soliscode.market.app.config.RfqSettlementJournal");

    @Test
    @DisplayName("none of the removed RFQ log classes loads")
    void noneOfTheRemovedClassesLoads() {
        ClassLoader loader = RfqChronicleLogsGoneTest.class.getClassLoader();
        for (final String name : GONE) {
            assertThatThrownBy(() -> Class.forName(name, false, loader)).as(name)
                    .isInstanceOf(ClassNotFoundException.class);
        }
    }
}
