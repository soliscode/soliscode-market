/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.VenueCommandIds;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0616: the bytes that a matching shard's service writes (its output records, its snapshot and
/// the replies it offers its client's session) for a fixed workload, compared with the bytes that
/// master wrote before the shard was made generic (`src/test/resources/t0616/service.txt`). Write and
/// read move together in a round trip, so only a fixture recorded by another build can show a
/// format that changed. Run with `-Dt0616.record=true` to record the fixture again: only when a
/// format is meant to change, and with its version raised.
@Tag("unit")
class ShardFormatFixtureTest extends ClusteredServiceHarness {

    static final String RECORD = "t0616.record";
    private static final Path FIXTURE = Path.of("src/test/resources/t0616/service.txt");

    @Test
    @DisplayName("T-0616: the output records, the snapshot and the replies are master's, byte for byte")
    void theServiceWritesMastersBytes() {
        session.capture = true;
        Member member = new Member(new int[] {MOVING, STAYING});
        long request = 0L;

        ingress.putInt(ClusterProtocol.HEADER_LENGTH, 1);
        ingress.putInt(ClusterProtocol.HEADER_LENGTH + 4, 250);
        ingress.putInt(ClusterProtocol.HEADER_LENGTH + 8, 0);
        member.send(ClusterProtocol.COLLAR, ++request, 12);
        member.send(ClusterProtocol.SESSION_LOGON, ++request, body(ClusterProtocol.SESSION_LOGON));
        command(member, ++request, order(MOVING, 0, 100));
        command(member, ++request, order(MOVING, 1, 100));
        command(member, ++request, order(STAYING, 0, 90));
        byte[] block = block(ClientBlock.TYPE_ORDER, ClientBlock.MIN_LENGTH + 24);
        commandWithBlock(member, ++request, order(STAYING, 1, 95), block, block.length);
        byte[] suspended = block(ClientBlock.TYPE_SUSPENDED, ClientBlock.MIN_LENGTH + 40);
        suspended(member, ++request, suspended, suspended.length);
        member.send(ClusterProtocol.SUSPENDED_END, ++request, end("CXL-1"));
        long resting = nextOrderId - 2;
        command(member, ++request, new MutableMatchingCommand().commandType(CommandType.CANCEL.wireValue())
                .sessionId(1).instrumentId(STAYING).orderId(resting).side(0).firmId(1).clOrdId(""));
        command(member, ++request, new MutableMatchingCommand()
                .commandType(CommandType.KILL_SWITCH_ACCOUNT.wireValue()).instrumentId(-1).accountId(42)
                .orderId(VenueCommandIds.of(PRODUCER, 1)).clOrdId(""));
        command(member, ++request, new MutableMatchingCommand()
                .commandType(CommandType.KILL_SWITCH_ACCOUNT.wireValue()).instrumentId(-1).accountId(42)
                .orderId(VenueCommandIds.of(PRODUCER, 1)).clOrdId(""));
        member.send(ClusterProtocol.ALIVE, ++request, 0);
        member.send(ClusterProtocol.ALIVE, request, 0);
        member.send(ClusterProtocol.ALIVE, request + 2, 0);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 77L);
        member.control(ClusterProtocol.BOOK_REFRESH, 8);
        replay(member, 1L, 3L);
        member.control(99, 4);
        member.send(ClusterProtocol.SESSION_LOGOFF, ++request, body(ClusterProtocol.SESSION_LOGOFF));

        List<String> lines = new ArrayList<>();
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        for (long number = 1L; number <= member.service.eventNumber(); number++) {
            int length = member.service.outputRecord(number, record);
            lines.add("record " + number + " " + hex(record.byteArray(), length));
        }
        byte[] snapshot = member.service.snapshotState();
        lines.add("snapshot " + hex(snapshot, snapshot.length));
        for (int i = 0; i < session.replies.size(); i++) {
            byte[] reply = session.replies.get(i);
            lines.add("reply " + (i + 1) + " " + hex(reply, reply.length));
        }

        assertThat(lines).as("the workload writes records, a snapshot and replies").hasSizeGreaterThan(20);
        compareWithFixture(FIXTURE, lines);
    }

    static String hex(final byte[] bytes, final int length) {
        return HexFormat.of().formatHex(bytes, 0, length);
    }

    /// Compares lines with a fixture, or records them as the fixture under `-Dt0616.record=true`.
    static void compareWithFixture(final Path fixture, final List<String> lines) {
        try {
            if (Boolean.getBoolean(RECORD)) {
                Files.createDirectories(fixture.getParent());
                Files.write(fixture, lines, StandardCharsets.US_ASCII);
                return;
            }
            assertThat(lines).as("the bytes recorded on master in " + fixture)
                    .containsExactlyElementsOf(Files.readAllLines(fixture, StandardCharsets.US_ASCII));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
