package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifExport;
import com.bi1kbu.qsl.adif.AdifWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.callsign.ContestPreset;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.reference.ReferenceContribution;
import com.bi1kbu.qsl.reference.ReferenceModels;
import com.bi1kbu.qsl.reference.ReferenceService;
import com.bi1kbu.qsl.reference.SharedProfile;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class QsoServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final QsoOperations operations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final ReferenceService shared = mock(ReferenceService.class);
    private final QsoReferences references = new QsoReferences(shared);
    private final CallsignOperations activityOperations = new CallsignOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final ActivityService activities = new ActivityService(client, callsigns, activityOperations, audit);
    private final QsoService service = new QsoService(client, callsigns, audit, operations, references, activities);
    private final Actor alice = new Actor("alice", false, true, true);
    private final Actor admin = new Actor("admin", true, false, true);
    private final Map<String, Qso> records = new HashMap<>();
    private final Map<String, Activity> activityRecords = new HashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private final Map<String, ReferenceContribution> completed = new LinkedHashMap<>();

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
        when(callsigns.permissions(any(Actor.class), any(CallsignInstance.class))).thenReturn(Mono.just(
            new ApiModels.InstancePermissions(true, true, true, true, true, true,
                true, true, true, true, true, true, true)));
        operations.indexesReady();
        activityOperations.indexesReady();
        when(client.fetch(eq(Activity.class), anyString())).thenAnswer(call ->
            Mono.justOrEmpty(activityRecords.get(call.getArgument(1))));
        successfulAudit();
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(invocation ->
            Mono.fromSupplier(() -> copy(records.get(invocation.getArgument(1)))));
        when(client.create(any(Qso.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persist(invocation.getArgument(0), true)));
        successfulUpdates();
        when(shared.prepare(anyString(), nullable(String.class), anyString(), any(Instant.class), anyList(), anyMap(), anyList()))
            .thenAnswer(call -> {
                List<ReferenceModels.EquipmentInput> inputs = call.getArgument(4);
                Map<SharedProfile.Field, String> values = call.getArgument(5);
                return Mono.just(new ReferenceContribution(call.getArgument(0), call.getArgument(1),
                    call.getArgument(2), call.getArgument(3), inputs.stream().filter(item -> item.value() != null)
                    .map(item -> new ReferenceContribution.Equipment(item.category(), item.value(), null,
                        item.counterpart(), false)).toList(), values));
            });
        successfulReferences();
        for (String id : new String[] {"instance-a", "instance-b"}) {
            var instance = mock(CallsignInstance.class);
            var spec = mock(CallsignInstance.Spec.class);
            when(instance.getSpec()).thenReturn(spec);
            when(spec.callsign()).thenReturn(id.equals("instance-a") ? "BI1KBU" : "BI1BBB");
            when(spec.defaultActivityId()).thenReturn("default-" + id);
            when(callsigns.requireAccessible(alice, id)).thenReturn(Mono.just(instance));
            when(callsigns.requireAccessible(admin, id)).thenReturn(Mono.just(instance));
            var activity = new Activity();
            activity.setMetadata(RequestIdentity.metadata("default-" + id));
            activity.setSpec(new Activity.Spec(id, "默认活动", true, "alice", Instant.EPOCH, "alice", Instant.EPOCH));
            activityRecords.put("default-" + id, activity);
        }
    }

    @Test
    void contestUsesPresetLocationsAndExportsMappedAndRetainedFields() {
        var activity = activity("contest-a", "instance-a", "竞赛");
        activity.getMetadata().setVersion(1L);
        var preset = ContestPreset.validated(new ContestPreset(1, List.of(
            contestText("RST_RCVD", true), contestText("SRX_STRING", false),
            new ContestPreset.Field("交换组", "EXCHANGE_GROUP", ContestPreset.Type.CHOICE, true,
                null, null, null, null, List.of("A", "B")))));
        activity.setDetails(new Activity.Details(null, null, null, null, Activity.Template.empty(), false,
            Activity.Candidates.empty(), null, Activity.Mode.CONTEST, null, preset));
        var request = contestRequest(UUID.randomUUID().toString(),
            Map.of("RST_RCVD", "59", "SRX_STRING", "101DX", "EXCHANGE_GROUP", "B"));
        var created = service.create(alice, "instance-a", request).block();
        assertThat(created.myCity()).isNull();
        assertThat(created.qth()).isNull();
        assertThat(created.details().rstRcvd()).isEqualTo("59");
        var saved = records.get(created.qsoId());
        assertThat(saved.getRetainedValues()).extracting(value -> value.name()).containsExactly("SRX_STRING", "EXCHANGE_GROUP");
        for (var format : AdifWriter.Format.values()) {
            var exported = AdifExport.project(format, List.of(new AdifExport.Input(created.qsoId(), created.version(),
                saved.getSpec().fields(), saved.getRetainedValues())), List.of());
            assertThat(exported.document().records().getFirst().fields()).extracting(AdifDocument.Field::name)
                .contains("RST_RCVD", "SRX_STRING", "EXCHANGE_GROUP");
            assertThat(exported.document().definitions()).extracting(AdifDocument.Definition::name)
                .containsExactly("EXCHANGE_GROUP");
        }
        assertStatus(400, () -> service.create(alice, "instance-a", contestRequest(UUID.randomUUID().toString(), Map.of())).block());
        assertStatus(409, () -> service.create(alice, "instance-a", contestRequest(request.requestId(),
            Map.of("RST_RCVD", "57", "EXCHANGE_GROUP", "A"))).block());
        activity.getMetadata().setVersion(2L);
        assertThat(service.create(alice, "instance-a", request).block().qsoId()).isEqualTo(created.qsoId());
        assertStatus(409, () -> service.create(alice, "instance-a",
            contestRequest(UUID.randomUUID().toString(), request.contestValues())).block());
    }

    @Test
    void contestSubmodeWorksWithOrWithoutAPresetFieldAndMustMatchItsMode() {
        var activity = activity("contest-a", "instance-a", "竞赛");
        activity.getMetadata().setVersion(1L);
        activity.setDetails(new Activity.Details(null, null, null, null, Activity.Template.empty(), false,
            Activity.Candidates.empty(), null, Activity.Mode.CONTEST, null, new ContestPreset(1, List.of())));
        var body = new LinkedHashMap<String, Object>(Map.of(
            "requestId", UUID.randomUUID().toString(), "activityId", "contest-a", "activityVersion", 1,
            "qsoDate", "2026-11-27", "timeOn", "09:30", "call", "BG4ABC", "mode", "SSB",
            "freq", "14.250", "contestValues", Map.of(), "details", Map.of("submode", "usb")));
        var created = service.create(alice, "instance-a", createRequest(body)).block();
        assertThat(created.details().submode()).isEqualTo("USB");
        assertThat(AdifExport.sourceFields(records.get(created.qsoId()).getSpec().fields()))
            .containsEntry("MODE", "SSB").containsEntry("SUBMODE", "USB");

        body.put("requestId", UUID.randomUUID().toString());
        body.put("details", Map.of("submode", "FT4"));
        assertStatus(400, () -> service.create(alice, "instance-a", createRequest(body)).block());

        var preset = ContestPreset.validated(new ContestPreset(1, List.of(contestText("SUBMODE", true))));
        activity.setDetails(new Activity.Details(null, null, null, null, Activity.Template.empty(), false,
            Activity.Candidates.empty(), null, Activity.Mode.CONTEST, null, preset));
        body.remove("details");
        body.put("contestValues", Map.of("SUBMODE", "FT4"));
        assertStatus(400, () -> service.create(alice, "instance-a", createRequest(body)).block());
        body.put("contestValues", Map.of("SUBMODE", "LSB"));
        assertThat(service.create(alice, "instance-a", createRequest(body)).block().details().submode())
            .isEqualTo("LSB");
    }

    @Test
    void callsignSuggestionsPrioritizeMatchesAndDeduplicateWithinInstance() {
        Qso exact = records.get(service.create(alice, "instance-a", request(UUID.randomUUID().toString(), "BG4ABC")).block().qsoId());
        Qso prefix = records.get(service.create(alice, "instance-a", request(UUID.randomUUID().toString(), "BG4ABC/P")).block().qsoId());
        Qso partial = records.get(service.create(alice, "instance-a", request(UUID.randomUUID().toString(), "ABG4ABC")).block().qsoId());
        when(client.listAll(eq(Qso.class), any(run.halo.app.extension.ListOptions.class), eq(QsoQuery.sort())))
            .thenReturn(Flux.just(exact), Flux.just(prefix, prefix), Flux.just(partial));
        assertThat(service.callsignSuggestions(alice, "instance-a", " bg4abc ").block())
            .containsExactly("BG4ABC", "ABG4ABC");
        assertThat(service.callsignSuggestions(alice, "instance-a", "").block()).isEmpty();
        assertStatus(403, () -> service.callsignSuggestions(alice, "foreign", "BG4ABC").block());
    }

    private static ContestPreset.Field contestText(String key, boolean required) {
        return new ContestPreset.Field(key, key, ContestPreset.Type.TEXT, required, null, null, null, null, List.of());
    }

    private static ApiModels.CreateQso contestRequest(String requestId, Map<String, String> fields) {
        var body = Map.of("requestId", requestId, "activityId", "contest-a", "activityVersion", 1,
            "qsoDate", "2026-11-27", "timeOn", "09:30", "stationCallsign", "BI1KBU", "call", "BG4ABC",
            "mode", "SSB", "freq", "14.250", "contestValues", fields);
        return JsonUtils.jsonToObject(JsonUtils.objectToJson(body), ApiModels.CreateQso.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newEntryRequiresFrequencyAndDerivesOwnCallsignAndBandWithoutLocations(boolean contest) {
        var activity = activity("event-a", "instance-a", "通联");
        activity.getMetadata().setVersion(3L);
        var mode = contest ? Activity.Mode.CONTEST : Activity.Mode.REGULAR;
        var empty = new ContestPreset(1, List.of());
        activity.setDetails(new Activity.Details(null, null, null, "/P", Activity.Template.empty(), false,
            Activity.Candidates.empty(), null, mode, null, contest ? empty : null, contest ? null : empty));
        String payloadKey = contest ? "contestValues" : "regularValues";
        var request = Map.<String, Object>of("requestId", UUID.randomUUID().toString(),
            "activityId", "event-a", "activityVersion", 3, "qsoDate", "2026-11-27", "timeOn", "09:30",
            "call", "BG4ABC", "mode", "SSB", "freq", "14.250", payloadKey, Map.of());
        var created = service.create(alice, "instance-a", createRequest(request)).block();
        assertThat(created.stationCallsign()).isEqualTo("BI1KBU/P");
        assertThat(created.band()).isEqualTo("20m");
        assertThat(created.myCity()).isNull();
        assertThat(created.qth()).isNull();
        assertThat(service.create(alice, "instance-a", createRequest(request)).block()).isEqualTo(created);

        var missingFrequency = new LinkedHashMap<>(request);
        missingFrequency.put("requestId", UUID.randomUUID().toString());
        missingFrequency.remove("freq");
        missingFrequency.put("band", "20m");
        assertThatThrownBy(() -> service.create(alice, "instance-a", createRequest(missingFrequency)).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(error.getReason()).contains("频率");
            });
    }

    @Test
    void regularPresetValidatesRequiredFieldsAndPreservesFullFormFactsAndUserFields() {
        var activity = activity("regular-a", "instance-a", "常规");
        activity.getMetadata().setVersion(3L);
        var preset = ContestPreset.validated(new ContestPreset(1, List.of(
            contestText("RST_RCVD", true), contestText("EXCHANGE_GROUP", true))));
        activity.setDetails(new Activity.Details(null, null, null, null, Activity.Template.empty(), false,
            Activity.Candidates.empty(), null, Activity.Mode.REGULAR, null, null, preset));
        var body = new LinkedHashMap<String, Object>(Map.of(
            "requestId", UUID.randomUUID().toString(), "activityId", "regular-a", "activityVersion", 3,
            "qsoDate", "2026-11-27", "timeOn", "09:30", "call", "BG4ABC", "mode", "SSB", "freq", "14.25",
            "regularValues", Map.of("RST_RCVD", "59", "EXCHANGE_GROUP", "B")));
        body.put("details", Map.of("rstRcvd", "59", "myAntennaLength", "3.25"));
        body.put("myFeedline", "RG-58");
        var saved = service.create(alice, "instance-a", createRequest(body)).block();
        assertThat(saved.details().rstRcvd()).isEqualTo("59");
        assertThat(saved.details().myAntennaLength()).isEqualTo("3.25");
        assertThat(saved.myFeedline()).isEqualTo("RG-58");
        var persisted = records.get(saved.qsoId());
        assertThat(persisted.getRetainedValues()).singleElement()
            .satisfies(extra -> assertThat(extra.field().value()).isEqualTo("B"));
        for (var format : AdifWriter.Format.values()) {
            var exported = AdifExport.project(format, List.of(new AdifExport.Input(saved.qsoId(), saved.version(),
                persisted.getSpec().fields(), persisted.getRetainedValues())), List.of());
            assertThat(exported.document().definitions()).extracting(AdifDocument.Definition::name)
                .containsExactly("EXCHANGE_GROUP");
        }
        body.put("requestId", UUID.randomUUID().toString());
        body.put("regularValues", Map.of("RST_RCVD", "58", "EXCHANGE_GROUP", "B"));
        assertStatus(400, () -> service.create(alice, "instance-a", createRequest(body)).block());
        body.remove("activityVersion");
        body.remove("regularValues");
        assertStatus(400, () -> service.create(alice, "instance-a", createRequest(body)).block());
    }

    @Test
    void regularPowerLevelsSurvivePresetAndFullFormsWithoutBecomingAdifWatts() {
        var activity = activity("regular-a", "instance-a", "常规");
        activity.getMetadata().setVersion(3L);
        activity.setDetails(new Activity.Details(null, null, null, null, Activity.Template.empty(), false,
            Activity.Candidates.empty(), null, Activity.Mode.REGULAR, null, null, ContestPreset.standardFields()));
        var body = new LinkedHashMap<String, Object>(Map.of(
            "requestId", UUID.randomUUID().toString(), "activityId", "regular-a", "activityVersion", 3,
            "qsoDate", "2026-11-27", "timeOn", "09:30", "call", "BG4ABC", "mode", "FM", "freq", "438.45",
            "regularValues", Map.of("TX_PWR", "h", "RX_PWR", "M")));
        var saved = service.create(alice, "instance-a", createRequest(body)).block();
        assertThat(saved.txPwr()).isEqualTo("H");
        assertThat(saved.rxPwr()).isEqualTo("M");
        assertThat(AdifExport.sourceFields(records.get(saved.qsoId()).getSpec().fields()))
            .doesNotContainKeys("TX_PWR", "RX_PWR");

        body.put("requestId", UUID.randomUUID().toString());
        body.put("timeOn", "09:31");
        body.put("regularValues", Map.of());
        body.put("txPwr", "2.5");
        body.put("rxPwr", "L");
        var full = service.create(alice, "instance-a", createRequest(body)).block();
        assertThat(full.txPwr()).isEqualTo("2.5");
        assertThat(full.rxPwr()).isEqualTo("L");
        body.put("requestId", UUID.randomUUID().toString());
        body.put("regularValues", Map.of("TX_PWR", "H"));
        assertStatus(400, () -> service.create(alice, "instance-a", createRequest(body)).block());
    }

    @Test
    void regularFullFormPreservesNativeTextLimitsUnlessPresetSpecifiesOne() {
        var activity = activity("regular-a", "instance-a", "常规");
        activity.getMetadata().setVersion(3L);
        activity.setDetails(new Activity.Details(null, null, null, null, Activity.Template.empty(), false,
            Activity.Candidates.empty(), null, Activity.Mode.REGULAR, null, null, ContestPreset.standardFields()));
        String comment = "R".repeat(750);
        var body = new LinkedHashMap<String, Object>(Map.of(
            "requestId", UUID.randomUUID().toString(), "activityId", "regular-a", "activityVersion", 3,
            "qsoDate", "2026-11-27", "timeOn", "09:30", "call", "BG4ABC", "mode", "SSB", "freq", "14.25",
            "regularValues", Map.of()));
        body.put("details", Map.of("comment", comment));
        assertThat(service.create(alice, "instance-a", createRequest(body)).block().details().comment())
            .isEqualTo(comment);

        body.put("requestId", UUID.randomUUID().toString());
        body.put("regularValues", Map.of("COMMENT", comment));
        body.remove("details");
        assertStatus(400, () -> service.create(alice, "instance-a", createRequest(body)).block());

        var limited = ContestPreset.validatedRegularPreset(new ContestPreset(1, List.of(
            new ContestPreset.Field("通联备注", "COMMENT", ContestPreset.Type.TEXT, false, null,
                500, null, null, List.of()))));
        activity.getMetadata().setVersion(4L);
        activity.setDetails(new Activity.Details(null, null, null, null, Activity.Template.empty(), false,
            Activity.Candidates.empty(), null, Activity.Mode.REGULAR, null, null, limited));
        body.put("activityVersion", 4);
        body.put("regularValues", Map.of());
        body.put("details", Map.of("comment", comment));
        assertStatus(400, () -> service.create(alice, "instance-a", createRequest(body)).block());
    }

    private static ApiModels.CreateQso createRequest(Map<String, Object> body) {
        return JsonUtils.jsonToObject(JsonUtils.objectToJson(body), ApiModels.CreateQso.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void activityChangePreservesFactsAndOriginalCreateRetryForEveryPublishedDigest(int digestKind) {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var created = service.create(alice, "instance-a", input).block();
        var before = records.get(created.qsoId());
        if (digestKind == 0) {
            before.setCreationDigest(null);
            // The old no-digest record also predates automatic subject association.
            var s = before.getSpec();
            before.setSpec(new Qso.Spec(s.callsignId(), s.activityId(), QsoInput.validate(input),
                s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        } else if (digestKind == 1) {
            before.setCreationDigest(QsoChanges.creationDigest(QsoInput.validate(input)));
        }
        var fields = before.getSpec().fields();
        var target = activity("field-a", "instance-a", "野外活动");
        target.setDetails(new Activity.Details(null, null, null, "/P",
            new Activity.Template("不能套用", "其他天线", "其他馈线", "100", "其他城市", "PM01"), false));
        var moved = service.changeActivity(admin, "instance-a", created.qsoId(),
            new QsoCommands.ChangeActivity(created.version(), "field-a")).block();
        var saved = records.get(created.qsoId());
        assertThat(saved.getSpec().fields()).isEqualTo(fields);
        assertThat(moved.activityId()).isEqualTo("field-a");
        assertThat(moved.activityName()).isEqualTo("野外活动");
        assertThat(moved.callsignId()).isEqualTo(created.callsignId());
        assertThat(moved.createdAt()).isEqualTo(created.createdAt());
        assertThat(moved.createdBy()).isEqualTo(created.createdBy());
        assertThat(moved.contactProfileId()).isEqualTo(created.contactProfileId());
        assertThat(moved.updatedBy()).isEqualTo("admin");
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(moved);
        assertStatus(409, () -> service.create(alice, "instance-a", inActivity(input, "field-a")).block());
        assertThat(events.values()).extracting(AuditEvent::action).containsExactly("CREATE", "CHANGE_ACTIVITY");
        assertThat(events.get(created.qsoId() + ":activity:" + records.get(created.qsoId()).getBusinessRevision()).changes())
            .containsExactly(new AuditEvent.Change("activityId", "default-instance-a", "field-a"),
                new AuditEvent.Change("activityName", "默认活动", "野外活动"));
        assertThat(completed).hasSize(1);
    }

    @Test
    void activityChangeValidatesTargetStateAndVersionWithoutChangingOriginal() {
        var created = service.create(alice, "instance-a", request(UUID.randomUUID().toString(), "BG4ABC")).block();
        activity("other-instance", "instance-b", "不能跨实例");
        var deleted = activity("deleted-activity", "instance-a", "已删活动");
        deleted.setDetails(new Activity.Details(null, null, null, null, Activity.Template.empty(), true));
        var pending = activity("pending-activity", "instance-a", "待补活动");
        pending.setPendingAudit(new AuditEvent("pending", Instant.now(), "alice", "instance-a", "Activity",
            "pending-activity", "MANUAL_UPDATE", List.of()));
        for (String target : new String[] {"other-instance", "missing"}) {
            assertStatus(404, () -> service.changeActivity(alice, "instance-a", created.qsoId(),
                new QsoCommands.ChangeActivity(created.version(), target)).block());
        }
        for (String target : new String[] {"deleted-activity", "pending-activity"}) {
            assertStatus(409, () -> service.changeActivity(alice, "instance-a", created.qsoId(),
                new QsoCommands.ChangeActivity(created.version(), target)).block());
        }
        assertStatus(400, () -> service.changeActivity(alice, "instance-a", created.qsoId(),
            new QsoCommands.ChangeActivity(created.version(), " ")).block());
        assertStatus(409, () -> service.changeActivity(alice, "instance-a", created.qsoId(),
            new QsoCommands.ChangeActivity(created.version() - 1, "default-instance-a")).block());
        assertThat(service.changeActivity(alice, "instance-a", created.qsoId(),
            new QsoCommands.ChangeActivity(created.version(), "default-instance-a")).block()).isEqualTo(created);
        assertThat(service.get(alice, "instance-a", created.qsoId()).block()).isEqualTo(created);
        assertThat(events).hasSize(1);
    }

    @Test
    void onlyP03ManagerCanRemoveCardSuppressionAndNormalQsoChangesPreserveIt() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var created = service.create(alice, "instance-a", input).block();
        records.get(created.qsoId()).setCardSuppressed(true);
        var edited = service.edit(alice, "instance-a", created.qsoId(), edit(created.version(), input)).block();
        assertThat(edited.cardSuppressed()).isTrue();
        when(callsigns.requireManagement(alice, "instance-a", PermissionNode.P03))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要P03管理")));
        assertStatus(403, () -> service.allowCard(alice, "instance-a", created.qsoId(),
            new QsoCommands.AllowCard(edited.version())).block());
        assertThat(records.get(created.qsoId()).getCardSuppressed()).isTrue();
        var oldRevision = records.get(created.qsoId()).getBusinessRevision();
        var restored = service.allowCard(admin, "instance-a", created.qsoId(),
            new QsoCommands.AllowCard(edited.version())).block();
        assertThat(restored.cardSuppressed()).isFalse();
        assertThat(restored.cardSuppressionPending()).isFalse();
        assertThat(records.get(created.qsoId()).getBusinessRevision()).isNotEqualTo(oldRevision);
        assertThat(restored.call()).isEqualTo(edited.call());
        assertThat(restored.updatedBy()).isEqualTo("admin");
        assertThat(events.values()).filteredOn(event -> event.action().equals("ALLOW_CARD"))
            .singleElement().satisfies(event -> assertThat(event.changes())
                .containsExactly(new AuditEvent.Change("cardSuppressed", "true", "false")));
        assertThat(service.allowCard(admin, "instance-a", created.qsoId(),
            new QsoCommands.AllowCard(restored.version())).block()).isEqualTo(restored);
    }

    @Test
    void removingSuppressionChecksScopeVersionAndPendingWork() {
        var created = service.create(alice, "instance-a", request(UUID.randomUUID().toString(), "BG4ABC")).block();
        var qso = records.get(created.qsoId());
        qso.setCardSuppressed(true);
        assertStatus(400, () -> service.allowCard(admin, "instance-a", created.qsoId(), null).block());
        assertStatus(409, () -> service.allowCard(admin, "instance-a", created.qsoId(), new QsoCommands.AllowCard(-1L + created.version())).block());
        var other = new CallsignInstance();
        when(callsigns.requireManagement(admin, "other", PermissionNode.P03)).thenReturn(Mono.just(other));
        assertStatus(404, () -> service.allowCard(admin, "other", created.qsoId(), new QsoCommands.AllowCard(created.version())).block());
        qso.setDeleted(true);
        assertStatus(409, () -> service.allowCard(admin, "instance-a", created.qsoId(), new QsoCommands.AllowCard(created.version())).block());
        assertThat(qso.getCardSuppressed()).isTrue();
    }

    @Test
    void managerCanFinishOnlyTheSavedSuppressionAuditWithoutRepeatingBusinessChange() {
        var created = service.create(alice, "instance-a", request(UUID.randomUUID().toString(), "BG4ABC")).block();
        records.get(created.qsoId()).setCardSuppressed(true);
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        assertStatus(503, () -> service.allowCard(admin, "instance-a", created.qsoId(),
            new QsoCommands.AllowCard(created.version())).block());
        var pending = copy(records.get(created.qsoId()));
        assertThat(ApiModels.QsoView.from(pending).cardSuppressionPending()).isTrue();
        assertThat(pending.getCardSuppressed()).isFalse();
        successfulAudit();
        var completed = service.allowCard(admin, "instance-a", created.qsoId(),
            new QsoCommands.AllowCard(pending.getMetadata().getVersion())).block();
        assertThat(completed.cardSuppressionPending()).isFalse();
        assertThat(records.get(created.qsoId()).getBusinessRevision()).isEqualTo(pending.getBusinessRevision());
        assertThat(completed.updatedAt()).isEqualTo(pending.getSpec().updatedAt());
        assertThat(events.values()).contains(pending.getPendingAudit());
    }

    @Test
    void softDeleteRetainsContentAndReferencesButDeniesFurtherEditAndActivityChanges() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var created = service.create(alice, "instance-a", input).block();
        var before = copy(records.get(created.qsoId()));
        var deleted = service.softDelete(admin, "instance-a", created.qsoId(),
            new QsoCommands.Delete(created.version())).block();
        var saved = records.get(created.qsoId());
        assertThat(deleted.deleted()).isTrue();
        assertThat(saved.getSpec().fields()).isEqualTo(before.getSpec().fields());
        assertThat(saved.getCreationDigest()).isEqualTo(before.getCreationDigest());
        assertThat(deleted.activityId()).isEqualTo(created.activityId());
        assertThat(deleted.activityName()).isEqualTo(created.activityName());
        assertThat(deleted.contactProfileId()).isEqualTo(created.contactProfileId());
        assertThat(deleted.createdAt()).isEqualTo(created.createdAt());
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(deleted);
        assertStatus(409, () -> service.edit(admin, "instance-a", created.qsoId(), edit(deleted.version(), input)).block());
        assertStatus(409, () -> service.changeActivity(admin, "instance-a", created.qsoId(),
            new QsoCommands.ChangeActivity(deleted.version(), created.activityId())).block());
        assertStatus(409, () -> service.softDelete(admin, "instance-a", created.qsoId(),
            new QsoCommands.Delete(deleted.version())).block());
        assertThat(events.values()).extracting(AuditEvent::action).containsExactly("CREATE", "SOFT_DELETE");
        assertThat(events.get(created.qsoId() + ":delete:" + records.get(created.qsoId()).getBusinessRevision()).changes())
            .containsExactly(new AuditEvent.Change("deleted", "false", "true"));
        assertThat(completed).hasSize(1);
    }

    @Test
    void hiddenQsoReadAndCreateReplayRequireCurrentManagementPermission() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var created = service.create(alice, "instance-a", input).block();
        var deleted = service.softDelete(admin, "instance-a", created.qsoId(),
            new QsoCommands.Delete(created.version())).block();
        when(callsigns.permissions(eq(alice), any(CallsignInstance.class))).thenReturn(Mono.just(
            new ApiModels.InstancePermissions(false, false, true, false, false, false,
                false, false, false, false, false, true, false)));
        assertStatus(403, () -> service.get(alice, "instance-a", created.qsoId()).block());
        assertStatus(403, () -> service.create(alice, "instance-a", input).block());
        assertStatus(403, () -> service.retryAudit(alice, "instance-a", created.qsoId()).block());
        assertStatus(403, () -> service.resumeReference(alice, "instance-a", created.qsoId()).block());
        assertStatus(403, () -> service.deleted(alice, "instance-a", QsoQuery.page(1, 20)).block());
        assertThat(service.get(admin, "instance-a", created.qsoId()).block()).isEqualTo(deleted);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void activityAndDeleteAuditFailurePersistOriginalActorAndRecoverWithoutRepeatingAction(boolean deleting) {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var created = service.create(alice, "instance-a", input).block();
        activity("field-a", "instance-a", "野外活动");
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        assertStatus(503, () -> {
            if (deleting) {
                service.softDelete(admin, "instance-a", created.qsoId(), new QsoCommands.Delete(created.version())).block();
            } else {
                service.changeActivity(admin, "instance-a", created.qsoId(),
                    new QsoCommands.ChangeActivity(created.version(), "field-a")).block();
            }
        });
        var pending = service.get(admin, "instance-a", created.qsoId()).block();
        var frozenEvent = records.get(created.qsoId()).getPendingAudit();
        assertThat(pending.deleted()).isEqualTo(deleting);
        assertThat(pending.auditPending()).isTrue();
        assertThat(pending.activityId()).isEqualTo(deleting ? "default-instance-a" : "field-a");
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(pending);
        assertStatus(409, () -> service.softDelete(admin, "instance-a", created.qsoId(),
            new QsoCommands.Delete(pending.version())).block());
        successfulAudit();
        var recovered = service.retryAudit(alice, "instance-a", created.qsoId()).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.updatedBy()).isEqualTo("admin");
        assertThat(recovered.updatedAt()).isEqualTo(pending.updatedAt());
        assertThat(events.values()).contains(frozenEvent).hasSize(2);
        assertThat(service.retryAudit(alice, "instance-a", created.qsoId()).block()).isEqualTo(recovered);
    }

    @Test
    void deleteAndActivityChangesRequireCurrentPermissionsVersionsAndCompletedReferences() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var created = service.create(alice, "instance-a", input).block();
        assertStatus(400, () -> service.softDelete(alice, "instance-a", created.qsoId(), new QsoCommands.Delete(null)).block());
        assertStatus(409, () -> service.softDelete(alice, "instance-a", created.qsoId(), new QsoCommands.Delete(0L)).block());
        assertStatus(404, () -> service.softDelete(alice, "instance-b", created.qsoId(),
            new QsoCommands.Delete(created.version())).block());
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "封锁中不允许写入")))
            .when(callsigns).requireManagement(admin, "instance-a", PermissionNode.P02);
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "封锁中不允许写入")))
            .when(callsigns).requireOperation(admin, "instance-a", PermissionNode.P02);
        assertStatus(403, () -> service.softDelete(admin, "instance-a", created.qsoId(),
            new QsoCommands.Delete(created.version())).block());
        assertStatus(403, () -> service.changeActivity(admin, "instance-a", created.qsoId(),
            new QsoCommands.ChangeActivity(created.version(), "default-instance-a")).block());
        when(shared.complete(any(ReferenceContribution.class))).thenReturn(Mono.error(new IllegalStateException("reference failed")));
        assertStatus(503, () -> service.edit(alice, "instance-a", created.qsoId(),
            edit(created.version(), request(input.requestId(), "BG5XYZ"))).block());
        var pending = service.get(alice, "instance-a", created.qsoId()).block();
        assertStatus(409, () -> service.softDelete(alice, "instance-a", created.qsoId(),
            new QsoCommands.Delete(pending.version())).block());
        assertStatus(409, () -> service.changeActivity(alice, "instance-a", created.qsoId(),
            new QsoCommands.ChangeActivity(pending.version(), "default-instance-a")).block());
        assertThat(service.get(alice, "instance-a", created.qsoId()).block()).isEqualTo(pending);
    }

    @Test
    void businessRevisionChangesForFactsButSurvivesNoOpReplayAndReferenceCompletion() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var created = service.create(alice, "instance-a", input).block();
        String first = records.get(created.qsoId()).getBusinessRevision();
        assertThat(UUID.fromString(first).toString()).isEqualTo(first);
        service.create(alice, "instance-a", input).block();
        service.edit(alice, "instance-a", created.qsoId(), edit(created.version(), input)).block();
        assertThat(records.get(created.qsoId()).getBusinessRevision()).isEqualTo(first);

        records.get(created.qsoId()).getMetadata().setVersion(0L);
        service.edit(alice, "instance-a", created.qsoId(),
            edit(0L, request(input.requestId(), "BG5XYZ"))).block();
        String second = records.get(created.qsoId()).getBusinessRevision();
        assertThat(second).isNotEqualTo(first);
        // Restore can reuse Halo version 0; the next contribution/audit still needs a distinct ID.
        records.get(created.qsoId()).getMetadata().setVersion(0L);
        var reverted = service.edit(alice, "instance-a", created.qsoId(), edit(0L, input)).block();
        String third = records.get(created.qsoId()).getBusinessRevision();
        assertThat(third).isNotEqualTo(first).isNotEqualTo(second);
        assertThat(completed.keySet().stream().filter(id -> id.startsWith(created.qsoId() + ":edit:")))
            .containsExactlyInAnyOrder(created.qsoId() + ":edit:" + second, created.qsoId() + ":edit:" + third);
        assertThat(events.values().stream().filter(event -> event.action().equals("MANUAL_UPDATE"))).hasSize(2);

        activityRecords.put("revision-activity", activity("revision-activity", "instance-a", "修订活动"));
        var moved = service.changeActivity(alice, "instance-a", created.qsoId(),
            new QsoCommands.ChangeActivity(reverted.version(), "revision-activity")).block();
        String fourth = records.get(created.qsoId()).getBusinessRevision();
        assertThat(fourth).isNotEqualTo(third);
        service.softDelete(alice, "instance-a", created.qsoId(), new QsoCommands.Delete(moved.version())).block();
        assertThat(records.get(created.qsoId()).getBusinessRevision()).isNotEqualTo(fourth);
    }

    private Activity activity(String id, String callsignId, String name) {
        var activity = new Activity();
        activity.setMetadata(RequestIdentity.metadata(id));
        activity.setSpec(new Activity.Spec(callsignId, name, false, "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        activityRecords.put(id, activity);
        return activity;
    }

    @Test
    void selectedActivityIsFrozenAndCreateReplayDoesNotDependOnLaterDeletion() {
        var activity = new Activity();
        activity.setMetadata(RequestIdentity.metadata("field-a"));
        activity.setSpec(new Activity.Spec("instance-a", "野外活动原名", false,
            "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        activityRecords.put("field-a", activity);
        var request = inActivity(request(UUID.randomUUID().toString(), "BG4ABC"), "field-a");
        var created = service.create(alice, "instance-a", request).block();
        assertThat(created.activityName()).isEqualTo("野外活动原名");
        assertThat(created.activityId()).isEqualTo("field-a");
        activity.setSpec(new Activity.Spec("instance-a", "活动新名", false,
            "alice", Instant.EPOCH, "alice", Instant.now()));
        activity.setDetails(new Activity.Details(null, null, null, null, Activity.Template.empty(), true));
        var edited = service.edit(alice, "instance-a", created.qsoId(),
            edit(created.version(), request(UUID.randomUUID().toString(), "BG5XYZ"))).block();
        assertThat(edited.activityName()).isEqualTo("野外活动原名");
        assertThat(service.create(alice, "instance-a", request).block()).isEqualTo(edited);
        assertStatus(409, () -> service.create(alice, "instance-a",
            inActivity(request, "default-instance-a")).block());
        assertStatus(409, () -> service.create(alice, "instance-a",
            inActivity(request(UUID.randomUUID().toString(), "BG4ABC"), "field-a")).block());
        assertStatus(404, () -> service.create(alice, "instance-b", request).block());
    }

    @Test
    void legacyFieldDigestRemainsReplayableButCannotChangeActivity() {
        var request = request(UUID.randomUUID().toString(), "BG4ABC");
        var created = service.create(alice, "instance-a", request).block();
        var legacy = records.get(created.qsoId());
        legacy.setCreationDigest(QsoChanges.creationDigest(QsoInput.validate(request)));
        legacy.setActivityName(null);
        var edited = service.edit(alice, "instance-a", created.qsoId(),
            edit(created.version(), request(UUID.randomUUID().toString(), "BG5XYZ"))).block();
        assertThat(service.create(alice, "instance-a", request).block()).isEqualTo(edited);
        assertThat(edited.activityName()).isNull();
        assertStatus(409, () -> service.create(alice, "instance-a", inActivity(request, "different")).block());
    }

    @Test
    void duplicateCreateKeepsOriginalActorPrecisionAndOneAudit() {
        var request = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", request).block();
        var equivalent = request(request.requestId(), "BG4ABC", "14.0740");
        assertThat(service.create(alice, "instance-a", equivalent).block()).isEqualTo(original);
        assertThat(records).hasSize(1);
        assertThat(events).hasSize(1);
        var event = events.values().iterator().next();
        assertThat(event.action()).isEqualTo("CREATE");
        assertThat(event.actor()).isEqualTo(original.createdBy()).isEqualTo("alice");
        assertThat(event.occurredAt()).isEqualTo(original.createdAt());
        assertThat(original.freq()).isEqualTo("14.074");
        assertThat(original.timeOn()).isEqualTo("12:34");
        assertThat(original.activityId()).isEqualTo("default-instance-a");
        assertThat(original.auditPending()).isFalse();
        assertThat(records.get(original.qsoId()).getSpec().fields().qsoDate())
            .isEqualTo(LocalDate.of(2026, 10, 17));
        assertStatus(409, () -> service.create(alice, "instance-a",
            request(request.requestId(), "BG5XYZ")).block());
    }

    @Test
    void frequencyOnlyEntrySavesTheDerivedBandAndCanReplayTheOriginalRequest() {
        var input = new ApiModels.CreateQso(UUID.randomUUID().toString(), "2026-10-17", "12:34",
            "BI1KBU", "BG4ABC", "FM", null, "145.500", "北京", "OM89", "上海", null, "PM01",
            null, null, null, null, null, null, null, null, null, null);

        var created = service.create(alice, "instance-a", input).block();
        assertThat(created.freq()).isEqualTo("145.5");
        assertThat(created.band()).isEqualTo("2m");
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(created);
        assertThat(records).hasSize(1);
        assertThat(events.values()).singleElement()
            .satisfies(event -> assertThat(event.changes()).contains(new AuditEvent.Change("band", null, "2m")));
    }

    @Test
    void legacyBandOnlyCommandCanReplayButCannotCreateASecondRecord() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC", null);
        String id = RequestIdentity.name("qso", "instance-a:alice", input.requestId());
        String activityId = "default-instance-a";
        var facts = QsoInput.validate(input);
        var current = new Qso();
        current.setMetadata(RequestIdentity.metadata(id));
        current.getMetadata().setVersion(1L);
        current.setSpec(new Qso.Spec("instance-a", activityId, facts,
            "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        current.setCreationDigest(QsoChanges.creationDigest(facts, activityId));
        records.put(id, current);
        assertThat(service.create(alice, "instance-a", input).block().qsoId()).isEqualTo(id);
        assertStatus(400, () -> service.create(alice, "instance-a",
            request(UUID.randomUUID().toString(), "BG4ABC", null)).block());
        assertThat(records).hasSize(1);
    }

    @Test
    void originalCreateReplayReturnsEditedCurrentRecordWithoutUndoingIt() {
        var request = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", request).block();
        var edited = service.edit(admin, "instance-a", original.qsoId(),
            edit(original.version(), request(request.requestId(), "BG5XYZ"))).block();
        assertThat(service.create(alice, "instance-a", request).block()).isEqualTo(edited);
        assertThat(events).hasSize(2);
        assertThat(edited.createdBy()).isEqualTo("alice");
        assertThat(edited.updatedBy()).isEqualTo("admin");
        assertThat(edited.createdAt()).isEqualTo(original.createdAt());
        assertStatus(409, () -> service.create(alice, "instance-a",
            request(request.requestId(), "BG5XYZ")).block());
    }

    @Test
    void sameTextAndRequestKeyCannotMergeDifferentInstanceBusiness() {
        var request = request(UUID.randomUUID().toString(), "BG4ABC");
        var one = service.create(alice, "instance-a", request).block();
        var two = service.create(alice, "instance-b", request).block();
        assertThat(one.qsoId()).isNotEqualTo(two.qsoId());
        assertThat(one.callsignId()).isEqualTo("instance-a");
        assertThat(two.callsignId()).isEqualTo("instance-b");
        assertThat(records).hasSize(2);
    }

    @Test
    void authorizationFailureCannotReadWriteOrRetryQso() {
        when(callsigns.requireAccessible(alice, "private-instance")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问")));
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        assertStatus(403, () -> service.create(alice, "private-instance", input).block());
        assertStatus(403, () -> service.get(alice, "private-instance", "qso").block());
        assertStatus(403, () -> service.edit(alice, "private-instance", "qso", edit(1L, input)).block());
        assertStatus(403, () -> service.retryAudit(alice, "private-instance", "qso").block());
        assertStatus(403, () -> service.resumeReference(alice, "private-instance", "qso").block());
        assertStatus(403, () -> service.list(alice, "private-instance", 1, 20).block());
        assertStatus(403, () -> service.pending(alice, "private-instance", 1, 20).block());
        assertStatus(403, () -> service.hasCounterpartSubject(alice, "private-instance", "BG4ABC").block());
        verify(client, never()).fetch(eq(Qso.class), anyString());
        verify(client, never()).listAll(eq(Qso.class), any(run.halo.app.extension.ListOptions.class), any(Sort.class));
        verify(client, never()).create(any(Qso.class));
        verify(client, never()).update(any(Qso.class));
    }

    @Test
    void contactEligibilityUsesOnlyCurrentNonDeletedQsosOfTheAccessibleInstance() {
        var matching = service.create(alice, "instance-a", request(UUID.randomUUID().toString(), "BG4ABC/P")).block();
        service.create(alice, "instance-a", request(UUID.randomUUID().toString(), "BG5XYZ")).block();
        service.create(alice, "instance-b", request(UUID.randomUUID().toString(), "BG4ABC")).block();
        when(client.listAll(eq(Qso.class), any(run.halo.app.extension.ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.fromIterable(records.values()));
        assertThat(service.hasCounterpartSubject(alice, "instance-a", "BG4ABC").block()).isTrue();
        records.get(matching.qsoId()).setDeleted(true);
        assertThat(service.hasCounterpartSubject(alice, "instance-a", "BG4ABC").block()).isFalse();
        assertThat(service.hasCounterpartSubject(alice, "instance-b", "BG4ABC").block()).isTrue();
        when(callsigns.requireAccessible(alice, "instance-a")).thenReturn(
            Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "已撤销访问权限")));
        assertStatus(403, () -> service.hasCounterpartSubject(alice, "instance-a", "BG4ABC").block());
    }

    @Test
    void foreignObjectIsNotEditableEvenWhenBothInstancesAreAccessible() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        assertStatus(404, () -> service.get(alice, "instance-b", original.qsoId()).block());
        assertStatus(404, () -> service.edit(alice, "instance-b", original.qsoId(),
            edit(original.version(), input)).block());
        assertStatus(404, () -> service.retryAudit(alice, "instance-b", original.qsoId()).block());
        assertStatus(404, () -> service.resumeReference(alice, "instance-b", original.qsoId()).block());
        assertThat(service.get(alice, "instance-a", original.qsoId()).block()).isEqualTo(original);
        assertThat(events).hasSize(1);
    }

    @Test
    void manualEditClearsOptionalValuesAndRecordsOnlyActualFieldChanges() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        var replacement = new ApiModels.EditQso(original.version(), "2026-10-18", "00:00:01",
            "BI1KBU/M", "BG4ABC", "FT8", "20m", null, "北京", null, null,
            "新通信地址", null,
            null, null, null, null, null, null, null, null, null);
        var edited = service.edit(admin, "instance-a", original.qsoId(), replacement).block();
        assertThat(edited.callsignId()).isEqualTo(original.callsignId());
        assertThat(edited.activityId()).isEqualTo(original.activityId());
        assertThat(edited.createdAt()).isEqualTo(original.createdAt());
        assertThat(edited.createdBy()).isEqualTo(original.createdBy());
        assertThat(edited.timeOn()).isEqualTo("00:00:01");
        assertThat(edited.freq()).isNull();
        assertThat(edited.qth()).isNull();
        assertThat(edited.address()).isEqualTo("新通信地址");
        assertThat(edited.version()).isGreaterThan(original.version());
        var event = events.get(original.qsoId() + ":edit:" + records.get(original.qsoId()).getBusinessRevision());
        assertThat(event.action()).isEqualTo("MANUAL_UPDATE");
        assertThat(event.actor()).isEqualTo(edited.updatedBy()).isEqualTo("admin");
        assertThat(event.occurredAt()).isEqualTo(edited.updatedAt());
        assertThat(event.changes()).containsExactly(
            new AuditEvent.Change("qsoDate", "2026-10-17", "2026-10-18"),
            new AuditEvent.Change("timeOn", "12:34", "00:00:01"),
            new AuditEvent.Change("stationCallsign", "BI1KBU/P", "BI1KBU/M"),
            new AuditEvent.Change("freq", "14.074", null),
            new AuditEvent.Change("myGridsquare", "OM89", null),
            new AuditEvent.Change("qth", "上海", null),
            new AuditEvent.Change("address", null, "新通信地址"),
            new AuditEvent.Change("gridsquare", "PM01", null));
    }

    @Test
    void noChangeAndOrdinaryReadDoNotChangeVersionBusinessMetadataOrAudit() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        var noChange = edit(original.version(), request(input.requestId(), "BG4ABC", "14.0740"));
        assertThat(service.edit(admin, "instance-a", original.qsoId(), noChange).block()).isEqualTo(original);
        assertThat(service.get(admin, "instance-a", original.qsoId()).block()).isEqualTo(original);
        assertThat(service.retryAudit(admin, "instance-a", original.qsoId()).block()).isEqualTo(original);
        assertThat(events).hasSize(1);
    }

    @Test
    void invalidVersionAndIncompleteManualEditCannotChangeCurrentFacts() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        for (Long version : new Long[] {null, -1L}) {
            assertStatus(400, () -> service.edit(alice, "instance-a", original.qsoId(), edit(version, input)).block());
        }
        assertStatus(409, () -> service.edit(alice, "instance-a", original.qsoId(),
            edit(original.version() - 1, input)).block());
        var incomplete = new ApiModels.EditQso(original.version(), input.qsoDate(), input.timeOn(),
            input.stationCallsign(), input.call(), input.mode(), input.band(), input.freq(),
            null, null, input.qth(), input.address(), input.gridsquare(),
            input.callSubject(), input.myRig(), input.myAntenna(), input.myFeedline(), input.txPwr(),
            input.rig(), input.antenna(), input.feedline(), input.rxPwr());
        assertStatus(400, () -> service.edit(alice, "instance-a", original.qsoId(), incomplete).block());
        assertThat(service.get(alice, "instance-a", original.qsoId()).block()).isEqualTo(original);
        assertThat(events).hasSize(1);
    }

    @Test
    void actualStorageCasConflictReturns409AndDoesNotPauseLaterOperations() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        var changed = edit(original.version(), request(input.requestId(), "BG5XYZ"));
        when(client.update(any(Qso.class))).thenReturn(Mono.error(new OptimisticLockingFailureException("race")));
        assertStatus(409, () -> service.edit(alice, "instance-a", original.qsoId(), changed).block());
        assertThat(service.get(alice, "instance-a", original.qsoId()).block()).isEqualTo(original);
        successfulUpdates();
        assertThat(service.edit(alice, "instance-a", original.qsoId(), changed).block().call()).isEqualTo("BG5XYZ");
        assertThat(events).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uncertainBusinessWriteReportsFailureAndRequiresIndexRecovery(boolean afterCommit) {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        when(client.create(any(Qso.class))).thenAnswer(invocation -> Mono.defer(() -> {
            if (afterCommit) persist(invocation.getArgument(0), true);
            return Mono.error(new IllegalStateException("create outcome unknown"));
        }));
        assertStatus(503, () -> service.create(alice, "instance-a", input).block());
        assertThat(records).hasSize(afterCommit ? 1 : 0);
        assertThat(events).isEmpty();
        assertStatus(503, () -> service.list(alice, "instance-a", 1, 20).block());
        assertStatus(503, () -> service.pending(alice, "instance-a", 1, 20).block());
        if (afterCommit) {
            var id = RequestIdentity.name("qso", "instance-a:alice", input.requestId());
            var current = service.get(alice, "instance-a", id).block();
            assertThat(current.auditPending()).isTrue();
            operations.indexesReady();
            var recovered = service.create(alice, "instance-a", input).block();
            assertThat(recovered.auditPending()).isFalse();
            assertThat(recovered.createdAt()).isEqualTo(current.createdAt());
            assertThat(records).hasSize(1);
            assertThat(events).hasSize(1);
        }
    }

    @Test
    void auditFailureLeavesDiscoverablePendingCreateAndOriginalActorSurvivesRecovery() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        assertStatus(503, () -> service.create(alice, "instance-a", input).block());
        var id = RequestIdentity.name("qso", "instance-a:alice", input.requestId());
        var before = service.get(alice, "instance-a", id).block();
        assertThat(before.auditPending()).isTrue();
        var pending = records.get(id).getPendingAudit();
        assertStatus(409, () -> service.edit(alice, "instance-a", id, edit(before.version(), input)).block());
        successfulAudit();
        var permittedRecovery = callsigns.requireAccessible(admin, "instance-a");
        doReturn(Mono.error(new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN, "业务写入暂停")))
            .when(callsigns).requireOperation(admin, "instance-a", PermissionNode.P02);
        doReturn(permittedRecovery).when(callsigns).requireAuditRecovery(admin, "instance-a", PermissionNode.P02);
        assertStatus(403, () -> service.edit(admin, "instance-a", id, edit(before.version(), input)).block());
        var recovered = service.retryAudit(admin, "instance-a", id).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.createdAt()).isEqualTo(before.createdAt());
        assertThat(recovered.updatedAt()).isEqualTo(before.updatedAt());
        assertThat(recovered.updatedBy()).isEqualTo(before.updatedBy());
        assertThat(events.values()).containsExactly(pending);
        assertThat(service.retryAudit(admin, "instance-a", id).block()).isEqualTo(recovered);
        assertThat(recovered.referencePending()).isTrue();
        assertStatus(403, () -> service.resumeReference(admin, "instance-a", id).block());
        var completedCreate = service.create(alice, "instance-a", input).block();
        assertThat(completedCreate.referencePending()).isFalse();
        assertThat(completedCreate.call()).isEqualTo(recovered.call());
        assertThat(completedCreate.updatedAt()).isEqualTo(recovered.updatedAt());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uncertainEditCanBeInspectedWithoutAssumingWhetherItCommitted(boolean afterCommit) {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        when(client.update(any(Qso.class))).thenAnswer(invocation -> Mono.defer(() -> {
            if (afterCommit) persist(invocation.getArgument(0), false);
            return Mono.error(new IllegalStateException("edit outcome unknown"));
        }));
        assertStatus(503, () -> service.edit(admin, "instance-a", original.qsoId(),
            edit(original.version(), request(input.requestId(), "BG5XYZ"))).block());
        var inspected = service.get(alice, "instance-a", original.qsoId()).block();
        assertThat(inspected.call()).isEqualTo(afterCommit ? "BG5XYZ" : "BG4ABC");
        assertThat(inspected.auditPending()).isEqualTo(afterCommit);
        assertThat(inspected.createdAt()).isEqualTo(original.createdAt());
        assertThat(events).hasSize(1);
        assertStatus(503, () -> service.list(alice, "instance-a", 1, 20).block());
        successfulUpdates();
        operations.indexesReady();
        var recovered = service.retryAudit(alice, "instance-a", original.qsoId()).block();
        assertThat(recovered.call()).isEqualTo(inspected.call());
        assertThat(recovered.updatedAt()).isEqualTo(inspected.updatedAt());
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events).hasSize(afterCommit ? 2 : 1);
    }

    @Test
    void pendingEditCannotBeOverwrittenAndOriginalCreateDoesNotReapplyOrAcknowledgeIt() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        assertStatus(503, () -> service.edit(admin, "instance-a", original.qsoId(),
            edit(original.version(), request(input.requestId(), "BG5XYZ"))).block());
        var before = service.get(alice, "instance-a", original.qsoId()).block();
        assertThat(before.call()).isEqualTo("BG5XYZ");
        assertThat(before.auditPending()).isTrue();
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(before);
        var pending = records.get(original.qsoId()).getPendingAudit();
        assertStatus(409, () -> service.edit(alice, "instance-a", before.qsoId(), edit(before.version(), input)).block());
        successfulAudit();
        var after = service.retryAudit(alice, "instance-a", before.qsoId()).block();
        assertThat(after.updatedBy()).isEqualTo("admin");
        assertThat(after.updatedAt()).isEqualTo(before.updatedAt());
        assertThat(after.call()).isEqualTo(before.call());
        assertThat(events.values()).contains(pending);
        assertThat(service.retryAudit(alice, "instance-a", before.qsoId()).block()).isEqualTo(after);
        assertThat(events).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lostAuditAckIsNotSuccessAndRecoveryDoesNotDuplicateAudit(boolean afterCommit) {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var fail = new AtomicBoolean(true);
        when(client.update(any(Qso.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            Qso qso = invocation.getArgument(0);
            if (qso.getPendingAudit() == null && fail.getAndSet(false)) {
                if (afterCommit) persist(qso, false);
                throw new IllegalStateException("ack outcome unknown");
            }
            return persist(qso, false);
        }));
        assertStatus(503, () -> service.create(alice, "instance-a", input).block());
        var id = RequestIdentity.name("qso", "instance-a:alice", input.requestId());
        var before = service.get(alice, "instance-a", id).block();
        assertThat(before.auditPending()).isEqualTo(!afterCommit);
        assertThat(events).hasSize(1);
        assertStatus(503, () -> service.retryAudit(alice, "instance-a", id).block());
        operations.indexesReady();
        var after = service.retryAudit(admin, "instance-a", id).block();
        assertThat(after.auditPending()).isFalse();
        assertThat(after.createdBy()).isEqualTo(before.createdBy());
        assertThat(after.createdAt()).isEqualTo(before.createdAt());
        assertThat(after.updatedAt()).isEqualTo(before.updatedAt());
        assertThat(events).hasSize(1);
    }

    @Test
    void legacyFirstEditCapturesOriginalCreateDigestWithoutInventingOldAudit() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var id = RequestIdentity.name("qso", "instance-a:alice", input.requestId());
        var legacy = new Qso();
        legacy.setMetadata(RequestIdentity.metadata(id));
        legacy.getMetadata().setVersion(5L);
        Instant created = Instant.parse("2026-10-18T01:00:00Z");
        legacy.setSpec(new Qso.Spec("instance-a", "default-instance-a", QsoInput.validate(input),
            "alice", created, "alice", created));
        records.put(id, copy(legacy));
        var passiveRead = service.get(admin, "instance-a", id).block();
        assertThat(passiveRead.callSubject()).isNull();
        assertThat(passiveRead.contactProfileId()).isNull();
        assertThat(passiveRead.version()).isEqualTo(5L);
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(passiveRead);
        assertThat(records.get(id).getCreationDigest()).isNull();
        var associated = service.edit(admin, "instance-a", id, edit(5L, input)).block();
        assertThat(associated.callSubject()).isEqualTo("BG4ABC");
        assertThat(associated.contactProfileId()).isEqualTo("profile-BG4ABC");
        assertThat(associated.version()).isGreaterThan(5L);
        var changed = service.edit(admin, "instance-a", id,
            edit(associated.version(), request(input.requestId(), "BG5XYZ"))).block();
        assertThat(records.get(id).getCreationDigest()).isNotBlank();
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(changed);
        assertThat(events.values()).extracting(AuditEvent::action).containsExactly("MANUAL_UPDATE", "MANUAL_UPDATE");
        assertThat(changed.createdAt()).isEqualTo(created);
    }

    @Test
    void frozenContributionUsesSavedSubjectAndAllFinalNonEmptyFacts() {
        var input = new ApiModels.CreateQso(UUID.randomUUID().toString(), "2026-10-20", "12:34",
            "BI1KBU/P", "BG4ABC/P", "SSB", "20m", "14.25", "北京", "OM89", "上海", null, "PM01",
            null, "我方自制设备", "我方天线", "我方馈线", "0.0", "对方设备", "对方天线", "对方馈线", "0.00", null);
        var saved = service.create(alice, "instance-a", input).block();
        var command = completed.get(saved.qsoId() + ":create");
        assertThat(saved.call()).isEqualTo("BG4ABC/P");
        assertThat(saved.callSubject()).isEqualTo("BG4ABC");
        assertThat(saved.referencePending()).isFalse();
        assertThat(command.subject()).isEqualTo("BG4ABC");
        assertThat(command.actor()).isEqualTo("alice");
        assertThat(command.occurredAt()).isEqualTo(saved.createdAt());
        assertThat(command.values()).containsExactlyInAnyOrderEntriesOf(Map.of(
            SharedProfile.Field.QTH, "上海", SharedProfile.Field.GRID, "PM01", SharedProfile.Field.POWER, "0"));
        assertThat(command.equipment()).extracting(ReferenceContribution.Equipment::value)
            .containsExactly("我方自制设备", "我方天线", "我方馈线", "对方设备", "对方天线", "对方馈线");
        assertThat(command.equipment()).extracting(ReferenceContribution.Equipment::counterpart)
            .containsExactly(false, false, false, true, true, true);
        assertThat(saved.txPwr()).isEqualTo("0");
        assertThat(saved.rxPwr()).isEqualTo("0");
    }

    @Test
    void sharedFailureIsPersistentAndRecoveryRequiresCurrentP02OperationPermission() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        when(shared.complete(any(ReferenceContribution.class))).thenReturn(Mono.error(new IllegalStateException("shared offline")));
        assertStatus(503, () -> service.create(alice, "instance-a", input).block());
        String id = RequestIdentity.name("qso", "instance-a:alice", input.requestId());
        var pending = service.get(alice, "instance-a", id).block();
        var command = records.get(id).getPendingReference();
        assertThat(pending.auditPending()).isFalse();
        assertThat(pending.referencePending()).isTrue();
        assertThat(pending.contactProfileId()).isNull();
        assertThat(command.actor()).isEqualTo("alice");
        assertThat(command.occurredAt()).isEqualTo(pending.createdAt());
        assertStatus(409, () -> service.edit(alice, "instance-a", id, edit(pending.version(), input)).block());
        assertThat(service.retryAudit(admin, "instance-a", id).block()).isEqualTo(pending);
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "封锁中不允许业务补充")))
            .when(callsigns).requireOperation(admin, "instance-a", PermissionNode.P02);
        assertStatus(403, () -> service.resumeReference(admin, "instance-a", id).block());
        assertThat(service.get(admin, "instance-a", id).block()).isEqualTo(pending);
        successfulReferences();
        var recovered = service.resumeReference(alice, "instance-a", id).block();
        assertThat(recovered.referencePending()).isFalse();
        assertThat(recovered.contactProfileId()).isEqualTo("profile-BG4ABC");
        assertThat(recovered.updatedAt()).isEqualTo(pending.updatedAt());
        assertThat(recovered.updatedBy()).isEqualTo("alice");
        assertThat(completed.values()).containsExactly(command);
        assertThat(service.resumeReference(alice, "instance-a", id).block()).isEqualTo(recovered);
    }

    @Test
    void originalCreateReplayCannotFinishALaterEditsContribution() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        var attempts = new AtomicInteger();
        when(shared.complete(any(ReferenceContribution.class))).thenAnswer(call -> {
            attempts.incrementAndGet();
            return Mono.error(new IllegalStateException("later contribution not complete"));
        });
        assertStatus(503, () -> service.edit(admin, "instance-a", original.qsoId(),
            edit(original.version(), request(input.requestId(), "BG5XYZ"))).block());
        var pending = service.get(alice, "instance-a", original.qsoId()).block();
        var command = records.get(original.qsoId()).getPendingReference();
        assertThat(command.id()).isEqualTo(original.qsoId() + ":edit:" + records.get(original.qsoId()).getBusinessRevision());
        assertThat(command.actor()).isEqualTo("admin");
        assertThat(pending.referencePending()).isTrue();
        assertThat(pending.auditPending()).isFalse();
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(pending);
        assertThat(attempts).hasValue(1);
        successfulReferences();
        var recovered = service.resumeReference(alice, "instance-a", original.qsoId()).block();
        assertThat(recovered.call()).isEqualTo("BG5XYZ");
        assertThat(recovered.callSubject()).isEqualTo("BG5XYZ");
        assertThat(recovered.contactProfileId()).isEqualTo("profile-BG5XYZ");
        assertThat(recovered.updatedBy()).isEqualTo("admin");
        assertThat(recovered.updatedAt()).isEqualTo(pending.updatedAt());
        assertThat(completed.get(command.id())).isEqualTo(command);
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(recovered);
    }

    @Test
    void qsoEditRetainsOnlyItsExistingImportOnlyModeAndAllowsOfficialReplacementOrConfirmedClear() {
        var created = service.create(alice, "instance-a", request(UUID.randomUUID().toString(), "BG4ABC")).block();
        var original = copy(records.get(created.qsoId()));
        assertStatus(400, () -> service.edit(alice, "instance-a", created.qsoId(),
            partialEdit(created.version(), Map.of("mode", "C4FM"), true)).block());
        assertThat(records.get(created.qsoId())).usingRecursiveComparison().isEqualTo(original);

        var cleared = service.edit(alice, "instance-a", created.qsoId(),
            partialEdit(created.version(), Map.of(), true)).block();
        assertStatus(400, () -> service.edit(alice, "instance-a", created.qsoId(),
            partialEdit(cleared.version(), Map.of("mode", "C4FM"), true)).block());
        var old = records.get(created.qsoId());
        var spec = old.getSpec();
        var legacyFields = QsoInput.validateHistorical(JsonUtils.jsonToObject("{\"mode\":\"C4FM\"}", ApiModels.CreateQso.class));
        old.setSpec(new Qso.Spec(spec.callsignId(), spec.activityId(), legacyFields,
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        var retained = service.edit(alice, "instance-a", created.qsoId(),
            partialEdit(cleared.version(), Map.of("mode", "c4fm", "myRig", "只改已知设备"), true)).block();
        assertThat(retained.mode()).isEqualTo("C4FM");
        assertThat(retained.myRig()).isEqualTo("只改已知设备");
        var retainedRecord = copy(records.get(created.qsoId()));
        for (String invalid : List.of("DSTAR", "NOT_A_MODE")) {
            assertStatus(400, () -> service.edit(alice, "instance-a", created.qsoId(),
                partialEdit(retained.version(), Map.of("mode", invalid), true)).block());
            assertThat(records.get(created.qsoId())).usingRecursiveComparison().isEqualTo(retainedRecord);
        }
        var replaced = service.edit(alice, "instance-a", created.qsoId(),
            partialEdit(retained.version(), Map.of("mode", "CW"), true)).block();
        assertThat(replaced.mode()).isEqualTo("CW");
        var finalClear = service.edit(alice, "instance-a", created.qsoId(),
            partialEdit(replaced.version(), Map.of(), true)).block();
        assertThat(finalClear.mode()).isNull();
        assertThat(finalClear.createdAt()).isEqualTo(created.createdAt());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void everyQsoSourceRequiresConfirmationToClearFactsAndRetainsSourceAndCreation(boolean imported) {
        var created = service.create(alice, "instance-a", request(UUID.randomUUID().toString(), "BG4ABC")).block();
        if (imported) { records.get(created.qsoId()).setImportOrigin(importOrigin()); }
        var before = copy(records.get(created.qsoId()));
        for (Boolean confirmed : new Boolean[] {null, false}) {
            var command = partialEdit(created.version(), Map.of("myRig", "Known rig"), confirmed);
            assertThatThrownBy(() -> service.edit(alice, "instance-a", created.qsoId(), command).block())
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                    assertThat(error.getStatusCode().value()).isEqualTo(400);
                    assertThat(error.getReason()).contains("再次确认", "通联日期", "我方实际呼号", "对方呼号");
                });
            assertThat(records.get(created.qsoId())).usingRecursiveComparison().isEqualTo(before);
        }
        var edited = service.edit(alice, "instance-a", created.qsoId(),
            partialEdit(created.version(), Map.of("myRig", "Known rig"), true)).block();
        assertThat(edited.qsoDate()).isNull();
        assertThat(edited.timeOn()).isNull();
        assertThat(edited.stationCallsign()).isNull();
        assertThat(edited.call()).isNull();
        assertThat(edited.callSubject()).isNull();
        assertThat(edited.contactProfileId()).isNull();
        assertThat(edited.mode()).isNull();
        assertThat(edited.freq()).isNull();
        assertThat(edited.txPwr()).isNull();
        assertThat(edited.myRig()).isEqualTo("Known rig");
        assertThat(edited.createdAt()).isEqualTo(created.createdAt());
        assertThat(edited.createdBy()).isEqualTo(created.createdBy());
        assertThat(edited.activityId()).isEqualTo(created.activityId());
        assertThat(edited.importOrigin()).isEqualTo(before.getImportOrigin());
        assertThat(edited.referencePending()).isFalse();
        if (!imported) {
            assertThat(completed.get(created.qsoId() + ":edit:" + records.get(created.qsoId()).getBusinessRevision()).subject()).isNull();
        }
    }

    @ParameterizedTest
    @CsvSource({"qsoDate,2026-02-30", "timeOn,25:00", "mode,NOT_A_MODE", "myGridsquare,INVALID",
        "freq,-1", "txPwr,-1", "callSubject,BG4ABC"})
    void confirmedPartialEditStillRejectsInvalidFilledFactsForEverySource(String field, String invalid) {
        for (boolean imported : new boolean[] {false, true}) {
            var created = service.create(alice, "instance-a", request(UUID.randomUUID().toString(), "BG4ABC")).block();
            if (imported) { records.get(created.qsoId()).setImportOrigin(importOrigin()); }
            var before = copy(records.get(created.qsoId()));
            assertStatus(400, () -> service.edit(alice, "instance-a", created.qsoId(),
                partialEdit(created.version(), Map.of(field, invalid), true)).block());
            assertThat(records.get(created.qsoId())).usingRecursiveComparison().isEqualTo(before);
        }
    }

    @Test
    void mergeAndFillCanAddFactsToConfirmedIncompleteManualQsoWithoutInventingMissingFacts() {
        var created = service.create(alice, "instance-a", request(UUID.randomUUID().toString(), "BG4ABC")).block();
        service.edit(alice, "instance-a", created.qsoId(), partialEdit(created.version(), Map.of(), true)).block();
        var mutations = new QsoImportMutations(client, callsigns, activities, operations, audit);
        var patch = QsoInput.validateHistorical(JsonUtils.jsonToObject("{\"myCity\":\"北京\"}", ApiModels.CreateQso.class));
        var filled = mutations.fillEmpty(alice, "instance-a", created.qsoId(), "fill-partial-manual", patch,
            "已知位置", Instant.now(), false).block();
        assertThat(filled.changedFields()).containsExactly("myCity");
        var incoming = QsoInput.validateHistorical(JsonUtils.jsonToObject("{\"qth\":\"上海\"}", ApiModels.CreateQso.class));
        var preview = mutations.preview(alice, "instance-a", created.qsoId(), incoming, importOrigin(),
            null, List.of(), List.of()).block();
        assertThat(preview.validationError()).isNull();
        var version = records.get(created.qsoId()).getBusinessRevision();
        mutations.merge(alice, "instance-a", created.qsoId(), version, "merge-partial-manual", incoming,
            importOrigin(), null, List.of(), List.of(), Map.of(), Map.of(), false, Instant.now()).block();
        var current = records.get(created.qsoId());
        assertThat(current.getSpec().fields().myCity()).isEqualTo("北京");
        assertThat(current.getSpec().fields().qth()).isEqualTo("上海");
        assertThat(current.getSpec().fields().call()).isNull();
        assertThat(current.getSpec().fields().qsoDate()).isNull();
        assertThat(current.getImportOrigin()).isNull();
    }

    @Test
    void importedHistoricalEditPreservesMissingFactsAndDoesNotAccumulateSharedReferences() {
        Instant created = Instant.parse("2020-01-02T03:04:00Z");
        var origin = importOrigin();
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("qso-import-edit"));
        qso.getMetadata().setVersion(1L);
        qso.setSpec(new Qso.Spec("instance-a", "default-instance-a",
            new QsoFields(null, null, null, "BG4ABC", "CW", null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null),
            "alice", created, "alice", created));
        qso.setImportOrigin(origin);
        records.put("qso-import-edit", copy(qso));

        var edited = service.edit(alice, "instance-a", "qso-import-edit",
            new ApiModels.EditQso(1L, null, null, null, "BG4ABC", "CW", null, null,
                null, null, null, null, null, null, "Updated rig", null, null, null,
                null, null, null, null, null, false, true)).block();

        assertThat(edited.qsoDate()).isNull();
        assertThat(edited.timeOn()).isNull();
        assertThat(edited.myRig()).isEqualTo("Updated rig");
        assertThat(edited.importOrigin()).isEqualTo(origin);
        assertThat(edited.referencePending()).isFalse();
        verify(shared, never()).prepare(anyString(), anyString(), anyString(), any(Instant.class),
            anyList(), anyMap(), anyList());
    }

    @Test
    void importReplayReturnsCurrentRecordAndCompletesOnlyItsPendingImportAudit() {
        Instant created = Instant.parse("2020-01-02T03:04:00Z");
        var origin = importOrigin();
        var currentFields = new QsoFields(null, null, null, "BG5XYZ", "MORSE", null, null,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("qso-import-replay"));
        qso.getMetadata().setVersion(1L);
        qso.setSpec(new Qso.Spec("instance-a", "default-instance-a", currentFields,
            "alice", created, "admin", created.plusSeconds(10)));
        qso.setImportOrigin(origin);
        var pending = new AuditEvent("qso-import-replay:import", created, "alice", "instance-a",
            "Qso", "qso-import-replay", "CREATE_IMPORT", List.of());
        qso.setPendingAudit(pending);
        records.put("qso-import-replay", copy(qso));

        var mutations = new QsoImportMutations(client, callsigns, activities, operations, audit);
        var result = mutations.create(alice, "instance-a", "default-instance-a", "qso-import-replay", "legacy-recovery",
            new QsoFields(null, null, null, "BG4ABC", "MORSE", null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null),
            importOrigin(), null, List.of(), Instant.now()).block();

        assertThat(result.qsoId()).isEqualTo("qso-import-replay");
        assertThat(records.get("qso-import-replay").getSpec().fields()).isEqualTo(currentFields);
        assertThat(records.get("qso-import-replay").getImportOrigin()).isEqualTo(origin);
        assertThat(records.get("qso-import-replay").getPendingAudit()).isNull();
        assertThat(events.values()).contains(pending);
    }

    @Test
    void importCandidateKeyNormalizesCallAndIgnoresSeconds() {
        var first = new QsoFields(LocalDate.parse("2020-01-02"), "03:04:01", " bi1kbu/p ", " bg4abc ",
            "MORSE", null, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null);
        var sameMinute = new QsoFields(LocalDate.parse("2020-01-02"), "03:04:59", "BI1KBU/P", "BG4ABC",
            "MORSE", null, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null);

        assertThat(QsoService.candidateKey(first)).isEqualTo(QsoService.candidateKey(sameMinute));
        var otherStation = new QsoFields(LocalDate.parse("2020-01-02"), "03:04:59", "BI1KBU",
            "BG4ABC", "MORSE", null, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null);
        assertThat(QsoService.candidateKey(first)).isNotEqualTo(QsoService.candidateKey(otherStation));
        assertThat(QsoService.candidateKey(new QsoFields(null, "03:04", null, "BG4ABC", "MORSE",
            null, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null))).isNull();
    }

    private static ImportOrigin importOrigin() {
        return new ImportOrigin("batch-a", 2, "a".repeat(64), "log.adi", "Testlogger",
            List.of(new AdifDocument.Field("CALL", "BG4ABC", "S", Map.of())), List.of());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uncertainReferenceAcknowledgementPreservesDiscoverableOutcomeAndFrozenCommand(boolean afterCommit) {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var fail = new AtomicBoolean(true);
        when(client.update(any(Qso.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            Qso qso = call.getArgument(0);
            if (qso.getPendingAudit() == null && qso.getPendingReference() == null && fail.getAndSet(false)) {
                if (afterCommit) { persist(qso, false); }
                throw new IllegalStateException("shared completion acknowledgement unknown");
            }
            return persist(qso, false);
        }));
        assertStatus(503, () -> service.create(alice, "instance-a", input).block());
        String id = RequestIdentity.name("qso", "instance-a:alice", input.requestId());
        var current = service.get(admin, "instance-a", id).block();
        assertThat(current.referencePending()).isEqualTo(!afterCommit);
        assertThat(current.auditPending()).isFalse();
        assertThat(completed).hasSize(1);
        var command = completed.values().iterator().next();
        assertStatus(503, () -> service.resumeReference(admin, "instance-a", id).block());
        operations.indexesReady();
        successfulUpdates();
        var recovered = service.resumeReference(admin, "instance-a", id).block();
        assertThat(recovered.referencePending()).isFalse();
        assertThat(recovered.contactProfileId()).isEqualTo("profile-BG4ABC");
        assertThat(recovered.updatedAt()).isEqualTo(current.updatedAt());
        assertThat(recovered.updatedBy()).isEqualTo(current.updatedBy());
        assertThat(completed.values()).containsExactly(command);
        assertThat(events).hasSize(1);
    }

    private void successfulUpdates() {
        when(client.update(any(Qso.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persist(invocation.getArgument(0), false)));
    }

    private void successfulAudit() {
        when(audit.append(any(AuditEvent.class))).thenAnswer(invocation -> Mono.fromRunnable(() -> {
            AuditEvent event = invocation.getArgument(0);
            var previous = events.putIfAbsent(event.id(), event);
            assertThat(previous == null || previous.equals(event)).isTrue();
        }));
    }

    private void successfulReferences() {
        when(shared.complete(any(ReferenceContribution.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            ReferenceContribution contribution = call.getArgument(0);
            var previous = completed.putIfAbsent(contribution.id(), contribution);
            assertThat(previous == null || previous.equals(contribution)).isTrue();
            return new ReferenceModels.Completion(contribution.subject() == null ? null : "profile-" + contribution.subject(), List.of());
        }));
    }

    private Qso persist(Qso qso, boolean creating) {
        Qso saved = copy(qso);
        if (creating) {
            saved.getMetadata().setVersion(1L);
        } else {
            var previous = records.get(saved.getMetadata().getName());
            if (!previous.getMetadata().getVersion().equals(saved.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale storage version");
            }
            saved.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
        }
        records.put(saved.getMetadata().getName(), copy(saved));
        return copy(saved);
    }

    private static Qso copy(Qso qso) {
        return qso == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(qso), Qso.class);
    }

    private static ApiModels.EditQso partialEdit(Long version, Map<String, String> facts, Boolean confirmed) {
        var json = new LinkedHashMap<String, Object>(facts);
        json.put("version", version);
        if (confirmed != null) { json.put("confirmIncomplete", confirmed); }
        return JsonUtils.jsonToObject(JsonUtils.objectToJson(json), ApiModels.EditQso.class);
    }

    private static ApiModels.EditQso edit(Long version, ApiModels.CreateQso input) {
        return new ApiModels.EditQso(version, input.qsoDate(), input.timeOn(), input.stationCallsign(),
            input.call(), input.mode(), input.band(), input.freq(), input.myCity(), input.myGridsquare(),
            input.qth(), input.address(), input.gridsquare(),
            input.callSubject(), input.myRig(), input.myAntenna(), input.myFeedline(), input.txPwr(),
            input.rig(), input.antenna(), input.feedline(), input.rxPwr());
    }

    private static ApiModels.CreateQso inActivity(ApiModels.CreateQso input, String activityId) {
        return new ApiModels.CreateQso(input.requestId(), input.qsoDate(), input.timeOn(), input.stationCallsign(),
            input.call(), input.mode(), input.band(), input.freq(), input.myCity(), input.myGridsquare(),
            input.qth(), input.address(), input.gridsquare(), input.callSubject(), input.myRig(),
            input.myAntenna(), input.myFeedline(), input.txPwr(), input.rig(), input.antenna(),
            input.feedline(), input.rxPwr(), activityId);
    }

    private static ApiModels.CreateQso request(String requestId, String call) {
        return request(requestId, call, "14.074000");
    }

    private static ApiModels.CreateQso request(String requestId, String call, String frequency) {
        return new ApiModels.CreateQso(requestId, "2026-10-17", "12:34", "BI1KBU/P", call,
            "FT8", "20m", frequency, "北京", "OM89", "上海", null, "PM01",
            null, null, null, null, null, null, null, null, null, null);
    }

    private static void assertStatus(int status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
