/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.EventLogCatchUpReader;
import com.soliscode.market.session.MassCancelTotalAffectedSemantics;
import com.soliscode.market.session.MassCancelUnknownInstrument;
import com.soliscode.market.session.SessionJournalPosition;
import com.soliscode.market.transport.inprocess.InMemoryEventJournal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// The decisions of [SessionConfiguration]'s wiring: the mass-cancel defaults (T-0041) and which
/// event journal the outbound poller reads (ADR 045).
@Tag("unit")
class SessionConfigurationWiringTest {

    private final ArtioOutboundEventPoller poller = mock(ArtioOutboundEventPoller.class);

    @Test
    @DisplayName("T-0543: the expiry monitor follows the translator's suspended orders: an accepted one is "
            + "tracked, and one that its client ends is dropped")
    @SuppressWarnings("unchecked")
    void theExpiryMonitorFollowsSuspendedOrders() {
        com.soliscode.market.session.ArtioFixTranslator translator =
                org.mockito.Mockito.mock(com.soliscode.market.session.ArtioFixTranslator.class);
        com.soliscode.market.session.NewOrderBlocks blocks =
                org.mockito.Mockito.mock(com.soliscode.market.session.NewOrderBlocks.class);
        org.mockito.Mockito.when(translator.blocks()).thenReturn(blocks);
        com.soliscode.market.session.GtdExpiryMonitor monitor =
                org.mockito.Mockito.mock(com.soliscode.market.session.GtdExpiryMonitor.class);

        SessionConfiguration.followSuspended(translator, monitor);

        org.mockito.ArgumentCaptor<java.util.function.Consumer<com.soliscode.market.session.MutableOrderContext>>
                accepted = org.mockito.ArgumentCaptor.forClass(java.util.function.Consumer.class);
        org.mockito.ArgumentCaptor<java.util.function.LongConsumer> ended =
                org.mockito.ArgumentCaptor.forClass(java.util.function.LongConsumer.class);
        org.mockito.Mockito.verify(blocks).suspendedExpiry(accepted.capture(), ended.capture());
        com.soliscode.market.session.MutableOrderContext order =
                org.mockito.Mockito.mock(com.soliscode.market.session.MutableOrderContext.class);
        accepted.getValue().accept(order);
        ended.getValue().accept(42L);
        org.mockito.Mockito.verify(monitor).track(order);
        org.mockito.Mockito.verify(monitor).suspendedEnded(42L);
    }

    @Test
    @DisplayName("T-0587 review: the block sweep checks each suspended order whose entry the translator sent")
    @SuppressWarnings("unchecked")
    void theSweepChecksEachSuspendedOrderSent() {
        com.soliscode.market.session.ArtioFixTranslator translator =
                org.mockito.Mockito.mock(com.soliscode.market.session.ArtioFixTranslator.class);
        com.soliscode.market.session.NewOrderBlocks blocks =
                org.mockito.Mockito.mock(com.soliscode.market.session.NewOrderBlocks.class);
        org.mockito.Mockito.when(translator.blocks()).thenReturn(blocks);
        com.soliscode.market.session.BlockSweep sweep =
                org.mockito.Mockito.mock(com.soliscode.market.session.BlockSweep.class);

        SessionConfiguration.followSuspendedEnds(translator, sweep);

        org.mockito.ArgumentCaptor<java.util.function.Consumer<com.soliscode.market.session.MutableOrderContext>>
                sent = org.mockito.ArgumentCaptor.forClass(java.util.function.Consumer.class);
        org.mockito.Mockito.verify(blocks).afterSuspendedSent(sent.capture());
        com.soliscode.market.session.MutableOrderContext order =
                org.mockito.Mockito.mock(com.soliscode.market.session.MutableOrderContext.class);
        sent.getValue().accept(order);
        org.mockito.Mockito.verify(sweep).onSuspendedSent(order);
    }

    @Test
    @DisplayName("each mass-cancel setting has its default when the block or its key is left out")
    void theMassCancelSettingsDefault() {
        assertThat(SessionConfiguration.massCancelSemantics(null))
                .isEqualTo(MassCancelTotalAffectedSemantics.DISPATCHED);
        assertThat(SessionConfiguration.massCancelTimeoutSeconds(null)).isEqualTo(5);
        assertThat(SessionConfiguration.massCancelUnknownInstrument(null))
                .isEqualTo(MassCancelUnknownInstrument.REJECT);
        SessionStoreProperties.MassCancel empty = new SessionStoreProperties.MassCancel(null, null, null);
        assertThat(SessionConfiguration.massCancelSemantics(empty))
                .isEqualTo(MassCancelTotalAffectedSemantics.DISPATCHED);
        assertThat(SessionConfiguration.massCancelTimeoutSeconds(empty)).isEqualTo(5);
        assertThat(SessionConfiguration.massCancelUnknownInstrument(empty))
                .isEqualTo(MassCancelUnknownInstrument.REJECT);
        SessionStoreProperties.MassCancel set = new SessionStoreProperties.MassCancel(
                MassCancelTotalAffectedSemantics.REQUESTED, 9, MassCancelUnknownInstrument.ACCEPT);
        assertThat(SessionConfiguration.massCancelSemantics(set))
                .isEqualTo(MassCancelTotalAffectedSemantics.REQUESTED);
        assertThat(SessionConfiguration.massCancelTimeoutSeconds(set)).isEqualTo(9);
        assertThat(SessionConfiguration.massCancelUnknownInstrument(set))
                .isEqualTo(MassCancelUnknownInstrument.ACCEPT);
    }

    @Test
    @DisplayName("a role-driven process polls its matching channel: no event journal is set")
    void aRoleDrivenProcessSetsNoEventJournal() {
        SessionConfiguration.wireEventJournal(poller, new InMemoryEventJournal(16), position -> null,
                mock(SessionJournalPosition.class), mock(EventLogCatchUpReader.class), environment("ROLE_DRIVEN"));
        verify(poller, never()).setEventJournal(any(), any(), any());
    }

    @Test
    @DisplayName("with persistence the poller reads the event log from the reported position, once rebuilt")
    @SuppressWarnings("unchecked")
    void withPersistenceThePollerReadsTheEventLogFromTheReportedPosition() {
        EventLogTailer tailer = mock(EventLogTailer.class);
        EventLogTailerSupplier supplier = position -> position == 42L ? tailer : null;
        SessionJournalPosition positions = mock(SessionJournalPosition.class);
        when(positions.reported()).thenReturn(42L);
        EventLogCatchUpReader rebuild = mock(EventLogCatchUpReader.class);
        when(rebuild.rebuilt()).thenReturn(false, true);

        SessionConfiguration.wireEventJournal(poller, new InMemoryEventJournal(16), supplier, positions, rebuild,
                environment("MULTI_PROCESS_LOCAL_PRIMARY"));

        ArgumentCaptor<Supplier<EventLogTailer>> opener = ArgumentCaptor.forClass(Supplier.class);
        ArgumentCaptor<BooleanSupplier> ready = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(poller).setEventJournal(opener.capture(), ready.capture(), org.mockito.ArgumentMatchers.same(positions));
        assertThat(opener.getValue().get()).isSameAs(tailer);
        assertThat(ready.getValue().getAsBoolean()).isFalse();
        assertThat(ready.getValue().getAsBoolean()).isTrue();
    }

    @Test
    @DisplayName("without persistence the poller reads the in-memory journal from its start, at once")
    @SuppressWarnings("unchecked")
    void withoutPersistenceThePollerReadsTheInMemoryJournal() {
        InMemoryEventJournal journal = new InMemoryEventJournal(16);
        // The event log's supplier alone is not enough: positions and the rebuild are needed too.
        SessionConfiguration.wireEventJournal(poller, journal, position -> null, null, null, environment(""));

        ArgumentCaptor<Supplier<EventLogTailer>> opener = ArgumentCaptor.forClass(Supplier.class);
        ArgumentCaptor<BooleanSupplier> ready = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(poller).setEventJournal(opener.capture(), ready.capture(), isNull());
        assertThat(opener.getValue().get()).isNotNull();
        assertThat(ready.getValue().getAsBoolean()).isTrue();
    }

    @Test
    @DisplayName("with neither journal the poller is left as it is")
    void withNeitherJournalNothingIsSet() {
        SessionConfiguration.wireEventJournal(poller, null, null, mock(SessionJournalPosition.class), null,
                environment(""));
        verify(poller, never()).setEventJournal(any(), any(), any());
    }

    private static StandardEnvironment environment(final String topology) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of("market.topology", topology)));
        return env;
    }
}
