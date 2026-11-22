/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.adminui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.market.eventfeed.venue.VenueProjections;
import com.soliscode.webui.metadata.MetadataError;
import com.soliscode.webui.metadata.MetadataValidator;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0195 — the admin UI's WebUI app definitions (`admin-ui/webui/`): one for the dev monolith (the
/// venue plugin) and one for production (Kafka state topics). ADR-037: the same tables, panels and
/// commands in both modes; only the table source differs. Both pass WebUI's own validator, and
/// every table is one the feed actually publishes.
class AppDefinitionTest {

    private static final Path DEV = Path.of("webui", "market-admin-dev.json");
    private static final Path PROD = Path.of("webui", "market-admin-prod.json");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    @DisplayName("the dev definition passes web uis validator")
    void theDevDefinitionPassesWebUisValidator() throws IOException {
        List<MetadataError> errors = new MetadataValidator().validate(Files.readString(DEV));

        assertThat(errors).isEmpty();
    }

    /// The production tables name their Kafka topic in `sourceOptions` (WebUI #217, metadataVersion
    /// 1.18): `market.${VENUE_ID}.state.<table>`, resolved from the monolith's environment.
    @Test
    @DisplayName("the prod definition passes web uis validator with a topic per table")
    void theProdDefinitionPassesWebUisValidatorWithATopicPerTable() throws IOException {
        String prod = Files.readString(PROD);
        for (final JsonNode table : JSON.readTree(prod).get("tables")) {
            assertThat(table.path("sourceOptions").path("topic").asString())
                    .isEqualTo("market.${VENUE_ID}.state." + table.get("id").asString());
        }

        assertThat(new MetadataValidator().validate(prod)).isEmpty();
    }

    @Test
    @DisplayName("both modes share their tables panels and commands only the sources differ")
    void bothModesShareTheirTablesPanelsAndCommandsOnlyTheSourcesDiffer() throws IOException {
        ObjectNode dev = (ObjectNode) JSON.readTree(Files.readString(DEV));
        ObjectNode prod = (ObjectNode) JSON.readTree(Files.readString(PROD));
        for (final ObjectNode doc : List.of(dev, prod)) {
            doc.remove("dataSources");
            ((ObjectNode) doc.get("app")).remove("title");
            for (final JsonNode table : doc.get("tables")) {
                ((ObjectNode) table).remove("sourceOptions");
            }
        }

        assertThat(dev).isEqualTo(prod);
    }

    @Test
    @DisplayName("every table is a feed entity and every action names a command the plugin runs")
    void everyTableIsAFeedEntityAndEveryActionNamesACommandThePluginRuns() throws IOException {
        JsonNode dev = JSON.readTree(Files.readString(DEV));
        Set<String> entities = new HashSet<>(VenueProjections.STANDARD_STATE_ENTITIES);
        entities.add(FeedSink.FEED_STATUS_ENTITY);
        for (final JsonNode table : dev.get("tables")) {
            assertThat(entities).as("feed entity for table %s", table.get("id")).contains(table.get("id").asString());
        }
        Set<String> commands = new HashSet<>();
        for (final JsonNode command : dev.get("commands")) {
            commands.add(command.get("id").asString());
            assertThat(AdminCommandPlugin.ROUTES).containsKey(command.get("id").asString());
            assertThat(command.get("params").findValuesAsString("id")).contains(AdminCommandPlugin.REASON);
        }
        for (final JsonNode action : actions(dev)) {
            assertThat(commands).contains(action.path("target").path("command").asString());
        }
    }

    private static List<JsonNode> actions(final JsonNode doc) {
        ArrayNode found = JSON.createArrayNode();
        for (Iterator<JsonNode> it = doc.get("panels").iterator(); it.hasNext();) {
            found.addAll(it.next().findValues("rowActions").stream()
                    .flatMap(array -> array.valueStream()).toList());
        }
        return found.valueStream().toList();
    }
}
