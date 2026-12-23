package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationReservations;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eyeball.EyeballActivity;
import com.bi1kbu.qsl.eyeball.EyeballActivityService;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedTestSupport;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class PreissuedCardServiceTest {
    private static final String SCOPE = "instance-a";
    private static final String DESIGN = "design-a";
    private static final Instant NOW = Instant.parse("2026-12-07T23:59:59Z");
    private final Actor alice = new Actor("alice", false, true, true);
    private final Actor forbidden = new Actor("no-card-permission", false, false, true);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardImageService images = mock(CardImageService.class);
    private final ApplicationReservations reservations = mock(ApplicationReservations.class);
    private final CardOperations operations = new CardOperations(new QslMaintenance());
    private final Clock clock = mock(Clock.class);
    private final StockService stock = new StockService(client, callsigns, operations, audit, images, reservations);
    private final com.bi1kbu.qsl.received.ReceivedOperations received = ReceivedTestSupport.readyOperations();
    private final CardService cardService = new CardService(client, callsigns, stock, operations, audit, images,
        new QsoOperations(new QslMaintenance()), received, (actor, event) -> Mono.empty());
    private final EyeballActivityService activityService = new EyeballActivityService(client, callsigns, operations, audit);
    private final PreissuedCardService service = new PreissuedCardService(client, callsigns, operations, stock,
        cardService, audit, activityService, received, clock);
    private final Map<String, Card> stored = new HashMap<>();
    private final Map<String, EyeballActivity> activities = new HashMap<>();
    private final Map<String, AuditEvent> events = new HashMap<>();
    private CardDesign design;
    private String failingAuditAction;
    private int failingBatchIndex;

    @BeforeEach
    void storage() {
        operations.indexesReady();
        when(clock.instant()).thenReturn(NOW);
        when(images.view(null)).thenReturn(Mono.empty());
        when(reservations.remaining(anyString(), anyString())).thenReturn(Mono.just(0L));
        when(callsigns.requireOperation(any(), anyString(), eq(PermissionNode.P03)))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "无卡片权限")));
        when(callsigns.requireCardContinuation(any(), anyString()))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "无卡片权限")));
        for (String scope : List.of(SCOPE, "instance-b")) {
            var instance = new CallsignInstance();
            instance.setMetadata(RequestIdentity.metadata(scope));
            instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "default", true,
                false, "alice", NOW, "alice", NOW, null, 0));
            when(callsigns.requireOperation(alice, scope, PermissionNode.P03)).thenReturn(Mono.just(instance));
            when(callsigns.requireCardContinuation(alice, scope)).thenReturn(Mono.just(instance));
        }
        design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata(DESIGN));
        design.getMetadata().setVersion(1L);
        design.setSpec(new CardDesign.Spec(SCOPE, "空白实物", new CardDesign.Usages(false, false, true),
            null, true, false, 1L, 5L, "alice", NOW, "alice", NOW));
        when(client.fetch(eq(CardDesign.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() ->
            DESIGN.equals(call.getArgument(1)) ? copy(design, CardDesign.class) : null));
        when(client.fetch(eq(Card.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() ->
            copy(stored.get(call.getArgument(1)), Card.class)));
        when(client.fetch(eq(EyeballActivity.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() ->
            copy(activities.get(call.getArgument(1)), EyeballActivity.class)));
        when(client.listAll(eq(EyeballActivity.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> Flux.fromIterable(new ArrayList<>(activities.values()))));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> Flux.fromIterable(stored.values().stream().map(card -> copy(card, Card.class)).toList())));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call -> {
            PageRequest page = call.getArgument(2);
            var found = stored.values().stream().filter(card -> card.isPreissuedBlank()
                && !card.getSpec().released() && !card.getSpec().deleted() && !card.voided()).toList();
            return Mono.just(new ListResult<>(page.getPageNumber(), page.getPageSize(), found.size(),
                found.stream().skip((long) (page.getPageNumber() - 1) * page.getPageSize()).limit(page.getPageSize()).toList()));
        });
        when(client.countBy(eq(Card.class), any(ListOptions.class)))
            .thenAnswer(call -> Mono.fromSupplier(() -> count(call.getArgument(1))));
        when(client.create(any(Card.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            Card value = call.getArgument(0);
            assertThat(stored).doesNotContainKey(value.getMetadata().getName());
            return save(value, 1L);
        }));
        when(client.update(any(Card.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            Card value = call.getArgument(0);
            assertThat(value.getMetadata().getVersion()).isEqualTo(stored.get(value.getMetadata().getName()).getMetadata().getVersion());
            return save(value, value.getMetadata().getVersion() + 1);
        }));
        when(audit.append(any())).thenAnswer(call -> Mono.defer(() -> {
            AuditEvent value = call.getArgument(0);
            var card = stored.get(value.objectId());
            if (value.action().equals(failingAuditAction)
                && (failingBatchIndex == 0 || card != null && card.getPreissue().index() == failingBatchIndex)) {
                return Mono.error(new IllegalStateException("audit offline"));
            }
            var previous = events.putIfAbsent(value.id(), value);
            assertThat(previous == null || previous.equals(value)).isTrue();
            return Mono.empty();
        }));
    }

    @Test
    void exportPendingUsesTheExistingWaitingForIssueFilterWithoutAPageOrContentMutation() {
        var created = service.create(alice, SCOPE, new PreissuedCardModels.Create("11111111-1111-4111-8111-111111111111", DESIGN, 1L, 2L)).block();
        var first = stored.get(created.items().getFirst().cardId());
        var issued = stored.get(created.items().getLast().cardId());
        issued.setPreissue(null);
        var expected = ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE))
            .andQuery(equal("type", Card.Type.EYEBALL_OFFLINE.name())).andQuery(equal("preissuedBlank", "true"))
            .andQuery(equal("spec.released", "false")).andQuery(equal("spec.deleted", "false"))
            .andQuery(equal("voided", "false")).build();
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            assertThat(call.<ListOptions>getArgument(1).getFieldSelector().query()).isEqualTo(expected.getFieldSelector().query());
            return Flux.fromIterable(stored.values()).filter(Card::isPreissuedBlank);
        });
        var before = copy(first, Card.class);
        events.clear();
        var rows = service.exportPending(alice, SCOPE).block();
        assertThat(rows).extracting(CardModels.CardView::cardId).containsExactly(first.getMetadata().getName());
        assertThat(first.getSpec()).isEqualTo(before.getSpec());
        assertThat(events).isEmpty();
        assertThatThrownBy(() -> service.exportPending(forbidden, SCOPE).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(403));
    }

    @Test
    void batchCreatesOnlyNumberAndDesignOccupiesStockAndReplayCannotAllocateAgain() {
        var command = create(3);
        var batch = service.create(alice, SCOPE, command).block();
        assertThat(batch.complete()).isTrue();
        assertThat(batch.items()).hasSize(3).allSatisfy(card -> {
            assertThat(card.preissue().issue()).isNull();
            assertThat(card.eyeball().fields().call()).isNull();
            assertThat(card.eyeball().fields().stationCallsign()).isNull();
            assertThat(card.eyeball().activity()).isNull();
            assertThat(card.eyeball().exchangeId()).isNull();
            assertThat(card.qsoSnapshots()).isEmpty();
            assertThat(card.stage()).isEqualTo(Card.Stage.CREATION);
            assertThat(card.production()).isNull();
        });
        assertThat(stock.inventory(design).block().occupied()).isEqualTo(3);
        assertThat(service.create(alice, SCOPE, command).block()).isEqualTo(batch);
        assertThat(stored).hasSize(3);
        assertThat(stock.inventory(design).block().available()).isEqualTo(2);
        assertStatus(409, () -> service.create(alice, SCOPE,
            new PreissuedCardModels.Create(command.requestId(), DESIGN, 1L, 2L)).block());
        assertStatus(409, () -> service.create(alice, SCOPE, create(3)).block());
        assertThat(stored).hasSize(3);
    }

    @Test
    void partialAuditFailureStopsBatchAndSameRequestRecoversWithoutDuplicateOrReleasedReplacement() {
        failingAuditAction = "PREISSUE";
        failingBatchIndex = 2;
        var command = create(3);
        var first = service.create(alice, SCOPE, command).block();
        assertThat(first.complete()).isFalse();
        assertThat(first.items()).hasSize(1);
        assertThat(first.failure().index()).isEqualTo(2);
        assertThat(first.failure().status()).isEqualTo(503);
        assertThat(stored).hasSize(2);
        assertThat(stored.get(first.failure().cardId()).getPendingAudit()).isNotNull();
        var released = stored.get(first.items().getFirst().cardId());
        released.setSpec(released.getSpec().releasedBy("alice", NOW));
        failingAuditAction = null;
        var recovered = service.create(alice, SCOPE, command).block();
        assertThat(recovered.complete()).isTrue();
        assertThat(recovered.items()).hasSize(3);
        assertThat(recovered.items().getFirst().released()).isTrue();
        assertThat(stored).hasSize(3);
        assertThat(stock.inventory(design).block().occupied()).isEqualTo(2);
        assertThat(events.values().stream().filter(event -> "PREISSUE".equals(event.action())).count()).isEqualTo(3);
    }

    @Test
    void reservationsAndWholeBatchInventoryAreCheckedBeforeTheFirstNewWrite() {
        when(reservations.remaining(SCOPE, DESIGN)).thenReturn(Mono.just(4L));
        assertStatus(409, () -> service.create(alice, SCOPE, create(2)).block());
        assertThat(stored).isEmpty();
        var created = service.create(alice, SCOPE, create(1)).block();
        assertThat(created.complete()).isTrue();
        assertThat(stock.inventory(design).block().available()).isZero();
    }

    @Test
    void inspectionOnlyReportsExistingIdentitiesAndCanExplainAStoppedBatchWithoutFinishingIt() {
        failingAuditAction = "PREISSUE";
        failingBatchIndex = 2;
        var command = create(3);
        var partial = service.create(alice, SCOPE, command).block();
        var first = stored.get(partial.items().getFirst().cardId());
        first.setSpec(first.getSpec().deletedBy("alice", NOW));
        String before = JsonUtils.objectToJson(stored);
        int audits = events.size();
        var inspection = service.inspectBatch(alice, SCOPE, command).block();
        assertThat(inspection.complete()).isFalse();
        assertThat(inspection.items()).hasSize(3);
        assertThat(inspection.items().getFirst().deleted()).isTrue();
        assertThat(inspection.items().get(1).auditPending()).isTrue();
        assertThat(inspection.items().getLast().exists()).isFalse();
        assertThat(inspection.items().getLast().stage()).isNull();
        assertThat(JsonUtils.objectToJson(stored)).isEqualTo(before);
        assertThat(events).hasSize(audits);
        assertStatus(409, () -> service.inspectBatch(alice, SCOPE,
            new PreissuedCardModels.Create(command.requestId(), DESIGN, 1L, 4L)).block());
        assertStatus(403, () -> service.inspectBatch(forbidden, SCOPE, command).block());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, 101})
    void invalidQuantityCannotCreate(long quantity) {
        assertStatus(400, () -> service.create(alice, SCOPE, create(quantity)).block());
        assertThat(stored).isEmpty();
    }

    @Test
    void issuingBindsActualCallAndUniqueDateActivityAndRecordsHandoverWithoutMoreStock() {
        activity("activity-a", SCOPE, "2026-12-07", "当天活动");
        activity("other-instance", "instance-b", "2026-12-07", "不应匹配");
        var original = new CardImage("back", "/back.png");
        design.setBackImage(original);
        var layout = design.designLayoutKey();
        var blank = service.create(alice, SCOPE, create(1)).block().items().getFirst();
        design.setBackImage(null);
        design.setPrintSide(CardDesign.Side.FRONT);
        var input = issue(blank, "bg1abc/p", null, null, null);
        var issued = service.issue(alice, SCOPE, blank.cardId(), input).block();
        var saved = stored.get(blank.cardId());
        assertThat(saved.getDesignLayoutKey()).isEqualTo(layout);
        assertThat(saved.getPrintImage()).isEqualTo(original);
        assertThat(saved.getPrintSide()).isEqualTo(CardDesign.Side.BACK);
        assertThat(issued.eyeball().fields().call()).isEqualTo("BG1ABC/P");
        assertThat(issued.eyeball().fields().callSubject()).isEqualTo("BG1ABC");
        assertThat(issued.eyeball().activity().id()).isEqualTo("activity-a");
        assertThat(issued.eyeball().fields().exchangeDate()).isEqualTo("2026-12-07");
        assertThat(issued.handover().date()).isEqualTo("2026-12-07");
        assertThat(issued.handover().time()).isEqualTo("23:59:59");
        assertThat(issued.handover().status()).isEqualTo(Card.HandoverStatus.HANDED_OVER);
        assertThat(issued.stage()).isEqualTo(Card.Stage.MADE);
        assertThat(issued.production().method()).isEqualTo(Card.ProductionMethod.HANDWRITTEN);
        assertThat(issued.production().at()).isEqualTo(NOW);
        assertThat(issued.preissue().issue().actor()).isEqualTo("alice");
        var issuanceAudit = events.values().stream().filter(event -> "ISSUE_PREISSUED".equals(event.action())).findFirst().orElseThrow();
        assertThat(issuanceAudit.changes()).filteredOn(change -> "handover.actor".equals(change.field()))
            .singleElement().satisfies(change -> assertThat(change.before()).isEqualTo("alice"));
        assertThat(issuanceAudit.changes()).filteredOn(change -> "handover.at".equals(change.field()))
            .singleElement().satisfies(change -> assertThat(change.before()).isEqualTo(NOW.toString()));
        assertThat(stored.get(issued.cardId()).isReceivedMatchPending()).isFalse();
        assertThat(stored.get(issued.cardId()).getPaperMailEvent()).isNull();
        assertThat(stock.inventory(design).block().occupied()).isEqualTo(1);
        assertThat(service.list(alice, SCOPE, 1, 20).block().items()).isEmpty();
        when(clock.instant()).thenReturn(NOW.plusSeconds(2));
        assertThat(service.issue(alice, SCOPE, blank.cardId(), input).block()).isEqualTo(issued);
        assertStatus(409, () -> service.issue(alice, SCOPE, blank.cardId(),
            issue(blank, "BG2XYZ", null, null, null)).block());
        assertThat(stock.inventory(design).block().occupied()).isEqualTo(1);
    }

    @Test
    void multipleDateMatchesRequireManualChoiceAndNoMatchUsesDailyExchange() {
        activity("a", SCOPE, "2026-12-07", "活动甲");
        activity("b", SCOPE, "2026-12-07", "活动乙");
        var preview = service.activityMatch(alice, SCOPE, null).block();
        assertThat(preview.activity()).isNull();
        assertThat(preview.candidates()).hasSize(2);
        var blanks = service.create(alice, SCOPE, create(2)).block().items();
        var first = blanks.getFirst();
        assertStatus(409, () -> service.issue(alice, SCOPE, first.cardId(), issue(first, "BG1ABC", null, null, null)).block());
        assertThat(stored.get(first.cardId()).isPreissuedBlank()).isTrue();
        var chosen = service.issue(alice, SCOPE, first.cardId(), issue(first, "BG1ABC", "b", "2026-12-09", "10:11")).block();
        assertThat(chosen.eyeball().activity().id()).isEqualTo("b");
        assertThat(chosen.handover().date()).isEqualTo("2026-12-09");
        assertThat(chosen.handover().time()).isEqualTo("10:11");
        var second = blanks.getLast();
        when(clock.instant()).thenReturn(NOW.plusSeconds(1));
        var daily = service.issue(alice, SCOPE, second.cardId(), issue(second, "BG1ABC", null, null, null)).block();
        assertThat(daily.eyeball().activity()).isEqualTo(EyeballActivity.defaultSnapshot(SCOPE));
        assertThat(daily.eyeball().activity().name()).isEqualTo("日常换卡");
        assertThat(daily.handover().date()).isEqualTo("2026-12-08");
        assertThat(daily.handover().time()).isEqualTo("00:00:00");
    }

    @Test
    void issueAuditFailureKeepsTheCommittedTimeAndRecipientAndCanResumeTheOriginalRequest() {
        var blank = service.create(alice, SCOPE, create(1)).block().items().getFirst();
        var command = issue(blank, "BG1ABC", null, null, null);
        failingAuditAction = "ISSUE_PREISSUED";
        assertStatus(503, () -> service.issue(alice, SCOPE, blank.cardId(), command).block());
        var saved = stored.get(blank.cardId());
        assertThat(saved.isPreissuedBlank()).isFalse();
        assertThat(saved.getHandover().status()).isEqualTo(Card.HandoverStatus.HANDED_OVER);
        assertThat(saved.getHandover().time()).isEqualTo("23:59:59");
        when(clock.instant()).thenReturn(NOW.plusSeconds(10));
        failingAuditAction = null;
        var recovered = service.issue(alice, SCOPE, blank.cardId(), command).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.handover()).isEqualTo(saved.getHandover());
        assertThat(recovered.eyeball().fields()).isEqualTo(saved.getEyeball().fields());
        assertThat(stored.get(blank.cardId()).isReceivedMatchPending()).isFalse();
    }

    @Test
    void invalidDatesWrongInstanceAndStaleVersionCannotBindAnyFacts() {
        var blank = service.create(alice, SCOPE, create(1)).block().items().getFirst();
        assertStatus(400, () -> service.issue(alice, SCOPE, blank.cardId(), issue(blank, "BG1ABC", null, "2026-02-30", null)).block());
        assertStatus(400, () -> service.issue(alice, SCOPE, blank.cardId(), issue(blank, "BG1ABC", null, null, "24:01")).block());
        assertStatus(404, () -> service.issue(alice, "instance-b", blank.cardId(), issue(blank, "BG1ABC", null, null, null)).block());
        activity("other", "instance-b", "2026-12-07", "跨实例活动");
        assertStatus(404, () -> service.issue(alice, SCOPE, blank.cardId(), issue(blank, "BG1ABC", "other", null, null)).block());
        var stale = new PreissuedCardModels.Issue(UUID.randomUUID().toString(), 0L, "BG1ABC", null, null, null, null, null, null, null, Card.ProductionMethod.HANDWRITTEN);
        assertStatus(409, () -> service.issue(alice, SCOPE, blank.cardId(), stale).block());
        assertThat(stored.get(blank.cardId()).isPreissuedBlank()).isTrue();
        assertThat(stored.get(blank.cardId()).getEyeball().activity()).isNull();
    }

    @Test
    void permissionsAreRecheckedAndBlockingNewCardsDoesNotBlockExistingContinuation() {
        assertStatus(403, () -> service.create(forbidden, SCOPE, create(1)).block());
        var blank = service.create(alice, SCOPE, create(1)).block().items().getFirst();
        assertStatus(403, () -> service.get(forbidden, SCOPE, blank.cardId()).block());
        assertStatus(403, () -> service.issue(forbidden, SCOPE, blank.cardId(), issue(blank, "BG1ABC", null, null, null)).block());
        when(callsigns.requireOperation(alice, SCOPE, PermissionNode.P03))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "封锁新建卡片")));
        assertStatus(409, () -> service.create(alice, SCOPE, create(1)).block());
        assertThat(service.issue(alice, SCOPE, blank.cardId(), issue(blank, "BG1ABC", null, null, null)).block().stage()).isEqualTo(Card.Stage.MADE);
    }

    @Test
    void ordinaryEditsProductionAndHandoverCannotBypassDedicatedBindingAndLegacyCardsAreNotAdopted() {
        var blank = service.create(alice, SCOPE, create(1)).block().items().getFirst();
        assertStatus(409, () -> cardService.complete(alice, SCOPE, blank.cardId(),
            new CardModels.CompleteCard(blank.version(), Card.ProductionMethod.HANDWRITTEN)).block());
        assertStatus(409, () -> cardService.recordHandover(alice, SCOPE, blank.cardId(),
            new CardModels.ChangeHandover(blank.version(), Card.HandoverStatus.UNKNOWN, null, null)).block());
        assertStatus(409, () -> cardService.editEyeball(alice, SCOPE, blank.cardId(),
            new CardModels.EditEyeball(blank.version(), new EyeballFields("BI1KBU", "BG1ABC", "2026-12-07", "12:00", null, null), "场合")).block());
        stored.get(blank.cardId()).setPreissue(null);
        assertStatus(404, () -> service.issue(alice, SCOPE, blank.cardId(), issue(blank, "BG1ABC", null, null, null)).block());
        assertThat(service.list(alice, SCOPE, 1, 20).block().items()).isEmpty();
    }

    private PreissuedCardModels.Create create(long quantity) {
        return new PreissuedCardModels.Create(UUID.randomUUID().toString(), DESIGN, 1L, quantity);
    }

    private PreissuedCardModels.Issue issue(CardModels.CardView card, String call, String activity, String date, String time) {
        return new PreissuedCardModels.Issue(UUID.randomUUID().toString(), card.version(), call, activity, date, time,
            null, null, null, null, Card.ProductionMethod.HANDWRITTEN);
    }

    private void activity(String id, String scope, String date, String name) {
        var value = new EyeballActivity();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new EyeballActivity.Spec(scope, name, new EyeballActivity.Defaults(date, null, null, null, null)));
        activities.put(id, value);
    }

    private Card save(Card card, long version) {
        card.getMetadata().setVersion(version);
        stored.put(card.getMetadata().getName(), copy(card, Card.class));
        return card;
    }

    private long count(ListOptions query) {
        for (Card.Type type : new Card.Type[] {null, Card.Type.EYEBALL_ONLINE, Card.Type.EYEBALL_OFFLINE}) {
            var expected = ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE))
                .andQuery(equal("spec.cardDesignId", DESIGN)).andQuery(equal("spec.released", "false"));
            if (type != null) { expected.andQuery(equal("type", type.name())); }
            if (query.equals(expected.build())) {
                return stored.values().stream().filter(card -> SCOPE.equals(card.getSpec().callsignId())
                    && DESIGN.equals(card.getSpec().cardDesignId()) && !card.getSpec().released()
                    && (type == null || card.type() == type)).count();
            }
        }
        throw new AssertionError("unexpected count query: " + query);
    }

    private static <T> T copy(T value, Class<T> type) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), type);
    }

    private static void assertStatus(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
