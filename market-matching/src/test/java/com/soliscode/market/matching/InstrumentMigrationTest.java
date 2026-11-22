/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookSnapshotProvider;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// ADR 041 (T-0092) — moving an instrument between shards: copied at any command
/// ([InstrumentBookSnapshots]), restored on the target as a shadow, and brought up to date with the
/// source's commands for it ([MatchingInstruments#dispatchTo]), the target holds exactly the
/// source's state for the instrument, however differently the two shards number their commands.
/// Until the move completes the shadow is out of the target's reach; on the source the instrument
/// is retired.
///
/// The scenario is [VenueSnapshotEquivalenceTest]'s: resting levels, an iceberg, stops, an
/// All-Or-None order, pegs, an intraday auction, partial fills, cancels and replaces, a kill switch.
@Tag("unit")
class InstrumentMigrationTest {

    private static final int I1 = 1;
    private static final int I2 = 2;
    /// The target numbers its commands from here: far from the source's numbers.
    private static final long TARGET_BASE = 10_000L;

    @Test
    @DisplayName("an instrument copied at any command and caught up on the sources commands has the sources state")
    void anInstrumentCopiedAtAnyCommandAndCaughtUpOnTheSourcesCommandsHasTheSourcesState() {
        List<MatchingCommand> scenario = VenueSnapshotEquivalenceTest.scenario();
        for (int cut = 0; cut <= scenario.size(); cut++) {
            VenueSnapshotEquivalenceTest.Venue source = new VenueSnapshotEquivalenceTest.Venue();
            for (int i = 0; i < cut; i++) {
                source.apply(i + 1L, scenario.get(i));
            }
            BookSnapshotProvider.Snapshot copy = new InstrumentBookSnapshots(source.instruments).snapshot(I1);
            assertThat(copy.snapshotSeqNum()).isEqualTo(cut);

            VenueSnapshotEquivalenceTest.Venue target = targetWithout(I1);
            long targetSeq = TARGET_BASE;
            target.instruments.restoreInstrument(I1, copy.body(), ++targetSeq);
            assertThat(target.instruments.isShadow(I1)).isTrue();
            for (int i = cut; i < scenario.size(); i++) {
                MatchingCommand command = scenario.get(i);
                source.apply(i + 1L, command);
                if (MatchingInstruments.affects(command, I1)) {
                    target.instruments.dispatchTo(I1, ++targetSeq, command);
                }
            }

            assertThat(state(target, I1)).as("instrument %d moved after command %d", I1, cut)
                    .isEqualTo(state(source, I1));
        }
    }

    @Test
    @DisplayName("a shadow is out of the targets reach until activated")
    void aShadowIsOutOfTheTargetsReachUntilActivated() {
        VenueSnapshotEquivalenceTest.Venue source = new VenueSnapshotEquivalenceTest.Venue();
        source.apply(1, order(11, I1, 0, 100));
        VenueSnapshotEquivalenceTest.Venue target = targetWithout(I1);
        target.instruments.restoreInstrument(I1, new InstrumentBookSnapshots(source.instruments).snapshot(I1).body(),
                TARGET_BASE);
        byte[] restored = state(target, I1);

        // The target's own venue-wide commands, and commands addressed to the shadow, do not reach it.
        target.apply(TARGET_BASE + 1, new MutableMatchingCommand().commandType(CommandType.CANCEL_ALL.wireValue())
                .instrumentId(-1).sessionId(1).clOrdId(""));
        target.apply(TARGET_BASE + 2, order(12, I1, 1, 100));
        assertThat(state(target, I1)).isEqualTo(restored);
        assertThatThrownBy(() -> new InstrumentBookSnapshots(target.instruments).snapshot(I1))
                .isInstanceOf(IllegalStateException.class);

        assertThat(target.instruments.activate(I1)).isTrue();
        target.apply(TARGET_BASE + 3, order(13, I1, 1, 100));
        assertThat(target.instruments.processor(I1).orderManager.getState(11))
                .as("the resting buy, filled by the sell once the instrument trades here").isNull();
    }

    @Test
    @DisplayName("a retired instrument leaves the source and is not created again")
    void aRetiredInstrumentLeavesTheSourceAndIsNotCreatedAgain() {
        VenueSnapshotEquivalenceTest.Venue source = new VenueSnapshotEquivalenceTest.Venue();
        source.apply(1, order(11, I1, 0, 100));
        assertThat(source.instruments.retire(I1)).isTrue();

        assertThat(source.instruments.processor(I1)).isNull();
        assertThat(source.instruments.isRetired(I1)).isTrue();
        assertThat(Arrays.stream(source.instruments.all()).map(p -> p.instrumentId)).containsExactly(I2);
        source.apply(2, order(12, I1, 1, 100));
        assertThat(source.instruments.processor(I1)).as("not created again by a command").isNull();
        assertThat(source.instruments.retiredInstruments()).containsExactly(I1);
    }

    @Test
    @DisplayName("the migration state survives the shards snapshot")
    void theMigrationStateSurvivesTheShardsSnapshot() {
        VenueSnapshotEquivalenceTest.Venue target = targetWithout(I1);
        VenueSnapshotEquivalenceTest.Venue source = new VenueSnapshotEquivalenceTest.Venue();
        source.apply(1, order(11, I1, 0, 100));
        target.instruments.restoreInstrument(I1, new InstrumentBookSnapshots(source.instruments).snapshot(I1).body(),
                TARGET_BASE);
        byte[] snapshot = target.snapshot();

        VenueSnapshotEquivalenceTest.Venue restarted = new VenueSnapshotEquivalenceTest.Venue();
        restarted.restore(snapshot);
        restarted.instruments.restoreMigrationState(target.instruments.retiredInstruments(),
                target.instruments.shadowInstruments());

        assertThat(restarted.instruments.isShadow(I1)).isTrue();
        assertThat(state(restarted, I1)).isEqualTo(state(target, I1));
    }

    /// A venue of instruments 1 and 2 with `instrumentId` retired, so a copy of it can be restored.
    private static VenueSnapshotEquivalenceTest.Venue targetWithout(final int instrumentId) {
        VenueSnapshotEquivalenceTest.Venue target = new VenueSnapshotEquivalenceTest.Venue();
        target.instruments.retire(instrumentId);
        return target;
    }

    /// An instrument's canonical state, without the command number it was last applied at (each
    /// shard numbers its own commands).
    private static byte[] state(final VenueSnapshotEquivalenceTest.Venue venue, final int instrumentId) {
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(true);
        assertThat(venue.instruments.writeInstrument(instrumentId, out)).isTrue();
        byte[] bytes = out.toByteArray();
        return Arrays.copyOfRange(bytes, Long.BYTES, bytes.length);
    }

    private static MutableMatchingCommand order(final long orderId, final int instrumentId, final int side,
            final long price) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(instrumentId).orderId(orderId).side(side).orderType(OrderType.LIMIT.wireValue())
                .price(price).quantity(10).accountId(1).firmId(1).clOrdId("");
    }
}
