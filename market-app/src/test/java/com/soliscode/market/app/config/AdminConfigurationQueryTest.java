/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.admin.auth.AdminCredentialsStore;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.session.SessionTradingStateCache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0190: the matching admin transport's instrument-state query; and the REST API's credentials,
/// from a file or the single key.
@Tag("unit")
class AdminConfigurationQueryTest {

    private final SessionTradingStateCache states = new SessionTradingStateCache();

    private AdminResponse query(final AdminCommandType type, final int instrumentId) {
        return AdminConfiguration.matchingQuery(states, new SimpleAdminCommand()
                .withCommandType(type.wireValue()).withCorrelationId(9L).withInstrumentId(instrumentId));
    }

    @Test
    void anInstrumentsStateIsAnsweredWithItsFlags() {
        states.setState(1, TradingState.HALTED);
        states.setState(2, TradingState.SUSPENDED);
        states.setState(3, TradingState.CONTINUOUS);

        AdminResponse halted = query(AdminCommandType.QUERY_INSTRUMENT_STATE, 1);

        assertThat(halted.correlationId()).isEqualTo(9L);
        assertThat(halted.payload()).isEqualTo("{\"instrumentId\":1,\"tradingState\":\"HALTED\",\"subPhase\":\"NONE\","
                + "\"halted\":true,\"suspended\":false,\"auction\":false}");
        assertThat(query(AdminCommandType.QUERY_INSTRUMENT_STATE, 2).payload())
                .contains("\"halted\":false,\"suspended\":true,\"auction\":false");
        assertThat(query(AdminCommandType.QUERY_INSTRUMENT_STATE, 3).payload())
                .contains("\"tradingState\":\"CONTINUOUS\"").contains("\"halted\":false,\"suspended\":false,"
                        + "\"auction\":false");
    }

    @Test
    void eachAuctionIsAnAuction() {
        for (final TradingState auction : List.of(TradingState.OPENING_AUCTION, TradingState.INTRADAY_AUCTION,
                TradingState.CLOSING_AUCTION)) {
            states.setState(4, auction);
            assertThat(query(AdminCommandType.QUERY_INSTRUMENT_STATE, 4).payload()).as("%s", auction)
                    .endsWith("\"auction\":true}");
        }
    }

    @Test
    void anotherQueryIsAnEmptyOk() {
        AdminResponse book = query(AdminCommandType.QUERY_INSTRUMENT_BOOK, 1);

        assertThat(book.status()).isZero();
        assertThat(book.correlationId()).isEqualTo(9L);
        assertThat(book.payload()).doesNotContain("tradingState");
    }

    private static AdminProperties admin(final AdminProperties.AdminRest rest) {
        return new AdminProperties(true, null, rest, null, 0, null);
    }

    private static AdminProperties.AdminRest rest(final String credentialsPath, final String apiKey) {
        return new AdminProperties.AdminRest(0, null, credentialsPath, 0, 0, apiKey, "ops", List.of("VENUE_OPERATOR"));
    }

    @Test
    void withoutRestSettingsNoKeyIsAccepted() {
        assertThat(AdminConfiguration.buildCredentialsStore(admin(null)).size()).isZero();
    }

    @Test
    void theSingleKeyIsUsedWithoutACredentialsFile() {
        AdminCredentialsStore store = AdminConfiguration.buildCredentialsStore(admin(rest(" ", "secret")));

        assertThat(store.findByApiKey("secret")).hasValueSatisfying(c -> assertThat(c.name()).isEqualTo("ops"));
        assertThat(AdminConfiguration.buildCredentialsStore(admin(rest(null, "secret"))).size()).isEqualTo(1);
    }

    @Test
    void aCredentialsFileIsLoadedInsteadOfTheSingleKey(@TempDir final Path dir) throws IOException {
        Path file = dir.resolve("credentials.yml");
        Files.writeString(file, "users:\n  - name: alice\n    apiKey: k1\n    roles: [VENUE_OPERATOR]\n");

        AdminCredentialsStore store = AdminConfiguration.buildCredentialsStore(admin(rest(file.toString(), "secret")));

        assertThat(store.findByApiKey("k1")).isPresent();
        assertThat(store.findByApiKey("secret")).isEmpty();
    }

    @Test
    void aCredentialsFileThatCannotBeReadFailsTheStart(@TempDir final Path dir) {
        String missing = dir.resolve("missing.yml").toString();

        assertThatThrownBy(() -> AdminConfiguration.buildCredentialsStore(admin(rest(missing, "secret"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("failed to load admin credentials file: " + missing)
                .hasCauseInstanceOf(IOException.class);
    }
}
