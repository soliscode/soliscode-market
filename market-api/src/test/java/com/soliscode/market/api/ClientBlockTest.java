/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Arrays;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0520: the client block's layout, its limits and what a reader refuses.
@Tag("unit")
class ClientBlockTest {

    private static final int VERSION_OFFSET = 0;
    private static final int TYPE_OFFSET = 2;
    private static final int LENGTH_OFFSET = 4;

    private static OrderContext order(final String clOrdId, final String expireDate) {
        return new OrderContext(0x1122334455667788L, clOrdId, 7, 9, 1, 2, 6, 1_234_500L, 100L, 10L, 5L, 41, 42,
                1_700_000_000_000L, 1_700_000_000_123_456_789L, expireDate, 990_000L, (byte) 0x83, -3, 1_250_000L,
                0b10110);
    }

    private static byte[] copy(final ClientBlock block) {
        return Arrays.copyOf(block.bytes(), block.length());
    }

    @Test
    void anOrderIsReadBackWithEveryNumberAndText() {
        ClientBlock block = new ClientBlock();
        OrderContext sent = order("CL-1", "20261231");

        assertThat(block.encode(ClientBlock.TYPE_ORDER, sent, "ACC-9", "FIRM_A", "6 S")).isTrue();
        byte[] bytes = copy(block);
        ClientBlock.Order read = ClientBlock.decode(bytes, 0, bytes.length);

        assertThat(read.type()).isEqualTo(ClientBlock.TYPE_ORDER);
        assertThat(read.order()).isEqualTo(sent);
        assertThat(read.account()).isEqualTo("ACC-9");
        assertThat(read.senderCompId()).isEqualTo("FIRM_A");
        assertThat(read.execInstText()).isEqualTo("6 S");
        assertThat(ClientBlock.version(bytes, 0)).isEqualTo(ClientBlock.VERSION);
    }

    @Test
    void aBlockIsReadAtAnOffsetInsideAnEntry() {
        ClientBlock block = new ClientBlock();
        block.encode(ClientBlock.TYPE_SUSPENDED, order("CL-2", null), null, null, null);
        byte[] entry = new byte[184 + block.length()];
        System.arraycopy(block.bytes(), 0, entry, 184, block.length());

        ClientBlock.Order read = ClientBlock.decode(entry, 184, block.length());

        assertThat(read.type()).isEqualTo(ClientBlock.TYPE_SUSPENDED);
        assertThat(read.order().clOrdId()).isEqualTo("CL-2");
    }

    @Test
    void aTextTheOrderDoesNotHaveIsNotAnEmptyText() {
        ClientBlock block = new ClientBlock();
        block.encode(ClientBlock.TYPE_ORDER, order("C", null), "", null, null);
        byte[] bytes = copy(block);

        ClientBlock.Order read = ClientBlock.decode(bytes, 0, bytes.length);

        assertThat(read.account()).isEmpty();
        assertThat(read.order().expireDate()).isNull();
        assertThat(read.senderCompId()).isNull();
        assertThat(read.execInstText()).isNull();
        assertThat(bytes).hasSize(ClientBlock.MIN_LENGTH + 1);
    }

    @Test
    void textsLongerThan255BytesAreKeptWhole() {
        String clOrdId = "C".repeat(300);
        String account = "A".repeat(300);
        ClientBlock block = new ClientBlock();

        assertThat(block.encode(ClientBlock.TYPE_ORDER, order(clOrdId, null), account, "S", null)).isTrue();
        byte[] bytes = copy(block);
        ClientBlock.Order read = ClientBlock.decode(bytes, 0, bytes.length);

        assertThat(read.order().clOrdId()).isEqualTo(clOrdId);
        assertThat(read.account()).isEqualTo(account);
    }

    @Test
    void aBlockOfExactlyTheLimitIsMadeAndOneByteMoreIsNot() {
        int room = ClientBlock.MAX_LENGTH - ClientBlock.MIN_LENGTH;
        ClientBlock block = new ClientBlock();

        assertThat(block.encode(ClientBlock.TYPE_ORDER, order("C".repeat(room), null), null, null, null)).isTrue();
        assertThat(block.length()).isEqualTo(ClientBlock.MAX_LENGTH);

        assertThat(block.encode(ClientBlock.TYPE_ORDER, order("C".repeat(room + 1), null), null, null, null))
                .isFalse();
        assertThat(block.length()).as("a block that was not made is empty").isZero();
        assertThat(block.encode(ClientBlock.TYPE_ORDER, order("C", null), null, null, "X".repeat(room)))
                .as("the last text does not fit").isFalse();
    }

    @Test
    void aTextIsNeverRefusedForItsCharacters() {
        ClientBlock block = new ClientBlock();
        // A decoder can give the byte 0xE9 as the char 0xFFE9 (a sign extended), or as U+FFFD when it
        // decodes as ASCII; a caller can give any character.
        String signExtended = "CAF" + (char) (byte) 0xE9;
        String replaced = "CAF" + (char) 0xFFFD;
        String wide = "Z" + (char) 0x0141 + (char) 0xE9;

        assertThat(block.encode(ClientBlock.TYPE_ORDER, order("C", null), signExtended, replaced, wide)).isTrue();
        byte[] bytes = copy(block);
        ClientBlock.Order read = ClientBlock.decode(bytes, 0, bytes.length);

        assertThat(read.account()).as("the client's byte, read as ISO-8859-1").isEqualTo("CAF" + (char) 0xE9);
        assertThat(read.senderCompId()).as("a byte that the decoder lost").isEqualTo("CAF?");
        assertThat(read.execInstText()).isEqualTo("Z?" + (char) 0xE9);
    }

    @Test
    void anotherVersionIsRefused() {
        byte[] bytes = minimal();
        bytes[VERSION_OFFSET] = 2;

        assertThatThrownBy(() -> ClientBlock.decode(bytes, 0, bytes.length))
                .isInstanceOfSatisfying(ClientBlock.RefusedException.class,
                        e -> assertThat(e.refusal()).isEqualTo(ClientBlock.Refusal.UNKNOWN_VERSION))
                .hasMessageContaining("version 2");
    }

    @Test
    void theTypeKeptForTheCancelOfASuspendedOrderIsRefused() {
        byte[] bytes = minimal();
        bytes[TYPE_OFFSET] = ClientBlock.TYPE_SUSPENDED_CANCEL;

        assertThatThrownBy(() -> ClientBlock.decode(bytes, 0, bytes.length))
                .isInstanceOfSatisfying(ClientBlock.RefusedException.class,
                        e -> assertThat(e.refusal()).isEqualTo(ClientBlock.Refusal.UNKNOWN_TYPE))
                .hasMessageContaining("type 3");
    }

    @Test
    void aLengthThatDisagreesWithTheEntryIsRefused() {
        byte[] bytes = minimal();
        byte[] longer = Arrays.copyOf(bytes, bytes.length + 4);
        byte[] lying = bytes.clone();
        lying[LENGTH_OFFSET] = (byte) (bytes.length - 1);

        assertBadLength(longer, longer.length, "says");
        assertBadLength(lying, lying.length, "says");
        assertBadLength(bytes, ClientBlock.MIN_LENGTH - 1, "shortest");
    }

    @Test
    void textsThatRunPastTheEndOrStopBeforeItAreRefused() {
        ClientBlock block = new ClientBlock();
        block.encode(ClientBlock.TYPE_ORDER, order("CLORD", null), null, null, null);
        byte[] bytes = copy(block);
        int clOrdIdLength = ClientBlock.MIN_LENGTH - 5 * Short.BYTES;

        byte[] tooLong = bytes.clone();
        tooLong[clOrdIdLength] = 100;
        assertBadLength(tooLong, tooLong.length, "runs past");

        byte[] tooShort = bytes.clone();
        tooShort[clOrdIdLength] = 1;
        assertBadLength(tooShort, tooShort.length, "past its end");

        byte[] spare = bytes.clone();
        spare[clOrdIdLength] = 3;
        spare[clOrdIdLength + 5] = 0;
        spare[clOrdIdLength + 6] = 0;
        assertBadLength(spare, spare.length, "after its last text");

        byte[] noClOrdId = minimal();
        noClOrdId[clOrdIdLength] = (byte) 0xFF;
        noClOrdId[clOrdIdLength + 1] = (byte) 0xFF;
        assertBadLength(Arrays.copyOf(noClOrdId, noClOrdId.length - 1), noClOrdId.length - 1, "");
    }

    private static void assertBadLength(final byte[] bytes, final int available, final String message) {
        assertThatThrownBy(() -> ClientBlock.decode(bytes, 0, available))
                .isInstanceOfSatisfying(ClientBlock.RefusedException.class,
                        e -> assertThat(e.refusal()).isEqualTo(ClientBlock.Refusal.BAD_LENGTH))
                .hasMessageContaining(message);
    }

    private static byte[] minimal() {
        ClientBlock block = new ClientBlock();
        block.encode(ClientBlock.TYPE_ORDER, order("C", null), null, null, null);
        return copy(block);
    }
}
