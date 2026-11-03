package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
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
import org.springframework.data.domain.Sort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class StockServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final CardOperations operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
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
        when(client.fetch(eq(CardDesignOrder.class), anyString())).thenReturn(Mono.empty());
        when(client.listAll(eq(CardDesign.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(invocation -> reactor.core.publisher.Flux.defer(() ->
                reactor.core.publisher.Flux.fromIterable(designs.values().stream().map(StockServiceTest::copy).toList())));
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

    @Test
    void designCapacityDefaultsToOneAndCanBeChangedWithoutChangingOriginalCreateReceipt() {
        String requestId = UUID.randomUUID().toString();
        var created = service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(requestId, "测试卡款", null)).block();
        assertThat(created.qsoCapacity()).isEqualTo(1);
        var updated = service.updateDesign(alice, "instance-a", created.cardDesignId(),
            new StockModels.UpdateDesign(created.version(), "测试卡款", CardDesign.Purpose.QSL,
                null, true, null, 3L)).block();
        assertThat(updated.qsoCapacity()).isEqualTo(3);
        assertThat(service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(requestId, "测试卡款", null)).block().qsoCapacity()).isEqualTo(3);
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(requestId, "测试卡款", null, null, null, null, 2L)).block())
            .hasMessageContaining("409");
    }

    @Test
    void designCapacityMustBePositive() {
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "测试卡款", null,
                null, null, null, 0L)).block()).hasMessageContaining("400");
        assertThat(designs).isEmpty();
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
        assertThatThrownBy(() -> service.forCardBuild(alice, "instance-b", batch.batchId()).block())
            .hasMessageContaining("404");
        assertThatThrownBy(() -> service.requireBatch("instance-b", "absent").block())
            .hasMessageContaining("404");
        assertThat(batches).hasSize(1);
    }

    @Test
    void inventoryCountsAllUnreleasedCardsAndReportsNegativeAvailabilityWithoutUsingReserve() {
        var batch = createBatch(200L, 180L);
        when(client.countBy(Card.class, occupancyOptions(batch.batchId(), null))).thenReturn(Mono.just(181L));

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
        verify(client, times(3)).countBy(eq(Card.class), any(ListOptions.class));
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
        String revision = stored.getBusinessRevision();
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
        assertThat(designs.get(id).getBusinessRevision()).isEqualTo(revision);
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
        String revision = stored.getBusinessRevision();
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
        assertThat(batches.get(pending.batchId()).getBusinessRevision()).isEqualTo(revision);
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
    void designEditRetainsOriginalImageAndCreateRetryDoesNotOverwriteCurrentContent() {
        var firstImage = new CardImage("image-a", "/image-a.png");
        var secondImage = new CardImage("image-b", "/image-b.png");
        when(images.select(alice, "image-a")).thenReturn(Mono.just(firstImage));
        when(images.select(alice, "image-b")).thenReturn(Mono.just(secondImage));
        when(images.view(firstImage)).thenReturn(Mono.just(mock(CardImageService.ImageView.class)));
        when(images.view(secondImage)).thenReturn(Mono.just(mock(CardImageService.ImageView.class)));
        var request = new StockModels.CreateDesign(UUID.randomUUID().toString(), "原名", "image-a",
            CardDesign.Purpose.QSL, "一版", true);
        var created = service.createDesign(alice, "instance-a", request).block();

        var updated = service.updateDesign(alice, "instance-a", created.cardDesignId(),
            new StockModels.UpdateDesign(created.version(), "新名", CardDesign.Purpose.BOTH,
                "二版", false, "image-b")).block();
        assertThat(updated.name()).isEqualTo("新名");
        assertThat(updated.enabled()).isFalse();
        assertThat(updated.purpose()).isEqualTo(CardDesign.Purpose.BOTH);
        assertThat(designs.get(created.cardDesignId()).imagesForRetention())
            .containsExactly(secondImage, firstImage);
        assertThat(service.createDesign(alice, "instance-a", request).block()).isEqualTo(updated);
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(request.requestId(), "新名", "image-a")).block())
            .hasMessageContaining("409");
        assertThat(events).hasSize(2);
    }

    @Test
    void designCannotReuseOldImagePathOrEditWithStaleVersion() {
        var original = new CardImage("image-a", "/same.png");
        when(images.select(alice, "image-a")).thenReturn(Mono.just(original));
        when(images.select(alice, "image-b")).thenReturn(Mono.just(new CardImage("image-b", "/same.png")));
        when(images.view(original)).thenReturn(Mono.just(mock(CardImageService.ImageView.class)));
        var created = service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "卡款", "image-a")).block();
        var changed = new StockModels.UpdateDesign(created.version(), "新名", CardDesign.Purpose.QSL,
            null, true, "image-b");
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", created.cardDesignId(), changed).block())
            .hasMessageContaining("409");
        assertThat(designs.get(created.cardDesignId()).imagesForRetention()).containsExactly(original);
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", created.cardDesignId(),
            new StockModels.UpdateDesign(1L, "新名", CardDesign.Purpose.QSL,
                null, true, "image-a")).block()).hasMessageContaining("409");
    }

    @Test
    void designNameEditKeepsCurrentAttachmentWithoutReselectingOwnership() {
        var image = new CardImage("image-a", "/image-a.png");
        when(images.select(alice, "image-a")).thenReturn(Mono.just(image));
        when(images.view(image)).thenReturn(Mono.just(mock(CardImageService.ImageView.class)));
        var created = service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "原名", "image-a")).block();
        when(images.select(alice, "image-a")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前附件不再归本人")));

        var edited = service.updateDesign(alice, "instance-a", created.cardDesignId(),
            new StockModels.UpdateDesign(created.version(), "更名", CardDesign.Purpose.QSL,
                null, true, "image-a")).block();
        assertThat(edited.name()).isEqualTo("更名");
        assertThat(designs.get(created.cardDesignId()).imagesForRetention()).containsExactly(image);
        verify(images, times(1)).select(alice, "image-a");
    }

    @Test
    void deletedDesignAndBatchRemainStoredAndCannotBeEdited() {
        var batch = createBatch(20, 18);
        var design = service.getDesign(alice, "instance-a", batch.cardDesignId()).block();
        var deletedDesign = service.softDeleteDesign(alice, "instance-a", design.cardDesignId(),
            new StockModels.ChangeStock(design.version())).block();
        assertThat(deletedDesign.deleted()).isTrue();
        assertThatThrownBy(() -> service.createBatch(alice, "instance-a",
            new StockModels.CreateBatch(UUID.randomUUID().toString(), design.cardDesignId(),
                "另一批", 10L, 10L)).block()).hasMessageContaining("409");
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", design.cardDesignId(),
            new StockModels.UpdateDesign(deletedDesign.version(), "更名", CardDesign.Purpose.QSL,
                null, true, null)).block()).hasMessageContaining("409");
        var deletedBatch = service.softDeleteBatch(alice, "instance-a", batch.batchId(),
            new StockModels.ChangeStock(batch.version())).block();
        assertThat(deletedBatch.deleted()).isTrue();
        assertThat(service.getBatch(alice, "instance-a", batch.batchId()).block().occupied()).isZero();
        assertThatThrownBy(() -> service.updateBatch(alice, "instance-a", batch.batchId(),
            new StockModels.UpdateBatch(deletedBatch.version(), "更名", 20L, 18L, true, null)).block())
            .hasMessageContaining("409");
    }

    @Test
    void hiddenStockCannotLeakThroughOriginalCreateOrAuditRetry() {
        var designCommand = new StockModels.CreateDesign(UUID.randomUUID().toString(), "隐藏卡款", null);
        var design = service.createDesign(alice, "instance-a", designCommand).block();
        var batchCommand = new StockModels.CreateBatch(UUID.randomUUID().toString(),
            design.cardDesignId(), "隐藏批次", 2L, 2L);
        var batch = service.createBatch(alice, "instance-a", batchCommand).block();
        service.softDeleteDesign(alice, "instance-a", design.cardDesignId(),
            new StockModels.ChangeStock(design.version())).block();
        service.softDeleteBatch(alice, "instance-a", batch.batchId(),
            new StockModels.ChangeStock(batch.version())).block();
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "无管理权限")))
            .when(callsigns).requireManagement(alice, "instance-a", PermissionNode.P03);

        assertThatThrownBy(() -> service.createDesign(alice, "instance-a", designCommand).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.createBatch(alice, "instance-a", batchCommand).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.retryDesignAudit(alice, "instance-a", design.cardDesignId()).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.retryBatchAudit(alice, "instance-a", batch.batchId()).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.getDesign(alice, "instance-a", design.cardDesignId()).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.getBatch(alice, "instance-a", batch.batchId()).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.forCardBuild(alice, "instance-a", batch.batchId()).block())
            .hasMessageContaining("403");
    }

    @Test
    void blockedSuperuserCanReadAndRecoverHiddenStockWithoutBusinessManagement() {
        var design = service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "隐藏卡款", null)).block();
        var batch = service.createBatch(alice, "instance-a",
            new StockModels.CreateBatch(UUID.randomUUID().toString(), design.cardDesignId(),
                "隐藏批次", 2L, 2L)).block();
        service.softDeleteDesign(alice, "instance-a", design.cardDesignId(),
            new StockModels.ChangeStock(design.version())).block();
        service.softDeleteBatch(alice, "instance-a", batch.batchId(),
            new StockModels.ChangeStock(batch.version())).block();
        designs.get(design.cardDesignId()).setPendingAudit(new AuditEvent(
            design.cardDesignId() + ":blocked-retry", Instant.now(), "alice", "instance-a",
            "CardDesign", design.cardDesignId(), "UPDATE", java.util.List.of()));
        batches.get(batch.batchId()).setPendingAudit(new AuditEvent(
            batch.batchId() + ":blocked-retry", Instant.now(), "alice", "instance-a",
            "CardBatch", batch.batchId(), "UPDATE", java.util.List.of()));
        var admin = new Actor("admin", true, true, true);
        var blocked = new CallsignInstance();
        blocked.setMetadata(RequestIdentity.metadata("instance-a"));
        blocked.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "default-instance-a",
            true, true, "alice", Instant.now(), "alice", Instant.now(), null, 0));
        when(callsigns.requireAccessible(admin, "instance-a")).thenReturn(Mono.just(blocked));
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "封锁时不可经营")))
            .when(callsigns).requireManagement(admin, "instance-a", PermissionNode.P03);
        when(client.listBy(eq(CardBatch.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 20, 1,
                java.util.List.of(copy(batches.get(batch.batchId()))))));

        assertThat(service.getDesign(admin, "instance-a", design.cardDesignId()).block().deleted()).isTrue();
        assertThat(service.getBatch(admin, "instance-a", batch.batchId()).block().deleted()).isTrue();
        assertThat(service.listDesigns(admin, "instance-a", 1, 20, true, false).block().total()).isPositive();
        assertThat(service.listBatches(admin, "instance-a", null, 1, 20, true, false)
            .block().items()).hasSize(1);
        assertThat(service.retryDesignAudit(admin, "instance-a", design.cardDesignId())
            .block().deleted()).isTrue();
        assertThat(service.retryBatchAudit(admin, "instance-a", batch.batchId())
            .block().deleted()).isTrue();
        verify(callsigns, never()).requireManagement(admin, "instance-a", PermissionNode.P03);
    }

    @Test
    void batchEditChecksLiveOccupancyAndCreationRetryReturnsEditedState() {
        String designId = createDesign();
        var request = new StockModels.CreateBatch(UUID.randomUUID().toString(), designId,
            "批次", 20L, 18L);
        var created = service.createBatch(alice, "instance-a", request).block();
        when(client.countBy(Card.class, occupancyOptions(created.batchId(), null))).thenReturn(Mono.just(9L));
        assertThatThrownBy(() -> service.updateBatch(alice, "instance-a", created.batchId(),
            new StockModels.UpdateBatch(created.version(), "批次", 20L, 8L, true, "核对")).block())
            .hasMessageContaining("409");
        var edited = service.updateBatch(alice, "instance-a", created.batchId(),
            new StockModels.UpdateBatch(created.version(), "新批次", 20L, 9L, false, "实物盘点")).block();
        assertThat(edited.available()).isZero();
        assertThat(edited.enabled()).isFalse();
        assertThat(service.createBatch(alice, "instance-a", request).block()).isEqualTo(edited);
        assertThat(events.values()).anySatisfy(event -> assertThat(event.changes())
            .contains(new AuditEvent.Change("quantityReason", null, "实物盘点")));
    }

    @Test
    void countFailureBlocksBatchQuantityEditWithoutWriting() {
        var batch = createBatch(20L, 18L);
        when(client.countBy(eq(Card.class), any(ListOptions.class)))
            .thenReturn(Mono.error(new IllegalStateException("index failed")));
        assertThatThrownBy(() -> service.updateBatch(alice, "instance-a", batch.batchId(),
            new StockModels.UpdateBatch(batch.version(), "新批次", 20L, 18L, true, null)).block())
            .hasMessageContaining("503");
        assertThat(batches.get(batch.batchId()).getSpec().name()).isEqualTo("测试批次");
    }

    @Test
    void designEditAuditFailureKeepsSavedEditAndBlocksAnotherEditUntilRecovery() {
        String id = createDesign();
        var original = service.getDesign(alice, "instance-a", id).block();
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit failed")));
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", id,
            new StockModels.UpdateDesign(original.version(), "已保存", CardDesign.Purpose.QSL,
                null, true, null)).block()).hasMessageContaining("503");
        var pending = service.getDesign(alice, "instance-a", id).block();
        assertThat(pending.name()).isEqualTo("已保存");
        assertThat(pending.auditPending()).isTrue();
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", id,
            new StockModels.UpdateDesign(pending.version(), "不能覆盖", CardDesign.Purpose.QSL,
                null, true, null)).block()).hasMessageContaining("409");
        successfulAudit();
        assertThat(service.retryDesignAudit(alice, "instance-a", id).block().auditPending()).isFalse();
        assertThat(events).hasSize(2);
    }

    @Test
    void designDirectoryPaginatesAfterCatalogOrder() {
        String lateId = createDesign();
        String earlyId = createDesign();
        var late = designs.get(lateId);
        var early = designs.get(earlyId);
        late.setSpec(new CardDesign.Spec("instance-a", late.getSpec().name(), "alice",
            Instant.parse("2026-10-23T02:00:00Z"), "alice", late.getSpec().updatedAt()));
        early.setSpec(new CardDesign.Spec("instance-a", early.getSpec().name(), "alice",
            Instant.parse("2026-10-23T01:00:00Z"), "alice", early.getSpec().updatedAt()));

        var first = service.listDesigns(alice, "instance-a", 1, 1).block();
        var second = service.listDesigns(alice, "instance-a", 2, 1).block();
        assertThat(first.total()).isEqualTo(2);
        assertThat(first.items()).extracting(StockModels.DesignView::cardDesignId).containsExactly(earlyId);
        assertThat(second.items()).extracting(StockModels.DesignView::cardDesignId).containsExactly(lateId);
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

    @Test
    void summaryOnlyCountsUsableBatchesButStillReportsHiddenAnomalies() {
        String id = createDesign();
        var a = summaryBatch(id, 20, 10, true);
        var b = summaryBatch(id, 20, 10, true);
        var disabled = summaryBatch(id, 20, 10, false);
        var deleted = summaryBatch(id, 20, 10, true);
        service.softDeleteBatch(alice, "instance-a", deleted.batchId(),
            new StockModels.ChangeStock(deleted.version())).block();
        var pending = summaryBatch(id, 20, 10, true);
        batches.get(pending.batchId()).setPendingAudit(new AuditEvent("pending", Instant.now(), "alice",
            "instance-a", "CardBatch", pending.batchId(), "UPDATE", java.util.List.of()));
        var negative = summaryBatch(id, 20, 1, false);
        summaryCounts(id, java.util.Map.of(a.batchId(), 3L, b.batchId(), 2L,
            disabled.batchId(), 1L, deleted.batchId(), 1L, pending.batchId(), 1L, negative.batchId(), 2L));

        var result = service.summaries(alice, "instance-a", java.util.List.of(id)).block();
        assertThat(result.items()).containsExactly(new StockModels.DesignInventory(id, 15, true));
        assertThat(service.getBatch(alice, "instance-a", a.batchId()).block().occupied()).isEqualTo(3);
        assertThat(service.getBatch(alice, "instance-a", negative.batchId()).block().available()).isEqualTo(-1);
        // No cards, batches or audit facts are changed by aggregation; unused reserve stays excluded.
        assertThat(batches.get(a.batchId()).getSpec().initialAvailable()).isEqualTo(10);
    }

    @Test
    void enabledEyeballDesignsHaveCreatableQuantityAndUnavailableDesignsDoNot() {
        String id = createDesign();
        var batch = summaryBatch(id, 20, 18, true);
        summaryCounts(id, java.util.Map.of(batch.batchId(), 3L));
        var d = service.getDesign(alice, "instance-a", id).block();
        for (var purpose : java.util.List.of(CardDesign.Purpose.EYEBALL, CardDesign.Purpose.QSL)) {
            d = service.updateDesign(alice, "instance-a", id, new StockModels.UpdateDesign(d.version(),
                d.name(), purpose, null, purpose == CardDesign.Purpose.EYEBALL, null)).block();
            assertThat(service.summaries(alice, "instance-a", java.util.List.of(id)).block().items().getFirst()
                .creatable()).isEqualTo(purpose == CardDesign.Purpose.EYEBALL ? 15 : 0);
        }
        d = service.updateDesign(alice, "instance-a", id, new StockModels.UpdateDesign(d.version(),
            d.name(), CardDesign.Purpose.BOTH, null, true, null)).block();
        assertThat(service.summaries(alice, "instance-a", java.util.List.of(id)).block().items().getFirst()
            .creatable()).isEqualTo(15);
        designs.get(id).setPendingAudit(new AuditEvent("pending-design", Instant.now(), "alice",
            "instance-a", "CardDesign", id, "UPDATE", java.util.List.of()));
        assertThat(service.summaries(alice, "instance-a", java.util.List.of(id)).block().items().getFirst()
            .creatable()).isZero();
        designs.get(id).setPendingAudit(null);
        service.softDeleteDesign(alice, "instance-a", id, new StockModels.ChangeStock(d.version())).block();
        assertThat(service.summaries(alice, "instance-a", java.util.List.of(id)).block().items().getFirst()
            .creatable()).isZero();
    }

    @Test
    void summaryDoesNotLeakForeignOrHiddenDesignsAndValidatesSelection() {
        String id = createDesign();
        assertThatThrownBy(() -> service.summaries(alice, "instance-b", java.util.List.of(id)).block())
            .hasMessageContaining("404");
        assertThatThrownBy(() -> service.summaries(alice, "private-instance", java.util.List.of(id)).block())
            .hasMessageContaining("403");
        var d = service.getDesign(alice, "instance-a", id).block();
        service.softDeleteDesign(alice, "instance-a", id, new StockModels.ChangeStock(d.version())).block();
        when(callsigns.requireManagement(alice, "instance-a", PermissionNode.P03))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertThatThrownBy(() -> service.summaries(alice, "instance-a", java.util.List.of(id)).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.summaries(alice, "instance-a", java.util.List.of())).hasMessageContaining("400");
        assertThatThrownBy(() -> service.summaries(alice, "instance-a", java.util.List.of(id, id))).hasMessageContaining("400");
        assertThatThrownBy(() -> service.summaries(alice, "instance-a", java.util.Collections.nCopies(101, id)))
            .hasMessageContaining("400");
    }

    @Test
    void summaryNeverReturnsPartialOrZeroAvailabilityAfterIndexFailure() {
        String id = createDesign();
        var batch = summaryBatch(id, 20, 18, true);
        summaryCounts(id, java.util.Map.of(batch.batchId(), 3L));
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(Mono.empty());
        assertThatThrownBy(() -> service.summaries(alice, "instance-a", java.util.List.of(id)).block())
            .hasMessageContaining("503");
        when(client.listAll(eq(CardBatch.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(reactor.core.publisher.Flux.error(new IllegalStateException("unavailable")));
        assertThatThrownBy(() -> service.summaries(alice, "instance-a", java.util.List.of(id)).block())
            .hasMessageContaining("503");
        operations.indexesStopped();
        assertThatThrownBy(() -> service.summaries(alice, "instance-a", java.util.List.of(id)).block())
            .hasMessageContaining("索引尚未就绪");
    }

    @ParameterizedTest
    @EnumSource(value = Card.Type.class, names = {"EYEBALL_ONLINE", "EYEBALL_OFFLINE"})
    void selectableEyeballDesignsUseEyeballAndBothPurposeQuery(Card.Type usage) {
        String id = createDesign();
        var original = service.getDesign(alice, "instance-a", id).block();
        service.updateDesign(alice, "instance-a", id, new StockModels.UpdateDesign(original.version(),
            original.name(), CardDesign.Purpose.EYEBALL, null, true, null)).block();
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", "instance-a"))
            .andQuery(equal("deleted", "false")).andQuery(equal("enabled", "true"))
            .andQuery(run.halo.app.extension.index.query.Queries.or(equal("purpose", "EYEBALL"),
                equal("purpose", "BOTH"))).andQuery(equal("auditPending", "false")).build();
        when(client.listAll(eq(CardDesign.class), eq(options), any(Sort.class)))
            .thenReturn(reactor.core.publisher.Flux.just(copy(designs.get(id))));

        var result = service.listDesigns(alice, "instance-a", 1, 20, false, true, usage).block();
        assertThat(result.items()).extracting(StockModels.DesignView::cardDesignId).containsExactly(id);
        verify(client).listAll(CardDesign.class, options, Sort.unsorted());
    }

    @ParameterizedTest
    @MethodSource("cardPurposes")
    void selectableBatchesAndCreationUseTheSamePurposeRule(CardDesign.Purpose purpose,
                                                          Card.Type usage, boolean allowed) {
        String id = createDesign();
        var original = service.getDesign(alice, "instance-a", id).block();
        var design = service.updateDesign(alice, "instance-a", id,
            new StockModels.UpdateDesign(original.version(), original.name(), purpose,
                null, true, null)).block();
        var batch = summaryBatch(id, 20, 18, true);
        when(client.listBy(eq(CardBatch.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<CardBatch>(1, 20, 1, java.util.List.of(
                copy(batches.get(batch.batchId()))))));
        if (allowed) {
            assertThat(service.listBatches(alice, "instance-a", id, 1, 20, false, true, usage)
                .block().items()).extracting(StockModels.BatchView::batchId).containsExactly(batch.batchId());
            var stock = operations.run(() -> service.forNewCard("instance-a", batch.batchId(),
                design.version(), batch.version(), usage)).block();
            assertThat(stock.design().getMetadata().getName()).isEqualTo(id);
            assertThat(stock.batch().getMetadata().getName()).isEqualTo(batch.batchId());
        } else {
            assertThatThrownBy(() -> service.listBatches(alice, "instance-a", id, 1, 20,
                false, true, usage).block()).hasMessageContaining("409");
            assertThatThrownBy(() -> operations.run(() -> service.forNewCard("instance-a", batch.batchId(),
                design.version(), batch.version(), usage)).block())
                .isInstanceOfSatisfying(CardCreationConflict.class, error ->
                    assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_UNAVAILABLE));
        }
    }

    @Test
    void omittedUsageStillRestrictsSelectableBatchesToQslPurpose() {
        String id = createDesign();
        var original = service.getDesign(alice, "instance-a", id).block();
        service.updateDesign(alice, "instance-a", id, new StockModels.UpdateDesign(original.version(),
            original.name(), CardDesign.Purpose.EYEBALL, null, true, null)).block();
        assertThatThrownBy(() -> service.listBatches(alice, "instance-a", id, 1, 20, false, true).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                assertThat(error.getReason()).isEqualTo("此卡款当前不可用于新建 QSL 卡片");
            });
    }

    @Test
    void offlineSelectionCannotReadStockWithoutInstancePermission() {
        when(callsigns.requireAccessible(alice, "instance-a"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问")));
        assertThatThrownBy(() -> service.listDesigns(alice, "instance-a", 1, 20, false, true,
            Card.Type.EYEBALL_OFFLINE).block()).hasMessageContaining("403");
        assertThatThrownBy(() -> service.listBatches(alice, "instance-a", "design-a", 1, 20, false, true,
            Card.Type.EYEBALL_OFFLINE).block()).hasMessageContaining("403");
        verify(client, never()).fetch(eq(CardDesign.class), anyString());
        verify(client, never()).countBy(eq(Card.class), any(ListOptions.class));
    }

    private static Stream<Arguments> cardPurposes() {
        return Stream.of(
            Arguments.of(CardDesign.Purpose.QSL, Card.Type.QSL, true),
            Arguments.of(CardDesign.Purpose.QSL, Card.Type.EYEBALL_ONLINE, false),
            Arguments.of(CardDesign.Purpose.EYEBALL, Card.Type.QSL, false),
            Arguments.of(CardDesign.Purpose.EYEBALL, Card.Type.EYEBALL_ONLINE, true),
            Arguments.of(CardDesign.Purpose.BOTH, Card.Type.QSL, true),
            Arguments.of(CardDesign.Purpose.BOTH, Card.Type.EYEBALL_ONLINE, true),
            Arguments.of(CardDesign.Purpose.QSL, Card.Type.EYEBALL_OFFLINE, false),
            Arguments.of(CardDesign.Purpose.EYEBALL, Card.Type.EYEBALL_OFFLINE, true),
            Arguments.of(CardDesign.Purpose.BOTH, Card.Type.EYEBALL_OFFLINE, true));
    }

    @Test
    void batchUsageSharesTotalInventoryAndIncludesSoftDeletedUnreleasedCards() {
        var batch = createBatch(20, 18);
        var totalOptions = occupancyOptions(batch.batchId(), null);
        var eyeOptions = occupancyOptions(batch.batchId(), Card.Type.EYEBALL_ONLINE);
        var offlineOptions = occupancyOptions(batch.batchId(), Card.Type.EYEBALL_OFFLINE);
        when(client.countBy(Card.class, totalOptions)).thenReturn(Mono.just(12L));
        when(client.countBy(Card.class, eyeOptions)).thenReturn(Mono.just(4L));
        when(client.countBy(Card.class, offlineOptions)).thenReturn(Mono.just(3L));
        org.mockito.Mockito.clearInvocations(client);

        var result = service.getBatch(alice, "instance-a", batch.batchId()).block();
        assertThat(result.occupied()).isEqualTo(12);
        assertThat(result.qslOccupied()).isEqualTo(5);
        assertThat(result.onlineEyeballOccupied()).isEqualTo(4);
        assertThat(result.offlineEyeballOccupied()).isEqualTo(3);
        assertThat(result.available()).isEqualTo(6);
        assertThat(result.anomaly()).isFalse();
        // No query filters soft deletion; all exclude released cards and other batches/instances.
        verify(client).countBy(Card.class, totalOptions);
        verify(client).countBy(Card.class, eyeOptions);
        verify(client).countBy(Card.class, offlineOptions);
    }

    @ParameterizedTest
    @MethodSource("exactOccupancyCounts")
    void allEyeOccupancyCanExactlyFillTheTotalWithoutOverflow(long total, long online, long offline) {
        var batch = createBatch(20, 18);
        when(client.countBy(Card.class, occupancyOptions(batch.batchId(), null))).thenReturn(Mono.just(total));
        when(client.countBy(Card.class, occupancyOptions(batch.batchId(), Card.Type.EYEBALL_ONLINE)))
            .thenReturn(Mono.just(online));
        when(client.countBy(Card.class, occupancyOptions(batch.batchId(), Card.Type.EYEBALL_OFFLINE)))
            .thenReturn(Mono.just(offline));
        var result = service.getBatch(alice, "instance-a", batch.batchId()).block();
        assertThat(result.occupied()).isEqualTo(total);
        assertThat(result.qslOccupied()).isZero();
        assertThat(result.onlineEyeballOccupied()).isEqualTo(online);
        assertThat(result.offlineEyeballOccupied()).isEqualTo(offline);
        assertThat(result.available()).isEqualTo(18 - total);
    }

    private static Stream<Arguments> exactOccupancyCounts() {
        return Stream.of(Arguments.of(0L, 0L, 0L), Arguments.of(3L, 1L, 2L),
            Arguments.of(Long.MAX_VALUE, Long.MAX_VALUE - 1, 1L));
    }

    @ParameterizedTest
    @MethodSource("invalidOccupancyCounts")
    void inconsistentUsageCountsFailInsteadOfInventingAnInventory(long total, long online, long offline) {
        var batch = createBatch(20, 18);
        when(client.countBy(Card.class, occupancyOptions(batch.batchId(), null))).thenReturn(Mono.just(total));
        when(client.countBy(Card.class, occupancyOptions(batch.batchId(), Card.Type.EYEBALL_ONLINE)))
            .thenReturn(Mono.just(online));
        when(client.countBy(Card.class, occupancyOptions(batch.batchId(), Card.Type.EYEBALL_OFFLINE)))
            .thenReturn(Mono.just(offline));
        assertThatThrownBy(() -> service.getBatch(alice, "instance-a", batch.batchId()).block())
            .hasMessageContaining("503").hasRootCauseMessage("卡片分类占用计数与总占用不一致");
    }

    private static Stream<Arguments> invalidOccupancyCounts() {
        return Stream.of(Arguments.of(3L, 4L, 0L), Arguments.of(-1L, 0L, 0L),
            Arguments.of(3L, -1L, 0L), Arguments.of(3L, 0L, -1L), Arguments.of(3L, 2L, 2L),
            Arguments.of(Long.MAX_VALUE, Long.MAX_VALUE, 1L));
    }

    @ParameterizedTest
    @EnumSource(value = Card.Type.class, names = {"EYEBALL_ONLINE", "EYEBALL_OFFLINE"})
    void missingOrFailedUsageCountNeverReturnsTheKnownTotalAsSuccess(Card.Type usage) {
        var batch = createBatch(20, 18);
        when(client.countBy(Card.class, occupancyOptions(batch.batchId(), null))).thenReturn(Mono.just(3L));
        when(client.countBy(Card.class, occupancyOptions(batch.batchId(), usage))).thenReturn(Mono.empty());
        assertThatThrownBy(() -> service.getBatch(alice, "instance-a", batch.batchId()).block())
            .hasMessageContaining("503").hasRootCauseMessage("库存索引未返回计数");
        when(client.countBy(Card.class, occupancyOptions(batch.batchId(), usage)))
            .thenReturn(Mono.error(new IllegalStateException("usage index unavailable")));
        assertThatThrownBy(() -> service.getBatch(alice, "instance-a", batch.batchId()).block())
            .hasMessageContaining("503").hasRootCauseMessage("usage index unavailable");
    }

    @Test
    void stockBusinessRevisionsSurviveCreateReplayNoOpAndStorageVersionReset() {
        var designCommand = new StockModels.CreateDesign(UUID.randomUUID().toString(), "修订卡款", null);
        var design = service.createDesign(alice, "instance-a", designCommand).block();
        var batchCommand = new StockModels.CreateBatch(UUID.randomUUID().toString(),
            design.cardDesignId(), "修订批次", 20L, 18L);
        var batch = service.createBatch(alice, "instance-a", batchCommand).block();
        var original = service.forCardBuild(alice, "instance-a", batch.batchId()).block();
        assertThat(UUID.fromString(original.designBusinessRevision())).isNotNull();
        assertThat(UUID.fromString(original.batchBusinessRevision())).isNotNull();
        assertThat(original.designBusinessRevision()).isNotEqualTo(original.batchBusinessRevision());

        service.createDesign(alice, "instance-a", designCommand).block();
        service.createBatch(alice, "instance-a", batchCommand).block();
        service.updateDesign(alice, "instance-a", design.cardDesignId(),
            new StockModels.UpdateDesign(design.version(), "修订卡款", CardDesign.Purpose.QSL,
                null, true, null)).block();
        service.updateBatch(alice, "instance-a", batch.batchId(),
            new StockModels.UpdateBatch(batch.version(), "修订批次", 20L, 18L, true, null)).block();
        assertThat(service.forCardBuild(alice, "instance-a", batch.batchId()).block()).isEqualTo(original);
        assertThat(events).hasSize(2);

        // Native restore recreates storage versions while the serialized business facts survive.
        designs.get(design.cardDesignId()).getMetadata().setVersion(0L);
        batches.get(batch.batchId()).getMetadata().setVersion(0L);
        var restored = service.forCardBuild(alice, "instance-a", batch.batchId()).block();
        assertThat(restored.design().version()).isZero();
        assertThat(restored.batch().version()).isZero();
        assertThat(restored.designBusinessRevision()).isEqualTo(original.designBusinessRevision());
        assertThat(restored.batchBusinessRevision()).isEqualTo(original.batchBusinessRevision());
        var stock = operations.run(() -> service.forNewCardRevisions("instance-a", batch.batchId(),
            original.designBusinessRevision(), original.batchBusinessRevision(), Card.Type.QSL)).block();
        assertThat(stock.design().getBusinessRevision()).isEqualTo(original.designBusinessRevision());
        assertThat(stock.batch().getBusinessRevision()).isEqualTo(original.batchBusinessRevision());
        assertThat(events).hasSize(2);
    }

    @Test
    void stockBusinessRevisionsChangeOnlyForCommittedEditsAndFirstSoftDeletion() {
        var batch = createBatch(20, 18);
        var original = service.forCardBuild(alice, "instance-a", batch.batchId()).block();
        var design = service.updateDesign(alice, "instance-a", batch.cardDesignId(),
            new StockModels.UpdateDesign(original.design().version(), "新卡款名", CardDesign.Purpose.QSL,
                null, true, null, 2L)).block();
        var updatedBatch = service.updateBatch(alice, "instance-a", batch.batchId(),
            new StockModels.UpdateBatch(batch.version(), "新批次名", 30L, 18L, true, null)).block();
        var edited = service.forCardBuild(alice, "instance-a", batch.batchId()).block();
        assertThat(edited.designBusinessRevision()).isNotEqualTo(original.designBusinessRevision());
        assertThat(edited.batchBusinessRevision()).isNotEqualTo(original.batchBusinessRevision());

        var deletedDesign = service.softDeleteDesign(alice, "instance-a", design.cardDesignId(),
            new StockModels.ChangeStock(design.version())).block();
        var deletedBatch = service.softDeleteBatch(alice, "instance-a", batch.batchId(),
            new StockModels.ChangeStock(updatedBatch.version())).block();
        var deleted = service.forCardBuild(alice, "instance-a", batch.batchId()).block();
        assertThat(deleted.designBusinessRevision()).isNotEqualTo(edited.designBusinessRevision());
        assertThat(deleted.batchBusinessRevision()).isNotEqualTo(edited.batchBusinessRevision());
        service.softDeleteDesign(alice, "instance-a", design.cardDesignId(),
            new StockModels.ChangeStock(deletedDesign.version())).block();
        service.softDeleteBatch(alice, "instance-a", batch.batchId(),
            new StockModels.ChangeStock(deletedBatch.version())).block();
        assertThat(service.forCardBuild(alice, "instance-a", batch.batchId()).block()).isEqualTo(deleted);
        assertThat(events).hasSize(6);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void plannedStockRejectsChangedBusinessRevisionEvenWhenHaloVersionMatchesAgain(boolean changeDesign) {
        var batch = createBatch(20, 18);
        var original = service.forCardBuild(alice, "instance-a", batch.batchId()).block();
        if (changeDesign) {
            service.updateDesign(alice, "instance-a", batch.cardDesignId(),
                new StockModels.UpdateDesign(original.design().version(), "修订卡款", CardDesign.Purpose.QSL,
                    null, true, null)).block();
            designs.get(batch.cardDesignId()).getMetadata().setVersion(original.design().version());
        } else {
            service.updateBatch(alice, "instance-a", batch.batchId(),
                new StockModels.UpdateBatch(batch.version(), "修订批次", 20L, 18L, true, null)).block();
            batches.get(batch.batchId()).getMetadata().setVersion(batch.version());
        }
        assertThatThrownBy(() -> operations.run(() -> service.forNewCardRevisions("instance-a", batch.batchId(),
            original.designBusinessRevision(), original.batchBusinessRevision(), Card.Type.QSL)).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error ->
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_CHANGED));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" "})
    void plannedStockCannotGuessMissingBusinessRevisions(String missing) {
        var batch = createBatch(20, 18);
        var original = service.forCardBuild(alice, "instance-a", batch.batchId()).block();
        assertThatThrownBy(() -> operations.run(() -> service.forNewCardRevisions("instance-a", batch.batchId(),
            missing, original.batchBusinessRevision(), Card.Type.QSL)).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error ->
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_CHANGED));
        assertThatThrownBy(() -> operations.run(() -> service.forNewCardRevisions("instance-a", batch.batchId(),
            original.designBusinessRevision(), missing, Card.Type.QSL)).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error ->
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_CHANGED));
        designs.get(batch.cardDesignId()).setBusinessRevision(null);
        assertThatThrownBy(() -> operations.run(() -> service.forNewCardRevisions("instance-a", batch.batchId(),
            original.designBusinessRevision(), original.batchBusinessRevision(), Card.Type.QSL)).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error ->
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_CHANGED));
    }

    @Test
    void stockEditsAfterStorageVersionReusePersistDistinctAuditEvents() {
        var batch = createBatch(20, 18);
        var original = service.forCardBuild(alice, "instance-a", batch.batchId()).block();
        for (int attempt = 1; attempt <= 2; attempt++) {
            designs.get(batch.cardDesignId()).getMetadata().setVersion(original.design().version());
            batches.get(batch.batchId()).getMetadata().setVersion(batch.version());
            service.updateDesign(alice, "instance-a", batch.cardDesignId(),
                new StockModels.UpdateDesign(original.design().version(), "卡款更正" + attempt,
                    CardDesign.Purpose.QSL, null, true, null)).block();
            service.updateBatch(alice, "instance-a", batch.batchId(),
                new StockModels.UpdateBatch(batch.version(), "批次更正" + attempt, 20L, 18L, true, null)).block();
        }
        assertThat(events).hasSize(6);
        assertThat(designs.get(batch.cardDesignId()).getPendingAudit()).isNull();
        assertThat(batches.get(batch.batchId()).getPendingAudit()).isNull();
        assertThat(designs.get(batch.cardDesignId()).getSpec().name()).isEqualTo("卡款更正2");
        assertThat(batches.get(batch.batchId()).getSpec().name()).isEqualTo("批次更正2");
    }

    @Test
    void newCardStockKeepsVersionFailureAndUnknownBatchReasons() {
        var batch = createBatch(20, 18);
        assertThatThrownBy(() -> operations.run(() -> service.forNewCard("instance-a", batch.batchId(),
            null, batch.version() + 1, Card.Type.QSL)).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error -> {
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_CHANGED);
                assertThat(error.getReason()).isEqualTo("批次已变化，请刷新预览");
            });
        assertThatThrownBy(() -> operations.run(() -> service.forNewCard("instance-a", batch.batchId(),
            100L, batch.version(), Card.Type.EYEBALL_ONLINE)).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error -> {
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_CHANGED);
                assertThat(error.getReason()).isEqualTo("卡款已变化，请刷新预览");
            });
        assertThatThrownBy(() -> operations.run(() -> service.forNewCard("instance-b", batch.batchId(),
            null, null, Card.Type.EYEBALL_ONLINE)).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error -> {
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_UNAVAILABLE);
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            });
    }

    private static ListOptions occupancyOptions(String batchId, Card.Type usage) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", "instance-a"))
            .andQuery(equal("spec.batchId", batchId)).andQuery(equal("spec.released", "false"));
        if (usage != null) { options.andQuery(equal("type", usage.name())); }
        return options.build();
    }

    private StockModels.BatchView summaryBatch(String designId, long total, long initial, boolean enabled) {
        return service.createBatch(alice, "instance-a", new StockModels.CreateBatch(UUID.randomUUID().toString(),
            designId, "summary batch", total, initial, enabled)).block();
    }

    private void summaryCounts(String designId, Map<String, Long> counts) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", "instance-a"))
            .andQuery(equal("spec.cardDesignId", designId)).build();
        when(client.listAll(eq(CardBatch.class), eq(options), any(Sort.class)))
            .thenAnswer(call -> reactor.core.publisher.Flux.fromIterable(batches.values().stream()
                .filter(batch -> batch.getSpec().cardDesignId().equals(designId))
                .map(StockServiceTest::copy).toList()));
        counts.forEach((id, count) -> when(client.countBy(Card.class, ListOptions.builder()
            .andQuery(equal("spec.callsignId", "instance-a")).andQuery(equal("spec.batchId", id))
            .andQuery(equal("spec.released", "false")).build())).thenReturn(Mono.just(count)));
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
