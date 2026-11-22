/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.app.config.SessionStoreProperties.ReferencePrice.ReferencePriceStoreType;
import com.soliscode.market.session.FileReferencePriceStore;
import com.soliscode.market.session.JdbcReferencePriceStore;
import com.soliscode.market.session.ReferencePriceStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/// T-0423: the reference-price store `market.session-store.reference-price.store-type` selects.
@Tag("unit")
class ReferencePriceConfigurationTest {

    private final ReferencePriceConfiguration configuration = new ReferencePriceConfiguration();

    private static SessionStoreProperties store(final SessionStoreProperties.@Nullable ReferencePrice price) {
        return new SessionStoreProperties(SessionStoreProperties.StoreType.MEMORY, null, null, price);
    }

    private static boolean isNoOp(final ReferencePriceStore store) {
        return !(store instanceof FileReferencePriceStore) && !(store instanceof JdbcReferencePriceStore);
    }

    @Test
    @DisplayName("no reference-price block, or NONE, keeps no store")
    void noStore() {
        assertThat(isNoOp(configuration.referencePriceStore(store(null), null))).isTrue();
        assertThat(isNoOp(configuration.referencePriceStore(
                store(new SessionStoreProperties.ReferencePrice(ReferencePriceStoreType.NONE, null)), null)))
                .isTrue();
    }

    @Test
    @DisplayName("FILE keeps the prices in the named file")
    void fileStore() {
        assertThat(configuration.referencePriceStore(
                store(new SessionStoreProperties.ReferencePrice(ReferencePriceStoreType.FILE, "/tmp/ref-prices")),
                null)).isInstanceOf(FileReferencePriceStore.class);
    }

    @Test
    @DisplayName("JDBC keeps the prices in the database, and needs a data source")
    void jdbcStore() {
        SessionStoreProperties jdbc = store(new SessionStoreProperties.ReferencePrice(ReferencePriceStoreType.JDBC,
                null));
        assertThat(configuration.referencePriceStore(jdbc, mock(DataSource.class)))
                .isInstanceOf(JdbcReferencePriceStore.class);
        assertThatThrownBy(() -> configuration.referencePriceStore(jdbc, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("DataSource required for reference-price.store-type=JDBC");
    }
}
