/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Arrays;

import org.junit.jupiter.api.DisplayName;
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
        assertThat(bytes[VERSION_OFFSET]).as("T-0543: this release writes version 2").isEqualTo((byte) 2);
        bytes[VERSION_OFFSET] = 3;

        assertThatThrownBy(() -> ClientBlock.decode(bytes, 0, bytes.length))
                .isInstanceOfSatisfying(ClientBlock.RefusedException.class,
                        e -> assertThat(e.refusal()).isEqualTo(ClientBlock.Refusal.UNKNOWN_VERSION))
                .hasMessageContaining("version 3").hasMessageContaining("reads version 2");
    }

    @Test
    @DisplayName("T-0543: a block of version 1, which has no counted value, is refused, never read out of place")
    void aBlockOfTheVersionBeforeIsRefused() {
        byte[] bytes = minimal();
        bytes[VERSION_OFFSET] = 1;

        assertThat(ClientBlock.version(bytes, 0)).isEqualTo(1);
        assertThatThrownBy(() -> ClientBlock.decode(bytes, 0, bytes.length))
                .isInstanceOfSatisfying(ClientBlock.RefusedException.class,
                        e -> assertThat(e.refusal()).isEqualTo(ClientBlock.Refusal.UNKNOWN_VERSION))
                .hasMessageContaining("version 1").hasMessageContaining("reads version 2");
    }

    @Test
    @DisplayName("T-0543: peg values set after the block is encoded are read back, and move no other field")
    void thePegValuesSetAfterwardsAreReadBack() {
        ClientBlock block = new ClientBlock();
        OrderContext plain = order("CL-1", null);
        block.encode(ClientBlock.TYPE_REPLACE, plain, "ACC", "FIRM_A", null);
        byte[] before = copy(block);

        block.peg((byte) 3, -25, 123_456_789L);

        byte[] after = copy(block);
        OrderContext read = ClientBlock.decode(after, 0, after.length).order();
        assertThat(read.pegType()).isEqualTo((byte) 3);
        assertThat(read.pegOffset()).isEqualTo(-25);
        assertThat(read.pegLimitPrice()).isEqualTo(123_456_789L);
        assertThat(after).hasSameSizeAs(before);
        block.peg(plain.pegType(), plain.pegOffset(), plain.pegLimitPrice());
        assertThat(copy(block)).as("with the order's own values again, the block is as it was").isEqualTo(before);
    }

    @Test
    @DisplayName("T-0543: the counted value is 0 until it is set, is read back, and a new order in the block clears it")
    void theCountedValueIsReadBack() {
        ClientBlock block = new ClientBlock();
        block.encode(ClientBlock.TYPE_ORDER, order("CL-1", null), "ACC", "FIRM_A", null);
        byte[] unset = copy(block);
        assertThat(ClientBlock.decode(unset, 0, unset.length).counted()).isZero();

        block.counted(1_234_567_890_123L);
        byte[] set = copy(block);
        ClientBlock.Order read = ClientBlock.decode(set, 0, set.length);
        assertThat(read.counted()).isEqualTo(1_234_567_890_123L);
        assertThat(read.order()).as("the counted value moves no other field").isEqualTo(order("CL-1", null));
        assertThat(read.account()).isEqualTo("ACC");
        assertThat(read.senderCompId()).isEqualTo("FIRM_A");
        assertThat(set).hasSameSizeAs(unset);

        block.encode(ClientBlock.TYPE_ORDER, order("CL-2", null), null, null, null);
        byte[] next = copy(block);
        assertThat(ClientBlock.decode(next, 0, next.length).counted()).as("not the order before's").isZero();
    }

    @Test
    @DisplayName("T-0543: a replace's block is read back with its type, and the limits are a header of 28 bytes' ones")
    void aReplacesBlockIsReadBack() {
        ClientBlock block = new ClientBlock();
        OrderContext after = order("CL-REPLACED", "20261231");
        assertThat(block.encode(ClientBlock.TYPE_REPLACE, after, "ACC-9", "FIRM_A", "6")).isTrue();
        block.counted(42L);
        byte[] bytes = copy(block);

        ClientBlock.Order read = ClientBlock.decode(bytes, 0, bytes.length);
        assertThat(read.type()).isEqualTo(ClientBlock.TYPE_REPLACE);
        assertThat(read.order()).isEqualTo(after);
        assertThat(read.counted()).isEqualTo(42L);
        assertThat(ClientBlock.TYPE_REPLACE).isEqualTo(4);
        assertThat(ClientBlock.VERSION).isEqualTo(2);
        assertThat(ClientBlock.MAX_LENGTH).as("an entry of 2,048 bytes less its header of 28 and the command's 164")
                .isEqualTo(1856);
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

    private static String text(final int... chars) {
        StringBuilder text = new StringBuilder();
        for (final int c : chars) {
            text.append((char) c);
        }
        return text.toString();
    }

    @Test
    @DisplayName("T-0513: a text of characters up to U+00FF is given back as the same String")
    void aTextOfOneByteCharactersIsGivenBackAsItIs() {
        String sent = text('C', 'L', '-', 0x00E9, 0x00FF, '-', '1');

        assertThat(ClientBlock.asRead(sent)).isSameAs(sent);
        assertThat(ClientBlock.asRead("")).isEmpty();
    }

    @Test
    @DisplayName("T-0513: a lost byte (U+FFFD) and a character above U+00FF are read as '?', the rest unchanged")
    void aTextWithALostByteIsReadWithAQuestionMark() {
        assertThat(ClientBlock.asRead(text('A', 0xFFFD, 'B'))).isEqualTo("A?B");
        assertThat(ClientBlock.asRead(text(0x00E9, 0x0100, 'x', 0x20AC, 0xFF7F)))
                .isEqualTo(text(0x00E9, '?', 'x', '?', '?'));
    }

    @Test
    @DisplayName("T-0513: a sign-extended byte (U+FF80 to U+FFFC) is read as its low byte's character")
    void aSignExtendedByteIsReadAsItsLowByte() {
        assertThat(ClientBlock.asRead(text(0xFF80, 0xFFE9, 0xFFFC))).isEqualTo(text(0x0080, 0x00E9, 0x00FC));
    }

    @Test
    @DisplayName("T-0513: asRead gives what a decoder reads of the block that an encoder made of the text")
    void asReadIsWhatTheBlockGivesBack() {
        String clOrdId = text('A', 0xFFFD, 0x00E9, 0xFFE9, 0x0100, '?');
        ClientBlock block = new ClientBlock();
        block.encode(ClientBlock.TYPE_ORDER, order(clOrdId, null), null, null, null);
        byte[] bytes = copy(block);

        assertThat(ClientBlock.decode(bytes, 0, bytes.length).order().clOrdId())
                .isEqualTo(ClientBlock.asRead(clOrdId))
                .isEqualTo(text('A', '?', 0x00E9, 0x00E9, '?', '?'));
    }
}
