package com.soliscode.market.session;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [PendingMassCancelRegistry] (T-0164): registration,
/// per-order confirmation accounting, reverse-mapping cleanup, and
/// post-clear behaviour.
@Tag("unit")
class PendingMassCancelRegistryTest {

    private PendingMassCancelRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new PendingMassCancelRegistry();
    }

    @Test
    void register_storesSinglePendingEntry_forThreeOrderIds() {
        registry.register("Q-1", '7', "AAPL", List.of(1L, 2L, 3L), 3);

        assertThat(registry.size()).isEqualTo(1);
        PendingMassCancelRegistry.PendingEntry entry = registry.get("Q-1");
        assertThat(entry).isNotNull();
        assertThat(entry.expectedCount).isEqualTo(3);
        assertThat(entry.confirmedCount).isZero();
        assertThat(entry.symbol).isEqualTo("AAPL");
        assertThat(entry.massCancelResponse).isEqualTo('7');
    }

    @Test
    void recordConfirmation_threeTimes_reachesConfirmedCountThree_sameEntry() {
        registry.register("Q-1", '7', "AAPL", List.of(1L, 2L, 3L), 3);

        PendingMassCancelRegistry.PendingEntry e1 = registry.recordConfirmation(1L);
        PendingMassCancelRegistry.PendingEntry e2 = registry.recordConfirmation(2L);
        PendingMassCancelRegistry.PendingEntry e3 = registry.recordConfirmation(3L);

        assertThat(e1).isNotNull();
        assertThat(e1).isSameAs(e2).isSameAs(e3);
        assertThat(e3.confirmedCount).isEqualTo(3);
    }

    @Test
    void recordConfirmation_unknownOrderId_returnsNull() {
        registry.register("Q-1", '7', "AAPL", List.of(1L, 2L), 2);

        assertThat(registry.recordConfirmation(999L)).isNull();
    }

    @Test
    void recordConfirmation_sameOrderIdTwice_secondReturnsNull() {
        registry.register("Q-1", '7', "AAPL", List.of(1L), 1);

        assertThat(registry.recordConfirmation(1L)).isNotNull();
        // Reverse mapping is removed on first confirmation.
        assertThat(registry.recordConfirmation(1L)).isNull();
    }

    @Test
    void clear_removesEntryAndReverseMappings() {
        registry.register("Q-1", '7', "AAPL", List.of(1L, 2L, 3L), 3);
        // Confirm one; two reverse-mappings remain.
        registry.recordConfirmation(1L);

        registry.clear("Q-1");

        assertThat(registry.size()).isZero();
        assertThat(registry.get("Q-1")).isNull();
        // Remaining reverse-mappings were purged: confirming a previously
        // registered orderId now returns null.
        assertThat(registry.recordConfirmation(2L)).isNull();
        assertThat(registry.recordConfirmation(3L)).isNull();
    }

    @Test
    void clear_unknownClOrdId_isNoOp() {
        registry.register("Q-1", '7', "AAPL", List.of(1L), 1);
        registry.clear("Q-NOPE");
        assertThat(registry.size()).isEqualTo(1);
    }

    @Test
    void confirmationAfterClear_returnsNull() {
        registry.register("Q-1", '7', "AAPL", List.of(1L, 2L), 2);
        registry.clear("Q-1");

        assertThat(registry.recordConfirmation(1L)).isNull();
    }

    @Test
    void register_withNullSymbol_isAccepted() {
        registry.register("Q-2", '8', null, List.of(5L), 1);
        PendingMassCancelRegistry.PendingEntry entry = registry.get("Q-2");
        assertThat(entry).isNotNull();
        assertThat(entry.symbol).isNull();
    }
}
