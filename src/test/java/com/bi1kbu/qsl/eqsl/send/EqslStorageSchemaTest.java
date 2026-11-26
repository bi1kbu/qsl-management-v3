package com.bi1kbu.qsl.eqsl.send;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.Alignment;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.VerticalAlignment;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateModels;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URL;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.openapi4j.core.model.v3.OAI3;
import org.openapi4j.core.model.v3.OAI3Context;
import org.openapi4j.schema.validator.ValidationContext;
import org.openapi4j.schema.validator.ValidationData;
import org.openapi4j.schema.validator.v3.SchemaValidator;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

class EqslStorageSchemaTest extends EqslSendFixture {
    @Override
    EqslCard.QsoSnapshot qso(String id) {
        return new EqslCard.QsoSnapshot(id, "qso-revision", JsonUtils.jsonToObject("""
            {"qsoId":"%s","callsignId":"scope","stationCallsign":"BI1KBU/P",
             "call":"BG1TEST/M","qsoDate":"2026-11-24","timeOn":"08:00:00",
             "qth":"北京市 海淀区","freq":"14.050000","version":1,
             "createdBy":"alice","createdAt":"2026-11-24T08:00:00Z",
             "updatedBy":"alice","updatedAt":"2026-11-24T08:00:00Z","referenceWarnings":[]}
            """.formatted(id), ApiModels.QsoView.class));
    }

    @Test
    void newTaskStoresKnownQsoFactsAndAllowsUnknownOptionalFields() {
        var task = task("new-task-schema", 1, false);
        task.setState(EqslSendTask.State.DRAFT);
        assertStoredQso(task, "spec/plan/*/qso/data");
    }

    @Test
    void cardSnapshotStoresTheSameKnownAndUnknownQsoFacts() {
        assertStoredQso(card("card-schema", "qso-schema"), "currentSnapshot/qso/data");
    }

    @Test
    void resendTaskAndAttemptPreserveTheOriginalSnapshotWithUnknownFields() {
        var task = task("resend-schema", 1, true);
        assertStoredQso(task, "spec/plan/*/existingSnapshot/qso/data");
        assertStoredQso(attempt(task, 1, EqslSendAttempt.State.SENDING), "spec/cardSnapshot/qso/data");
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void migratedQsoDoesNotRequireInventedCreationOrUpdateFacts() {
        JsonNode stored = JsonUtils.mapper().valueToTree(task("historical-task-schema", 1, false));
        ObjectNode qso = (ObjectNode) stored.at("/spec/plan/0/qso/data");
        for (String field : List.of("createdBy", "createdAt", "updatedBy", "updatedAt")) {
            qso.putNull(field);
        }
        assertStoredQso(JsonUtils.jsonToObject(stored.toString(), EqslSendTask.class), "spec/plan/*/qso/data");
    }

    @Test
    void cardImageAndMailSnapshotsHaveDistinctStorageSchemas() {
        var task = task("distinct-snapshots", 1, true);
        assertSchemaFields(task, "spec/plan/*/imageTemplate", "templateId", "layout", "image");
        assertSchemaFields(task, "spec/plan/*/mailTemplate", "templateId", "subject", "body");
        assertSchemaFields(task, "spec/plan/*/existingSnapshot", "snapshotId", "qso", "template", "png");
        assertSchemaFields(card("distinct-card", "qso"), "currentSnapshot/template", "templateId", "layout", "image");
        var attempt = attempt(task, 1, EqslSendAttempt.State.FAILED);
        assertSchemaFields(attempt, "spec/cardSnapshot", "snapshotId", "qso", "template", "png");
        assertSchemaFields(attempt, "spec/mailTemplate", "templateId", "subject", "body");
    }

    @ParameterizedTest
    @NullSource
    @EnumSource(VerticalAlignment.class)
    void nativeStorageAcceptsLegacyAndNinePositionAlignmentInEveryTemplateSnapshot(VerticalAlignment vertical) throws Exception {
        var task = task("alignment-schema", 1, true);
        var card = cardObjects.get("card-1");
        var attempt = attempt(task, 1, EqslSendAttempt.State.SENDING);
        var image = new EqslTemplate();
        image.setMetadata(RequestIdentity.metadata("image-template"));
        image.setSpec(new EqslTemplate.Spec("scope", "中文卡图", true, template.layout(), "alice", NOW, "alice", NOW));
        image.setImage(template.image()); image.setBusinessRevision("image-revision"); image.setCreationDigest("create-image");
        for (var horizontal : Alignment.values()) {
            var element = new EqslTemplateModels.Element("call", "{{call}}", 0L, 0L, 64L, 64L,
                "noto-sans-sc", 20.0, "#123456", false, false, horizontal, vertical);
            JsonNode elements = Unstructured.OBJECT_MAPPER.valueToTree(List.of(element));
            for (var value : List.of(image, card, task, attempt)) {
                JsonNode input = Unstructured.OBJECT_MAPPER.valueToTree(value);
                var layouts = input.findParents("elements");
                assertThat(layouts).as(value.getKind() + " carries a template layout").isNotEmpty();
                for (var layout : layouts) { ((ObjectNode) layout).set("elements", elements.deepCopy()); }
                JsonNode persisted = assertNativeStorageAccepts(value, input);
                assertThat(persisted).as(value.getKind() + " keeps the stored alignment").isEqualTo(input);
                for (var stored : persisted.findParents("alignment")) {
                    assertThat(stored.path("alignment").asText()).isEqualTo(horizontal.name());
                    if (vertical == null) { assertThat(stored.has("verticalAlignment")).isFalse(); }
                    else { assertThat(stored.path("verticalAlignment").asText()).isEqualTo(vertical.name()); }
                }
            }
        }
    }

    private static JsonNode assertNativeStorageAccepts(AbstractExtension original, JsonNode input) throws Exception {
        var converted = Unstructured.OBJECT_MAPPER.treeToValue(input, original.getClass());
        JsonNode persisted = Unstructured.OBJECT_MAPPER.valueToTree(converted);
        JsonNode schema = Scheme.buildFromType(original.getClass()).openApiSchema();
        var context = new ValidationContext<OAI3>(new OAI3Context(new URL("file:/"), schema));
        context.setFastFail(false);
        var validation = new ValidationData<>();
        new SchemaValidator(context, null, schema).validate(persisted, validation);
        assertThat(validation.isValid()).as("Halo native %s storage validation: %s", original.getKind(), validation.results()).isTrue();
        return persisted;
    }

    private static void assertSchemaFields(AbstractExtension value, String path, String... fields) {
        JsonNode schema = Scheme.buildFromType(value.getClass()).openApiSchema();
        JsonNode definition = resolve(schema, schema);
        for (String part : path.split("/")) {
            definition = resolve(schema, part.equals("*") ? definition.path("items") : definition.path("properties").path(part));
        }
        for (String field : fields) {
            assertThat(definition.path("properties").has(field)).as(value.getKind() + " " + path + "/" + field).isTrue();
        }
    }

    @SuppressWarnings({"removal", "deprecation"})
    private static void assertStoredQso(AbstractExtension value, String path) {
        JsonNode schema = Scheme.buildFromType(value.getClass()).openApiSchema();
        JsonNode definition = resolve(schema, schema);
        JsonNode stored = JsonUtils.mapper().valueToTree(value);
        JsonNode qso = stored;
        for (String part : path.split("/")) {
            if (part.equals("*")) {
                definition = resolve(schema, definition.path("items"));
                qso = qso.path(0);
            } else {
                definition = resolve(schema, definition.path("properties").path(part));
                qso = qso.path(part);
            }
        }
        assertThat(qso.isObject()).as(path + " contains the persisted QSO").isTrue();
        assertThat(definition.path("properties").has("qsoId"))
            .as(path + " resolves to the QSO schema: " + definition).isTrue();
        assertThat(qso.path("stationCallsign").asText()).isEqualTo("BI1KBU/P");
        assertThat(qso.path("call").asText()).isEqualTo("BG1TEST/M");
        assertThat(qso.path("qsoDate").asText()).isEqualTo("2026-11-24");
        assertThat(qso.path("timeOn").asText()).isEqualTo("08:00:00");
        assertThat(qso.path("qth").asText()).isEqualTo("北京市 海淀区");
        assertThat(qso.path("freq").asText()).isEqualTo("14.050000");
        for (String field : List.of("activityId", "band", "mode", "details", "importOrigin")) {
            assertThat(qso.has(field) && qso.path(field).isNull())
                .as(path + "/" + field + " retains an explicit unknown value").isTrue();
        }
        var fields = qso.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            if (field.getValue().isNull()) {
                assertThat(resolve(schema, definition.path("properties").path(field.getKey())).path("nullable").asBoolean())
                    .as(value.getKind() + " " + path + "/" + field.getKey()
                        + " schema accepts the null emitted by Halo storage").isTrue();
            }
        }
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(value), value.getClass());
        JsonNode restoredJson = JsonUtils.mapper().valueToTree(restored);
        assertThat(restoredJson).isEqualTo(stored);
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
