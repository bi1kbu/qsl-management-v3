package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.migration.V2EquipmentConversion.Disposition;
import com.bi1kbu.qsl.migration.V2EquipmentConversion.InvalidConversion;
import com.bi1kbu.qsl.reference.EquipmentModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

@SuppressWarnings({"removal", "deprecation"})
class V2EquipmentConversionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @ParameterizedTest
    @CsvSource({"RIG,RIG", "ANT,ANTENNA"})
    void keepsOriginalNameAndNoteAsAPendingProposalWithoutInventingBrand(String old, String category) {
        var source = source(Map.of("type", old, "value", " 电台/天线原名称 ", "remarks", " 通联记录自动补充\n原备注 "));
        source.getData().put("metadata", Map.of("name", "old-equipment", "creationTimestamp", "2026-11-01T08:00:00+08:00"));
        source.getData().put("status", Map.of("enabled", false));
        JsonNode before = JSON.valueToTree(source.getData());
        var result = V2EquipmentConversion.convert(source, "target-equipment");
        var model = result.model();
        assertThat(result.disposition()).isEqualTo(Disposition.PROPOSAL);
        assertThat(model.getSpec().category().name()).isEqualTo(category);
        assertThat(model.getSpec().model()).isEqualTo(" 电台/天线原名称 ");
        assertThat(model.getSpec().originalName()).isEqualTo(model.getSpec().model());
        assertThat(model.getSpec().source()).isEqualTo(" 通联记录自动补充\n原备注 ");
        assertThat(model.getSpec().review()).isEqualTo(EquipmentModel.Review.PENDING);
        assertThat(model.getSpec().deleted()).isFalse();
        assertThat(model.getSpec().brand()).isNull();
        assertThat(model.getSpec().ratedPower()).isNull();
        assertThat(model.getSpec().linkedModelId()).isNull();
        assertThat(model.getSpec().aliases()).isEmpty();
        assertThat(model.getSpec().createdBy()).isNull();
        assertThat(model.getSpec().createdAt()).isEqualTo(Instant.parse("2026-11-01T00:00:00Z"));
        assertThat(model.getSpec().updatedBy()).isNull();
        assertThat(model.getSpec().updatedAt()).isNull();
        assertThat(model.getPendingAudit()).isNull();
        assertThat(JSON.<JsonNode>valueToTree(source.getData())).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PWR", "MODE"})
    void nonModelCategoriesAreExplicitlyRetainedForReconciliation(String type) {
        var result = V2EquipmentConversion.convert(source(Map.of("type", type, "value", "原文".repeat(300))), null);
        assertThat(result.disposition()).isEqualTo(Disposition.NON_MODEL_CATEGORY);
        assertThat(result.model()).isNull();
        assertThat(result.sourceId()).isEqualTo("old-equipment");
    }

    @Test
    void emptyEntryDoesNotGenerateAnEmptyModelAndUnknownKindsAreNotSilentlyDiscarded() {
        assertThat(V2EquipmentConversion.convert(source(Map.of()), null).disposition()).isEqualTo(Disposition.EMPTY_ENTRY);
        assertProblem(source(Map.of("type", "OTHER", "value", "原文")), "UNSUPPORTED_SOURCE_CATEGORY");
        assertProblem(source(Map.of("value", "原文")), "UNSUPPORTED_SOURCE_CATEGORY");
        assertProblem(source(Map.of("type", "RIG", "value", " ")), "MODEL_NAME_REQUIRED");
    }

    @Test
    void invalidFieldsAreNotTruncatedOrCoerced() {
        assertProblem(source(Map.of("type", "RIG", "value", 123)), "INVALID_FIELD_TYPE");
        assertProblem(source(Map.of("type", "RIG", "value", "x".repeat(501))), "FIELD_TOO_LONG");
        assertProblem(source(Map.of("type", "RIG", "value", "A", "remarks", "x".repeat(1001))), "FIELD_TOO_LONG");
        var source = source(Map.of("type", "RIG", "value", "A"));
        source.getData().put("kind", "StationEquipment");
        assertProblem(source, "SOURCE_IDENTITY_MISMATCH");
        assertThatThrownBy(() -> V2EquipmentConversion.convert(source(Map.of("type", "RIG", "value", "A")), " "))
            .isInstanceOfSatisfying(InvalidConversion.class, error -> assertThat(error.code()).isEqualTo("TARGET_IDENTITY_REQUIRED"));
    }

    @Test
    void absentHistoricalDetailsAreLegalForHaloStorageAndRoundTrip() {
        var model = V2EquipmentConversion.convert(source(Map.of("type", "RIG", "value", "A")), "target").model();
        JsonNode stored = JsonUtils.mapper().valueToTree(model);
        JsonNode schema = Scheme.buildFromType(EquipmentModel.class).openApiSchema();
        JsonNode root = resolve(schema, schema);
        JsonNode spec = resolve(schema, root.path("properties").path("spec"));
        for (String field : List.of("brand", "ratedPower", "source", "linkedModelId", "createdBy", "createdAt", "updatedBy", "updatedAt")) {
            assertThat(stored.path("spec").has(field)).as(field + " omitted").isFalse();
            assertThat(spec.path("properties").has(field)).isTrue();
            for (var required : spec.path("required")) { assertThat(required.asText()).isNotEqualTo(field); }
        }
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(model), EquipmentModel.class);
        assertThat(restored.getSpec()).isEqualTo(model.getSpec());
    }

    private static JsonNode resolve(JsonNode root, JsonNode node) {
        return node.has("$ref") ? root.at(node.path("$ref").asText().substring(1)) : node;
    }

    private static void assertProblem(Unstructured source, String code) {
        assertThatThrownBy(() -> V2EquipmentConversion.convert(source, "target"))
            .isInstanceOfSatisfying(InvalidConversion.class, error -> assertThat(error.code()).isEqualTo(code));
    }

    private static Unstructured source(Map<String, ?> spec) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", "EquipmentCatalogEntry");
        data.put("metadata", Map.of("name", "old-equipment"));
        data.put("spec", new LinkedHashMap<>(spec));
        return new Unstructured(data);
    }
}
