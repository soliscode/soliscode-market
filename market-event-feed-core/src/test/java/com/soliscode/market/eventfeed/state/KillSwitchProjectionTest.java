/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.state;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.source.CommandLogRecord;
import com.soliscode.market.eventfeed.source.CommandLogRecords;
import com.soliscode.market.eventfeed.source.OpenResult;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.text.TextCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0190 — a `kill-switch` row appears on a kill command, is confirmed by its `KILL_SWITCH_ACK`,
/// and is deleted on release.
class KillSwitchProjectionTest {

    private final SbeCodec codec = new SbeCodec();
    private final InMemoryFeedSink sink = new InMemoryFeedSink();
    private final KillSwitchProjection projection = new KillSwitchProjection(codec, () -> 42L);

    @Test
    @DisplayName("kill command adds an unconfirmed row and its ack confirms it")
    void killCommandAddsAnUnconfirmedRowAndItsAckConfirmsIt() {
        command(10L, kill(CommandType.KILL_SWITCH_FIRM).firmId(7));

        assertThat(row("FIRM:7")).containsEntry("scope", "FIRM").containsEntry("targetId", 7L)
                .containsEntry("confirmed", false).containsEntry("commandSeq", 10L).containsEntry("ts", 42L);

        ack(KillSwitchScope.FIRM, 7, true, 10L);
        assertThat(row("FIRM:7")).containsEntry("confirmed", true);
    }

    @Test
    @DisplayName("ack before its command is confirmed and the later command does not unconfirm")
    void ackBeforeItsCommandIsConfirmedAndTheLaterCommandDoesNotUnconfirm() {
        ack(KillSwitchScope.SESSION, 3, true, 10L);
        assertThat(row("SESSION:3")).containsEntry("confirmed", true);

        command(10L, kill(CommandType.KILL_SWITCH_SESSION).sessionId(3));
        assertThat(row("SESSION:3")).containsEntry("confirmed", true);
    }

    @Test
    @DisplayName("release deletes the row and stale records do not resurrect it")
    void releaseDeletesTheRowAndStaleRecordsDoNotResurrectIt() {
        command(10L, kill(CommandType.KILL_SWITCH_ACCOUNT).accountId(9));
        command(11L, release(KillSwitchScope.ACCOUNT).accountId(9));
        assertThat(sink.rows(KillSwitchProjection.ENTITY)).isEmpty();

        ack(KillSwitchScope.ACCOUNT, 9, true, 10L);
        ack(KillSwitchScope.ACCOUNT, 9, false, 11L);
        assertThat(sink.rows(KillSwitchProjection.ENTITY)).isEmpty();
    }

    @Test
    @DisplayName("re kill after release is unconfirmed until its own ack")
    void reKillAfterReleaseIsUnconfirmedUntilItsOwnAck() {
        command(10L, kill(CommandType.KILL_SWITCH_FIRM).firmId(7));
        ack(KillSwitchScope.FIRM, 7, true, 10L);
        command(11L, release(KillSwitchScope.FIRM).firmId(7));
        command(12L, kill(CommandType.KILL_SWITCH_FIRM).firmId(7));

        assertThat(row("FIRM:7")).containsEntry("confirmed", false).containsEntry("commandSeq", 12L);
        ack(KillSwitchScope.FIRM, 7, false, 11L);
        assertThat(row("FIRM:7")).as("older release ack ignored").containsEntry("confirmed", false);
        ack(KillSwitchScope.FIRM, 7, true, 12L);
        assertThat(row("FIRM:7")).containsEntry("confirmed", true);
    }

    @Test
    void targetsAreKeyedByScope() {
        command(10L, kill(CommandType.KILL_SWITCH_FIRM).firmId(7));
        command(11L, kill(CommandType.KILL_SWITCH_ACCOUNT).accountId(7));

        assertThat(sink.rows(KillSwitchProjection.ENTITY)).containsOnlyKeys("FIRM:7", "ACCOUNT:7");
    }

    @Test
    @DisplayName("other commands and undecodable payloads are ignored")
    void otherCommandsAndUndecodablePayloadsAreIgnored() {
        command(10L, new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue())
                .instrumentId(1).firmId(7));
        projection.commandLog().onRecord(CommandLogRecords.of(11L, new byte[] {1, 2, 3}), 11L, sink);

        assertThat(sink.rows(KillSwitchProjection.ENTITY)).isEmpty();
    }

    @Test
    @DisplayName("recovery fence and source reset clear the table")
    void recoveryFenceAndSourceResetClearTheTable() {
        command(10L, kill(CommandType.KILL_SWITCH_FIRM).firmId(7));
        projection.eventLog().onRecord(new MutableMatchingEvent().eventType(-1), 1L, sink);
        assertThat(sink.rows(KillSwitchProjection.ENTITY)).isEmpty();

        command(11L, kill(CommandType.KILL_SWITCH_FIRM).firmId(8));
        projection.commandLog().onSourceReset(OpenResult.COLD_START, sink);
        assertThat(sink.rows(KillSwitchProjection.ENTITY)).isEmpty();
    }

    @Test
    @DisplayName("text codec command log is decoded too")
    void textCodecCommandLogIsDecodedToo() {
        TextCodec text = new TextCodec();
        KillSwitchProjection textProjection = new KillSwitchProjection(text, () -> 42L);
        ByteBuffer buffer = ByteBuffer.allocate(4096);
        int length = text.encode(kill(CommandType.KILL_SWITCH_SESSION).sessionId(5), buffer, 0);

        textProjection.commandLog().onRecord(
                CommandLogRecords.of(10L, Arrays.copyOf(buffer.array(), length)), 10L, sink);

        assertThat(row("SESSION:5")).containsEntry("confirmed", false);
    }

    @Test
    @DisplayName("an ack after restoring the state confirms the row and an older ack is still ignored")
    void anAckAfterRestoringTheStateConfirmsTheRowAndAnOlderAckIsStillIgnored() {
        command(10L, kill(CommandType.KILL_SWITCH_FIRM).firmId(7));
        command(11L, release(KillSwitchScope.FIRM).firmId(7));
        command(12L, kill(CommandType.KILL_SWITCH_FIRM).firmId(7));
        KillSwitchProjection restored = new KillSwitchProjection(codec, () -> 42L);
        restored.restoreState(projection.saveState());

        restored.eventLog().onRecord(new MutableMatchingEvent().eventType(EventType.KILL_SWITCH_ACK.wireValue())
                .orderId(7).execType(KillSwitchScope.FIRM.wireValue()).fillPrice(1L).leavesQuantity(10L), 1L, sink);
        assertThat(row("FIRM:7")).as("ack of an older command").containsEntry("confirmed", false);
        restored.eventLog().onRecord(new MutableMatchingEvent().eventType(EventType.KILL_SWITCH_ACK.wireValue())
                .orderId(7).execType(KillSwitchScope.FIRM.wireValue()).fillPrice(1L).leavesQuantity(12L), 2L, sink);
        assertThat(row("FIRM:7")).containsEntry("confirmed", true);
    }

    private void command(final long seq, final MatchingCommand command) {
        ByteBuffer buffer = ByteBuffer.allocate(4096);
        int length = codec.encode(command, buffer, 0);
        CommandLogRecord record = CommandLogRecords.of(seq, Arrays.copyOf(buffer.array(), length));
        projection.commandLog().onRecord(record, seq, sink);
    }

    private void ack(final KillSwitchScope scope, final int id, final boolean blocked, final long commandSeq) {
        projection.eventLog().onRecord(new MutableMatchingEvent().eventType(EventType.KILL_SWITCH_ACK.wireValue())
                .orderId(id).execType(scope.wireValue()).fillPrice(blocked ? 1L : 0L)
                .leavesQuantity(commandSeq), commandSeq, sink);
    }

    private Map<String, Object> row(final String key) {
        return sink.row(KillSwitchProjection.ENTITY, key).orElseThrow().fields();
    }

    private static MutableMatchingCommand kill(final CommandType type) {
        return new MutableMatchingCommand().commandType(type.wireValue()).instrumentId(-1);
    }

    private static MutableMatchingCommand release(final KillSwitchScope scope) {
        return new MutableMatchingCommand().commandType(CommandType.KILL_SWITCH_RELEASE.wireValue())
                .instrumentId(-1).quantity(scope.wireValue());
    }
}
