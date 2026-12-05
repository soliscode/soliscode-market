/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.ConfigProvider;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.TradingState;

import static org.assertj.core.api.Assertions.assertThat;

/// `AdminCommandProcessor`'s runtime config updates, its unsequenced kill switches, and the edges
/// of its bust window: fills busted since, and snapshots of both formats.
@Tag("unit")
class AdminCommandProcessorAdminTest {

    private static final long PX = 100_0000L;

    // ---- UPDATE_CONFIG ----

    @Test
    @DisplayName("an update config command sets the key to the parameter")
    void anUpdateConfigCommandSetsTheKeyToTheParameter() {
        RecordingConfig config = new RecordingConfig();
        AdminCommandProcessor processor = new AdminCommandProcessor(
                new InstrumentStateStore[0], new InstrumentProcessor[0], null, 0, config);

        processor.onCommand(1L, new Command(AdminCommandType.UPDATE_CONFIG, 0, 0, 0, 42L, "market.collar-bps"));

        assertThat(config.values).containsExactly(Map.entry("market.collar-bps", 42L));
    }

    @Test
    @DisplayName("an update config command without a key changes nothing")
    void anUpdateConfigCommandWithoutAKeyChangesNothing() {
        RecordingConfig config = new RecordingConfig();
        AdminCommandProcessor processor = new AdminCommandProcessor(
                new InstrumentStateStore[0], new InstrumentProcessor[0], null, 0, config);

        processor.onCommand(1L, new Command(AdminCommandType.UPDATE_CONFIG, 0, 0, 0, 42L, ""));

        assertThat(config.values).isEmpty();
    }

    @Test
    @DisplayName("an update config command with no config provider leaves the venue as it is")
    void anUpdateConfigCommandWithNoConfigProviderLeavesTheVenueAsItIs() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(MatchingCommandFixtures.limitBuy(1L, PX, 10));

        venue.admin.onCommand(1L, new Command(AdminCommandType.UPDATE_CONFIG, 0, 0, 0, 42L, "market.collar-bps"));

        assertThat(venue.engine().bids().orderCount()).isEqualTo(1);
        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
    }

    // ---- kill switches ----

    @Test
    @DisplayName("a session kill switch cancels that session's orders only")
    void aSessionKillSwitchCancelsThatSessionsOrdersOnly() {
        TestVenue venue = venueWithOrders();

        venue.admin.onCommand(1L, new Command(AdminCommandType.KILL_SWITCH_SESSION, 2, 0, 0, 0L, ""));

        assertThat(cancelled(venue)).containsExactly(2L);
    }

    @Test
    @DisplayName("a firm kill switch cancels that firm's orders only")
    void aFirmKillSwitchCancelsThatFirmsOrdersOnly() {
        TestVenue venue = venueWithOrders();

        venue.admin.onCommand(1L, new Command(AdminCommandType.KILL_SWITCH_FIRM, 0, 3, 0, 0L, ""));

        assertThat(cancelled(venue)).containsExactly(3L);
    }

    @Test
    @DisplayName("an account kill switch cancels that account's orders only")
    void anAccountKillSwitchCancelsThatAccountsOrdersOnly() {
        TestVenue venue = venueWithOrders();

        venue.admin.onCommand(1L, new Command(AdminCommandType.KILL_SWITCH_ACCOUNT, 0, 0, 4, 0L, ""));

        assertThat(cancelled(venue)).containsExactly(4L);
    }

    @Test
    @DisplayName("a kill switch skips an instrument slot with no processor")
    void aKillSwitchSkipsAnInstrumentSlotWithNoProcessor() {
        TestVenue venue = venueWithOrders();
        AdminCommandProcessor sparse = new AdminCommandProcessor(
                new InstrumentStateStore[0], new InstrumentProcessor[] {null, venue.processor()});

        sparse.onCommand(1L, new Command(AdminCommandType.KILL_SWITCH_SESSION, 2, 0, 0, 0L, ""));

        assertThat(cancelled(venue)).containsExactly(2L);
    }

    // ---- the bust window ----

    @Test
    @DisplayName("a fill busted since it was recorded is passed over when the window makes room")
    void aFillBustedSinceItWasRecordedIsPassedOverWhenTheWindowMakesRoom() {
        AdminCommandProcessor processor = new AdminCommandProcessor(
                new InstrumentStateStore[0], new InstrumentProcessor[0], new FillEntryPool(2), 16);
        processor.recordFill(1L, 100L, 200L, PX, 10L);
        processor.recordFill(2L, 101L, 201L, PX, 10L);
        processor.onCommand(1L, new Command(AdminCommandType.BUST_TRADE, 0, 0, 0, 0L, "", 1L));
        processor.recordFill(3L, 102L, 202L, PX, 10L); // takes the busted fill's entry

        processor.recordFill(4L, 103L, 203L, PX, 10L); // the window is full: fill 1 is gone, fill 2 leaves

        assertThat(processor.fillIndex().containsKey(2L)).isFalse();
        assertThat(processor.fillIndex().containsKey(3L)).isTrue();
        assertThat(processor.fillIndex().containsKey(4L)).isTrue();
        assertThat(processor.evictedFills()).as("the busted fill is not counted as evicted").isEqualTo(1L);
    }

    @Test
    @DisplayName("the bust window comes back from a snapshot with each fill's instrument and accounts")
    void theBustWindowComesBackFromASnapshotWithEachFillsInstrumentAndAccounts() {
        AdminCommandProcessor source = new AdminCommandProcessor(
                new InstrumentStateStore[0], new InstrumentProcessor[0], new FillEntryPool(4), 16);
        source.recordFill(7L, 100L, 200L, PX, 10L, 3, 11, 12, 0x10001, 0x20002);
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(true);
        source.writeFillIndex(out);
        byte[] bytes = out.toByteArray();

        AdminCommandProcessor restored = new AdminCommandProcessor(
                new InstrumentStateStore[0], new InstrumentProcessor[0], new FillEntryPool(4), 16);
        restored.restoreFillIndex(SnapshotBuffer.forReading(bytes, 0, bytes.length));

        FillEntry entry = restored.fillIndex().get(7L);
        assertThat(entry).isNotNull();
        assertThat(entry.sellOrderId()).isEqualTo(200L);
        assertThat(entry.instrumentId()).isEqualTo(3);
        assertThat(entry.buyAccountId()).isEqualTo(11);
        assertThat(entry.sellAccountId()).isEqualTo(12);
        assertThat(entry.buySessionId()).as("T-0522: the sessions survive a snapshot").isEqualTo(0x10001);
        assertThat(entry.sellSessionId()).isEqualTo(0x20002);
        assertThat(entry.busted()).isFalse();
    }

    @Test
    @DisplayName("a version 1 snapshot's fills come back with no instrument or accounts and their busted flag")
    void aVersion1SnapshotsFillsComeBackWithNoInstrumentOrAccountsAndTheirBustedFlag() {
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(true);
        out.putInt(1);
        out.putLong(7L).putLong(100L).putLong(200L).putLong(PX).putLong(10L).putBoolean(true);
        byte[] bytes = out.toByteArray();
        AdminCommandProcessor restored = new AdminCommandProcessor(
                new InstrumentStateStore[0], new InstrumentProcessor[0], new FillEntryPool(4), 16);

        restored.restoreFillIndex(SnapshotBuffer.forReading(bytes, 0, bytes.length), 1);

        FillEntry entry = restored.fillIndex().get(7L);
        assertThat(entry).isNotNull();
        assertThat(entry.fillQty()).isEqualTo(10L);
        assertThat(entry.instrumentId()).isZero();
        assertThat(entry.buyAccountId()).isZero();
        assertThat(entry.busted()).isTrue();
    }

    @Test
    @DisplayName("a snapshot's fills are not restored while fills are not recorded")
    void aSnapshotsFillsAreNotRestoredWhileFillsAreNotRecorded() {
        AdminCommandProcessor source = new AdminCommandProcessor(
                new InstrumentStateStore[0], new InstrumentProcessor[0], new FillEntryPool(4), 16);
        source.recordFill(7L, 100L, 200L, PX, 10L, 3, 11, 12, 0x10001, 0x20002);
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(true);
        source.writeFillIndex(out);
        byte[] bytes = out.toByteArray();
        AdminCommandProcessor restored = new AdminCommandProcessor(
                new InstrumentStateStore[0], new InstrumentProcessor[0], new FillEntryPool(4), 16);
        restored.recordingFills(false);

        restored.restoreFillIndex(SnapshotBuffer.forReading(bytes, 0, bytes.length));

        assertThat(restored.fillIndex()).isEmpty();
    }

    // ---- helpers ----

    /// Orders 1-4 resting: order 2 is session 2's, order 3 firm 3's, order 4 account 4's; order 1 is
    /// none of them.
    private static TestVenue venueWithOrders() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(MatchingCommandFixtures.limitBuy(1L, PX, 10));
        venue.apply(MatchingCommandFixtures.limitBuy(2L, PX, 10).sessionId(2));
        venue.apply(MatchingCommandFixtures.limitBuy(3L, PX, 10).firmId(3));
        venue.apply(MatchingCommandFixtures.limitBuy(4L, PX, 10).accountId(4));
        venue.events.clear();
        return venue;
    }

    private static List<Long> cancelled(final TestVenue venue) {
        return venue.events.stream().filter(e -> e[0] == 1 && e[2] == ExecType.CANCELLED.wireValue())
                .map(e -> e[1]).toList();
    }

    /// An admin command of a type with its targets, parameter, config key and fill id.
    private record Command(AdminCommandType type, int sessionId, int firmId, int accountId, long parameter,
                           String configKey, long fillId) implements AdminCommand {

        Command(final AdminCommandType typeArg, final int sessionIdArg, final int firmIdArg, final int accountIdArg,
                final long parameterArg, final String configKeyArg) {
            this(typeArg, sessionIdArg, firmIdArg, accountIdArg, parameterArg, configKeyArg, 0L);
        }

        @Override public int commandType() { return type.wireValue(); }
        @Override public int instrumentId() { return 0; }
        @Override public long correlationId() { return 0; }
    }

    /// Records each value set.
    private static final class RecordingConfig implements ConfigProvider {
        final Map<String, Long> values = new HashMap<>();

        @Override
        public long getLong(final String key, final long defaultValue) {
            return values.getOrDefault(key, defaultValue);
        }

        @Override
        public void set(final String key, final long value) {
            values.put(key, value);
        }

        @Override
        public void addListener(final String key, final ConfigChangeListener listener) {
            // not needed
        }
    }
}
