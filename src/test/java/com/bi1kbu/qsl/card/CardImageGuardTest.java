package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.card.EqslImages;
import com.bi1kbu.qsl.eqsl.send.EqslSendTask;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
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
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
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
    private final EqslOperations eqslOperations = new EqslOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final CardImageGuard guard = new CardImageGuard(client, operations, eqslOperations);
    private final Attachment current = attachment();

    @BeforeEach
    void readyIndexes() {
        operations.indexesReady();
        eqslOperations.indexesReady();
        when(client.fetch(Attachment.class, NAME)).thenReturn(Mono.empty());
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

    @Test
    void electronicTemplateReferencesBlockDeletionAndFileReplacementAcrossAllInstances() throws Exception {
        references(false, false);
        templateReferences(1);
        assertBlocked(exchange(HttpMethod.DELETE, null, new byte[0]));
        var expected = ListOptions.builder().andQuery(
            run.halo.app.extension.index.query.Queries.equal("imageAttachmentNames", NAME)).build();
        verify(client).listBy(eq(EqslTemplate.class), eq(expected), any(PageRequest.class));
        JsonNode changed = JSON.valueToTree(current);
        ((com.fasterxml.jackson.databind.node.ObjectNode) changed.path("status"))
            .put("permalink", "/upload/replaced.png");
        assertBlocked(exchange(HttpMethod.PUT, MediaType.APPLICATION_JSON, JSON.writeValueAsBytes(changed)));
        assertBlocked(exchange(HttpMethod.PATCH, MediaType.valueOf("application/json-patch+json"),
            "[{\"op\":\"replace\",\"path\":\"/status/permalink\",\"value\":\"/upload/replaced.png\"}]"
                .getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void electronicTemplateProtectionStillAllowsOrdinaryMetadataEdits() throws Exception {
        references(false, false);
        templateReferences(1);
        when(client.fetch(Attachment.class, NAME)).thenReturn(Mono.just(current));
        JsonNode changed = JSON.valueToTree(current);
        ((com.fasterxml.jackson.databind.node.ObjectNode) changed.path("metadata").path("labels"))
            .put("purpose", "电子卡底图");
        byte[] body = JSON.writeValueAsBytes(changed);
        var received = new AtomicReference<byte[]>();
        guard.filter(exchange(HttpMethod.PUT, MediaType.APPLICATION_JSON, body), captureBody(received)).block();
        assertThat(received.get()).isEqualTo(body);
    }

    @Test
    void generatedImageRemainsProtectedBeforeCardOrTaskReferenceWasSaved() throws Exception {
        references(false, false);
        current.getMetadata().setAnnotations(new java.util.HashMap<>(current.getMetadata().getAnnotations()));
        current.getMetadata().getAnnotations().put(EqslImages.MARKER_KEY, EqslImages.MARKER);
        current.getMetadata().getAnnotations().put(EqslImages.HASH_KEY, "a".repeat(64));
        when(client.fetch(Attachment.class, NAME)).thenReturn(Mono.just(current));

        assertBlocked(exchange(HttpMethod.DELETE, null, new byte[0]));
        JsonNode changed = JSON.valueToTree(current);
        ((com.fasterxml.jackson.databind.node.ObjectNode) changed.path("metadata").path("annotations"))
            .remove(EqslImages.MARKER_KEY);
        assertBlocked(exchange(HttpMethod.PUT, MediaType.APPLICATION_JSON, JSON.writeValueAsBytes(changed)));
        String patch = "[{\"op\":\"remove\",\"path\":\"/metadata/annotations/"
            + escapePointer(EqslImages.MARKER_KEY) + "\"}]";
        assertBlocked(exchange(HttpMethod.PATCH, MediaType.valueOf("application/json-patch+json"),
            patch.getBytes(StandardCharsets.UTF_8)));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"card", "task", "attempt"})
    void electronicCardAndFixedSendContentProtectTheirImages(String owner) {
        references(false, false);
        if (owner.equals("card")) {
            when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class)))
                .thenReturn(Mono.just(new ListResult<>(1, 1, 1, List.of())));
        } else if (owner.equals("task")) {
            when(client.listBy(eq(EqslSendTask.class), any(ListOptions.class), any(PageRequest.class)))
                .thenReturn(Mono.just(new ListResult<>(1, 1, 1, List.of())));
        } else {
            when(client.listBy(eq(EqslSendAttempt.class), any(ListOptions.class), any(PageRequest.class)))
                .thenReturn(Mono.just(new ListResult<>(1, 1, 1, List.of())));
        }
        assertBlocked(exchange(HttpMethod.DELETE, null, new byte[0]));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"empty", "failure"})
    void electronicReferenceLookupFailuresNeverAuthorizeNativeAttachmentChanges(String state) {
        references(false, false);
        var failure = new IllegalStateException("electronic image index unavailable");
        when(client.listBy(eq(EqslTemplate.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(state.equals("failure") ? Mono.error(failure) : Mono.empty());
        when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 0, List.of())));
        when(client.listBy(eq(EqslSendTask.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 0, List.of())));
        when(client.listBy(eq(EqslSendAttempt.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 0, List.of())));
        var called = new AtomicReference<>(false);
        var thrown = org.assertj.core.api.Assertions.catchThrowable(() -> guard.filter(
            exchange(HttpMethod.DELETE, null, new byte[0]), ignored -> {
                called.set(true);
                return Mono.empty();
            }).block());
        if (state.equals("failure")) { assertThat(thrown).isSameAs(failure); }
        else { assertThat(thrown).isInstanceOf(ResponseStatusException.class).hasMessageContaining("图片引用查询"); }
        assertThat(called.get()).isFalse();
    }

    @Test
    void attachmentDeletionWaitsForTemplateSelectionAndThenObservesItsSavedReference() {
        references(false, false);
        var releaseSelection = Sinks.<Void>one();
        var selected = new java.util.concurrent.atomic.AtomicBoolean();
        var business = eqslOperations.run(() -> releaseSelection.asMono().then(Mono.fromRunnable(() -> {
            templateReferences(1);
            selected.set(true);
        }))).cache();
        var exchange = exchange(HttpMethod.DELETE, null, new byte[0]);
        var called = new java.util.concurrent.atomic.AtomicBoolean();
        var deletion = guard.filter(exchange, ignored -> {
            called.set(true);
            return Mono.empty();
        }).cache();
        var businessSubscription = business.subscribe();
        var deleteSubscription = deletion.subscribe();
        try {
            verify(client, org.mockito.Mockito.never()).listBy(eq(EqslTemplate.class), any(ListOptions.class), any(PageRequest.class));
            assertThat(called).isFalse();
            assertThat(exchange.getResponse().getStatusCode()).isNull();
        } finally {
            releaseSelection.tryEmitEmpty();
            Mono.whenDelayError(business, deletion).block(java.time.Duration.ofSeconds(3));
            businessSubscription.dispose();
            deleteSubscription.dispose();
        }
        assertThat(selected).isTrue();
        assertThat(called).isFalse();
        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(403);
        assertThat(eqslOperations.run(() -> Mono.just("free")).block()).isEqualTo("free");
    }

    @Test
    void unavailableElectronicIndexesCannotBeBypassedButUnreferencedImagesCanBeChanged() {
        references(false, false);
        var called = new java.util.concurrent.atomic.AtomicBoolean();
        guard.filter(exchange(HttpMethod.DELETE, null, new byte[0]), ignored -> {
            called.set(true);
            return Mono.empty();
        }).block();
        assertThat(called).isTrue();
        eqslOperations.indexesStopped();
        called.set(false);
        assertThatThrownBy(() -> guard.filter(exchange(HttpMethod.DELETE, null, new byte[0]), ignored -> {
            called.set(true);
            return Mono.empty();
        }).block()).isInstanceOf(ResponseStatusException.class).hasMessageContaining("电子卡暂不可用");
        assertThat(called).isFalse();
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
        templateReferences(0);
        when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 0, List.of())));
        when(client.listBy(eq(EqslSendTask.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 0, List.of())));
        when(client.listBy(eq(EqslSendAttempt.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 0, List.of())));
    }

    private void templateReferences(long count) {
        when(client.listBy(eq(EqslTemplate.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, count, List.of())));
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
