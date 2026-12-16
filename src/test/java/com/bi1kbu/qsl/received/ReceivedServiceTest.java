package com.bi1kbu.qsl.received;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.between;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.ReceivedCardLinks;
import org.springframework.data.domain.Sort;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ReceivedServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final ReceivedOperations operations = new ReceivedOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final AuditWriter audit = mock(AuditWriter.class);
    private final ReceivedImages images = mock(ReceivedImages.class);
    private final CardOperations cardOperations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final List<com.bi1kbu.qsl.papermail.PaperMailEvent> mailEvents = new java.util.ArrayList<>();
    private final ReceivedService service = new ReceivedService(client, callsigns, operations, audit, images,
        cardOperations, new ReceivedCardLinks(client, callsigns), (mailActor, mailEvent) -> Mono.fromRunnable(() -> mailEvents.add(mailEvent)));
    private final Actor actor = new Actor("alice", false, true, true);
    private final Map<String, ReceivedItem> records = new LinkedHashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();

    @BeforeEach
    void storage() {
        operations.indexesReady();
        cardOperations.indexesReady();
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata("a"));
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "default-a", true, false,
            "alice", Instant.EPOCH, "alice", Instant.EPOCH, Instant.EPOCH, 0));
        when(callsigns.requireAccessible(actor, "a")).thenReturn(Mono.just(instance));
        when(callsigns.requireOperation(actor, "a", PermissionNode.P03)).thenReturn(Mono.just(instance));
        when(callsigns.requireManagement(actor, "a", PermissionNode.P03)).thenReturn(Mono.just(instance));
        when(callsigns.requireAuditRecovery(actor, "a", PermissionNode.P03)).thenReturn(Mono.just(instance));
        when(callsigns.permissions(actor, instance)).thenReturn(Mono.just(permissions(true, false)));
        when(client.fetch(eq(ReceivedItem.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(records.get(call.getArgument(1)))));
        when(client.create(any(ReceivedItem.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), true)));
        when(client.update(any(ReceivedItem.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), false)));
        when(client.listBy(eq(ReceivedItem.class), any(ListOptions.class), any(PageRequest.class)))
            .thenAnswer(call -> Mono.fromSupplier(() -> {
                assertThat((ListOptions) call.getArgument(1)).isEqualTo(ListOptions.builder()
                    .andQuery(equal("spec.callsignId", "a")).build());
                assertThat(((PageRequest) call.getArgument(2)).getSort().getOrderFor("spec.sequence").isDescending()).isTrue();
                var max = records.values().stream().filter(value -> value.getSpec().callsignId().equals("a"))
                    .max(Comparator.comparing(value -> value.getSpec().sequence()));
                return new ListResult<>(1, 1, records.size(), max.map(value -> List.of(copy(value))).orElse(List.of()));
            }));
        when(images.select(eq(actor), anyList(), anyList())).thenReturn(Mono.just(List.of()));
        when(images.view(anyList())).thenReturn(Mono.just(List.of()));
        auditWorks();
    }

    @Test
    void receivedNoticeUsesOneIndependentItemAndActualReceivedDate() {
        var original = input();
        var command = new ReceivedModels.Create(original.requestId(), original.fields(), original.images(), "recipient@example.test");
        var created = service.create(actor, "a", command).block();
        var event = records.get(created.id()).getPaperMailEvent();
        assertThat(event.email()).isEqualTo("recipient@example.test");
        assertThat(event.receivedDate()).isEqualTo(original.fields().receivedDate());
        assertThat(event.cardIds()).isEmpty();
        assertThat(event.receivedNumber()).isEqualTo(created.number());
        assertThat(mailEvents).containsExactly(event);
        service.create(actor, "a", command).block();
        assertThat(mailEvents).containsExactly(event, event);
        assertStatus(409, () -> service.create(actor, "a", new ReceivedModels.Create(original.requestId(),
            original.fields(), original.images(), "changed@example.test")).block());
    }

    @Test
    void offlineAndUnclassifiedEyeballReceiptsCannotRequestOnlineMail() {
        for (String source : java.util.Arrays.asList(null, "OFFLINE_EYEBALL")) {
            var fields = new ReceivedFields(ReceivedItem.Kind.EYEBALL, "BG1ABC", "2026-12-06", null, null, source);
            assertStatus(400, () -> service.create(actor, "a", new ReceivedModels.Create(java.util.UUID.randomUUID().toString(),
                fields, List.of(), "recipient@example.test")).block());
        }
        assertThat(records).isEmpty();
        assertThat(mailEvents).isEmpty();
    }

    @Test
    void continuesAfterThePreviouslyAllocatedNumberEvenWithoutAnySurvivingItem() {
        var instance = callsigns.requireOperation(actor, "a", PermissionNode.P03).block();
        instance.setReceivedSequenceFloor(282L);
        var first = service.create(actor, "a", input()).block();
        var second = service.create(actor, "a", input()).block();
        assertThat(first.number()).isEqualTo("R-000283");
        assertThat(second.number()).isEqualTo("R-000284");
        assertThat(instance.getReceivedSequenceFloor()).isEqualTo(282L);
    }

    @Test
    void refusesInvalidOrExhaustedPreviouslyAllocatedNumbersWithoutCreatingAnItem() {
        var instance = callsigns.requireOperation(actor, "a", PermissionNode.P03).block();
        instance.setReceivedSequenceFloor(-1L);
        assertStatus(503, () -> service.create(actor, "a", input()).block());
        instance.setReceivedSequenceFloor(Long.MAX_VALUE);
        assertStatus(409, () -> service.create(actor, "a", input()).block());
        assertThat(records).isEmpty();
    }

    @Test
    void createsIndependentNumberedItemsAndReplayKeepsEditedFactsAndOriginalNumber() {
        var input = input();
        var created = service.create(actor, "a", input).block();
        assertThat(created.sequence()).isEqualTo(1);
        assertThat(created.number()).isEqualTo("R-000001");
        var edited = service.edit(actor, "a", created.id(), edit(created.version(), "更正备注")).block();
        clearInvocations(images);
        assertThat(service.create(actor, "a", input).block()).isEqualTo(edited);
        verify(images, never()).select(any(), anyList(), anyList());
        var next = service.create(actor, "a", input()).block();
        assertThat(next.number()).isEqualTo("R-000002");
        assertStatus(409, () -> service.create(actor, "a", new ReceivedModels.Create(input.requestId(),
            new ReceivedFields(ReceivedItem.Kind.QSL, "JA1XYZ", "2026-10-26", null, null), null)).block());
        assertThat(records).hasSize(2);
        assertThat(events.values()).extracting(AuditEvent::resource).containsOnly("ReceivedItem");
        assertThat(lastEvent(created.id(), "UPDATE").changes())
            .containsExactly(new AuditEvent.Change("fields.note", "原始备注", "更正备注"));
    }

    @Test
    void sourceParticipatesInCreationIdentityReadbackAndCorrectionAudit() {
        var original = input();
        var f = original.fields();
        var fields = new ReceivedFields(f.kind(), f.call(), f.receivedDate(), f.name(), f.note(), "ONLINE_EYEBALL");
        var command = new ReceivedModels.Create(original.requestId(), fields, original.images());
        var created = service.create(actor, "a", command).block();
        assertThat(service.create(actor, "a", command).block().id()).isEqualTo(created.id());
        var changed = new ReceivedFields(f.kind(), f.call(), f.receivedDate(), f.name(), f.note(), "OFFLINE_EYEBALL");
        assertStatus(409, () -> service.create(actor, "a", new ReceivedModels.Create(original.requestId(), changed, original.images())).block());
        var edited = service.edit(actor, "a", created.id(), new ReceivedModels.Edit(created.version(), changed, original.images())).block();
        assertThat(edited.fields().source()).isEqualTo("OFFLINE_EYEBALL");
        assertThat(ReceivedModels.Summary.from(records.get(created.id())).source()).isEqualTo("OFFLINE_EYEBALL");
        assertThat(lastEvent(created.id(), "UPDATE").changes()).containsExactly(
            new AuditEvent.Change("fields.source", "ONLINE_EYEBALL", "OFFLINE_EYEBALL"));
        assertThat(records).hasSize(1);
    }

    @Test
    void editAfterRestoredStorageVersionReuseHasDistinctAuditAndPendingRetryKeepsItsIdentity() {
        var created = service.create(actor, "a", input()).block();
        service.edit(actor, "a", created.id(), edit(created.version(), "第一次更正")).block();
        var firstEdit = events.values().stream().filter(event -> event.action().equals("UPDATE"))
            .findFirst().orElseThrow();
        // Restore can reset Halo versions; later ordinary writes can reach this same number again.
        records.get(created.id()).getMetadata().setVersion(created.version());
        var editedAgain = service.edit(actor, "a", created.id(), edit(created.version(), "恢复后更正")).block();
        var edits = events.values().stream().filter(event -> event.action().equals("UPDATE")).toList();
        assertThat(edits).hasSize(2).extracting(AuditEvent::id).doesNotHaveDuplicates();
        assertThat(events.get(firstEdit.id())).isEqualTo(firstEdit);
        assertThat(editedAgain.fields().note()).isEqualTo("恢复后更正");
        assertThat(editedAgain.auditPending()).isFalse();

        auditFails();
        assertStatus(503, () -> service.edit(actor, "a", created.id(),
            edit(editedAgain.version(), "待补审计更正")).block());
        var pending = records.get(created.id()).getPendingAudit();
        auditWorks();
        var recovered = service.retryAudit(actor, "a", created.id()).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.get(pending.id())).isEqualTo(pending);
        service.retryAudit(actor, "a", created.id()).block();
        assertThat(events.values().stream().filter(event -> event.action().equals("UPDATE"))).hasSize(3);
    }

    @Test
    void concurrentCreatesAllocateUniqueIncreasingNumbersAndDeletedItemsKeepTheirNumber() {
        var created = Flux.range(0, 12).flatMap(index -> service.create(actor, "a", input())
            .subscribeOn(Schedulers.parallel())).collectList().block();
        assertThat(created).extracting(ReceivedModels.View::sequence)
            .containsExactlyInAnyOrderElementsOf(java.util.stream.LongStream.rangeClosed(1, 12).boxed().toList());
        var last = created.stream().max(Comparator.comparing(ReceivedModels.View::sequence)).orElseThrow();
        var deleted = service.softDelete(actor, "a", last.id(), new ReceivedModels.Delete(last.version())).block();
        assertThat(deleted.softDeleted()).isTrue();
        assertThat(deleted.number()).isEqualTo(last.number());
        assertThat(service.create(actor, "a", input()).block().number()).isEqualTo("R-000013");
        assertThat(records.get(last.id()).getSpec().fields()).isEqualTo(last.fields());
        assertStatus(409, () -> service.edit(actor, "a", last.id(), edit(deleted.version(), "不可更正")).block());
    }

    @Test
    void numericMaximumIncludesDeletedAndNeverUsesStringOrderOrReusesGaps() {
        var first = service.create(actor, "a", input()).block();
        var value = records.get(first.id());
        var s = value.getSpec();
        value.setSpec(new ReceivedItem.Spec("a", 1000000L, s.fields(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        value.setSoftDeleted(true);
        assertThat(service.create(actor, "a", input()).block().number()).isEqualTo("R-1000001");
        s = value.getSpec();
        value.setSpec(new ReceivedItem.Spec("a", Long.MAX_VALUE, s.fields(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        assertStatus(409, () -> service.create(actor, "a", input()).block());
        assertThat(records).hasSize(2);
    }

    @Test
    void originalCreateDoesNotResumeLaterPendingEditAndRecoveryPreservesOriginalAuditIdentity() {
        var command = input();
        var created = service.create(actor, "a", command).block();
        auditFails();
        assertStatus(503, () -> service.edit(actor, "a", created.id(), edit(created.version(), "更正备注")).block());
        var pending = records.get(created.id()).getPendingAudit();
        auditWorks();
        var replayed = service.create(actor, "a", command).block();
        assertThat(replayed.fields().note()).isEqualTo("更正备注");
        assertThat(replayed.auditPending()).isTrue();
        assertThat(events).doesNotContainKey(pending.id());
        assertThat(records.get(created.id()).getPendingAudit()).isEqualTo(pending);
        var recovered = service.retryAudit(actor, "a", created.id()).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.get(pending.id())).isEqualTo(pending);
        assertThat(recovered.sequence()).isEqualTo(created.sequence());
    }

    @Test
    void replacingImagesRetainsHistoryAndDeletionKeepsAllReferencesWithoutRevalidatingOriginalReplay() {
        var first = new ReceivedImage("first", "/images/first.jpg", "原始文件.jpg", ReceivedImage.Side.FRONT, null);
        var next = new ReceivedImage("next", "/images/next.jpg", "新文件.jpg", ReceivedImage.Side.BACK, "背面");
        var originalSelection = List.of(new ReceivedModels.ImageInput("first", ReceivedImage.Side.FRONT, null));
        var nextSelection = List.of(new ReceivedModels.ImageInput("next", ReceivedImage.Side.BACK, "背面"));
        when(images.select(eq(actor), eq(originalSelection), anyList())).thenReturn(Mono.just(List.of(first)));
        when(images.select(eq(actor), eq(nextSelection), anyList())).thenReturn(Mono.just(List.of(next)));
        var command = new ReceivedModels.Create(UUID.randomUUID().toString(), input().fields(), originalSelection);
        var created = service.create(actor, "a", command).block();
        assertThat(service.status(actor, "a", created.id()).block().imageCount()).isEqualTo(1);
        var changed = service.edit(actor, "a", created.id(), new ReceivedModels.Edit(created.version(), created.fields(), nextSelection)).block();
        var stored = records.get(created.id());
        assertThat(stored.getImages()).containsExactly(next);
        assertThat(stored.getImageHistory()).containsExactly(first);
        clearInvocations(images);
        service.create(actor, "a", command).block();
        verify(images, never()).select(any(), anyList(), anyList());
        service.softDelete(actor, "a", created.id(), new ReceivedModels.Delete(changed.version())).block();
        stored = records.get(created.id());
        assertThat(stored.getImages()).containsExactly(next);
        assertThat(stored.getImageHistory()).containsExactly(first);
        assertThat(stored.getSpec().sequence()).isEqualTo(created.sequence());
    }

    @Test
    void failedCreateAuditIsDurableAndOriginalReplayFinishesOnlyThatCreate() {
        auditFails();
        var command = input();
        assertStatus(503, () -> service.create(actor, "a", command).block());
        var stored = records.values().iterator().next();
        var pending = stored.getPendingAudit();
        assertThat(pending.action()).isEqualTo("CREATE");
        assertThat(stored.getSpec().sequence()).isEqualTo(1);
        assertThat(service.status(actor, "a", stored.getMetadata().getName()).block().auditPending()).isTrue();
        auditWorks();
        var recovered = service.create(actor, "a", command).block();
        assertThat(recovered.id()).isEqualTo(stored.getMetadata().getName());
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.get(pending.id())).isEqualTo(pending);
        assertThat(service.create(actor, "a", input()).block().sequence()).isEqualTo(2);
    }

    @Test
    void hiddenContentStatusReplayAndAuditRecoveryAllRequireCurrentManagement() {
        var command = input();
        var created = service.create(actor, "a", command).block();
        var deleted = service.softDelete(actor, "a", created.id(), new ReceivedModels.Delete(created.version())).block();
        assertThat(deleted.softDeleted()).isTrue();
        when(callsigns.requireManagement(actor, "a", PermissionNode.P03)).thenReturn(denied());
        when(callsigns.permissions(eq(actor), any(CallsignInstance.class))).thenReturn(Mono.just(permissions(false, false)));
        assertStatus(403, () -> service.get(actor, "a", created.id()).block());
        assertStatus(403, () -> service.status(actor, "a", created.id()).block());
        assertStatus(403, () -> service.create(actor, "a", command).block());
        assertStatus(403, () -> service.retryAudit(actor, "a", created.id()).block());
        assertStatus(403, () -> service.list(actor, "a", 1, 20, true, null, null, null, null, null, null).block());
        assertStatus(403, () -> service.softDelete(actor, "a", created.id(), new ReceivedModels.Delete(deleted.version())).block());
    }

    @Test
    void permissionsInstanceAndVersionAreRecheckedForEveryMutation() {
        var created = service.create(actor, "a", input()).block();
        assertStatus(400, () -> service.edit(actor, "a", created.id(), edit(null, "改")).block());
        assertStatus(409, () -> service.edit(actor, "a", created.id(), edit(0L, "改")).block());
        assertStatus(409, () -> service.softDelete(actor, "a", created.id(), new ReceivedModels.Delete(0L)).block());
        when(callsigns.requireOperation(actor, "a", PermissionNode.P03)).thenReturn(denied());
        assertStatus(403, () -> service.edit(actor, "a", created.id(), edit(created.version(), "改")).block());
        assertStatus(403, () -> service.create(actor, "a", input()).block());
        when(callsigns.requireAuditRecovery(actor, "a", PermissionNode.P03)).thenReturn(denied());
        assertStatus(403, () -> service.retryAudit(actor, "a", created.id()).block());
        var value = records.get(created.id());
        var s = value.getSpec();
        value.setSpec(new ReceivedItem.Spec("b", s.sequence(), s.fields(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        assertStatus(404, () -> service.get(actor, "a", created.id()).block());
        assertStatus(404, () -> service.status(actor, "a", created.id()).block());
        assertStatus(404, () -> service.softDelete(actor, "a", created.id(), new ReceivedModels.Delete(created.version())).block());
    }

    @Test
    void blockedInstanceSuperuserCanReadHiddenAndRecoverAuditWhileBusinessWritesRemainDenied() {
        var command = input();
        var created = service.create(actor, "a", command).block();
        auditFails();
        assertStatus(503, () -> service.softDelete(actor, "a", created.id(), new ReceivedModels.Delete(created.version())).block());
        var pending = records.get(created.id()).getPendingAudit();
        var superuser = new Actor("admin", true, false, true);
        var blocked = new CallsignInstance();
        blocked.setMetadata(RequestIdentity.metadata("a"));
        blocked.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "default-a", true, true,
            "alice", Instant.EPOCH, "alice", Instant.EPOCH, Instant.EPOCH, 0));
        when(callsigns.requireAccessible(superuser, "a")).thenReturn(Mono.just(blocked));
        when(callsigns.permissions(superuser, blocked)).thenReturn(Mono.just(permissions(false, true)));
        when(callsigns.requireAuditRecovery(superuser, "a", PermissionNode.P03)).thenReturn(Mono.just(blocked));
        when(callsigns.requireOperation(superuser, "a", PermissionNode.P03)).thenReturn(denied());
        when(callsigns.requireManagement(superuser, "a", PermissionNode.P03)).thenReturn(denied());
        when(client.listBy(eq(ReceivedItem.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 20, 1, List.of(records.get(created.id())))));
        assertThat(service.status(superuser, "a", created.id()).block().softDeleted()).isTrue();
        assertThat(service.list(superuser, "a", 1, 20, true, null, null, null, null, null, null).block().total()).isEqualTo(1);
        auditWorks();
        assertThat(service.get(superuser, "a", created.id()).block().softDeleted()).isTrue();
        assertThat(service.retryAudit(superuser, "a", created.id()).block().auditPending()).isFalse();
        assertThat(events.get(pending.id())).isEqualTo(pending);
        var current = records.get(created.id()).getMetadata().getVersion();
        assertStatus(403, () -> service.create(superuser, "a", input()).block());
        assertStatus(403, () -> service.edit(superuser, "a", created.id(), edit(current, "改")).block());
        assertStatus(403, () -> service.changeDate(superuser, "a", created.id(),
            new ReceivedModels.ChangeDate(current, created.fields().receivedDate())).block());
        assertStatus(403, () -> service.softDelete(superuser, "a", created.id(), new ReceivedModels.Delete(current)).block());
        when(callsigns.permissions(superuser, blocked)).thenReturn(Mono.just(permissions(false, false)));
        assertStatus(403, () -> service.get(superuser, "a", created.id()).block());
        assertStatus(403, () -> service.status(superuser, "a", created.id()).block());
    }

    @Test
    void detailFailsClosedOnAuditFailureWhileSafeSummaryRemainsReadable() {
        var created = service.create(actor, "a", input()).block();
        auditFails();
        assertStatus(503, () -> service.get(actor, "a", created.id()).block());
        var summary = service.status(actor, "a", created.id()).block();
        assertThat(summary.version()).isEqualTo(created.version());
        assertThat(JSON.writeValueAsString(summary)).doesNotContain("fields", "note", "原始备注", "images", "imageHistory");
    }

    @Test
    void queriesIncludeInstanceDeletionKindAndExactNumberBeforePaging() {
        var created = service.create(actor, "a", input()).block();
        when(client.listBy(eq(ReceivedItem.class), any(ListOptions.class), any(PageRequest.class)))
            .thenAnswer(call -> {
                assertThat((ListOptions) call.getArgument(1)).isEqualTo(ListOptions.builder()
                    .andQuery(equal("spec.callsignId", "a")).andQuery(equal("softDeleted", "false"))
                    .andQuery(equal("spec.fields.kind", "QSL")).andQuery(equal("spec.sequence", "1"))
                    .andQuery(equal("callSubject", "JA1ABC"))
                    .andQuery(between("spec.fields.receivedDate", "2025-12-31", true, "2026-10-26", true)).build());
                assertThat(((PageRequest) call.getArgument(2)).getSort().getOrderFor("callSubject").isAscending()).isTrue();
                return Mono.just(new ListResult<>(2, 5, 12, List.of(records.get(created.id()))));
            });
        var page = service.list(actor, "a", 2, 5, false, ReceivedItem.Kind.QSL, "R-000001",
            " ja1abc/mm ", "2025-12-31", "2026-10-26", null, "CALL", "ASC").block();
        assertThat(page.total()).isEqualTo(12);
        assertThat(page.items()).singleElement().satisfies(item -> {
            assertThat(item.number()).isEqualTo("R-000001");
            assertThat(item.call()).isEqualTo("JA1ABC/P");
        });
        for (String number : List.of("R-1", "R-000000", "R-0000001", "R-9223372036854775808")) {
            assertStatus(400, () -> service.list(actor, "a", 1, 20, false, null, number, null, null, null, null).block());
        }
        assertStatus(400, () -> service.list(actor, "a", 0, 20, false, null, null, null, null, null, null).block());
        assertStatus(400, () -> service.list(actor, "a", 1, 101, false, null, null, null, null, null, null).block());
        when(client.listBy(eq(ReceivedItem.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.error(new IllegalStateException("index failed")));
        assertThatThrownBy(() -> service.create(actor, "a", input()).block()).hasMessageContaining("index failed");
        assertThat(records).hasSize(1);
    }

    @Test
    void registrationIsConfirmedSeparatelyFromRecoverableMatchingFailure() {
        var command = input();
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("matching index failed")));
        var registered = service.create(actor, "a", command).block();
        assertThat(registered.number()).isEqualTo("R-000001");
        assertThat(registered.auditPending()).isFalse();
        assertThat(registered.matchPending()).isTrue();
        assertThat(registered.matchFailure()).isNotBlank();
        assertThat(service.status(actor, "a", registered.id()).block().matchPending()).isTrue();
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        var refreshed = service.create(actor, "a", command).block();
        assertThat(refreshed.id()).isEqualTo(registered.id());
        assertThat(refreshed.matchPending()).isFalse();
        assertThat(refreshed.matchFailure()).isNull();
        assertThat(records).hasSize(1);
    }

    @Test
    void unknownWritePausesFurtherAllocationButDirectStatusSurvives() {
        when(client.update(any(ReceivedItem.class))).thenReturn(Mono.error(new IllegalStateException("unknown write")));
        assertStatus(503, () -> service.create(actor, "a", input()).block());
        var stored = records.values().iterator().next();
        assertThat(service.status(actor, "a", stored.getMetadata().getName()).block().auditPending()).isTrue();
        assertStatus(503, () -> service.create(actor, "a", input()).block());
        assertStatus(503, () -> service.list(actor, "a", 1, 20, false, null, null, null, null, null, null).block());
        assertStatus(503, () -> service.retryAudit(actor, "a", stored.getMetadata().getName()).block());
    }

    @Test
    void dateCorrectionSupportsEveryReceiptKindAndSourceAndKeepsOtherFacts() {
        var fields = List.of(
            new ReceivedFields(ReceivedItem.Kind.QSL, "JA1ABC/P", "2026-10-26", null, "原始备注", "QSO"),
            new ReceivedFields(ReceivedItem.Kind.EYEBALL, "JA1ABC/P", "2026-10-26", null, "原始备注", "ONLINE_EYEBALL"),
            new ReceivedFields(ReceivedItem.Kind.EYEBALL, "JA1ABC/P", "2026-10-26", null, "原始备注", "OFFLINE_EYEBALL"),
            new ReceivedFields(ReceivedItem.Kind.EYEBALL, "JA1ABC/P", "2026-10-26", null, "原始备注", null),
            new ReceivedFields(ReceivedItem.Kind.OTHER, null, "2026-10-26", "纪念章", "原始备注", null));
        for (var original : fields) {
            var created = service.create(actor, "a", new ReceivedModels.Create(UUID.randomUUID().toString(), original, null)).block();
            var changed = service.changeDate(actor, "a", created.id(), new ReceivedModels.ChangeDate(created.version(), "2028-02-29")).block();
            assertThat(changed.receivedDate()).isEqualTo("2028-02-29");
            assertThat(changed.number()).isEqualTo(created.number());
            assertThat(changed.createdBy()).isEqualTo(created.createdBy());
            assertThat(changed.createdAt()).isEqualTo(created.createdAt());
            assertThat(records.get(created.id()).getSpec().fields()).isEqualTo(new ReceivedFields(original.kind(),
                original.call(), "2028-02-29", original.name(), original.note(), original.source()));
            assertThat(lastEvent(created.id(), "UPDATE").changes())
                .containsExactly(new AuditEvent.Change("fields.receivedDate", "2026-10-26", "2028-02-29"));
        }
    }

    @Test
    void dateCorrectionPreservesOriginalTextImagesRelationsAndMailSnapshotWithoutAnotherNotice() {
        var original = input();
        var created = service.create(actor, "a", new ReceivedModels.Create(original.requestId(), original.fields(),
            original.images(), "recipient@example.test")).block();
        var stored = records.get(created.id());
        var s = stored.getSpec();
        stored.setSpec(new ReceivedItem.Spec(s.callsignId(), s.sequence(), new ReceivedFields(s.fields().kind(),
            "ja1abc/P", s.fields().receivedDate(), null, " 保留原文 ", s.fields().source()),
            s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        stored.setImages(List.of(new ReceivedImage("current", "/current.jpg", "当前图.jpg", ReceivedImage.Side.FRONT, null)));
        stored.setImageHistory(List.of(new ReceivedImage("history", "/history.jpg", "历史图.jpg", ReceivedImage.Side.BACK, "原文")));
        stored.setCardMoves(List.of(new ReceivedCardMove("move", "source", 1L, "target", 2L, created.version(),
            "更正关系", actor.username(), Instant.EPOCH, Instant.EPOCH)));
        stored.setMatchPending(true);
        var before = copy(stored);
        clearInvocations(images);
        service.changeDate(actor, "a", created.id(), new ReceivedModels.ChangeDate(created.version(), "2026-10-27")).block();
        var after = records.get(created.id());
        assertThat(after.getSpec().fields().call()).isEqualTo("ja1abc/P");
        assertThat(after.getSpec().fields().note()).isEqualTo(" 保留原文 ");
        assertThat(after.getImages()).isEqualTo(before.getImages());
        assertThat(after.getImageHistory()).isEqualTo(before.getImageHistory());
        assertThat(after.getCardMoves()).isEqualTo(before.getCardMoves());
        assertThat(after.isMatchPending()).isTrue();
        assertThat(after.getCreationDigest()).isEqualTo(before.getCreationDigest());
        assertThat(after.getPaperMailEvent()).isEqualTo(before.getPaperMailEvent());
        assertThat(after.getPaperMailEvent().receivedDate()).isEqualTo("2026-10-26");
        assertThat(mailEvents).containsExactly(before.getPaperMailEvent());
        verify(images, never()).select(any(), anyList(), anyList());
        verify(images, never()).view(anyList());
        assertThat(lastEvent(created.id(), "UPDATE").changes())
            .containsExactly(new AuditEvent.Change("fields.receivedDate", "2026-10-26", "2026-10-27"));
    }

    @Test
    void dateCorrectionValidatesCalendarAndKeepsNormalRequiredFieldsForMigratedRecords() {
        var created = service.create(actor, "a", input()).block();
        for (String invalid : java.util.Arrays.asList(null, "", "2026-02-29", "2026-04-31", "2026-2-03", "0000-01-01", "10000-01-01")) {
            assertStatus(400, () -> service.changeDate(actor, "a", created.id(),
                new ReceivedModels.ChangeDate(created.version(), invalid)).block());
        }
        var stored = records.get(created.id());
        var s = stored.getSpec();
        stored.setSpec(new ReceivedItem.Spec(s.callsignId(), s.sequence(), new ReceivedFields(ReceivedItem.Kind.QSL,
            null, null, null, "历史缺项", null), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        assertStatus(400, () -> service.changeDate(actor, "a", created.id(),
            new ReceivedModels.ChangeDate(created.version(), "2026-10-27")).block());
        assertThat(records.get(created.id()).getSpec().fields().receivedDate()).isNull();
        stored.setSpec(new ReceivedItem.Spec(s.callsignId(), s.sequence(), new ReceivedFields(ReceivedItem.Kind.QSL,
            "JA1ABC", null, null, "历史缺项", null), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        assertThat(service.changeDate(actor, "a", created.id(), new ReceivedModels.ChangeDate(created.version(), "0001-01-01"))
            .block().receivedDate()).isEqualTo("0001-01-01");
        assertThat(lastEvent(created.id(), "UPDATE").changes())
            .containsExactly(new AuditEvent.Change("fields.receivedDate", null, "0001-01-01"));
    }

    @Test
    void unchangedDateIsNoOpButStillRequiresCurrentVersionPermissionAndAvailableRecord() {
        var created = service.create(actor, "a", input()).block();
        var command = new ReceivedModels.ChangeDate(created.version(), created.fields().receivedDate());
        var previous = copy(records.get(created.id()));
        int count = events.size();
        clearInvocations(client);
        var unchanged = service.changeDate(actor, "a", created.id(), command).block();
        assertThat(unchanged.version()).isEqualTo(created.version());
        assertThat(unchanged.updatedAt()).isEqualTo(created.updatedAt());
        assertThat(events).hasSize(count);
        verify(client, never()).update(any(ReceivedItem.class));
        assertStatus(400, () -> service.changeDate(actor, "a", created.id(), new ReceivedModels.ChangeDate(null, command.receivedDate())).block());
        assertStatus(400, () -> service.changeDate(actor, "a", created.id(), new ReceivedModels.ChangeDate(-1L, command.receivedDate())).block());
        assertStatus(409, () -> service.changeDate(actor, "a", created.id(), new ReceivedModels.ChangeDate(0L, command.receivedDate())).block());
        var stored = records.get(created.id());
        stored.setCardMoves(List.of(new ReceivedCardMove("pending", "source", 1L, "target", 2L, created.version(),
            "待续办", actor.username(), Instant.EPOCH, null)));
        assertStatus(409, () -> service.changeDate(actor, "a", created.id(), command).block());
        stored.setCardMoves(List.of());
        stored.setPendingAudit(lastEvent(created.id(), "CREATE"));
        assertStatus(409, () -> service.changeDate(actor, "a", created.id(), command).block());
        stored.setPendingAudit(null);
        stored.setSoftDeleted(true);
        assertStatus(409, () -> service.changeDate(actor, "a", created.id(), command).block());
        stored.setSoftDeleted(false);
        var s = stored.getSpec();
        stored.setSpec(new ReceivedItem.Spec("b", s.sequence(), s.fields(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        assertStatus(404, () -> service.changeDate(actor, "a", created.id(), command).block());
        records.put(created.id(), previous);
        when(callsigns.requireOperation(actor, "a", PermissionNode.P03)).thenReturn(denied());
        assertStatus(403, () -> service.changeDate(actor, "a", created.id(), command).block());
    }

    @Test
    void failedDateCorrectionAuditKeepsSavedDateAndRecoversTheSameEvent() {
        var created = service.create(actor, "a", input()).block();
        auditFails();
        assertStatus(503, () -> service.changeDate(actor, "a", created.id(),
            new ReceivedModels.ChangeDate(created.version(), "2026-10-27")).block());
        var state = service.status(actor, "a", created.id()).block();
        assertThat(state.receivedDate()).isEqualTo("2026-10-27");
        assertThat(state.auditPending()).isTrue();
        var pending = records.get(created.id()).getPendingAudit();
        assertStatus(409, () -> service.changeDate(actor, "a", created.id(),
            new ReceivedModels.ChangeDate(state.version(), state.receivedDate())).block());
        auditWorks();
        var recovered = service.retryAudit(actor, "a", created.id()).block();
        assertThat(recovered.receivedDate()).isEqualTo("2026-10-27");
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.get(pending.id())).isEqualTo(pending);
        service.retryAudit(actor, "a", created.id()).block();
        assertThat(events.values().stream().filter(event -> event.action().equals("UPDATE"))).hasSize(1);
        assertThat(mailEvents).isEmpty();
    }

    @Test
    void unknownDateCorrectionOutcomePausesWritesAndDirectStatusAllowsRecoveryAfterIndexRebuild() {
        var created = service.create(actor, "a", input()).block();
        when(client.update(any(ReceivedItem.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            persist(call.getArgument(0), false);
            throw new IllegalStateException("connection lost after commit");
        }));
        assertStatus(503, () -> service.changeDate(actor, "a", created.id(),
            new ReceivedModels.ChangeDate(created.version(), "2026-10-27")).block());
        var state = service.status(actor, "a", created.id()).block();
        assertThat(state.receivedDate()).isEqualTo("2026-10-27");
        assertThat(state.auditPending()).isTrue();
        var pending = records.get(created.id()).getPendingAudit();
        assertStatus(503, () -> service.changeDate(actor, "a", created.id(),
            new ReceivedModels.ChangeDate(state.version(), state.receivedDate())).block());
        assertStatus(503, () -> service.retryAudit(actor, "a", created.id()).block());
        assertStatus(503, () -> service.create(actor, "a", input()).block());
        when(client.update(any(ReceivedItem.class))).thenAnswer(call -> Mono.fromSupplier(() -> persist(call.getArgument(0), false)));
        operations.indexesReady();
        var recovered = service.retryAudit(actor, "a", created.id()).block();
        assertThat(recovered.receivedDate()).isEqualTo("2026-10-27");
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.get(pending.id())).isEqualTo(pending);
        assertStatus(409, () -> service.changeDate(actor, "a", created.id(),
            new ReceivedModels.ChangeDate(created.version(), "2026-10-28")).block());
        assertThat(mailEvents).isEmpty();
    }

    private AuditEvent lastEvent(String objectId, String action) {
        return events.values().stream().filter(event -> event.objectId().equals(objectId)
            && event.action().equals(action)).toList().getLast();
    }

    private ReceivedItem persist(ReceivedItem source, boolean create) {
        var value = copy(source);
        var before = records.get(value.getMetadata().getName());
        if (create) {
            assertThat(before).isNull();
            value.getMetadata().setVersion(1L);
        } else {
            if (before == null || !before.getMetadata().getVersion().equals(value.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale");
            }
            value.getMetadata().setVersion(before.getMetadata().getVersion() + 1);
        }
        records.put(value.getMetadata().getName(), copy(value));
        return copy(value);
    }

    private void auditWorks() {
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            var event = (AuditEvent) call.getArgument(0);
            var existing = events.putIfAbsent(event.id(), event);
            if (existing != null && !existing.withRecordedAt(null).equals(event.withRecordedAt(null))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "审计事件编号已对应不同内容");
            }
        }));
    }

    private void auditFails() {
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit offline")));
    }

    private static Mono<CallsignInstance> denied() {
        return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "无当前实例权限"));
    }

    private static ApiModels.InstancePermissions permissions(boolean manage, boolean readAudit) {
        return new ApiModels.InstancePermissions(false, false, false, false, false, manage,
            false, readAudit, false, false, false, false, false);
    }

    private static ReceivedModels.Create input() {
        return new ReceivedModels.Create(UUID.randomUUID().toString(),
            new ReceivedFields(ReceivedItem.Kind.QSL, "JA1ABC/P", "2026-10-26", null, "原始备注"), null);
    }

    private static ReceivedModels.Edit edit(Long version, String note) {
        return new ReceivedModels.Edit(version, new ReceivedFields(ReceivedItem.Kind.QSL, "JA1ABC/P", "2026-10-26", null, note), null);
    }

    private static ReceivedItem copy(ReceivedItem value) {
        return value == null ? null : JSON.readValue(JSON.writeValueAsString(value), ReceivedItem.class);
    }

    private static void assertStatus(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
