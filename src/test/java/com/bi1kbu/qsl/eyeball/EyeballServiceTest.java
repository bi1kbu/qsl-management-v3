package com.bi1kbu.qsl.eyeball;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.eyeball.EyeballExchange.Giving;
import com.bi1kbu.qsl.eyeball.EyeballExchange.Kind;
import com.bi1kbu.qsl.eyeball.EyeballExchange.Offline;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import tools.jackson.databind.json.JsonMapper;

class EyeballServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final CardOperations operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final AuditWriter audit = mock(AuditWriter.class);
    private final EyeballActivityService activities = new EyeballActivityService(client, callsigns, operations, audit);
    private final EyeballService service = new EyeballService(client, callsigns, operations, audit, activities);
    private final EyeballSources sources = new EyeballSources(client);
    private final Actor actor = new Actor("alice", false, true, true);
    private final Map<String, EyeballExchange> records = new LinkedHashMap<>();
    private final Map<String, EyeballActivity> activityRecords = new LinkedHashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();

    @BeforeEach
    void storage() {
        operations.indexesReady();
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata("a"));
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "default-a", true, false,
            "alice", Instant.EPOCH, "alice", Instant.EPOCH, Instant.EPOCH, 0));
        when(callsigns.requireAccessible(actor, "a")).thenReturn(Mono.just(instance));
        when(callsigns.requireOperation(actor, "a", PermissionNode.P03)).thenReturn(Mono.just(instance));
        when(callsigns.requireAuditRecovery(actor, "a", PermissionNode.P03)).thenReturn(Mono.just(instance));
        when(client.fetch(eq(EyeballExchange.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(records.get(call.getArgument(1)))));
        when(client.create(any(EyeballExchange.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), true)));
        when(client.update(any(EyeballExchange.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), false)));
        when(client.fetch(eq(EyeballActivity.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copyActivity(activityRecords.get(call.getArgument(1)))));
        when(client.create(any(EyeballActivity.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persistActivity(call.getArgument(0), true)));
        when(client.update(any(EyeballActivity.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persistActivity(call.getArgument(0), false)));
        when(client.listAll(eq(EyeballActivity.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.fromIterable(activityRecords.values())
                .filter(value -> value.getSpec().callsignId().equals("a")).map(EyeballServiceTest::copyActivity));
        auditWorks();
    }

    @Test
    void defaultAndOnlineActivitiesAreScopedAndOnlyOnlineQthIsPreset() {
        var views = activities.list(actor, "a").block();
        assertThat(views).extracting(EyeballActivityService.View::name).containsExactly("日常换卡", "线上换卡");
        assertThat(views).allMatch(EyeballActivityService.View::builtIn);
        assertThat(views.getFirst().defaults()).isEqualTo(new EyeballActivity.Defaults(null, null, null, null, null));
        var online = EyeballActivity.onlineSnapshot("a");
        assertThat(views.getLast().id()).isEqualTo(online.id());
        assertThat(online.id()).isNotEqualTo(EyeballActivity.onlineSnapshot("b").id());
        assertThat(views.getLast().defaults()).isEqualTo(new EyeballActivity.Defaults(null, null, "线上", "online", null));
        var input = input();
        assertStatus(404, () -> service.create(actor, "a", new EyeballModels.Create(input.requestId(),
            input.source(), input.fields(), Kind.ONLINE, null, EyeballActivity.onlineSnapshot("b").id())).block());
        assertStatus(409, () -> activities.edit(actor, "a", views.getFirst().id(),
            new EyeballActivityService.Edit(0L, "改名", null)).block());
        assertThat(records).isEmpty();
    }

    @Test
    void activityChangesNeverRewriteActualFactsOrTheSavedActivityName() {
        var command = new EyeballActivityService.Create(UUID.randomUUID().toString(), " 周末换卡 ",
            new EyeballActivity.Defaults("2028-02-29", "23:59:59", "预设", "Preset", "活动留言"));
        var activity = activities.create(actor, "a", command).block();
        assertThat(activity.name()).isEqualTo("周末换卡");
        assertThat(activity.defaults()).isEqualTo(command.defaults());
        var actual = new EyeballFields("BI1KBU/P", "JA1ABC", "2028-03-01", "00:00",
            null, "现场版本", "实填地点", null);
        var registration = new EyeballModels.Create(UUID.randomUUID().toString(), null, actual,
            Kind.ONLINE, null, activity.id());
        var created = service.create(actor, "a", registration).block();
        assertThat(created.activity()).isEqualTo(new EyeballActivity.Snapshot(activity.id(), "周末换卡"));
        assertThat(created.fields()).isEqualTo(actual);

        var renamed = activities.edit(actor, "a", activity.id(),
            new EyeballActivityService.Edit(activity.version(), "新的场次名称", null)).block();
        assertThat(renamed.defaults()).isEqualTo(EyeballActivity.EMPTY_DEFAULTS);
        assertThat(activities.create(actor, "a", command).block()).isEqualTo(renamed);
        assertThat(service.create(actor, "a", registration).block()).isEqualTo(created);
        var edited = service.edit(actor, "a", created.id(),
            new EyeballModels.Edit(created.version(), "补录", actual)).block();
        assertThat(edited.activity()).isEqualTo(created.activity());
        assertThat(edited.fields()).isEqualTo(actual);
    }

    @Test
    void activityWritesCheckP03AndRejectInvalidPresetsAndForeignActivities() {
        var valid = new EyeballActivityService.Create(UUID.randomUUID().toString(), "活动", null);
        for (var defaults : List.of(
                new EyeballActivity.Defaults("2026-02-29", null, null, null, null),
                new EyeballActivity.Defaults(null, "24:00", null, null, null),
                new EyeballActivity.Defaults(null, null, null, "x".repeat(501), null))) {
            assertStatus(400, () -> activities.create(actor, "a",
                new EyeballActivityService.Create(valid.requestId(), valid.name(), defaults)).block());
        }

        var foreign = new EyeballActivity();
        foreign.setMetadata(RequestIdentity.metadata("other-activity"));
        foreign.setSpec(new EyeballActivity.Spec("b", "其他实例活动", EyeballActivity.EMPTY_DEFAULTS));
        activityRecords.put("other-activity", foreign);
        assertStatus(404, () -> activities.edit(actor, "a", "other-activity",
            new EyeballActivityService.Edit(1L, "改名", null)).block());
        var registration = input();
        assertStatus(404, () -> service.create(actor, "a", new EyeballModels.Create(registration.requestId(),
            null, registration.fields(), Kind.ONLINE, null, "other-activity")).block());
        when(callsigns.requireOperation(actor, "a", PermissionNode.P03)).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertStatus(403, () -> activities.create(actor, "a", valid).block());
        assertThat(activities.list(actor, "a").block()).hasSize(2);
        assertThat(records).isEmpty();
    }

    @Test
    void replayReturnsCurrentEditedFactsAndKeepsOriginalDigest() {
        var input = input();
        var created = service.create(actor, "a", input).block();
        String digest = records.get(created.id()).getCreationDigest();
        var edited = service.edit(actor, "a", created.id(), edit(created.version(), "更正来源")).block();
        assertThat(service.create(actor, "a", input).block()).isEqualTo(edited);
        assertThat(records.get(created.id()).getCreationDigest()).isEqualTo(digest);
        assertStatus(409, () -> service.create(actor, "a", new EyeballModels.Create(input.requestId(), "其他来源",
            input.fields())).block());
        assertThat(records).hasSize(1);
        assertThat(events.values()).extracting(AuditEvent::action).containsExactly("CREATE", "UPDATE", "READ_CONTENT");
        assertThat(lastEvent(created.id(), "UPDATE").changes())
            .containsExactly(new AuditEvent.Change("source", "原始来源", "更正来源"));
    }

    @Test
    void publishedOnlineCreationDigestAndOmittedKindKeepTheirOriginalIdentity() {
        var input = input();
        String id = RequestIdentity.name("eyeball-exchange", "a:alice", input.requestId());
        var published = new EyeballExchange();
        published.setMetadata(RequestIdentity.metadata(id));
        published.getMetadata().setVersion(7L);
        published.setSpec(new EyeballExchange.Spec("a", input.source(), input.fields(), "alice", Instant.EPOCH,
            "alice", Instant.EPOCH));
        String digest = RequestIdentity.digest("原始来源", "BI1KBU/P", "JA1ABC", "2026-10-26", "12:34", "中文地点", "中文留言");
        published.setCreationDigest(digest);
        records.put(id, published);

        var replay = service.create(actor, "a", input).block();
        assertThat(replay.kind()).isEqualTo(Kind.ONLINE);
        assertThat(replay.offline()).isNull();
        assertThat(replay.version()).isEqualTo(7L);
        assertThat(service.create(actor, "a", new EyeballModels.Create(input.requestId(), input.source(),
            input.fields(), Kind.ONLINE, null)).block()).isEqualTo(replay);
        var edited = service.edit(actor, "a", id, edit(7L, "更正说明")).block();
        assertThat(service.create(actor, "a", input).block()).isEqualTo(edited);
        assertThat(records.get(id).getCreationDigest()).isEqualTo(digest);
        var summary = service.status(actor, "a", id).block();
        assertThat(summary.kind()).isEqualTo(Kind.ONLINE);
        assertThat(summary.occasion()).isNull();
        assertThat(summary.ownGiving()).isNull();
        assertThat(summary.partnerGiving()).isNull();
    }

    @Test
    void offlineHistoryStartsUnknownAndNeverInventsNotGivenOrConcreteCards() {
        var command = offline(new Offline(" 现场交换 ", null, null, " 历史独立说明 "));
        var created = service.create(actor, "a", command).block();
        assertThat(created.kind()).isEqualTo(Kind.OFFLINE);
        assertThat(created.source()).isNull();
        assertThat(created.offline()).isEqualTo(new Offline("现场交换", Giving.UNKNOWN, Giving.UNKNOWN, "历史独立说明"));
        assertThat(created.fields()).isEqualTo(input().fields());
        assertThat(records).hasSize(1);
        var summary = service.status(actor, "a", created.id()).block();
        assertThat(summary.occasion()).isEqualTo("现场交换");
        assertThat(summary.ownGiving()).isEqualTo(Giving.UNKNOWN).isNotEqualTo(Giving.NOT_GIVEN);
        assertThat(summary.partnerGiving()).isEqualTo(Giving.UNKNOWN).isNotEqualTo(Giving.NOT_GIVEN);
        assertThat(JSON.writeValueAsString(summary)).doesNotContain("note", "历史独立说明", "source", "location", "message");
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.resource()).isEqualTo("EyeballExchange");
            assertThat(event.changes()).contains(new AuditEvent.Change("kind", null, "OFFLINE"),
                new AuditEvent.Change("offline.occasion", null, "现场交换"),
                new AuditEvent.Change("offline.ownGiving", null, "UNKNOWN"),
                new AuditEvent.Change("offline.partnerGiving", null, "UNKNOWN"));
        });
        assertThat(service.create(actor, "a", new EyeballModels.Create(command.requestId(), null, command.fields(),
            Kind.OFFLINE, new Offline("现场交换", Giving.UNKNOWN, Giving.UNKNOWN, "历史独立说明"))).block()).isEqualTo(created);
        assertStatus(409, () -> service.create(actor, "a", new EyeballModels.Create(command.requestId(), null, command.fields(),
            Kind.OFFLINE, new Offline("现场交换", Giving.NOT_GIVEN, Giving.UNKNOWN, "历史独立说明"))).block());
    }

    @Test
    void offlineValidationRequiresOccasionAndFullUtcFactsAndKeepsNotesSeparateFromOnlineSource() {
        assertStatus(400, () -> service.create(actor, "a", offline(null)).block());
        for (String occasion : java.util.Arrays.asList(null, " ", "场".repeat(501))) {
            assertStatus(400, () -> service.create(actor, "a", offline(new Offline(occasion, null, null, null))).block());
        }
        assertStatus(400, () -> service.create(actor, "a", offline(new Offline("场合", null, null, "注".repeat(2001)))).block());
        assertStatus(400, () -> service.create(actor, "a", new EyeballModels.Create(UUID.randomUUID().toString(),
            "来源说明", input().fields(), Kind.OFFLINE, new Offline("场合", null, null, null))).block());
        var original = input().fields();
        for (EyeballFields fields : List.of(
            new EyeballFields(null, original.call(), original.exchangeDate(), original.exchangeTime(), null, null),
            new EyeballFields(original.stationCallsign(), null, original.exchangeDate(), original.exchangeTime(), null, null),
            new EyeballFields(original.stationCallsign(), original.call(), null, original.exchangeTime(), null, null),
            new EyeballFields(original.stationCallsign(), original.call(), original.exchangeDate(), null, null, null))) {
            assertStatus(400, () -> service.create(actor, "a", new EyeballModels.Create(UUID.randomUUID().toString(), null,
                fields, Kind.OFFLINE, new Offline("场合", null, null, null))).block());
        }
        assertThat(records).isEmpty();
        var boundary = service.create(actor, "a", offline(new Offline("场".repeat(500), Giving.GIVEN,
            Giving.NOT_GIVEN, "注".repeat(2000)))).block();
        assertThat(boundary.offline().occasion()).hasSize(500);
        assertThat(boundary.offline().note()).hasSize(2000);
        assertThat(boundary.offline().partnerGiving()).isEqualTo(Giving.NOT_GIVEN);
    }

    @Test
    void creationAndEditCannotConvertBetweenOnlineAndOffline() {
        var input = input();
        var offline = new Offline("场合", null, null, null);
        assertStatus(400, () -> service.create(actor, "a", new EyeballModels.Create(input.requestId(), null,
            input.fields(), null, offline)).block());
        assertStatus(400, () -> service.create(actor, "a", new EyeballModels.Create(input.requestId(), null,
            input.fields(), Kind.ONLINE, offline)).block());
        var online = service.create(actor, "a", input).block();
        assertStatus(400, () -> service.edit(actor, "a", online.id(), new EyeballModels.Edit(online.version(), null,
            online.fields(), offline)).block());
        assertStatus(409, () -> service.create(actor, "a", new EyeballModels.Create(input.requestId(), null,
            input.fields(), Kind.OFFLINE, offline)).block());
        var created = service.create(actor, "a", offline(offline)).block();
        assertStatus(400, () -> service.edit(actor, "a", created.id(), new EyeballModels.Edit(created.version(), null,
            created.fields())).block());
        assertStatus(400, () -> service.edit(actor, "a", created.id(), new EyeballModels.Edit(created.version(), "线上来源",
            created.fields(), created.offline())).block());
        assertThat(records.get(online.id()).kind()).isEqualTo(Kind.ONLINE);
        assertThat(records.get(created.id()).kind()).isEqualTo(Kind.OFFLINE);
    }

    @Test
    void offlineCorrectionsAuditEachFactWithoutChangingOldSourceValuesOrCreationReplay() {
        var command = offline(new Offline("旧场合", Giving.UNKNOWN, Giving.NOT_GIVEN, "旧备注"));
        var created = service.create(actor, "a", command).block();
        var selected = sources.requireForCard("a", created.id(), created.version()).block();
        var editedOffline = new Offline("新场合", Giving.GIVEN, Giving.UNKNOWN, "新备注");
        var changed = service.edit(actor, "a", created.id(), new EyeballModels.Edit(created.version(), null,
            created.fields(), editedOffline)).block();
        assertThat(changed.offline()).isEqualTo(editedOffline);
        assertThat(changed.fields()).isEqualTo(created.fields());
        assertThat(selected.getOffline()).isEqualTo(created.offline());
        assertThat(selected.getSpec().fields()).isEqualTo(created.fields());
        assertThat(lastEvent(created.id(), "UPDATE").changes()).containsExactly(
            new AuditEvent.Change("offline.occasion", "旧场合", "新场合"),
            new AuditEvent.Change("offline.ownGiving", "UNKNOWN", "GIVEN"),
            new AuditEvent.Change("offline.partnerGiving", "NOT_GIVEN", "UNKNOWN"),
            new AuditEvent.Change("offline.note", "旧备注", "新备注"));
        assertThat(service.create(actor, "a", command).block()).isEqualTo(changed);
        assertStatus(409, () -> service.create(actor, "a", new EyeballModels.Create(command.requestId(), null,
            command.fields(), Kind.OFFLINE, new Offline("不同场合", Giving.UNKNOWN, Giving.NOT_GIVEN, "旧备注"))).block());
        var noteOnly = service.edit(actor, "a", created.id(), new EyeballModels.Edit(changed.version(), null,
            changed.fields(), new Offline("新场合", Giving.GIVEN, Giving.UNKNOWN, "仅更新独立登记备注"))).block();
        assertThat(noteOnly.fields()).isEqualTo(changed.fields());
        assertThat(noteOnly.offline().occasion()).isEqualTo(changed.offline().occasion());
        assertThat(noteOnly.offline().ownGiving()).isEqualTo(changed.offline().ownGiving());
    }

    @Test
    void summarySourceBoundaryReadsPendingOfflineFactsWithoutAuthorizingNewCards() {
        auditFails();
        assertStatus(503, () -> service.create(actor, "a", offline(new Offline("场合", null, null, null))).block());
        var stored = records.values().iterator().next();
        String id = stored.getMetadata().getName();
        assertThat(sources.requireExisting("a", id).block().getOffline()).isEqualTo(stored.getOffline());
        assertStatus(404, () -> sources.requireExisting("b", id).block());
        assertStatus(409, () -> sources.requireForCard("a", id, stored.getMetadata().getVersion()).block());
    }

    @Test
    void offlineKindFilterIsPartOfTheInstanceScopedPageQueryAndSummaryKeepsNotesPrivate() {
        service.create(actor, "a", input()).block();
        var created = service.create(actor, "a", offline(new Offline("场合", null, Giving.GIVEN, "私有登记备注"))).block();
        when(client.listBy(eq(EyeballExchange.class), any(ListOptions.class), any(PageRequest.class)))
            .thenAnswer(call -> {
                assertThat((ListOptions) call.getArgument(1)).isEqualTo(ListOptions.builder()
                    .andQuery(equal("spec.callsignId", "a")).andQuery(equal("kind", "OFFLINE")).build());
                return Mono.just(new ListResult<>(1, 1, 1, List.of(records.get(created.id()))));
            });
        var page = service.list(actor, "a", 1, 1, Kind.OFFLINE).block();
        assertThat(page.items()).singleElement().satisfies(summary -> {
            assertThat(summary.kind()).isEqualTo(Kind.OFFLINE);
            assertThat(summary.occasion()).isEqualTo("场合");
            assertThat(summary.partnerGiving()).isEqualTo(Giving.GIVEN);
        });
        assertThat(JSON.writeValueAsString(page)).doesNotContain("note", "私有登记备注", "source", "location", "message");
    }

    @Test
    void httpBoundaryRejectsUnknownRegistrationKindAndGivingInsteadOfGuessingFacts() {
        var access = mock(AccessControl.class);
        when(access.currentActor()).thenReturn(Mono.just(actor));
        var http = WebTestClient.bindToRouterFunction(new EyeballEndpoint(access, service).endpoint()).build();
        String body = JSON.writeValueAsString(offline(new Offline("场合", Giving.UNKNOWN, Giving.GIVEN, null)));
        for (String invalid : List.of(body.replace("\"OFFLINE\"", "\"UNSUPPORTED\""),
            body.replace("\"UNKNOWN\"", "\"UNSUPPORTED\""), body.replace("\"GIVEN\"", "\"UNSUPPORTED\""))) {
            http.post().uri("/instances/a/eyeball-exchanges").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(invalid).exchange().expectStatus().isBadRequest();
        }
        for (String token : List.of("0", "\"0\"", "1", "\"1\"", "true")) {
            for (String invalid : List.of(body.replace("\"OFFLINE\"", token), body.replace("\"UNKNOWN\"", token),
                body.replace("\"GIVEN\"", token))) {
                http.post().uri("/instances/a/eyeball-exchanges").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(invalid).exchange().expectStatus().isBadRequest();
            }
        }
        assertThat(records).isEmpty();
    }

    @Test
    void createFailurePreservesFactsAndAuditIdentityUntilExplicitRecovery() {
        auditFails();
        var input = input();
        assertStatus(503, () -> service.create(actor, "a", input).block());
        var stored = records.values().iterator().next();
        String id = stored.getMetadata().getName();
        var pending = stored.getPendingAudit();
        assertThat(service.status(actor, "a", id).block().auditPending()).isTrue();
        assertStatus(409, () -> service.edit(actor, "a", id, edit(stored.getMetadata().getVersion(), "改变")).block());
        assertStatus(409, () -> sources.requireForCard("a", id, stored.getMetadata().getVersion()).block());
        assertThat(records.get(id).getSpec()).isEqualTo(stored.getSpec());
        auditWorks();
        var recovered = service.retryAudit(actor, "a", id).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.values()).containsExactly(pending);
        assertThat(records.get(id).getSpec()).isEqualTo(stored.getSpec());
        assertThat(service.create(actor, "a", input).block().id()).isEqualTo(id);
    }

    @Test
    void originalCreationReplayDoesNotFinishLaterPendingEdit() {
        var input = input();
        var created = service.create(actor, "a", input).block();
        auditFails();
        assertStatus(503, () -> service.edit(actor, "a", created.id(), edit(created.version(), "更正来源")).block());
        var pending = records.get(created.id()).getPendingAudit();
        auditWorks();
        var replayed = service.create(actor, "a", input).block();
        assertThat(replayed.source()).isEqualTo("更正来源");
        assertThat(replayed.auditPending()).isTrue();
        assertThat(records.get(created.id()).getPendingAudit()).isEqualTo(pending);
        assertThat(events).doesNotContainKey(pending.id());
    }

    @Test
    void importantReadFailsClosedWhileStatusStillWorksAndDoesNotWrite() {
        var created = service.create(actor, "a", input()).block();
        auditFails();
        assertStatus(503, () -> service.get(actor, "a", created.id()).block());
        var summary = service.status(actor, "a", created.id()).block();
        assertThat(summary.version()).isEqualTo(created.version());
        assertThat(summary.auditPending()).isFalse();
        assertThat(JSON.writeValueAsString(summary)).doesNotContain("source", "location", "message", "fields");
        assertThat(records.get(created.id()).getMetadata().getVersion()).isEqualTo(created.version());
    }

    @Test
    void paginatedListExposesOnlySummariesAndDoesNotAuditContentOrSwallowQueryFailure() {
        var created = service.create(actor, "a", input()).block();
        when(client.listBy(eq(EyeballExchange.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(2, 5, 12, List.of(records.get(created.id())))));
        auditFails();
        var page = service.list(actor, "a", 2, 5).block();
        assertThat(page.total()).isEqualTo(12);
        assertThat(page.page()).isEqualTo(2);
        assertThat(page.size()).isEqualTo(5);
        assertThat(page.items()).singleElement().satisfies(summary -> assertThat(summary.id()).isEqualTo(created.id()));
        assertThat(JSON.writeValueAsString(page)).doesNotContain("source", "location", "message", "fields");
        when(client.listBy(eq(EyeballExchange.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.error(new IllegalStateException("query failed")));
        assertThatThrownBy(() -> service.list(actor, "a", 1, 20).block()).hasMessageContaining("query failed");
        assertStatus(400, () -> service.list(actor, "a", 0, 20).block());
        assertStatus(400, () -> service.list(actor, "a", 1, 101).block());
    }

    @Test
    void httpBoundaryRejectsMalformedBodyAndFractionalOrStringVersionBeforeWriting() {
        var access = mock(AccessControl.class);
        when(access.currentActor()).thenReturn(Mono.just(actor));
        var http = WebTestClient.bindToRouterFunction(new EyeballEndpoint(access, service).endpoint()).build();
        String path = "/instances/a/eyeball-exchanges";
        for (String body : List.of("", "null", "{}", "{\"fields\":{}}", "{\"fields\":\"invalid\"}")) {
            http.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store");
        }
        assertThat(records).isEmpty();
        var created = service.create(actor, "a", input()).block();
        for (String version : List.of("1.5", "\"2\"", "true")) {
            http.put().uri(path + "/" + created.id()).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"version\":" + version + "}").exchange().expectStatus().isBadRequest();
        }
        for (String query : List.of("?page=0", "?size=101", "?page=1.5", "?kind=UNKNOWN", "?kind=")) {
            http.get().uri(path + query).exchange().expectStatus().isBadRequest();
        }
        assertThat(records.get(created.id()).getMetadata().getVersion()).isEqualTo(created.version());
    }

    @Test
    void sourceRequiresExactVersionAndInstanceAndReturnsIndependentFacts() {
        var created = service.create(actor, "a", input()).block();
        assertStatus(400, () -> sources.requireForCard("a", created.id(), null).block());
        assertStatus(409, () -> sources.requireForCard("a", created.id(), 0L).block());
        assertStatus(404, () -> sources.requireForCard("b", created.id(), created.version()).block());
        var source = sources.requireForCard("a", created.id(), created.version()).block();
        var snapshot = source.getSpec().fields();
        var editedFields = new EyeballFields("BI1KBU/P", "JA1ABC", "2026-10-27", "12:34", "新地点", "新留言");
        service.edit(actor, "a", created.id(), new EyeballModels.Edit(created.version(), null, editedFields)).block();
        assertThat(snapshot).isEqualTo(created.fields());
        assertThat(snapshot).isNotEqualTo(records.get(created.id()).getSpec().fields());
        assertThat(source.getSpec().source()).isEqualTo("原始来源");
    }

    @Test
    void wrongInstanceIsNotReadableEditableOrRecoverable() {
        var created = service.create(actor, "a", input()).block();
        var foreign = records.get(created.id());
        var s = foreign.getSpec();
        foreign.setSpec(new EyeballExchange.Spec("b", s.source(), s.fields(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        assertStatus(404, () -> service.get(actor, "a", created.id()).block());
        assertStatus(404, () -> service.status(actor, "a", created.id()).block());
        assertStatus(404, () -> service.edit(actor, "a", created.id(), edit(created.version(), "改")).block());
        assertStatus(404, () -> service.retryAudit(actor, "a", created.id()).block());
    }

    @Test
    void operationRecoveryAndReadUseTheirRespectiveCurrentPermissions() {
        var created = service.create(actor, "a", input()).block();
        var denied = new ResponseStatusException(HttpStatus.FORBIDDEN, "无当前实例权限");
        when(callsigns.requireOperation(actor, "a", PermissionNode.P03)).thenReturn(Mono.error(denied));
        assertStatus(403, () -> service.create(actor, "a", input()).block());
        assertStatus(403, () -> service.edit(actor, "a", created.id(), edit(created.version(), "改变")).block());
        assertThat(service.get(actor, "a", created.id()).block().id()).isEqualTo(created.id());
        when(callsigns.requireAuditRecovery(actor, "a", PermissionNode.P03)).thenReturn(Mono.error(denied));
        assertStatus(403, () -> service.retryAudit(actor, "a", created.id()).block());
        when(callsigns.requireAccessible(actor, "a")).thenReturn(Mono.error(denied));
        assertStatus(403, () -> service.get(actor, "a", created.id()).block());
        assertStatus(403, () -> service.status(actor, "a", created.id()).block());
        assertStatus(403, () -> service.list(actor, "a", 1, 20).block());
    }

    @Test
    void editsStayStrictAndStaleOrMissingVersionCannotChangeFacts() {
        var created = service.create(actor, "a", input()).block();
        assertStatus(400, () -> service.edit(actor, "a", created.id(), edit(null, "改")).block());
        assertStatus(409, () -> service.edit(actor, "a", created.id(), edit(0L, "改")).block());
        assertStatus(400, () -> service.edit(actor, "a", created.id(), new EyeballModels.Edit(created.version(), null,
            new EyeballFields("A", "B", null, "12:34", null, null))).block());
        assertStatus(400, () -> service.edit(actor, "a", created.id(), new EyeballModels.Edit(created.version(), null,
            new EyeballFields("A", "B", "2026-10-26", null, null, null))).block());
        assertStatus(400, () -> service.create(actor, "a", new EyeballModels.Create(UUID.randomUUID().toString(),
            "源".repeat(2001), input().fields())).block());
        assertThat(records.get(created.id()).getSpec().source()).isEqualTo("原始来源");
    }

    @Test
    void uncertainWritePausesGateButKeepsDirectRecoverySummaryAvailable() {
        when(client.update(any(EyeballExchange.class))).thenReturn(Mono.error(new IllegalStateException("unknown write")));
        assertStatus(503, () -> service.create(actor, "a", input()).block());
        var stored = records.values().iterator().next();
        assertThat(service.status(actor, "a", stored.getMetadata().getName()).block().auditPending()).isTrue();
        assertStatus(503, () -> service.list(actor, "a", 1, 20).block());
        assertStatus(503, () -> service.retryAudit(actor, "a", stored.getMetadata().getName()).block());
    }

    private AuditEvent lastEvent(String objectId, String action) {
        return events.values().stream().filter(event -> event.objectId().equals(objectId)
            && event.action().equals(action)).toList().getLast();
    }

    private EyeballExchange persist(EyeballExchange source, boolean create) {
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

    private EyeballActivity persistActivity(EyeballActivity source, boolean create) {
        var value = copyActivity(source);
        String id = value.getMetadata().getName();
        var before = activityRecords.get(id);
        if (create) {
            assertThat(before).isNull();
            value.getMetadata().setVersion(1L);
        } else {
            if (before == null || !before.getMetadata().getVersion().equals(value.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale");
            }
            value.getMetadata().setVersion(before.getMetadata().getVersion() + 1);
        }
        activityRecords.put(id, copyActivity(value));
        return value;
    }

    private static EyeballActivity copyActivity(EyeballActivity value) {
        return value == null ? null : JSON.readValue(JSON.writeValueAsString(value), EyeballActivity.class);
    }

    private void auditWorks() {
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            var event = (AuditEvent) call.getArgument(0);
            events.putIfAbsent(event.id(), event);
        }));
    }

    private void auditFails() {
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit offline")));
    }

    private static EyeballModels.Create input() {
        return new EyeballModels.Create(UUID.randomUUID().toString(), "原始来源",
            new EyeballFields("BI1KBU/P", "JA1ABC", "2026-10-26", "12:34", "中文地点", "中文留言"));
    }

    private static EyeballModels.Edit edit(Long version, String source) {
        return new EyeballModels.Edit(version, source, input().fields());
    }

    private static EyeballModels.Create offline(Offline offline) {
        return new EyeballModels.Create(UUID.randomUUID().toString(), null, input().fields(), Kind.OFFLINE, offline);
    }

    private static EyeballExchange copy(EyeballExchange value) {
        return value == null ? null : JSON.readValue(JSON.writeValueAsString(value), EyeballExchange.class);
    }

    private static void assertStatus(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
