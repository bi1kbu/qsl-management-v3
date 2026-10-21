package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class StockServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final CardOperations operations = new CardOperations();
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardImageService images = mock(CardImageService.class);
    private final StockService service = new StockService(client, callsigns, operations, audit, images);
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private final Actor alice = new Actor("alice", false, true, true);
    private final Map<String, CardDesign> designs = new HashMap<>();
    private final Map<String, CardBatch> batches = new HashMap<>();

    @BeforeEach
    void storage() {
        when(callsigns.requireAccessible(any(Actor.class), any(String.class))).thenReturn(
            Mono.error(new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN, "无权访问此呼号实例")));
        when(callsigns.requireOperation(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        when(callsigns.requireAuditRecovery(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireOperation(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
        when(callsigns.requireManagement(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        operations.indexesReady();
        successfulAudit();
        when(images.view(null)).thenReturn(Mono.empty());
        when(client.fetch(eq(CardDesign.class), anyString())).thenAnswer(invocation ->
            Mono.fromSupplier(() -> copy(designs.get(invocation.getArgument(1)))));
        when(client.create(any(CardDesign.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            CardDesign design = invocation.getArgument(0);
            design.getMetadata().setVersion(1L);
            designs.put(design.getMetadata().getName(), copy(design));
            return design;
        }));
        when(client.fetch(eq(CardBatch.class), anyString())).thenAnswer(invocation ->
            Mono.fromSupplier(() -> copy(batches.get(invocation.getArgument(1)))));
        when(client.create(any(CardBatch.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            CardBatch batch = invocation.getArgument(0);
            batch.getMetadata().setVersion(1L);
            batches.put(batch.getMetadata().getName(), copy(batch));
            return batch;
        }));
        successfulUpdates();
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(Mono.just(0L));
        for (String id : new String[] {"instance-a", "instance-b"}) {
            var instance = new CallsignInstance();
            instance.setMetadata(RequestIdentity.metadata(id));
            instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "default-" + id,
                true, false, "alice", Instant.now(), "alice", Instant.now(), null, 0));
            when(callsigns.requireAccessible(alice, id)).thenReturn(Mono.just(instance));
        }
    }

    @Test
    void designRetryReturnsOriginalIdentityActorAndTimeButRejectsChangedContent() {
        var request = new StockModels.CreateDesign(UUID.randomUUID().toString(), " 测试卡款 ", null);
        var first = service.createDesign(alice, "instance-a", request).block();
        var retry = service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(request.requestId(), "测试卡款", null)).block();

        assertThat(retry).isEqualTo(first);
        assertThat(service.getDesign(alice, "instance-a", first.cardDesignId()).block())
            .isEqualTo(first);
        assertThat(first.createdBy()).isEqualTo("alice");
        assertThat(first.updatedAt()).isEqualTo(first.createdAt());
        assertThat(first.version()).isEqualTo(2L);
        assertThat(events).hasSize(1);
        assertThat(first.auditPending()).isFalse();
        assertThat(designs).hasSize(1);
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(request.requestId(), "另一卡款", null)).block())
            .hasMessageContaining("409");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void missingDesignNameCannotCreate(String name) {
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), name, null)).block())
            .hasMessageContaining("400");
        assertThat(designs).isEmpty();
    }

    @Test
    void designImageKeepsSelectedPathAndOriginalRetryDoesNotSelectAgain() {
        var image = new CardImage("attachment-a", "2026/card-a.png");
        var view = mock(CardImageService.ImageView.class);
        when(images.select(alice, "attachment-a")).thenReturn(Mono.just(image));
        when(images.view(image)).thenReturn(Mono.just(view));
        var request = new StockModels.CreateDesign(UUID.randomUUID().toString(), "带图卡款", " attachment-a ");

        var created = service.createDesign(alice, "instance-a", request).block();

        assertThat(created.image()).isSameAs(view);
        assertThat(designs.get(created.cardDesignId()).getImage()).isEqualTo(image);
        assertThat(events.values().iterator().next().changes()).contains(
            new AuditEvent.Change("imageAttachmentName", null, "attachment-a"),
            new AuditEvent.Change("imagePath", null, "2026/card-a.png"));
        when(images.select(alice, "attachment-a")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.BAD_REQUEST, "附件现已不可选")));
        assertThat(service.createDesign(alice, "instance-a", request).block()).isEqualTo(created);
        assertThat(service.getDesign(alice, "instance-a", created.cardDesignId()).block()).isEqualTo(created);
        assertThat(service.retryDesignAudit(alice, "instance-a", created.cardDesignId()).block()).isEqualTo(created);
        verify(images, times(1)).select(alice, "attachment-a");
        assertThat(events).hasSize(1);
    }

    @Test
    void sameDesignRequestCannotChangeOrRemoveImage() {
        var image = new CardImage("attachment-a", "2026/card-a.png");
        when(images.select(alice, "attachment-a")).thenReturn(Mono.just(image));
        when(images.view(image)).thenReturn(Mono.just(mock(CardImageService.ImageView.class)));
        String requestId = UUID.randomUUID().toString();
        service.createDesign(alice, "instance-a", new StockModels.CreateDesign(requestId, "原卡款", "attachment-a")).block();

        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(requestId, "原卡款", "attachment-b")).block()).hasMessageContaining("409");
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(requestId, "原卡款", null)).block()).hasMessageContaining("409");
        verify(images, never()).select(alice, "attachment-b");
        assertThat(designs).hasSize(1);
        assertThat(events).hasSize(1);
    }

    @Test
    void invalidImageSelectionCannotPersistDesignOrInventSuccess() {
        when(images.select(alice, "private-attachment")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "不是本人附件")));
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "被拒卡款", "private-attachment")).block())
            .hasMessageContaining("403");
        assertThat(designs).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void imageLookupFailureAfterSaveStaysVisibleAndSameRequestRecoversStoredDesign() {
        var image = new CardImage("attachment-a", "2026/card-a.png");
        when(images.select(alice, "attachment-a")).thenReturn(Mono.just(image));
        when(images.view(image)).thenReturn(Mono.error(new IllegalStateException("image lookup unavailable")));
        var request = new StockModels.CreateDesign(UUID.randomUUID().toString(), "可恢复卡款", "attachment-a");
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a", request).block())
            .hasMessageContaining("image lookup unavailable");
        var saved = designs.values().iterator().next();
        assertThat(saved.getPendingAudit()).isNull();
        when(images.view(image)).thenReturn(Mono.just(mock(CardImageService.ImageView.class)));
        var recovered = service.createDesign(alice, "instance-a", request).block();
        assertThat(recovered.cardDesignId()).isEqualTo(saved.getMetadata().getName());
        assertThat(designs).hasSize(1);
        assertThat(events).hasSize(1);
        verify(images, times(1)).select(alice, "attachment-a");
    }

    @Test
    void oversizedDesignNameCannotCreate() {
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "卡".repeat(129), null)).block())
            .hasMessageContaining("400");
        assertThat(designs).isEmpty();
    }

    @Test
    void sameRequestInDifferentInstancesHasSeparateIdentityAndCannotReadAcrossInstances() {
        var request = new StockModels.CreateDesign(UUID.randomUUID().toString(), "测试卡款", null);
        var first = service.createDesign(alice, "instance-a", request).block();
        var second = service.createDesign(alice, "instance-b", request).block();

        assertThat(first.cardDesignId()).isNotEqualTo(second.cardDesignId());
        assertThat(designs).hasSize(2);
        assertThatThrownBy(() -> service.getDesign(alice, "instance-b", first.cardDesignId()).block())
            .hasMessageContaining("404");
        assertThatThrownBy(() -> service.getDesign(alice, "instance-b", "absent").block())
            .hasMessageContaining("404");
    }

    @ParameterizedTest
    @MethodSource("validQuantities")
    void createsBatchAtQuantityBoundaries(long total, long initial) {
        var result = createBatch(total, initial);

        assertThat(result.totalQuantity()).isEqualTo(total);
        assertThat(result.initialAvailable()).isEqualTo(initial);
        assertThat(result.occupied()).isZero();
        assertThat(result.available()).isEqualTo(initial);
        assertThat(result.anomaly()).isFalse();
        assertThat(result.version()).isEqualTo(2L);
        assertThat(result.createdBy()).isEqualTo("alice");
        assertThat(result.updatedAt()).isEqualTo(result.createdAt());
    }

    private static Stream<Arguments> validQuantities() {
        return Stream.of(Arguments.of(0L, 0L), Arguments.of(20L, 0L),
            Arguments.of(20L, 20L), Arguments.of(Long.MAX_VALUE, Long.MAX_VALUE));
    }

    @ParameterizedTest
    @MethodSource("invalidQuantities")
    void rejectsInvalidOrMissingQuantityWithoutWriting(Long total, Long initial) {
        String designId = createDesign();
        assertThatThrownBy(() -> service.createBatch(alice, "instance-a",
            new StockModels.CreateBatch(UUID.randomUUID().toString(), designId, "测试批次",
                total, initial)).block()).hasMessageContaining("400");
        assertThat(batches).isEmpty();
    }

    private static Stream<Arguments> invalidQuantities() {
        return Stream.of(Arguments.of(null, 0L), Arguments.of(0L, null),
            Arguments.of(-1L, 0L), Arguments.of(0L, -1L), Arguments.of(10L, 11L));
    }

    @Test
    void batchRetryPreservesStoredBaselineAndRejectsChangedQuantitiesOrDesign() {
        String designId = createDesign();
        String anotherDesignId = createDesign();
        String requestId = UUID.randomUUID().toString();
        var request = new StockModels.CreateBatch(requestId, designId, "测试批次", 20L, 18L);
        var first = service.createBatch(alice, "instance-a", request).block();

        assertThat(service.createBatch(alice, "instance-a", request).block()).isEqualTo(first);
        assertThat(batches).hasSize(1);
        assertThatThrownBy(() -> service.createBatch(alice, "instance-a",
            new StockModels.CreateBatch(requestId, designId, "测试批次", 21L, 18L)).block())
            .hasMessageContaining("409");
        assertThatThrownBy(() -> service.createBatch(alice, "instance-a",
            new StockModels.CreateBatch(requestId, designId, "测试批次", 20L, 19L)).block())
            .hasMessageContaining("409");
        assertThatThrownBy(() -> service.createBatch(alice, "instance-a",
            new StockModels.CreateBatch(requestId, anotherDesignId, "测试批次", 20L, 18L)).block())
            .hasMessageContaining("409");
    }

    @Test
    void foreignDesignCannotCreateBatchAndForeignBatchCannotBeRead() {
        var batch = createBatch(20L, 18L);

        assertThatThrownBy(() -> service.createBatch(alice, "instance-b",
            new StockModels.CreateBatch(UUID.randomUUID().toString(), batch.cardDesignId(),
                "错误归属批次", 20L, 18L)).block()).hasMessageContaining("404");
        assertThatThrownBy(() -> service.getBatch(alice, "instance-b", batch.batchId()).block())
            .hasMessageContaining("404");
        assertThatThrownBy(() -> service.requireBatch("instance-b", "absent").block())
            .hasMessageContaining("404");
        assertThat(batches).hasSize(1);
    }

    @Test
    void inventoryCountsAllUnreleasedCardsAndReportsNegativeAvailabilityWithoutUsingReserve() {
        var batch = createBatch(200L, 180L);
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(Mono.just(181L));

        var result = service.getBatch(alice, "instance-a", batch.batchId()).block();

        assertThat(result.occupied()).isEqualTo(181L);
        assertThat(result.available()).isEqualTo(-1L);
        assertThat(result.anomaly()).isTrue();
        assertThat(batches.get(batch.batchId()).getSpec().initialAvailable()).isEqualTo(180L);
        var expected = ListOptions.builder()
            .andQuery(equal("spec.callsignId", "instance-a"))
            .andQuery(equal("spec.batchId", batch.batchId()))
            .andQuery(equal("spec.released", "false"))
            .build();
        // This checks the service query contract only; actual Halo index behavior is integrated separately.
        verify(client, org.mockito.Mockito.atLeastOnce()).countBy(Card.class, expected);
    }

    @Test
    void countFailureDoesNotBecomeZeroOrSuccess() {
        var batch = createBatch(20L, 18L);
        var failure = new IllegalStateException("index unavailable");
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(Mono.error(failure));

        assertThatThrownBy(() -> service.getBatch(alice, "instance-a", batch.batchId()).block())
            .isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("503")
            .hasCause(failure);
    }

    @Test
    void emptyCountDoesNotBecomeZeroOrSuccess() {
        var batch = createBatch(20L, 18L);
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(Mono.empty());

        assertThatThrownBy(() -> service.getBatch(alice, "instance-a", batch.batchId()).block())
            .hasMessageContaining("503");
    }

    @Test
    void indexesNotReadyCannotReturnPreviouslyKnownInventory() {
        var batch = createBatch(20L, 18L);
        operations.indexesStopped();

        assertThatThrownBy(() -> service.getBatch(alice, "instance-a", batch.batchId()).block())
            .hasMessageContaining("503");
        verify(client, times(1)).countBy(eq(Card.class), any(ListOptions.class));
    }

    @Test
    void failedCountAfterCreateCanRetrySameBatchWithoutDuplicatingIt() {
        String designId = createDesign();
        var request = new StockModels.CreateBatch(UUID.randomUUID().toString(), designId,
            "测试批次", 20L, 18L);
        when(client.countBy(eq(Card.class), any(ListOptions.class)))
            .thenReturn(Mono.error(new IllegalStateException("index unavailable")));
        assertThatThrownBy(() -> service.createBatch(alice, "instance-a", request).block())
            .hasMessageContaining("503");
        assertThat(batches).hasSize(1);

        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(Mono.just(0L));
        var result = service.createBatch(alice, "instance-a", request).block();
        assertThat(batches).containsKey(result.batchId()).hasSize(1);
        assertThat(result.available()).isEqualTo(18L);
    }

    @Test
    void authorizationFailurePreventsStorageReadsAndWrites() {
        when(callsigns.requireAccessible(alice, "private-instance")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问")));

        assertThatThrownBy(() -> service.createDesign(alice, "private-instance",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "测试卡款", null)).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.getDesign(alice, "private-instance", "design").block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.createBatch(alice, "private-instance",
            new StockModels.CreateBatch(UUID.randomUUID().toString(), "design", "测试批次",
                20L, 18L)).block()).hasMessageContaining("403");
        assertThatThrownBy(() -> service.getBatch(alice, "private-instance", "batch").block())
            .hasMessageContaining("403");
        verify(client, never()).fetch(eq(CardDesign.class), anyString());
        verify(client, never()).fetch(eq(CardBatch.class), anyString());
        verify(client, never()).create(any(CardDesign.class));
        verify(client, never()).create(any(CardBatch.class));
        verify(client, never()).countBy(eq(Card.class), any(ListOptions.class));
    }

    @Test
    void failedDesignWriteDoesNotReturnSuccess() {
        when(client.create(any(CardDesign.class)))
            .thenReturn(Mono.error(new IllegalStateException("storage unavailable")));

        assertThatThrownBy(this::createDesign).hasMessageContaining("503");
        assertThatThrownBy(this::createDesign).hasMessageContaining("503");
        assertThat(designs).isEmpty();
    }

    @Test
    void lostBatchWriteAcknowledgementPausesThenRecoversOriginalObjectAfterRebuild() {
        String designId = createDesign();
        when(client.create(any(CardBatch.class))).thenAnswer(invocation -> Mono.defer(() -> {
            CardBatch batch = invocation.getArgument(0);
            batch.getMetadata().setVersion(1L);
            batches.put(batch.getMetadata().getName(), copy(batch));
            return Mono.error(new IllegalStateException("acknowledgement lost"));
        }));
        var command = new StockModels.CreateBatch(UUID.randomUUID().toString(), designId,
            "测试批次", 20L, 18L);
        assertThatThrownBy(() -> service.createBatch(alice, "instance-a", command).block())
            .hasMessageContaining("503");
        assertThat(batches).hasSize(1);
        var persisted = batches.values().iterator().next();
        var original = persisted.getPendingAudit();
        assertThat(original).isNotNull();
        assertThatThrownBy(() -> service.getBatch(alice, "instance-a", persisted.getMetadata().getName()).block())
            .hasMessageContaining("503");
        operations.indexesReady();
        var recovered = service.createBatch(alice, "instance-a", command).block();
        assertThat(recovered.batchId()).isEqualTo(persisted.getMetadata().getName());
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.get(original.id())).isEqualTo(original);
        assertThat(batches).hasSize(1);
    }

    @Test
    void designAuditFailureRemainsVisibleBlocksDependentCreateAndCanRetryOriginalEvent() {
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        var request = new StockModels.CreateDesign(UUID.randomUUID().toString(), "待补卡款", null);
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a", request).block())
            .hasMessageContaining("503");
        var stored = designs.values().iterator().next();
        var original = stored.getPendingAudit();
        String id = stored.getMetadata().getName();
        assertThat(service.getDesign(alice, "instance-a", id).block().auditPending()).isTrue();
        assertThatThrownBy(() -> service.createBatch(alice, "instance-a",
            new StockModels.CreateBatch(UUID.randomUUID().toString(), id, "不能提前办理", 2L, 2L)).block())
            .hasMessageContaining("409");
        assertThat(batches).isEmpty();
        successfulAudit();
        var recovered = service.retryDesignAudit(alice, "instance-a", id).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.values()).containsExactly(original);
        assertThat(service.createDesign(alice, "instance-a", request).block()).isEqualTo(recovered);
        assertThat(service.retryDesignAudit(alice, "instance-a", id).block()).isEqualTo(recovered);
        assertThat(events).hasSize(1);
    }

    @Test
    void batchAuditFailureDoesNotPretendBusinessWriteFailedAndRetriesOriginalQuantities() {
        String designId = createDesign();
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        var request = new StockModels.CreateBatch(UUID.randomUUID().toString(), designId, "待补批次", 20L, 18L);
        assertThatThrownBy(() -> service.createBatch(alice, "instance-a", request).block())
            .hasMessageContaining("503");
        var stored = batches.values().iterator().next();
        var original = stored.getPendingAudit();
        var pending = service.getBatch(alice, "instance-a", stored.getMetadata().getName()).block();
        assertThat(pending.auditPending()).isTrue();
        assertThat(pending.available()).isEqualTo(18L);
        successfulAudit();
        var recovered = service.retryBatchAudit(alice, "instance-a", pending.batchId()).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.get(original.id())).isEqualTo(original);
        assertThat(original.changes()).contains(new AuditEvent.Change("initialAvailable", null, "18"));
        assertThat(service.createBatch(alice, "instance-a", request).block()).isEqualTo(recovered);
        assertThat(service.retryBatchAudit(alice, "instance-a", pending.batchId()).block()).isEqualTo(recovered);
        assertThat(events).hasSize(2);
    }

    @Test
    void auditAcknowledgementFailurePreservesPendingAndPausesUntilRebuild() {
        when(client.update(any(CardDesign.class))).thenReturn(Mono.error(new IllegalStateException("write unknown")));
        assertThatThrownBy(this::createDesign).hasMessageContaining("503");
        var stored = designs.values().iterator().next();
        var original = stored.getPendingAudit();
        String id = stored.getMetadata().getName();
        assertThat(original).isNotNull();
        assertThat(events.values()).containsExactly(original);
        assertThat(service.getDesign(alice, "instance-a", id).block().auditPending()).isTrue();
        assertThatThrownBy(() -> service.retryDesignAudit(alice, "instance-a", id).block())
            .hasMessageContaining("503");
        successfulUpdates();
        operations.indexesReady();
        assertThat(service.retryDesignAudit(alice, "instance-a", id).block().auditPending()).isFalse();
        assertThat(events.values()).containsExactly(original);
    }

    @Test
    void legacyObjectsWithoutPendingDoNotAcquireInventedCreationAudits() {
        String id = createDesign();
        var batch = service.createBatch(alice, "instance-a",
            new StockModels.CreateBatch(UUID.randomUUID().toString(), id, "旧批次", 20L, 18L)).block();
        events.clear();
        var designVersion = designs.get(id).getMetadata().getVersion();
        var batchVersion = batches.get(batch.batchId()).getMetadata().getVersion();
        assertThat(service.retryDesignAudit(alice, "instance-a", id).block().version()).isEqualTo(designVersion);
        assertThat(service.retryBatchAudit(alice, "instance-a", batch.batchId()).block().version()).isEqualTo(batchVersion);
        assertThat(events).isEmpty();
    }

    @Test
    void foreignOrUnauthorizedAuditRetryCannotMutateObjects() {
        var batch = createBatch(20L, 18L);
        assertThatThrownBy(() -> service.retryDesignAudit(alice, "instance-b", batch.cardDesignId()).block())
            .hasMessageContaining("404");
        assertThatThrownBy(() -> service.retryBatchAudit(alice, "instance-b", batch.batchId()).block())
            .hasMessageContaining("404");
        assertThatThrownBy(() -> service.listBatches(alice, "instance-b", batch.cardDesignId(), 1, 20).block())
            .hasMessageContaining("404");
        when(callsigns.requireAccessible(alice, "private-instance")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问")));
        assertThatThrownBy(() -> service.retryDesignAudit(alice, "private-instance", batch.cardDesignId()).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.retryBatchAudit(alice, "private-instance", batch.batchId()).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.listDesigns(alice, "private-instance", 1, 20).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.pendingDesigns(alice, "private-instance", 1, 20).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.pendingBatches(alice, "private-instance", null, 1, 20).block())
            .hasMessageContaining("403");
        assertThat(events).hasSize(2);
    }

    @ParameterizedTest
    @MethodSource("invalidPages")
    void rejectsInvalidPagination(int page, int size) {
        assertThatThrownBy(() -> service.listDesigns(alice, "instance-a", page, size).block())
            .hasMessageContaining("400");
        assertThatThrownBy(() -> service.listBatches(alice, "instance-a", null, page, size).block())
            .hasMessageContaining("400");
        assertThatThrownBy(() -> service.pendingDesigns(alice, "instance-a", page, size).block())
            .hasMessageContaining("400");
        assertThatThrownBy(() -> service.pendingBatches(alice, "instance-a", null, page, size).block())
            .hasMessageContaining("400");
    }

    private static Stream<Arguments> invalidPages() {
        return Stream.of(Arguments.of(0, 20), Arguments.of(1, 0), Arguments.of(1, 101));
    }

    private void successfulAudit() {
        when(audit.append(any())).thenAnswer(invocation -> Mono.fromRunnable(() -> {
            AuditEvent event = invocation.getArgument(0);
            var existing = events.putIfAbsent(event.id(), event);
            assertThat(existing == null || existing.equals(event)).isTrue();
        }));
    }

    private void successfulUpdates() {
        when(client.update(any(CardDesign.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            CardDesign design = invocation.getArgument(0);
            design.getMetadata().setVersion(design.getMetadata().getVersion() + 1);
            designs.put(design.getMetadata().getName(), copy(design));
            return design;
        }));
        when(client.update(any(CardBatch.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            CardBatch batch = invocation.getArgument(0);
            batch.getMetadata().setVersion(batch.getMetadata().getVersion() + 1);
            batches.put(batch.getMetadata().getName(), copy(batch));
            return batch;
        }));
    }

    private static CardDesign copy(CardDesign value) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), CardDesign.class);
    }

    private static CardBatch copy(CardBatch value) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), CardBatch.class);
    }

    private String createDesign() {
        return service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "测试卡款", null))
            .block().cardDesignId();
    }

    private StockModels.BatchView createBatch(long total, long initial) {
        return service.createBatch(alice, "instance-a",
            new StockModels.CreateBatch(UUID.randomUUID().toString(), createDesign(),
                "测试批次", total, initial)).block();
    }
}
