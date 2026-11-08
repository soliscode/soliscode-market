package com.soliscode.market.admin.auth;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit coverage for `AdminCredentialsStore` — Feature 031 Phase 3
/// multi-user credentials file parsing + lookup.
@Tag("unit")
class AdminCredentialsStoreTest {

    @Test
    @DisplayName("single user builds store with one credential")
    void singleUserBuildsStoreWithOneCredential() {
        AdminCredentialsStore store = AdminCredentialsStore.singleUser(
                "alice", "key-42", List.of("VENUE_OPERATOR"));
        assertThat(store.size()).isEqualTo(1);
        Optional<AdminCredential> found = store.findByApiKey("key-42");
        assertThat(found).isPresent();
        assertThat(found.get().name()).isEqualTo("alice");
        assertThat(found.get().roles()).containsExactly("VENUE_OPERATOR");
    }

    @Test
    @DisplayName("single user with blank api key returns empty store")
    void singleUserWithBlankApiKeyReturnsEmptyStore() {
        AdminCredentialsStore store = AdminCredentialsStore.singleUser(
                "ignored", "", List.of("VENUE_OPERATOR"));
        assertThat(store.size()).isZero();
        assertThat(store.findByApiKey("anything")).isEmpty();
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("single user with null principal name uses default")
    void singleUserWithNullPrincipalNameUsesDefault() {
        AdminCredentialsStore store = AdminCredentialsStore.singleUser(
                null, "k", List.of());
        assertThat(store.findByApiKey("k")).isPresent()
                .get().extracting(AdminCredential::name)
                .isEqualTo("rest-admin");
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("find by api key returns empty when no match")
    void findByApiKeyReturnsEmptyWhenNoMatch() {
        AdminCredentialsStore store = new AdminCredentialsStore(List.of(
                new AdminCredential("a", "k1", List.of("VENUE_OPERATOR"))));
        assertThat(store.findByApiKey("unknown")).isEmpty();
        assertThat(store.findByApiKey(null)).isEmpty();
    }

    @Test
    @DisplayName("duplicate api keys throws")
    void duplicateApiKeysThrows() {
        assertThatThrownBy(() -> new AdminCredentialsStore(List.of(
                new AdminCredential("a", "same-key", List.of()),
                new AdminCredential("b", "same-key", List.of()))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("duplicate API key");
    }

    @Test
    @DisplayName("load from file parses multiple users")
    void loadFromFileParsesMultipleUsers(final @TempDir Path dir) throws IOException {
        Path file = dir.resolve("credentials.yml");
        Files.writeString(file,
                "users:\n"
                + "  - name: venue-op\n"
                + "    apiKey: key-venue\n"
                + "    roles: [VENUE_OPERATOR]\n"
                + "  - name: risk-bot\n"
                + "    apiKey: key-risk\n"
                + "    roles: [RISK_ADMIN]\n"
                + "  - name: firm42\n"
                + "    api-key: key-firm42\n"
                + "    roles:\n"
                + "      - FIRM_ADMIN:42\n");

        AdminCredentialsStore store = AdminCredentialsStore.loadFromFile(file);

        assertThat(store.size()).isEqualTo(3);
        assertThat(store.findByApiKey("key-venue")).isPresent()
                .get().extracting(AdminCredential::name).isEqualTo("venue-op");
        assertThat(store.findByApiKey("key-risk")).isPresent()
                .get().extracting(AdminCredential::roles)
                .isEqualTo(List.of("RISK_ADMIN"));
        assertThat(store.findByApiKey("key-firm42")).isPresent()
                .get().extracting(AdminCredential::roles)
                .isEqualTo(List.of("FIRM_ADMIN:42"));
    }

    @Test
    @DisplayName("load from file empty file yields empty store")
    void loadFromFileEmptyFileYieldsEmptyStore(final @TempDir Path dir) throws IOException {
        Path file = dir.resolve("empty.yml");
        Files.writeString(file, "");
        AdminCredentialsStore store = AdminCredentialsStore.loadFromFile(file);
        assertThat(store.size()).isZero();
    }

    @Test
    @DisplayName("load from file missing users key yields empty store")
    void loadFromFileMissingUsersKeyYieldsEmptyStore(final @TempDir Path dir) throws IOException {
        Path file = dir.resolve("other.yml");
        Files.writeString(file, "other: value\n");
        AdminCredentialsStore store = AdminCredentialsStore.loadFromFile(file);
        assertThat(store.size()).isZero();
    }

    @Test
    @DisplayName("load from file rejects malformed root")
    void loadFromFileRejectsMalformedRoot(final @TempDir Path dir) throws IOException {
        Path file = dir.resolve("bad.yml");
        Files.writeString(file, "- a\n- b\n");
        assertThatThrownBy(() -> AdminCredentialsStore.loadFromFile(file))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("must be a mapping");
    }

    @Test
    @DisplayName("credential to principal captures name and roles")
    void credentialToPrincipalCapturesNameAndRoles() {
        AdminCredential c = new AdminCredential(
                "bob", "k", List.of("RISK_ADMIN", "FIRM_ADMIN:7"));
        var principal = c.toPrincipal("rest:10.0.0.5");
        assertThat(principal.name()).isEqualTo("bob");
        assertThat(principal.roles())
                .containsExactlyInAnyOrder("RISK_ADMIN", "FIRM_ADMIN:7");
        assertThat(principal.origin()).isEqualTo("rest:10.0.0.5");
    }
}
