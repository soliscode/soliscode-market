package com.soliscode.market.audit;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Tag("unit")
class AuditRecoveryCoordinatorTest {

    private AuditEventConsumer consumer;
    private AuditMetrics metrics;

    @BeforeEach
    void setUp() {
        consumer = mock(AuditEventConsumer.class);
        metrics = new AuditMetrics();
    }

    private ShardTailerState shardState(final int shardId, final long watermarkPosition) {
        JdbcAuditEventLogWatermark wm = mock(JdbcAuditEventLogWatermark.class);
        when(wm.lastCommittedPosition()).thenReturn(watermarkPosition);
        return new ShardTailerState(shardId, null, wm, new int[]{0});
    }

    @Test
    void should_processCatchUp_forEachShard() {
        AuditRecoveryCoordinator coordinator =
            new AuditRecoveryCoordinator(consumer, metrics, 5);
        ShardTailerState shard0 = shardState(0, 10L);
        ShardTailerState shard1 = shardState(1, 20L);

        assertThatCode(() -> coordinator.runCatchUp(List.of(shard0, shard1)))
            .doesNotThrowAnyException();
    }

    @Test
    void should_continueProcessing_whenOneShardThrows() {
        JdbcAuditEventLogWatermark throwingWm = mock(JdbcAuditEventLogWatermark.class);
        // First call (outer log.info) returns normally; second call (runCatchUpForShard) throws
        when(throwingWm.lastCommittedPosition())
            .thenReturn(0L)
            .thenThrow(new RuntimeException("simulated failure inside runCatchUpForShard"));
        ShardTailerState badShard = new ShardTailerState(0, null, throwingWm, new int[]{0});
        ShardTailerState goodShard = shardState(1, 5L);

        AuditRecoveryCoordinator coordinator =
            new AuditRecoveryCoordinator(consumer, metrics, 5);

        assertThatCode(() -> coordinator.runCatchUp(List.of(badShard, goodShard)))
            .doesNotThrowAnyException();
    }

    @Test
    void should_readWatermark_fromShardState() {
        JdbcAuditEventLogWatermark wm = mock(JdbcAuditEventLogWatermark.class);
        when(wm.lastCommittedPosition()).thenReturn(5L);
        ShardTailerState shard = new ShardTailerState(0, null, wm, new int[]{0});

        AuditRecoveryCoordinator coordinator =
            new AuditRecoveryCoordinator(consumer, metrics, 5);
        coordinator.runCatchUp(List.of(shard));

        verify(wm, atLeastOnce()).lastCommittedPosition();
    }
}
