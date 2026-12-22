package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.migration.V2AddressBookConversion.InvalidConversion;
import com.bi1kbu.qsl.migration.V2AddressBookConversion.Target;
import com.bi1kbu.qsl.reference.SharedProfile;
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

class V2AddressBookConversionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void groupsOnlyTheCanonicalSubjectAndKeepsWholeIndependentAddressRows() {
        var first = source("old-one", " ba1abc ", Map.of("name", " 甲 ", "address", " 第一行\r\n第二行 ",
            "email", "first@example.invalid", "telephone", " 001 ", "postalCode", "000012",
            "destinationCountry", " 中国 ", "addressRemarks", " 第一组备注 "));
        var second = source("old-two", "BA1ABC", Map.of("name", "乙", "address", "地址乙",
            "email", "second@example.invalid", "telephone", "002", "addressRemarks", "第二组备注"));
        var sources = List.of(first, second);
        JsonNode original = JSON.valueToTree(sources.stream().map(Unstructured::getData).toList());
        assertThat(V2AddressBookConversion.groups(sources))
            .containsExactly(new V2AddressBookConversion.Group("BA1ABC", List.of("old-one", "old-two")));
        var profile = V2AddressBookConversion.convert(sources, List.of(new Target("BA1ABC", "profile-one",
            Map.of("old-one", "address-one", "old-two", "address-two")))).getFirst();

        assertThat(profile.getSpec().subject()).isEqualTo("BA1ABC");
        assertThat(profile.getSpec().email()).isNull();
        assertThat(profile.getSpec().note()).isNull();
        assertThat(profile.getSpec().defaultAddressId()).isNull();
        assertThat(profile.getSpec().candidates()).isEmpty();
        assertThat(profile.getSpec().addresses()).hasSize(2);
        var a = profile.getSpec().addresses().getFirst();
        var b = profile.getSpec().addresses().get(1);
        assertThat(a.id()).isEqualTo("address-one");
        assertThat(a.recipient()).isEqualTo(" 甲 ");
        assertThat(a.addressLine2()).isEqualTo(" 第一行\r\n第二行 ");
        assertThat(a.email()).isEqualTo("first@example.invalid");
        assertThat(a.phone()).isEqualTo(" 001 ");
        assertThat(a.postalCode()).isEqualTo("000012");
        assertThat(a.country()).isEqualTo(" 中国 ");
        assertThat(a.instructions()).isEqualTo(" 第一组备注 ");
        assertThat(b.id()).isEqualTo("address-two");
        assertThat(b.recipient()).isEqualTo("乙");
        assertThat(b.email()).isEqualTo("second@example.invalid");
        assertThat(b.phone()).isEqualTo("002");
        assertThat(b.instructions()).isEqualTo("第二组备注");
        assertThat(b.country()).isNull();
        assertThat(JSON.<JsonNode>valueToTree(sources.stream().map(Unstructured::getData).toList())).isEqualTo(original);
    }

    @Test
    void identicalRowsRemainTwoAddressesWithExplicitDistinctIds() {
        var fields = Map.of("name", "甲", "address", "相同地址", "email", "same@example.invalid");
        var sources = List.of(source("one", "BA1ABC", fields), source("two", "BA1ABC", fields));
        var addresses = V2AddressBookConversion.convert(sources,
            List.of(new Target("BA1ABC", "profile", Map.of("one", "a", "two", "b"))))
            .getFirst().getSpec().addresses();
        assertThat(addresses).extracting(SharedProfile.Address::id).containsExactly("a", "b");
        assertThat(addresses).extracting(SharedProfile.Address::email)
            .containsExactly("same@example.invalid", "same@example.invalid");
    }

    @Test
    void differentSubjectsStaySeparateAndCallerTargetOrderDoesNotReassignAddresses() {
        var sources = List.of(source("one", "BA1ABC", Map.of("email", "a@example.invalid")),
            source("two", "BG2XYZ", Map.of("email", "b@example.invalid")));
        var profiles = V2AddressBookConversion.convert(sources, List.of(
            new Target("BG2XYZ", "profile-b", Map.of("two", "b")),
            new Target("BA1ABC", "profile-a", Map.of("one", "a"))));
        assertThat(profiles).extracting(value -> value.getMetadata().getName()).containsExactly("profile-a", "profile-b");
        assertThat(profiles.getFirst().getSpec().addresses().getFirst().email()).isEqualTo("a@example.invalid");
        assertThat(profiles.get(1).getSpec().addresses().getFirst().email()).isEqualTo("b@example.invalid");
        assertThat(profiles).allSatisfy(value -> assertThat(value.getSpec().email()).isNull());
    }

    @Test
    void absentNullAndEmptyHistoricalContactFieldsAreNotFilledOrTrimmed() {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("name", null);
        fields.put("address", " 原地址 ");
        fields.put("telephone", "");
        fields.put("email", " 原邮箱文本 ");
        fields.put("addressRemarks", "\r\n 原备注 \n");
        var address = convert(source("old", "BA1ABC", fields)).getSpec().addresses().getFirst();
        assertThat(address.recipient()).isNull();
        assertThat(address.addressLine2()).isEqualTo(" 原地址 ");
        assertThat(address.phone()).isEmpty();
        assertThat(address.email()).isEqualTo(" 原邮箱文本 ");
        assertThat(address.instructions()).isEqualTo("\r\n 原备注 \n");
        assertThat(address.country()).isNull();
        assertThat(address.postalCode()).isNull();
        assertThat(address.source()).isNull();
        assertThat(address.verifiedAt()).isNull();
        var empty = convert(source("old", "BA1ABC", Map.of("name", ""))).getSpec().addresses().getFirst();
        assertThat(empty.recipient()).isEmpty();
        assertThat(empty.addressLine2()).isNull();
    }

    @Test
    void addressKeepsItsOriginalCreationInstantButTheNewAggregateHasNoInventedHistory() {
        var source = source("old", "BA1ABC", Map.of("address", "地址"));
        source.getData().put("metadata", Map.of("name", "old", "creationTimestamp", "2026-01-02T03:04:05+08:00"));
        var profile = convert(source);
        assertThat(profile.getSpec().createdAt()).isNull();
        assertThat(profile.getSpec().createdBy()).isNull();
        assertThat(profile.getSpec().updatedAt()).isNull();
        assertThat(profile.getSpec().updatedBy()).isNull();
        assertThat(profile.getSpec().deleted()).isFalse();
        var address = profile.getSpec().addresses().getFirst();
        assertThat(address.createdAt()).isEqualTo(Instant.parse("2026-01-01T19:04:05Z"));
        assertThat(address.createdBy()).isNull();
        assertThat(address.updatedBy()).isNull();
        assertThat(address.updatedAt()).isNull();
        assertThat(address.deleted()).isFalse();
        assertThat(profile.getMetadata().getCreationTimestamp()).isNull();
        assertThat(profile.getMetadata().getVersion()).isNull();
        assertThat(profile.getCreationDigest()).isNull();
        assertThat(profile.getPendingAudit()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"BA1ABC/P", " ba1abc/m ", "BA1ABC/MM", "BA1ABC/AM", "BA1ABC/QRP"})
    void usesAlreadyConfirmedOrdinarySuffixSubjectRules(String callsign) {
        assertThat(V2AddressBookConversion.groups(List.of(source("old", callsign, Map.of()))))
            .containsExactly(new V2AddressBookConversion.Group("BA1ABC", List.of("old")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "ABC", "123", "BA1 ABC", "EA8/BA1ABC", "BA1ABC/2", "BA1ABC/P/QRP"})
    void doesNotGuessComplexOrInvalidSubjects(String callsign) {
        assertProblem(() -> V2AddressBookConversion.groups(List.of(source("old", callsign, Map.of()))),
            "SUBJECT_REVIEW_REQUIRED");
    }

    @Test
    void rejectsWrongSourceIdentityMissingSpecAndDuplicateRows() {
        var source = source("old", "BA1ABC", Map.of());
        source.getData().put("kind", "BureauEntry");
        assertProblem(() -> convert(source), "SOURCE_IDENTITY_MISMATCH");
        source.getData().put("kind", "AddressBookEntry");
        assertProblem(() -> V2AddressBookConversion.groups(List.of(source, source)), "DUPLICATE_SOURCE_IDENTITY");
        source.getData().remove("spec");
        assertProblem(() -> convert(source), "SOURCE_SPEC_REQUIRED");
    }

    @Test
    void invalidContactTypesLengthsAndTimestampsFailWithoutPrintingPrivateValues() {
        assertProblem(() -> convert(source("old", "BA1ABC", Map.of("name", 123))), "INVALID_FIELD_TYPE");
        assertProblem(() -> convert(source("old", "BA1ABC", Map.of("addressRemarks", "长".repeat(2001)))), "FIELD_TOO_LONG");
        var source = source("old", "BA1ABC", Map.of("addressRemarks", "长".repeat(2000)));
        assertThat(convert(source).getSpec().addresses().getFirst().instructions()).hasSize(2000);
        source.getData().put("metadata", Map.of("name", "old", "creationTimestamp", "private-invalid-timestamp"));
        JsonNode before = JSON.valueToTree(source.getData());
        assertThatThrownBy(() -> convert(source)).isInstanceOfSatisfying(InvalidConversion.class, error -> {
            assertThat(error.code()).isEqualTo("INVALID_CREATION_TIME");
            assertThat(error.sourcePosition()).isEqualTo(1);
            assertThat(error.getMessage()).doesNotContain("private-invalid-timestamp");
        });
        assertThat(JSON.<JsonNode>valueToTree(source.getData())).isEqualTo(before);
    }

    @Test
    void targetPlanMustCoverExactlyTheSourcesAndCanonicalSubjects() {
        var sources = List.of(source("old", "BA1ABC", Map.of()));
        assertProblem(() -> V2AddressBookConversion.convert(sources, null), "TARGET_MAPPING_REQUIRED");
        assertProblem(() -> V2AddressBookConversion.convert(sources, List.of()), "TARGET_MAPPING_MISMATCH");
        assertProblem(() -> V2AddressBookConversion.convert(sources,
            List.of(new Target("ba1abc", "profile", Map.of("old", "a")))), "TARGET_SUBJECT_MISMATCH");
        assertProblem(() -> V2AddressBookConversion.convert(sources,
            List.of(new Target("BA1ABC", "profile", Map.of()))), "ADDRESS_MAPPING_MISMATCH");
        assertProblem(() -> V2AddressBookConversion.convert(sources,
            List.of(new Target("BA1ABC", "profile", Map.of("old", "a", "extra", "b")))), "ADDRESS_MAPPING_MISMATCH");
        var target = new Target("BA1ABC", "profile", Map.of("old", "a"));
        assertProblem(() -> V2AddressBookConversion.convert(sources, List.of(target, target)), "DUPLICATE_TARGET_SUBJECT");
        assertProblem(() -> V2AddressBookConversion.convert(sources,
            List.of(new Target("BA1ABC", " profile ", Map.of("old", "a")))), "INVALID_TARGET_IDENTITY");
        assertProblem(() -> V2AddressBookConversion.convert(sources,
            List.of(new Target("BA1ABC", "profile", Map.of("old", " ")))), "INVALID_TARGET_IDENTITY");
    }

    @Test
    void rejectsProfileAndAddressIdentityCollisionsAcrossTheWholeBatch() {
        var sources = List.of(source("one", "BA1ABC", Map.of()), source("two", "BG2XYZ", Map.of()));
        assertProblem(() -> V2AddressBookConversion.convert(sources, List.of(
            new Target("BA1ABC", "profile", Map.of("one", "a")),
            new Target("BG2XYZ", "profile", Map.of("two", "b")))), "DUPLICATE_TARGET_PROFILE_ID");
        assertProblem(() -> V2AddressBookConversion.convert(sources, List.of(
            new Target("BA1ABC", "profile-a", Map.of("one", "same")),
            new Target("BG2XYZ", "profile-b", Map.of("two", "same")))), "DUPLICATE_TARGET_ADDRESS_ID");
        var sameSubject = List.of(source("one", "BA1ABC", Map.of()), source("two", "BA1ABC", Map.of()));
        assertProblem(() -> V2AddressBookConversion.convert(sameSubject,
            List.of(new Target("BA1ABC", "profile", Map.of("one", "same", "two", "same")))),
            "DUPLICATE_TARGET_ADDRESS_ID");
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void haloRoundTripAndSchemaRetainIndependentAddressesAndAllowHistoricalMissingFacts() {
        var profile = convert(source("old", "BA1ABC", Map.of("address", "中文地址", "addressRemarks", " 原备注 ")));
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(profile), SharedProfile.class);
        assertThat(restored.getSpec()).isEqualTo(profile.getSpec());
        JsonNode stored = JsonUtils.mapper().valueToTree(profile);
        JsonNode schema = Scheme.buildFromType(SharedProfile.class).openApiSchema();
        JsonNode spec = resolve(schema, resolve(schema, schema).path("properties").path("spec"));
        for (String field : List.of("note", "email", "defaultAddressId", "createdBy", "createdAt", "updatedBy", "updatedAt")) {
            assertOmittedAllowed(stored.path("spec"), spec, field);
        }
        JsonNode address = resolve(schema, spec.path("properties").path("addresses").path("items"));
        JsonNode savedAddress = stored.at("/spec/addresses/0");
        for (String field : List.of("recipient", "country", "postalCode", "phone", "email", "source", "verifiedAt",
            "createdBy", "createdAt", "updatedBy", "updatedAt")) {
            assertOmittedAllowed(savedAddress, address, field);
        }
        assertThat(savedAddress.path("instructions").textValue()).isEqualTo(" 原备注 ");
    }

    private static void assertOmittedAllowed(JsonNode stored, JsonNode schema, String field) {
        assertThat(stored.has(field)).as(field + " unknown value is omitted by Halo storage").isFalse();
        assertThat(schema.path("properties").has(field)).as(field + " schema is declared").isTrue();
        for (var required : schema.path("required")) { assertThat(required.textValue()).isNotEqualTo(field); }
    }

    private static JsonNode resolve(JsonNode schema, JsonNode definition) {
        return definition.has("$ref") ? schema.at(definition.path("$ref").asText().substring(1)) : definition;
    }

    private static SharedProfile convert(Unstructured source) {
        return V2AddressBookConversion.convert(List.of(source),
            List.of(new Target("BA1ABC", "profile", Map.of("old", "address")))).getFirst();
    }

    private static Unstructured source(String id, String callsign, Map<String, ?> fields) {
        var spec = new LinkedHashMap<String, Object>(fields);
        spec.put("callSign", callsign);
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", "AddressBookEntry");
        data.put("metadata", Map.of("name", id));
        data.put("spec", spec);
        return new Unstructured(data);
    }

    private static void assertProblem(Runnable call, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(InvalidConversion.class,
            error -> assertThat(error.code()).isEqualTo(code));
    }
}
