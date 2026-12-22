package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Scheme;
import run.halo.app.infra.utils.JsonUtils;

class ApplicationSchemaTest {
    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void explicitlyConfirmedEyeSubjectRoundTripsAndOldMissingValueStaysUnknown() {
        var application = application(new PublicQsoFields(null, null, null, null, null, null, null, null));
        var spec = application.getSpec();
        application.setSpec(new CardApplication.Spec(spec.callsignId(), CardApplication.Kind.EYEBALL,
            spec.stationCallsign(), "EA8/BI1KBU/P", spec.submittedAt(), spec.selections(), spec.delivery(),
            spec.email(), spec.message(), spec.submissionDigest()));
        application.setConfirmedCallSubject("BI1KBU");

        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(application), CardApplication.class);
        assertThat(restored.getSpec().call()).isEqualTo("EA8/BI1KBU/P");
        assertThat(restored.callSubject()).isEqualTo("BI1KBU");
        var old = (ObjectNode) JsonUtils.mapper().valueToTree(application);
        old.remove("confirmedCallSubject");
        var historical = JsonUtils.jsonToObject(old.toString(), CardApplication.class);
        assertThat(historical.getSpec().call()).isEqualTo("EA8/BI1KBU/P");
        assertThat(historical.callSubject()).isNull();

        JsonNode schema = Scheme.buildFromType(CardApplication.class).openApiSchema();
        var property = resolve(schema, schema).path("properties").path("confirmedCallSubject");
        assertThat(property.path("type").asText()).isEqualTo("string");
        assertThat(property.path("nullable").asBoolean()).isTrue();
    }

    @Test
    void legalUnknownQthIsExplicitNullAndAcceptedByTheApplicationStorageSchema() {
        var application = application(new PublicQsoFields("BI1KBU", "BG1TEST/P", "2026-11-11", "12:00:00",
            "CW", "20m", "14.050", null));

        assertNullableStoredFields(application, List.of("qth"));
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(application), CardApplication.class);
        assertThat(restored.getSpec()).isEqualTo(application.getSpec());
        assertThat(restored.getSpec().selections().getFirst().qso().qth()).isNull();
    }

    @Test
    void everyUnknownPublicQsoFieldKeepsItsExplicitNullStorageContract() {
        var application = application(new PublicQsoFields(null, null, null, null, null, null, null, null));

        assertNullableStoredFields(application,
            List.of("stationCallsign", "call", "qsoDate", "timeOn", "mode", "band", "freq", "qth"));
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(application), CardApplication.class);
        assertThat(restored.getSpec()).isEqualTo(application.getSpec());
    }

    @Test
    void historicalReviewAndCreatedCardKeepUnknownPeopleAndTimesWithoutInventingARun() {
        var application = application(new PublicQsoFields(null, null, null, null, null, null, null, null));
        application.decide(new CardApplication.Decision(CardApplication.State.APPROVED, null, null, null));
        application.setItemResults(List.of(new ApplicationFulfilment.Result(1,
            ApplicationFulfilment.ItemState.CREATED, "card-history", null, null, null)));

        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(application), CardApplication.class);
        assertThat(restored.getDecisions()).isEqualTo(application.getDecisions());
        assertThat(restored.getItemResults()).isEqualTo(application.getItemResults());
        assertThat(restored.getFulfilment()).isNull();
        assertThat(restored.currentDecision().actor()).isNull();
        assertThat(restored.currentDecision().at()).isNull();
        assertThat(restored.getItemResults().getFirst().actor()).isNull();
        assertThat(restored.getItemResults().getFirst().at()).isNull();
        assertHistoricalMetadataNullable("decisions");
        assertHistoricalMetadataNullable("itemResults");
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void staffOnlyApplicationAndCorrectionPersistWithoutPublicCredentials() {
        var application = application(new PublicQsoFields(null, null, null, null, null, null, null, null));
        application.setProgressToken(null);
        application.setCorrections(List.of(new ApplicationCorrection("round", "digest", null, "operator",
            Instant.parse("2026-11-11T01:02:03Z"), Instant.parse("2026-11-18T01:02:03Z"), "请核实地址", null)));

        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(application), CardApplication.class);
        assertThat(restored.getProgressToken()).isNull();
        assertThat(restored.lastCorrection().token()).isNull();
        assertThat(restored.publicAccessAvailable()).isFalse();
        assertThat(JsonUtils.mapper().valueToTree(application).has("publicAccessAvailable")).isFalse();
        JsonNode schema = Scheme.buildFromType(CardApplication.class).openApiSchema();
        JsonNode root = resolve(schema, schema);
        assertThat(root.path("properties").path("progressToken").path("nullable").asBoolean()).isTrue();
        JsonNode correction = resolve(schema, root.path("properties").path("corrections").path("items"));
        assertThat(correction.path("properties").path("token").path("nullable").asBoolean()).isTrue();
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void unknownHistoricalSubmissionTimeRemainsNullInStorageAndSchema() {
        var application = application(new PublicQsoFields(null, null, null, null, null, null, null, null));
        var spec = application.getSpec();
        application.setSpec(new CardApplication.Spec(spec.callsignId(), spec.kind(), spec.stationCallsign(),
            spec.call(), null, spec.selections(), spec.delivery(), spec.email(), spec.message(), spec.submissionDigest()));
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(application), CardApplication.class);
        assertThat(restored.getSpec().submittedAt()).isNull();
        JsonNode schema = Scheme.buildFromType(CardApplication.class).openApiSchema();
        JsonNode specSchema = resolve(schema, resolve(schema, schema).path("properties").path("spec"));
        assertThat(specSchema.path("properties").path("submittedAt").path("nullable").asBoolean()).isTrue();
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void historicalContactKeepsKnownAddressAndUnknownRecipientWithoutBreakingStorage() {
        var application = application(new PublicQsoFields(null, null, null, null, null, null, null, null));
        var spec = application.getSpec();
        var contact = new CardApplication.Contact(null, null, "原有完整地址", null, "100000", null);
        application.setSpec(new CardApplication.Spec(spec.callsignId(), spec.kind(), spec.stationCallsign(),
            spec.call(), spec.submittedAt(), spec.selections(), new CardApplication.Delivery(
                CardApplication.Route.DIRECT, contact, null, null), spec.email(), spec.message(), spec.submissionDigest()));
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(application), CardApplication.class);
        assertThat(restored.getSpec().delivery().contact()).isEqualTo(contact);
        JsonNode schema = Scheme.buildFromType(CardApplication.class).openApiSchema();
        JsonNode specSchema = resolve(schema, resolve(schema, schema).path("properties").path("spec"));
        JsonNode delivery = resolve(schema, specSchema.path("properties").path("delivery"));
        JsonNode contactSchema = resolve(schema, delivery.path("properties").path("contact"));
        for (String field : List.of("recipient", "addressLine1", "addressLine2", "country", "postalCode", "phone")) {
            assertThat(contactSchema.path("properties").path(field).path("nullable").asBoolean()).as(field).isTrue();
        }
    }

    @SuppressWarnings({"removal", "deprecation"})
    private static void assertHistoricalMetadataNullable(String field) {
        JsonNode schema = Scheme.buildFromType(CardApplication.class).openApiSchema();
        JsonNode root = resolve(schema, schema);
        JsonNode item = resolve(schema, root.path("properties").path(field).path("items"));
        for (String name : List.of("actor", "at")) {
            assertThat(item.path("properties").path(name).path("nullable").asBoolean())
                .as(field + "." + name + " accepts unknown historical metadata").isTrue();
        }
    }

    @SuppressWarnings({"removal", "deprecation"})
    private static void assertNullableStoredFields(CardApplication application, List<String> fields) {
        JsonNode stored = JsonUtils.mapper().valueToTree(application);
        JsonNode qso = stored.path("spec").path("selections").get(0).path("qso");
        JsonNode schema = Scheme.buildFromType(CardApplication.class).openApiSchema();
        JsonNode spec = resolve(schema, resolve(schema, schema).path("properties").path("spec"));
        JsonNode selection = resolve(schema, spec.path("properties").path("selections").path("items"));
        JsonNode qsoSchema = resolve(schema, selection.path("properties").path("qso"));
        for (String field : fields) {
            assertThat(qso.has(field)).as(field + " stays present in Halo storage").isTrue();
            assertThat(qso.path(field).isNull()).as(field + " keeps its unknown value").isTrue();
            JsonNode property = qsoSchema.path("properties").path(field);
            assertThat(property.path("type").asText()).as(field + " is a string field").isEqualTo("string");
            assertThat(property.path("nullable").asBoolean())
                .as(field + " schema accepts the null emitted by Halo storage").isTrue();
        }
    }

    private static CardApplication application(PublicQsoFields qso) {
        var value = new CardApplication();
        value.setMetadata(RequestIdentity.metadata("application-schema"));
        value.setSpec(new CardApplication.Spec("instance", CardApplication.Kind.QSL, "BI1KBU", "BG1TEST/P",
            Instant.parse("2026-11-11T01:02:03Z"), List.of(new CardApplication.Selection("qso", "revision", qso,
                "design", "测试卡款", null)), new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("收件人", null, "完整地址", null, null, null), null, null),
            null, null, "digest"));
        return value;
    }

    private static JsonNode resolve(JsonNode schema, JsonNode definition) {
        if (!definition.has("$ref")) { return definition; }
        String reference = definition.path("$ref").asText();
        assertThat(reference).startsWith("#/components/schemas/");
        JsonNode resolved = schema.at(reference.substring(1));
        assertThat(resolved.isMissingNode()).as(reference + " resolves").isFalse();
        return resolved;
    }
}
