/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.admin;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit coverage for `AdminBroadcastFrame` — the Feature 031 Phase 2
/// binary codec for admin broadcast records.
@Tag("unit")
class AdminBroadcastFrameTest {

    private static final byte UPDATE = 0x41; // arbitrary command type

    @Test
    @DisplayName("roundtrips long entry")
    void roundtripsLongEntry() {
        byte[] buf = new byte[1024];
        int len = AdminBroadcastFrame.encode(
                buf, UPDATE, 7L, 1_234_000_000_000L,
                "alice", List.of("RISK_ADMIN"), "raise for EOD",
                List.of(new AdminBroadcastFrame.Entry(
                        "risk.max-order-notional",
                        AdminBroadcastFrame.TypeTag.LONG,
                        AdminBroadcastFrame.encodeLong(5_000_000_000L))));

        AdminBroadcastFrame.Decoded decoded =
                AdminBroadcastFrame.decode(buf, 0, len);

        assertThat(decoded.commandType()).isEqualTo(UPDATE);
        assertThat(decoded.correlationId()).isEqualTo(7L);
        assertThat(decoded.wallClockNanos()).isEqualTo(1_234_000_000_000L);
        assertThat(decoded.principalName()).isEqualTo("alice");
        assertThat(decoded.principalRoles()).containsExactly("RISK_ADMIN");
        assertThat(decoded.reason()).isEqualTo("raise for EOD");
        assertThat(decoded.entries()).hasSize(1);
        AdminBroadcastFrame.Entry e = decoded.entries().get(0);
        assertThat(e.keyName()).isEqualTo("risk.max-order-notional");
        assertThat(e.typeTag()).isEqualTo(AdminBroadcastFrame.TypeTag.LONG);
        assertThat(e.asLong()).isEqualTo(5_000_000_000L);
    }

    @Test
    @DisplayName("roundtrips double entry")
    void roundtripsDoubleEntry() {
        byte[] buf = new byte[1024];
        int len = AdminBroadcastFrame.encode(
                buf, UPDATE, 9L, 1L,
                "alice", List.of("VENUE_OPERATOR"), "tighten OTR",
                List.of(new AdminBroadcastFrame.Entry(
                        "rate-limit.otr.max-ratio",
                        AdminBroadcastFrame.TypeTag.DOUBLE,
                        AdminBroadcastFrame.encodeDouble(1.5))));

        AdminBroadcastFrame.Decoded decoded =
                AdminBroadcastFrame.decode(buf, 0, len);

        AdminBroadcastFrame.Entry e = decoded.entries().get(0);
        assertThat(e.typeTag()).isEqualTo(AdminBroadcastFrame.TypeTag.DOUBLE);
        assertThat(e.asDouble()).isEqualTo(1.5);
    }

    @Test
    @DisplayName("roundtrips multiple typed entries")
    void roundtripsMultipleTypedEntries() {
        byte[] buf = new byte[2048];
        int len = AdminBroadcastFrame.encode(
                buf, UPDATE, 1L, 0L,
                "bob", List.of("VENUE_OPERATOR"), "batch update",
                List.of(
                        new AdminBroadcastFrame.Entry(
                                "key.long",
                                AdminBroadcastFrame.TypeTag.LONG,
                                AdminBroadcastFrame.encodeLong(42L)),
                        new AdminBroadcastFrame.Entry(
                                "key.int",
                                AdminBroadcastFrame.TypeTag.INTEGER,
                                AdminBroadcastFrame.encodeInteger(99)),
                        new AdminBroadcastFrame.Entry(
                                "key.bool",
                                AdminBroadcastFrame.TypeTag.BOOLEAN,
                                AdminBroadcastFrame.encodeBoolean(true)),
                        new AdminBroadcastFrame.Entry(
                                "key.str",
                                AdminBroadcastFrame.TypeTag.STRING,
                                AdminBroadcastFrame.encodeString("hello"))));

        AdminBroadcastFrame.Decoded decoded =
                AdminBroadcastFrame.decode(buf, 0, len);
        assertThat(decoded.entries()).hasSize(4);
        assertThat(decoded.entries().get(0).asLong()).isEqualTo(42L);
        assertThat(decoded.entries().get(1).asInteger()).isEqualTo(99);
        assertThat(decoded.entries().get(2).asBoolean()).isTrue();
        assertThat(decoded.entries().get(3).asString()).isEqualTo("hello");
    }

    @Test
    @DisplayName("absent entry reports is absent")
    void absentEntryReportsIsAbsent() {
        byte[] buf = new byte[256];
        int len = AdminBroadcastFrame.encode(
                buf, (byte) 0x42, 2L, 0L,
                "carol", List.of(), "reset",
                List.of(new AdminBroadcastFrame.Entry(
                        "risk.max-order-notional",
                        AdminBroadcastFrame.TypeTag.ABSENT,
                        new byte[0])));
        AdminBroadcastFrame.Decoded d = AdminBroadcastFrame.decode(buf, 0, len);
        assertThat(d.entries().get(0).isAbsent()).isTrue();
    }

    @Test
    @DisplayName("decode rejects bad magic")
    void decodeRejectsBadMagic() {
        byte[] buf = new byte[26];
        buf[0] = 'X';
        buf[1] = 'Y';
        buf[2] = 'Z';
        buf[3] = 'W';
        assertThatThrownBy(() -> AdminBroadcastFrame.decode(buf, 0, 26))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("magic");
    }

    /// T-0290 (ADR 046): a version 1 record holds prices at 4 decimals and is refused, not misread.
    @Test
    @DisplayName("decode refuses a version 1 record")
    void decodeRefusesAVersion1Record() {
        byte[] buf = new byte[1024];
        int len = AdminBroadcastFrame.encode(buf, UPDATE, 7L, 1L, "alice", List.of(), "",
                List.of(new AdminBroadcastFrame.Entry("risk.max-order-notional", AdminBroadcastFrame.TypeTag.LONG,
                        AdminBroadcastFrame.encodeLong(5L))));
        assertThat(buf[4]).isEqualTo(AdminBroadcastFrame.VERSION);
        buf[4] = 1;
        assertThatThrownBy(() -> AdminBroadcastFrame.decode(buf, 0, len))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("version 1 holds prices at 4 decimals");
    }

    @Test
    @DisplayName("encode rejects empty entries")
    void encodeRejectsEmptyEntries() {
        byte[] buf = new byte[256];
        assertThatThrownBy(() -> AdminBroadcastFrame.encode(
                buf, UPDATE, 0L, 0L, "x", List.of(), "r", List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("entries");
    }

    @Test
    @DisplayName("entry type mismatch throws")
    void entryTypeMismatchThrows() {
        AdminBroadcastFrame.Entry e = new AdminBroadcastFrame.Entry(
                "k",
                AdminBroadcastFrame.TypeTag.LONG,
                AdminBroadcastFrame.encodeLong(1L));
        assertThatThrownBy(e::asBoolean).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(e::asString).isInstanceOf(IllegalStateException.class);
        assertThat(e.asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("encode writes a missing principal, roles, reason and value as empty")
    void encodeWritesMissingTextAsEmpty() {
        byte[] buf = new byte[256];
        int len = AdminBroadcastFrame.encode(buf, UPDATE, 3L, 4L, null, null, null,
                List.of(new AdminBroadcastFrame.Entry("k", AdminBroadcastFrame.TypeTag.ABSENT, null)));
        AdminBroadcastFrame.Decoded d = AdminBroadcastFrame.decode(buf, 0, len);
        assertThat(d.principalName()).isEmpty();
        assertThat(d.principalRoles()).isEmpty();
        assertThat(d.reason()).isEmpty();
        assertThat(d.entries().get(0).valueBytes()).isEmpty();
        assertThat(d.correlationId()).isEqualTo(3L);
    }

    @Test
    @DisplayName("encode refuses a missing buffer, missing entries and too many entries")
    void encodeRefusesBadArguments() {
        List<AdminBroadcastFrame.Entry> one = List.of(new AdminBroadcastFrame.Entry(
                "k", AdminBroadcastFrame.TypeTag.LONG, AdminBroadcastFrame.encodeLong(1L)));
        assertThatThrownBy(() -> AdminBroadcastFrame.encode(null, UPDATE, 0L, 0L, "x", List.of(), "r", one))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("dst is required");
        assertThatThrownBy(() -> AdminBroadcastFrame.encode(new byte[16], UPDATE, 0L, 0L, "x", List.of(), "r",
                null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("entries must not be empty");
        List<AdminBroadcastFrame.Entry> many = java.util.Collections.nCopies(0x10000, one.get(0));
        assertThatThrownBy(() -> AdminBroadcastFrame.encode(new byte[16], UPDATE, 0L, 0L, "x", List.of(), "r",
                many))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("too many entries: 65536");
    }

    @Test
    @DisplayName("encode refuses a value over 65535 bytes and a record over the maximum")
    void encodeRefusesOversizedValueAndRecord() {
        byte[] buf = new byte[3 * AdminBroadcastFrame.MAX_RECORD_BYTES];
        List<AdminBroadcastFrame.Entry> huge = List.of(new AdminBroadcastFrame.Entry(
                "k", AdminBroadcastFrame.TypeTag.STRING, new byte[0x10000]));
        assertThatThrownBy(() -> AdminBroadcastFrame.encode(buf, UPDATE, 0L, 0L, "x", List.of(), "r", huge))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("entry value too large: 65536");
        AdminBroadcastFrame.Entry big = new AdminBroadcastFrame.Entry(
                "k", AdminBroadcastFrame.TypeTag.STRING, new byte[0xFFFF]);
        assertThatThrownBy(() -> AdminBroadcastFrame.encode(buf, UPDATE, 0L, 0L, "x", List.of(), "r",
                List.of(big, big)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith("record too large: ");
    }

    @Test
    @DisplayName("decode refuses a missing buffer, a wrong length and an unknown version")
    void decodeRefusesStructuralViolations() {
        assertThatThrownBy(() -> AdminBroadcastFrame.decode(null, 0, 26))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("src is required");
        assertThatThrownBy(() -> AdminBroadcastFrame.decode(new byte[16], 0, AdminBroadcastFrame.MAX_RECORD_BYTES + 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith("record too large: ");
        assertThatThrownBy(() -> AdminBroadcastFrame.decode(new byte[16], 0, 25))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("record too small: 25");
        byte[] buf = new byte[256];
        int len = AdminBroadcastFrame.encode(buf, UPDATE, 0L, 0L, "x", List.of(), "r",
                List.of(new AdminBroadcastFrame.Entry("k", AdminBroadcastFrame.TypeTag.LONG,
                        AdminBroadcastFrame.encodeLong(1L))));
        buf[4] = (byte) (AdminBroadcastFrame.VERSION + 1);
        assertThatThrownBy(() -> AdminBroadcastFrame.decode(buf, 0, len))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("unsupported version: " + (AdminBroadcastFrame.VERSION + 1));
    }

    @Test
    @DisplayName("principal roles comma joined")
    void principalRolesCommaJoined() {
        byte[] buf = new byte[512];
        int len = AdminBroadcastFrame.encode(
                buf, UPDATE, 0L, 0L,
                "p", List.of("ROLE_A", "ROLE_B", "FIRM_ADMIN:42"),
                "test",
                List.of(new AdminBroadcastFrame.Entry(
                        "k", AdminBroadcastFrame.TypeTag.LONG,
                        AdminBroadcastFrame.encodeLong(0L))));
        AdminBroadcastFrame.Decoded d = AdminBroadcastFrame.decode(buf, 0, len);
        assertThat(d.principalRoles()).containsExactly("ROLE_A", "ROLE_B", "FIRM_ADMIN:42");
    }
}
