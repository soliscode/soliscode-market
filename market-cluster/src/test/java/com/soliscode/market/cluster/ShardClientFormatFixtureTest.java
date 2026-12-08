/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.codecs.MessageHeaderDecoder;
import io.aeron.cluster.codecs.SessionMessageHeaderDecoder;
import io.aeron.logbuffer.Header;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0616: the ingress entries that a shard's client writes, read back from a one-member cluster's
/// log, compared with those that master's client wrote (`src/test/resources/t0616/client.txt`). The
/// harness of [ShardFormatFixtureTest] writes its ingress by hand, so only a real client shows the
/// client's bytes.
///
/// The client sends some entries again on a timer (a proposal until it is answered, an open, its
/// outbox when an acknowledgement is late), so one entry is kept for each request: the first
/// proposal, the first open, and each numbered request at its first occurrence. The fields that
/// change between runs are masked: the header's epoch, the proposal's number and the open's token.
@Tag("cluster-spike")
class ShardClientFormatFixtureTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final Path FIXTURE = Path.of("src/test/resources/t0616/client.txt");
    private static final int PRODUCER = 1;

    @Test
    @DisplayName("T-0616: the client's ingress entries are master's, byte for byte")
    void theClientWritesMastersBytes() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("t0616-client-format"), 1,
                new SpikeVenue(4, 1 << 10), "backoff", 2_000, 1 << 10)) {
            cluster.awaitLeader(TIMEOUT);
            // Closed before the cluster, failed or not: a client left open outlives the client driver,
            // and Aeron's default error handler ends the process when its driver times out.
            try (ClusterCommandClient client = cluster.client(PRODUCER, (request, outcome, command) -> { })) {
                Runnable work = client::poll;
                SpikeCluster.await(() -> client.incarnation() != 0L, TIMEOUT, work, "the shard's incarnation");
                byte[] block = block(ClientBlock.TYPE_ORDER, 4_242L, 12);
                byte[] suspended = block(ClientBlock.TYPE_SUSPENDED, 4_243L, 30);
                send(() -> client.sendSession(true, 5, "SENDER-1", 11L), work);
                send(() -> client.send(order(4_242L, 0, 900L), block, block.length, 12L), work);
                send(() -> client.send(order(4_244L, 1, 1_100L)), work);
                send(() -> client.sendSuspended(suspended, suspended.length, 13L), work);
                send(() -> client.sendSuspendedEnd(4_243L, ClusterProtocol.END_CANCELLED, "CXL-1", 14L), work);
                send(client::sendAlive, work);
                send(() -> client.sendCollar(1, 250, 0), work);
                send(() -> client.sendSession(false, 5, "SENDER-1", 15L), work);
                SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the acknowledgements");
            }

            List<String> lines = new ArrayList<>();
            try (AeronArchive archive = cluster.archive(0)) {
                MemberArchive reader = MemberArchive.ofClient(archive.context().aeron(), archive,
                        cluster.replayChannel(0), 4343);
                try {
                    long log = MatchingClusterClientBlockTest.logRecording(cluster, 0);
                    Entries entries = new Entries();
                    reader.replay(log, 0L, archive.getRecordingPosition(log), entries);
                    lines.addAll(entries.firsts.values());
                    lines.addAll(entries.numbered.values());
                } finally {
                    reader.close();
                }
            }
            assertThat(lines).as("a proposal, an open and the eight numbered requests").hasSize(10);
            ShardFormatFixtureTest.compareWithFixture(FIXTURE, lines);
        }
    }

    private static void send(final java.util.function.LongSupplier sent, final Runnable work) {
        SpikeCluster.await(() -> sent.getAsLong() > 0, TIMEOUT, work, "room");
    }

    private static MutableMatchingCommand order(final long orderId, final int side, final long price) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(5)
                .instrumentId(1).orderId(orderId).side(side).orderType(2).price(price).quantity(3).accountId(1)
                .firmId(1).clOrdId("");
    }

    private static byte[] block(final int type, final long orderId, final int clOrdIdLength) {
        ClientBlock block = new ClientBlock();
        OrderContext order = new OrderContext(orderId, "C".repeat(clOrdIdLength), 1, 1, 0, 2, 0, 100L, 10L, 0L, 0L,
                1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(block.encode(type, order, null, null, null)).isTrue();
        return java.util.Arrays.copyOf(block.bytes(), block.length());
    }

    /// The client's entries of the log, one for each request, masked.
    private static final class Entries implements MemberArchive.Fragments {
        final Map<Integer, String> firsts = new TreeMap<>();
        final Map<Long, String> numbered = new TreeMap<>();
        private final MessageHeaderDecoder messageHeader = new MessageHeaderDecoder();

        @Override
        public boolean onMessage(final DirectBuffer buffer, final int offset, final int length, final Header header) {
            messageHeader.wrap(buffer, offset);
            if (messageHeader.schemaId() != MessageHeaderDecoder.SCHEMA_ID
                    || messageHeader.templateId() != SessionMessageHeaderDecoder.TEMPLATE_ID) {
                return true;
            }
            int at = offset + AeronCluster.SESSION_HEADER_LENGTH;
            int size = length - AeronCluster.SESSION_HEADER_LENGTH;
            if (buffer.getInt(at + ClusterProtocol.PRODUCER_OFFSET) != PRODUCER) {
                return true;
            }
            byte[] entry = new byte[size];
            buffer.getBytes(at, entry);
            int kind = ClusterProtocol.kindOf(buffer.getInt(at + ClusterProtocol.KIND_OFFSET));
            long request = buffer.getLong(at + ClusterProtocol.REQUEST_OFFSET);
            java.util.Arrays.fill(entry, ClusterProtocol.EPOCH_OFFSET, ClusterProtocol.EPOCH_OFFSET + Integer.BYTES,
                    (byte) 0);
            if (kind == ClusterProtocol.INCARNATION || kind == ClusterProtocol.OPEN_EPOCH) {
                java.util.Arrays.fill(entry, ClusterProtocol.HEADER_LENGTH, ClusterProtocol.HEADER_LENGTH + Long.BYTES,
                        (byte) 0);
                firsts.putIfAbsent(kind, "kind " + kind + " " + ShardFormatFixtureTest.hex(entry, entry.length));
            } else if (request > 0L) {
                numbered.putIfAbsent(request, "request " + request + " "
                        + ShardFormatFixtureTest.hex(entry, entry.length));
            }
            return true;
        }
    }
}
