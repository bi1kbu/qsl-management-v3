package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.extension.Scheme;
import run.halo.app.notification.UserIdentity;

final class ApplicationReasonSchemaAssertions {
    private ApplicationReasonSchemaAssertions() { }

    static void assertRequiredAuthor(UserIdentity author) {
        JsonNode schema = Scheme.buildFromType(Reason.class).openApiSchema();
        JsonNode spec = resolve(schema, resolve(schema, schema).path("properties").path("spec"));
        assertThat(spec.path("required").toString()).contains("\"author\"");
        assertThat(author).as("Halo Reason storage schema requires spec.author").isNotNull();
        assertThat(author.name()).isNotBlank();
    }

    private static JsonNode resolve(JsonNode schema, JsonNode definition) {
        return definition.has("$ref") ? schema.at(definition.path("$ref").asText().substring(1)) : definition;
    }
}
