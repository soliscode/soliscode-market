/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.transport.inprocess.InMemoryEventJournal;

/// ADR 045 — The in-memory event journal, for a process with no event log (persistence off:
/// Topology A). Matching writes its events to it; the session layer's poller reads them, each at a
/// position of its own. Where persistence is on, the event log is the journal and this bean is
/// absent; `ROLE_DRIVEN` processes do not use it yet.
@Configuration
@ConditionalOnExpression("'${market.persistence.enabled:false}' != 'true' "
        + "and '${market.topology:SINGLE_PROCESS}' != 'ROLE_DRIVEN'")
public class EventJournalConfiguration {

    /// Creates the configuration.
    public EventJournalConfiguration() {
    }

    /// The in-memory event journal.
    ///
    /// @param capacity its event slots (a power of two); `market.transport.event-journal-capacity`
    /// @return the journal
    @Bean
    public InMemoryEventJournal inMemoryEventJournal(
            final @Value("${market.transport.event-journal-capacity:65536}") int capacity) {
        return new InMemoryEventJournal(capacity);
    }
}
