package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.migration.V2BureauConversion.InvalidConversion;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.reference.BureauService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

@SuppressWarnings({"removal", "deprecation"})
class V2BureauConversionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void preservesTheOldActualRecipientAndIndependentPostalFactsWithoutChangingSource() {
        var source = source(Map.of("bureauName", " 原卡片局 ", "address", " 原地址\n第二行 ",
            "destinationCountry", "中国", "telephone", " 010-1234 ", "postalCode", "100000",
            "addressRemarks", " 原接收说明\n不要替换中文 "));
        source.getData().put("metadata", Map.of("name", "source-bureau",
            "creationTimestamp", "2026-01-02T03:04:05+08:00"));
        source.getData().put("status", Map.of("syncStatus", "未同步"));
        JsonNode before = JSON.valueToTree(source.getData());
        var bureau = V2BureauConversion.convert(source, "target-bureau");
        var spec = bureau.getSpec();

        assertThat(bureau.getMetadata().getName()).isEqualTo("target-bureau");
        assertThat(spec.name()).isEqualTo(" 原卡片局 ");
        assertThat(spec.recipient()).isEqualTo(spec.name());
        assertThat(spec.country()).isEqualTo("中国");
        assertThat(spec.addressLine2()).isEqualTo(" 原地址\n第二行 ");
        assertThat(spec.phone()).isEqualTo(" 010-1234 ");
        assertThat(spec.postalCode()).isEqualTo("100000");
        assertThat(spec.instructions()).isEqualTo(" 原接收说明\n不要替换中文 ");
        assertThat(spec.enabled()).isTrue();
        assertThat(spec.deleted()).isFalse();
        assertThat(spec.createdAt()).isEqualTo(Instant.parse("2026-01-01T19:04:05Z"));
        assertThat(spec.createdBy()).isNull();
        assertThat(spec.updatedBy()).isNull();
        assertThat(spec.updatedAt()).isNull();
        assertThat(spec.verifiedAt()).isNull();
        assertThat(spec.email()).isNull();
        assertThat(spec.serviceArea()).isNull();
        assertThat(bureau.getMetadata().getCreationTimestamp()).isNull();
        assertThat(bureau.getMetadata().getVersion()).isNull();
        assertThat(bureau.getPendingAudit()).isNull();
        assertThat(JSON.<JsonNode>valueToTree(source.getData())).isEqualTo(before);
    }

    @Test
    void missingCountryAndHistoricalActorsSurviveHaloSerializationAndSearch() {
        var bureau = V2BureauConversion.convert(source(Map.of("bureauName", "测试卡片局",
            "address", "测试中转地址")), "target-bureau");
        assertThat(bureau.getSpec().country()).isNull();
        assertThat(bureau.getSpec().createdAt()).isNull();
        assertThat(BureauService.search(bureau)).contains("测试卡片局", "测试中转地址");

        JsonNode stored = JsonUtils.mapper().valueToTree(bureau);
        JsonNode schema = Scheme.buildFromType(Bureau.class).openApiSchema();
        JsonNode root = resolve(schema, schema);
        JsonNode spec = resolve(schema, root.path("properties").path("spec"));
        for (String field : List.of("country", "createdBy", "createdAt", "updatedBy", "updatedAt",
            "verifiedAt", "serviceArea", "email")) {
            assertThat(stored.path("spec").has(field)).as(field + " unknown omitted by Halo serialization").isFalse();
            assertThat(spec.path("properties").has(field)).as(field + " declared in schema").isTrue();
            for (var required : spec.path("required")) {
                assertThat(required.asText()).as(field + " may remain absent").isNotEqualTo(field);
            }
        }
        Bureau restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(bureau), Bureau.class);
        assertThat(restored.getSpec()).isEqualTo(bureau.getSpec());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\n"})
    void anEmptyCountryDoesNotBecomeTheBureauNameOrAPlaceholder(String country) {
        var bureau = V2BureauConversion.convert(source(Map.of("bureauName", "测试卡片局",
            "address", "测试地址", "destinationCountry", country)), "target-bureau");
        assertThat(bureau.getSpec().country()).isNull();
        assertThat(bureau.getSpec().enabled()).isTrue();
    }

    @Test
    void rejectsWrongIdentityMalformedValuesAndOversizedFieldsWithoutTruncating() {
        var source = source(Map.of("bureauName", "名称", "address", "地址"));
        source.getData().put("kind", "AddressBookEntry");
        assertProblem(source, "SOURCE_IDENTITY_MISMATCH");
        assertProblem(source(Map.of("bureauName", "名称")), "ADDRESS_REQUIRED");
        assertProblem(source(Map.of("address", "地址")), "NAME_REQUIRED");
        assertProblem(source(Map.of("bureauName", "名称", "address", "地址", "destinationCountry", 86)),
            "INVALID_FIELD_TYPE");
        assertProblem(source(Map.of("bureauName", "名称", "address", "地址", "telephone", "1".repeat(101))),
            "FIELD_TOO_LONG");
        assertProblem(source(Map.of("bureauName", "名称", "address", "地址", "destinationCountry", "国".repeat(201))),
            "FIELD_TOO_LONG");
        var badDate = source(Map.of("bureauName", "名称", "address", "地址"));
        badDate.getData().put("metadata", Map.of("name", "source", "creationTimestamp", "2026-01-02 03:04:05"));
        assertProblem(badDate, "INVALID_CREATION_TIME");
        assertThatThrownBy(() -> V2BureauConversion.convert(source(Map.of("bureauName", "名称", "address", "地址")), " "))
            .isInstanceOfSatisfying(InvalidConversion.class, error ->
                assertThat(error.code()).isEqualTo("INVALID_TARGET_IDENTITY"));
    }

    private static JsonNode resolve(JsonNode schema, JsonNode definition) {
        return definition.has("$ref") ? schema.at(definition.path("$ref").asText().substring(1)) : definition;
    }

    private static void assertProblem(Unstructured source, String code) {
        assertThatThrownBy(() -> V2BureauConversion.convert(source, "target-bureau"))
            .isInstanceOfSatisfying(InvalidConversion.class, error -> assertThat(error.code()).isEqualTo(code));
    }

    private static Unstructured source(Map<String, ?> spec) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", "BureauEntry");
        data.put("metadata", new LinkedHashMap<>(Map.of("name", "source-bureau")));
        data.put("spec", new LinkedHashMap<>(spec));
        return new Unstructured(data);
    }
}
