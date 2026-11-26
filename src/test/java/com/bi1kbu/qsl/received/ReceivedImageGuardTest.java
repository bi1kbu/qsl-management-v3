package com.bi1kbu.qsl.received;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImageGuard;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.card.EqslImages;
import com.bi1kbu.qsl.eqsl.send.EqslSendTask;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.server.handler.DefaultWebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class ReceivedImageGuardTest {
    private static final String NAME = "received-image";
    private static final String UNUSED = "unused-image";
    private static final String NATIVE = "/apis/storage.halo.run/v1alpha1/attachments/";
    private static final MediaType PATCH = MediaType.valueOf("application/json-patch+json");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ReceivedOperations operations = new ReceivedOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final EqslOperations eqslOperations = new EqslOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final ReceivedImageGuard guard = new ReceivedImageGuard(client, operations);
    private final Attachment attachment = attachment();
    private final List<ReceivedItem> items = new ArrayList<>();

    @BeforeEach
    void storage() {
        operations.indexesReady();
        eqslOperations.indexesReady();
        when(client.listBy(eq(EqslTemplate.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<EqslTemplate>(1, 1, 0, List.of())));
        when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 0, List.of())));
        when(client.listBy(eq(EqslSendTask.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 0, List.of())));
        when(client.listBy(eq(EqslSendAttempt.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 0, List.of())));
        items.add(item(false, false));
        when(client.fetch(Attachment.class, NAME)).thenReturn(Mono.just(attachment));
        when(client.listBy(eq(ReceivedItem.class), any(ListOptions.class), any(PageRequest.class)))
            .thenAnswer(call -> Mono.fromSupplier(() -> {
                ListOptions query = call.getArgument(1);
                String name;
                if (query.equals(referenceQuery(NAME))) { name = NAME; }
                else if (query.equals(referenceQuery(UNUSED))) { name = UNUSED; }
                else { throw new AssertionError("Reference query must cover every instance, current/history and soft deletion"); }
                var matching = items.stream().filter(item -> Stream.concat(item.getImages().stream(),
                    item.getImageHistory().stream()).anyMatch(image -> image.attachmentName().equals(name))).toList();
                return new ListResult<ReceivedItem>(1, 1, matching.size(), matching.stream().limit(1).toList());
            }));
    }

    @ParameterizedTest
    @ValueSource(strings = {"current", "history", "soft-deleted-history"})
    void deletionProtectsCurrentHistoricalAndSoftDeletedReferences(String location) {
        items.clear();
        items.add(item(!location.equals("current"), location.equals("soft-deleted-history")));
        assertBlocked(exchange(HttpMethod.DELETE, NAME, null, ""));
        verify(client).listBy(eq(ReceivedItem.class), eq(referenceQuery(NAME)), any(PageRequest.class));
    }

    @Test
    void ordinaryMetadataAndRenamedDisplayLabelPassWithExactBodyBytes() throws Exception {
        ObjectNode changed = JsonUtils.mapper().valueToTree(attachment);
        ((ObjectNode) changed.path("metadata").path("labels")).put("purpose", "整理完成");
        ((ObjectNode) changed.path("spec")).put("displayName", "可修改的显示名称.png");
        byte[] body = JsonUtils.mapper().writeValueAsBytes(changed);
        var target = exchange(HttpMethod.PUT, NAME, MediaType.APPLICATION_JSON, new String(body, StandardCharsets.UTF_8));
        var received = new AtomicReference<byte[]>();
        guard.filter(target, capture(received)).block();
        assertThat(target.getResponse().getStatusCode()).isNull();
        assertThat(received.get()).isEqualTo(body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"name", "deletionTimestamp", "annotations", "policyName", "mediaType", "permalink"})
    void putRejectsChangesToFileIdentityOrStorageReference(String field) throws Exception {
        ObjectNode changed = JsonUtils.mapper().valueToTree(attachment);
        switch (field) {
            case "name" -> ((ObjectNode) changed.path("metadata")).put(field, "another-id");
            case "deletionTimestamp" -> ((ObjectNode) changed.path("metadata")).put(field, "2026-10-27T01:00:00Z");
            case "annotations" -> ((ObjectNode) changed.path("metadata").path("annotations"))
                .put(Constant.LOCAL_REL_PATH_ANNO_KEY, "upload/changed.png");
            case "policyName" -> ((ObjectNode) changed.path("spec")).put(field, "another-policy");
            case "mediaType" -> ((ObjectNode) changed.path("spec")).put(field, "text/plain");
            case "permalink" -> ((ObjectNode) changed.path("status")).put(field, "/upload/changed.png");
            default -> throw new AssertionError(field);
        }
        assertBlocked(exchange(HttpMethod.PUT, NAME, MediaType.APPLICATION_JSON, JsonUtils.objectToJson(changed)));
    }

    @Test
    void jsonPatchAllowsMetadataButBlocksReplaceCopyMoveAndRemovalOfFileReferences() {
        String allowed = "[{\"op\":\"add\",\"path\":\"/metadata/labels/checked\",\"value\":\"yes\"},"
            + "{\"op\":\"replace\",\"path\":\"/spec/displayName\",\"value\":\"整理标签.png\"}]";
        var received = new AtomicReference<byte[]>();
        guard.filter(exchange(HttpMethod.PATCH, NAME, PATCH, allowed), capture(received)).block();
        assertThat(received.get()).isEqualTo(allowed.getBytes(StandardCharsets.UTF_8));
        for (String forbidden : List.of(
            "[{\"op\":\"replace\",\"path\":\"/status/permalink\",\"value\":\"/upload/changed.png\"}]",
            "[{\"op\":\"copy\",\"from\":\"/spec/policyName\",\"path\":\"/status/permalink\"}]",
            "[{\"op\":\"move\",\"from\":\"/metadata/annotations/" + pointer(Constant.URI_ANNO_KEY)
                + "\",\"path\":\"/metadata/annotations/" + pointer(Constant.LOCAL_REL_PATH_ANNO_KEY) + "\"}]",
            "[{\"op\":\"remove\",\"path\":\"/metadata/annotations\"}]"
        )) {
            assertBlocked(exchange(HttpMethod.PATCH, NAME, PATCH, forbidden));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DELETE", "PUT", "PATCH"})
    void attachmentsNeverSelectedForAnItemContinueThroughTheNativeChain(String method) {
        String body = method.equals("DELETE") ? "" : "native body remains untouched";
        var target = exchange(HttpMethod.valueOf(method), UNUSED, MediaType.APPLICATION_JSON, body);
        var called = new AtomicBoolean();
        var received = new AtomicReference<byte[]>();
        guard.filter(target, exchange -> {
            called.set(true);
            return body.isEmpty() ? Mono.empty() : capture(received).filter(exchange);
        }).block();
        assertThat(called).isTrue();
        assertThat(target.getResponse().getStatusCode()).isNull();
        if (!body.isEmpty()) { assertThat(received.get()).isEqualTo(body.getBytes(StandardCharsets.UTF_8)); }
        verify(client, never()).fetch(eq(Attachment.class), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"failure", "empty"})
    void unresolvedReferenceLookupDoesNotReachTheNativeMutation(String failure) {
        when(client.listBy(eq(ReceivedItem.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(failure.equals("empty") ? Mono.empty() : Mono.error(new IllegalStateException("reference lookup failed")));
        var called = new AtomicBoolean();
        assertThatThrownBy(() -> guard.filter(exchange(HttpMethod.DELETE, NAME, null, ""), target -> {
            called.set(true);
            return Mono.empty();
        }).block()).isInstanceOf(failure.equals("empty") ? ResponseStatusException.class : IllegalStateException.class);
        assertThat(called).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "malformed", "unsupported"})
    void protectedAttachmentsRejectUnreadableModificationBodies(String failure) {
        String body = failure.equals("empty") ? "" : "[{";
        MediaType type = failure.equals("unsupported") ? MediaType.TEXT_PLAIN : PATCH;
        var called = new AtomicBoolean();
        assertThatThrownBy(() -> guard.filter(exchange(HttpMethod.PATCH, NAME, type, body), target -> {
            called.set(true);
            return Mono.empty();
        }).block()).isInstanceOf(ResponseStatusException.class);
        assertThat(called).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "failure"})
    void protectedAttachmentLookupFailureCannotAuthorizeAReplacement(String failure) {
        when(client.fetch(Attachment.class, NAME)).thenReturn(failure.equals("missing")
            ? Mono.empty() : Mono.error(new IllegalStateException("attachment lookup failed")));
        var called = new AtomicBoolean();
        assertThatThrownBy(() -> guard.filter(exchange(HttpMethod.PUT, NAME, MediaType.APPLICATION_JSON, "{}"), target -> {
            called.set(true);
            return Mono.empty();
        }).block()).isInstanceOf(failure.equals("missing") ? ResponseStatusException.class : IllegalStateException.class);
        assertThat(called).isFalse();
    }

    @Test
    void cardAndReceivedGuardsReplayTheSameMetadataRequestAndReleaseBothIndependentGates() throws Exception {
        var cardOperations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        cardOperations.indexesReady();
        var cardGuard = new CardImageGuard(client, cardOperations, eqslOperations);
        when(client.listBy(eq(CardDesign.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<CardDesign>(1, 1, 1, List.of())));
        when(client.listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<Card>(1, 1, 0, List.of())));
        ObjectNode changed = JsonUtils.mapper().valueToTree(attachment);
        ((ObjectNode) changed.path("metadata").path("labels")).put("checked", "both reference owners");
        byte[] bytes = JsonUtils.mapper().writeValueAsBytes(changed);
        var received = new AtomicReference<byte[]>();
        cardGuard.filter(exchange(HttpMethod.PUT, NAME, MediaType.APPLICATION_JSON, new String(bytes, StandardCharsets.UTF_8)),
            target -> guard.filter(target, capture(received))).block(Duration.ofSeconds(3));
        assertThat(received.get()).isEqualTo(bytes);
        assertThat(cardOperations.run(() -> Mono.just("card gate free")).block(Duration.ofSeconds(3))).isEqualTo("card gate free");
        assertThat(operations.run(() -> Mono.just("received gate free")).block(Duration.ofSeconds(3))).isEqualTo("received gate free");
    }

    @ParameterizedTest
    @ValueSource(strings = {"shared", "received-only"})
    void haloSortedAttachmentChainCannotInvertTheBusinessGateOrder(String referenceOwner) throws Exception {
        var nativeCardAttempt = Sinks.<Void>one();
        var cardRequests = new AtomicInteger();
        var cardOperations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance()) {
            @Override
            public <T> Mono<T> run(Supplier<Mono<T>> operation) {
                var queued = super.run(operation);
                return cardRequests.incrementAndGet() == 2
                    ? queued.doOnSubscribe(ignored -> nativeCardAttempt.tryEmitEmpty()) : queued;
            }
        };
        cardOperations.indexesReady();
        when(client.listBy(eq(CardDesign.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<CardDesign>(1, 1,
                referenceOwner.equals("shared") ? 1 : 0, List.of())));
        when(client.listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<Card>(1, 1, 0, List.of())));
        var filters = new ArrayList<WebFilter>(List.of(guard, new CardImageGuard(client, cardOperations, eqslOperations)));
        // Halo sorts plugin filters this way; start in the opposite registration order.
        AnnotationAwareOrderComparator.sort(filters);
        var businessCompleted = new AtomicBoolean();
        // Keep Card occupied until the attachment request reaches its Card queue. If the
        // attachment already holds Received at that point, both operations deadlock.
        var business = cardOperations.run(() -> nativeCardAttempt.asMono().then(Mono.defer(() ->
            operations.run(() -> Mono.fromRunnable(() -> businessCompleted.set(true)))))
            .timeout(Duration.ofSeconds(1)));
        ObjectNode changed = JsonUtils.mapper().valueToTree(attachment);
        ((ObjectNode) changed.path("metadata").path("labels")).put("checked", "并发整理");
        ((ObjectNode) changed.path("spec")).put("displayName", "仍可更正的显示名.png");
        byte[] body = JsonUtils.mapper().writeValueAsBytes(changed);
        var received = new AtomicReference<byte[]>();
        var nativeMutations = new AtomicInteger();
        WebFilterChain chain = new DefaultWebFilterChain(target -> {
            nativeMutations.incrementAndGet();
            return capture(received).filter(target);
        }, filters);
        var allowed = exchange(HttpMethod.PUT, NAME, MediaType.APPLICATION_JSON,
            new String(body, StandardCharsets.UTF_8));

        // Bound the held business operation itself, so a regression also releases Card
        // and drains the native request before reporting failure; no executor is created.
        Mono.whenDelayError(business, chain.filter(allowed)).block(Duration.ofSeconds(3));

        assertThat(businessCompleted).isTrue();
        assertThat(nativeMutations).hasValue(1);
        assertThat(received.get()).isEqualTo(body);
        assertThat(allowed.getResponse().getStatusCode()).isNull();
        var forbidden = exchange(HttpMethod.PATCH, NAME, PATCH,
            "[{\"op\":\"replace\",\"path\":\"/status/permalink\",\"value\":\"/upload/replaced.png\"}]");
        chain.filter(forbidden).block(Duration.ofSeconds(3));
        assertThat(forbidden.getResponse().getStatusCode().value()).isEqualTo(403);
        assertThat(nativeMutations).hasValue(1);
        assertThat(received.get()).isEqualTo(body);
        assertThat(cardOperations.run(() -> Mono.just("card gate free")).block(Duration.ofSeconds(3)))
            .isEqualTo("card gate free");
        assertThat(operations.run(() -> Mono.just("received gate free")).block(Duration.ofSeconds(3)))
            .isEqualTo("received gate free");
    }

    @Test
    void ordinaryReadsAndNativeUploadRoutesDoNotDependOnReceivedIndexes() {
        operations.indexesStopped();
        var called = new AtomicBoolean();
        guard.filter(exchange(HttpMethod.GET, NAME, null, ""), target -> {
            called.set(true);
            return Mono.empty();
        }).block();
        assertThat(called).isTrue();
        called.set(false);
        guard.filter(MockServerWebExchange.from(MockServerHttpRequest.post(
            "/apis/uc.api.storage.halo.run/v1alpha1/attachments/-/upload").build()), target -> {
                called.set(true);
                return Mono.empty();
            }).block();
        assertThat(called).isTrue();
        verify(client, never()).listBy(eq(ReceivedItem.class), any(ListOptions.class), any(PageRequest.class));
    }

    private void assertBlocked(ServerWebExchange exchange) {
        var called = new AtomicBoolean();
        guard.filter(exchange, target -> { called.set(true); return Mono.empty(); }).block();
        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(403);
        assertThat(called).isFalse();
    }

    private static ListOptions referenceQuery(String name) {
        return ListOptions.builder().andQuery(equal("imageAttachmentNames", name)).build();
    }

    private static ReceivedItem item(boolean history, boolean deleted) {
        var item = new ReceivedItem();
        item.setMetadata(RequestIdentity.metadata("received-a"));
        var reference = new ReceivedImage(NAME, "/upload/received.png", "选入时的名称.png", ReceivedImage.Side.FRONT, null);
        item.setImages(history ? List.of() : List.of(reference));
        item.setImageHistory(history ? List.of(reference) : List.of());
        item.setSoftDeleted(deleted);
        return item;
    }

    private static WebFilterChain capture(AtomicReference<byte[]> received) {
        return exchange -> DataBufferUtils.join(exchange.getRequest().getBody()).doOnNext(buffer -> {
            byte[] bytes = new byte[buffer.readableByteCount()];
            buffer.read(bytes);
            DataBufferUtils.release(buffer);
            received.set(bytes);
        }).then();
    }

    private static MockServerWebExchange exchange(HttpMethod method, String name, MediaType type, String body) {
        var request = MockServerHttpRequest.method(method, NATIVE + name);
        if (type != null) { request.contentType(type); }
        return MockServerWebExchange.from(body.isEmpty() ? request.build() : request.body(body));
    }

    private static Attachment attachment() {
        var value = new Attachment();
        value.setMetadata(RequestIdentity.metadata(NAME));
        value.getMetadata().setAnnotations(Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY, "upload/received.png",
            Constant.URI_ANNO_KEY, "/upload/received.png"));
        value.getMetadata().setLabels(Map.of("purpose", "original"));
        var spec = new Attachment.AttachmentSpec();
        spec.setOwnerName("alice");
        spec.setPolicyName("default-policy");
        spec.setMediaType("image/png");
        spec.setDisplayName("received.png");
        value.setSpec(spec);
        var status = new Attachment.AttachmentStatus();
        status.setPermalink("/upload/received.png");
        value.setStatus(status);
        return value;
    }

    private static String pointer(String value) { return value.replace("~", "~0").replace("/", "~1"); }
}
