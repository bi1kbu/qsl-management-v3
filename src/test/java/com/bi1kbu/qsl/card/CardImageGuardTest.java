package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class CardImageGuardTest {
    private static final ObjectMapper JSON = JsonUtils.mapper();
    private static final String NAME = "design-image";
    private static final String PATH = "/upload/card.png";

    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CardOperations operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final CardImageGuard guard = new CardImageGuard(client, operations);
    private final Attachment current = attachment();

    @BeforeEach
    void readyIndexes() {
        operations.indexesReady();
        references(true, false);
    }

    @Test
    void deletionIsDeniedForAnyActorWhenDesignOrCardReferencesTheAttachment() {
        var exchange = exchange(HttpMethod.DELETE, null, new byte[0]);
        var called = new AtomicReference<>(false);

        guard.filter(exchange, ignored -> {
            called.set(true);
            return Mono.empty();
        }).block();

        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(403);
        assertThat(called.get()).isFalse();

        references(false, true);
        var cardSnapshot = exchange(HttpMethod.DELETE, null, new byte[0]);
        guard.filter(cardSnapshot, ignored -> Mono.empty()).block();
        assertThat(cardSnapshot.getResponse().getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void putCanEditOrdinaryMetadataAndReplaysTheExactRequestBody() throws Exception {
        when(client.fetch(Attachment.class, NAME)).thenReturn(Mono.just(current));
        JsonNode updated = JSON.valueToTree(current);
        ((com.fasterxml.jackson.databind.node.ObjectNode) updated.path("metadata").path("labels"))
            .put("purpose", "qsl-card");
        byte[] body = JSON.writeValueAsBytes(updated);
        var exchange = exchange(HttpMethod.PUT, MediaType.APPLICATION_JSON, body);
        var received = new AtomicReference<byte[]>();

        guard.filter(exchange, captureBody(received)).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(received.get()).isEqualTo(body);
    }

    @Test
    void putCannotChangeFilePathOrDeletionTimestamp() throws Exception {
        when(client.fetch(Attachment.class, NAME)).thenReturn(Mono.just(current));
        JsonNode changedPath = JSON.valueToTree(current);
        ((com.fasterxml.jackson.databind.node.ObjectNode) changedPath.path("metadata").path("annotations"))
            .put(Constant.LOCAL_REL_PATH_ANNO_KEY, "upload/replaced.png");
        assertBlocked(exchange(HttpMethod.PUT, MediaType.APPLICATION_JSON, JSON.writeValueAsBytes(changedPath)));

        JsonNode deleted = JSON.valueToTree(current);
        ((com.fasterxml.jackson.databind.node.ObjectNode) deleted.path("metadata"))
            .put("deletionTimestamp", "2026-10-23T00:00:00Z");
        assertBlocked(exchange(HttpMethod.PUT, MediaType.APPLICATION_JSON, JSON.writeValueAsBytes(deleted)));

        JsonNode changedPermalink = JSON.valueToTree(current);
        ((com.fasterxml.jackson.databind.node.ObjectNode) changedPermalink.path("status"))
            .put("permalink", "https://other.example.test" + PATH);
        assertBlocked(exchange(HttpMethod.PUT, MediaType.APPLICATION_JSON,
            JSON.writeValueAsBytes(changedPermalink)));
    }

    @Test
    void jsonPatchUsesHaloJsonPatchSemanticsAndStillAllowsLabelChanges() throws Exception {
        when(client.fetch(Attachment.class, NAME)).thenReturn(Mono.just(current));
        byte[] allowed = ("[{\"op\":\"add\",\"path\":\"/metadata/labels/purpose\","
            + "\"value\":\"qsl-card\"}]").getBytes(StandardCharsets.UTF_8);
        var received = new AtomicReference<byte[]>();
        guard.filter(exchange(HttpMethod.PATCH,
                MediaType.valueOf("application/json-patch+json"), allowed), captureBody(received))
            .block();
        assertThat(received.get()).isEqualTo(allowed);

        for (String patch : List.of(
            "[{\"op\":\"replace\",\"path\":\"/metadata/annotations/"
                + escapePointer(Constant.LOCAL_REL_PATH_ANNO_KEY) + "\",\"value\":\"upload/other.png\"}]",
            "[{\"op\":\"add\",\"path\":\"/metadata/deletionTimestamp\","
                + "\"value\":\"2026-10-23T00:00:00Z\"}]",
            "[{\"op\":\"copy\",\"from\":\"/metadata/annotations/"
                + escapePointer(Constant.LOCAL_REL_PATH_ANNO_KEY) + "\",\"path\":\"/metadata/annotations/"
                + escapePointer(Constant.URI_ANNO_KEY) + "\"}]"
        )) {
            assertBlocked(exchange(HttpMethod.PATCH,
                MediaType.valueOf("application/json-patch+json"), patch.getBytes(StandardCharsets.UTF_8)));
        }
    }

    @Test
    void malformedPatchAndStorageLookupErrorsRemainVisible() throws Exception {
        when(client.fetch(Attachment.class, NAME)).thenReturn(Mono.just(current));
        var malformed = exchange(HttpMethod.PATCH, MediaType.valueOf("application/json-patch+json"),
            "[{".getBytes(StandardCharsets.UTF_8));
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> guard.filter(malformed,
            ignored -> Mono.empty()).block())).isNotNull();

        var failure = new IllegalStateException("card image index unavailable");
        when(client.listBy(eq(CardDesign.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.error(failure));
        var delete = exchange(HttpMethod.DELETE, null, new byte[0]);
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> guard.filter(delete,
            ignored -> Mono.empty()).block())).isSameAs(failure);
    }

    private void assertBlocked(ServerWebExchange exchange) {
        when(client.fetch(Attachment.class, NAME)).thenReturn(Mono.just(current));
        var called = new AtomicReference<>(false);
        guard.filter(exchange, ignored -> {
            called.set(true);
            return Mono.empty();
        }).block();
        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(403);
        assertThat(called.get()).isFalse();
    }

    private void references(boolean design, boolean card) {
        when(client.listBy(eq(CardDesign.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, design ? 1 : 0, List.of())));
        when(client.listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, card ? 1 : 0, List.of())));
    }

    private static WebFilterChain captureBody(AtomicReference<byte[]> received) {
        return exchange -> DataBufferUtils.join(exchange.getRequest().getBody())
            .doOnNext(buffer -> {
                byte[] bytes = new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                DataBufferUtils.release(buffer);
                received.set(bytes);
            }).then();
    }

    private static MockServerWebExchange exchange(HttpMethod method, MediaType mediaType, byte[] body) {
        var request = MockServerHttpRequest.method(method, "/apis/storage.halo.run/v1alpha1/attachments/" + NAME);
        if (mediaType != null) {
            request.contentType(mediaType);
        }
        return MockServerWebExchange.from(body.length == 0 ? request.build()
            : request.body(new String(body, StandardCharsets.UTF_8)));
    }

    private static Attachment attachment() {
        var attachment = new Attachment();
        attachment.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(NAME));
        attachment.getMetadata().setCreationTimestamp(Instant.parse("2026-10-23T00:00:00Z"));
        attachment.getMetadata().setAnnotations(java.util.Map.of(
            Constant.LOCAL_REL_PATH_ANNO_KEY, "attachments/upload/card.png",
            Constant.URI_ANNO_KEY, "/upload/card.png"));
        attachment.getMetadata().setLabels(java.util.Map.of("purpose", "original"));
        var spec = new Attachment.AttachmentSpec();
        spec.setOwnerName("alice");
        spec.setPolicyName("default-policy");
        spec.setMediaType("image/png");
        attachment.setSpec(spec);
        var status = new Attachment.AttachmentStatus();
        status.setPermalink("https://example.test" + PATH);
        attachment.setStatus(status);
        return attachment;
    }

    private static String escapePointer(String value) {
        return value.replace("~", "~0").replace("/", "~1");
    }
}
