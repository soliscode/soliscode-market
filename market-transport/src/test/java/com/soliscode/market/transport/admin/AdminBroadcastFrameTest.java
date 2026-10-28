package com.soliscode.market.transport.admin;

import java.util.List;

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
    void roundtrips_longEntry() {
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
    void roundtrips_doubleEntry() {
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
    void roundtrips_multipleTypedEntries() {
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
    void absentEntry_reportsIsAbsent() {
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
    void decode_rejectsBadMagic() {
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
    void decode_refusesAVersion1Record() {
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
    void encode_rejectsEmptyEntries() {
        byte[] buf = new byte[256];
        assertThatThrownBy(() -> AdminBroadcastFrame.encode(
                buf, UPDATE, 0L, 0L, "x", List.of(), "r", List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("entries");
    }

    @Test
    void entry_typeMismatchThrows() {
        AdminBroadcastFrame.Entry e = new AdminBroadcastFrame.Entry(
                "k",
                AdminBroadcastFrame.TypeTag.LONG,
                AdminBroadcastFrame.encodeLong(1L));
        assertThatThrownBy(e::asBoolean).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(e::asString).isInstanceOf(IllegalStateException.class);
        assertThat(e.asLong()).isEqualTo(1L);
    }

    @Test
    void principalRoles_commaJoined() {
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
