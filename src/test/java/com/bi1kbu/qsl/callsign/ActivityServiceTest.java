package com.bi1kbu.qsl.callsign;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ActivityServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final CallsignOperations operations = new CallsignOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final AuditWriter writer = mock(AuditWriter.class);
    private final ActivityService service = new ActivityService(client, callsigns, operations, writer);
    private final Actor actor = new Actor("alice", false, true, true);
    private final Map<String, Activity> records = new LinkedHashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();

    @BeforeEach
    void storage() {
        operations.indexesReady();
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata("a"));
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "default-a", true, false,
            "alice", Instant.EPOCH, "alice", Instant.EPOCH, Instant.EPOCH, 0));
        when(callsigns.requireAccessible(actor, "a")).thenReturn(Mono.just(instance));
        when(callsigns.requireOperation(actor, "a", PermissionNode.P02)).thenReturn(Mono.just(instance));
        when(callsigns.requireManagement(actor, "a", PermissionNode.P02)).thenReturn(Mono.just(instance));
        when(callsigns.requireAuditRecovery(actor, "a", PermissionNode.P02)).thenReturn(Mono.just(instance));
        when(client.fetch(eq(Activity.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(records.get(call.getArgument(1)))));
        when(client.create(any(Activity.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), true)));
        when(client.update(any(Activity.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), false)));
        auditWorks();
    }

    @Test
    void oldDefaultActivityReadsAsEmptyWithoutWritingOrInventingStationFacts() {
        var value = new Activity();
        value.setMetadata(RequestIdentity.metadata("default-a"));
        value.getMetadata().setVersion(1L);
        value.setSpec(new Activity.Spec("a", "默认活动", true, "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        records.put("default-a", value);
        var view = service.get(actor, "a", "default-a").block();
        assertThat(view.defaultActivity()).isTrue();
        assertThat(view.mode()).isEqualTo(Activity.Mode.REGULAR);
        assertThat(view.regularPreset()).isEqualTo(ContestPreset.standardFields());
        assertThat(view.regularPreset().fields()).filteredOn(ContestPreset.Field::required)
            .extracting(ContestPreset.Field::adifKey)
            .containsExactly("QSO_DATE", "TIME_ON", "CALL", "FREQ", "MODE");
        assertThat(view.template()).isEqualTo(Activity.Template.empty());
        assertThat(view.startsAt()).isNull();
        assertThat(view.tags()).isEmpty();
        assertThat(view.deleted()).isFalse();
        assertThat(records.get("default-a").getDetails()).isNull();
        assertStatus(409, () -> service.state(actor, "a", "default-a", new ActivityModels.State(1L, true)).block());
        assertThat(events).isEmpty();
    }

    @Test
    void addsDefaultCoreRowsToSavedPresetsWithoutLayoutAndPreservesCustomRows() {
        var value = new Activity();
        value.setMetadata(RequestIdentity.metadata("default-a"));
        value.getMetadata().setVersion(1L);
        value.setSpec(new Activity.Spec("a", "默认活动", true, "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        var optional = new ContestPreset.Field("接收交换", "SRX_STRING", ContestPreset.Type.TEXT,
            false, "A", null, null, null, List.of());
        var stored = new ContestPreset(1, List.of(optional));
        value.setDetails(new Activity.Details(null, null, null, null, null, false, null, null,
            Activity.Mode.REGULAR, null, null, stored));
        records.put("default-a", value);

        var effective = service.get(actor, "a", "default-a").block().regularPreset();
        assertThat(effective.fields()).extracting(ContestPreset.Field::adifKey)
            .containsExactly("QSO_DATE", "TIME_ON", "CALL", "FREQ", "MODE", "SRX_STRING");
        assertThat(effective.fields().getLast()).isEqualTo(optional);
        assertThat(records.get("default-a").details().regularPreset()).isEqualTo(stored);

        var custom = new ContestPreset(1, List.of(new ContestPreset.Field("接收交换", "SRX_STRING",
            ContestPreset.Type.TEXT, false, "A", null, null, null, List.of(), 1L, "1/4")));
        value.setDetails(new Activity.Details(null, null, null, null, null, false, null, null,
            Activity.Mode.REGULAR, null, null, custom));
        assertThat(service.get(actor, "a", "default-a").block().regularPreset()).isEqualTo(custom);
    }

    @Test
    void activityTagsFollowEditsAndStateChangesAndCanBeCleared() {
        var requestId = UUID.randomUUID().toString();
        var input = tagged(requestId, null, List.of(" 台网 ", "Field Day"));
        var created = service.create(actor, "a", input).block();
        assertThat(created.tags()).containsExactly("台网", "Field Day");
        assertThat(service.create(actor, "a", input).block().id()).isEqualTo(created.id());
        assertStatus(409, () -> service.create(actor, "a", tagged(requestId, null, List.of("比赛"))).block());

        var edited = service.edit(actor, "a", created.id(), edit(created.version(), "更名后的活动")).block();
        assertThat(edited.tags()).containsExactlyElementsOf(created.tags());
        var archived = service.state(actor, "a", edited.id(), new ActivityModels.State(edited.version(), true)).block();
        assertThat(archived.tags()).containsExactlyElementsOf(created.tags());
        var restored = service.state(actor, "a", archived.id(), new ActivityModels.State(archived.version(), false)).block();
        var cleared = service.edit(actor, "a", restored.id(), tagged(null, restored.version(), List.of())).block();
        assertThat(cleared.tags()).isEmpty();
        assertThat(service.get(actor, "a", cleared.id()).block().tags()).isEmpty();
        assertThat(events.values()).flatExtracting(AuditEvent::changes)
            .contains(new AuditEvent.Change("tags", "[\"台网\",\"Field Day\"]", "[]"));
    }

    @Test
    void invalidActivityTagsAreRejectedWithoutWriting() {
        for (var tags : List.of(List.of("台网", " 台网 "), List.of(" "), List.of("台\n网"),
                List.of("x".repeat(51)), java.util.stream.IntStream.range(0, 51).mapToObj(Integer::toString).toList())) {
            assertStatus(400, () -> service.create(actor, "a", tagged(UUID.randomUUID().toString(), null, tags)).block());
        }
        assertThat(records).isEmpty();
    }

    @Test
    void contestPresetIsScopedAndLegacyUpdatesKeepTheSnapshot() {
        var preset = new ContestPreset(1, List.of(new ContestPreset.Field("接收交换", "SRX_STRING",
            ContestPreset.Type.TEXT, true, null, 35, null, null, List.of())));
        var request = new ActivityModels.Input(UUID.randomUUID().toString(), null, "竞赛", null, null, null,
            null, null, null, null, Activity.Mode.CONTEST, null, preset);
        var operator = new Actor("bob", false, false, true);
        var allowed = callsigns.requireOperation(actor, "a", PermissionNode.P02);
        when(callsigns.requireOperation(operator, "a", PermissionNode.P02))
            .thenReturn(allowed);
        assertStatus(403, () -> service.create(operator, "a", request).block());
        var created = service.create(actor, "a", request).block();
        assertThat(created.mode()).isEqualTo(Activity.Mode.CONTEST);
        assertThat(created.contestPreset()).isEqualTo(preset);
        assertThat(created.regularPreset()).isNull();
        assertThat(service.create(actor, "a", request).block().id()).isEqualTo(created.id());

        var changed = new ActivityModels.Input(null, created.version(), "竞赛", null, null, null, null,
            null, null, null, Activity.Mode.CONTEST, null, new ContestPreset(1, List.of()));
        assertStatus(403, () -> service.edit(operator, "a", created.id(), changed).block());
        assertStatus(409, () -> service.create(actor, "a", new ActivityModels.Input(request.requestId(), null, "竞赛",
            null, null, null, null, null, null, null, Activity.Mode.CONTEST, null, new ContestPreset(1, List.of()))).block());
        var updated = service.edit(operator, "a", created.id(),
            new ActivityModels.Input(null, created.version(), "竞赛新名称", null, null, null, null, null)).block();
        assertThat(updated.contestPreset()).isEqualTo(preset);
        assertThat(service.state(actor, "a", updated.id(), new ActivityModels.State(updated.version(), true)).block()
            .contestPreset()).isEqualTo(preset);
    }

    @Test
    void regularPresetAllowsRemovingEveryOptionalFieldAndPreservesTheResultOnLegacyEdits() {
        var callLayout = new ContestPreset.Field("对方完整呼号", "CALL", ContestPreset.Type.SYSTEM,
            true, null, null, null, null, List.of(), 7L, "1/2");
        var custom = ContestPreset.validatedRegularPreset(new ContestPreset(1, List.of(callLayout, new ContestPreset.Field(
            "收信机型号", "RECEIVER", ContestPreset.Type.TEXT, false, "RX1", null, null, null, List.of(),
            7L, "1/3"))));
        var empty = new ContestPreset(1, List.of());
        var create = new ActivityModels.Input(UUID.randomUUID().toString(), null, "常规活动", null, null, null, null,
            null, null, null, Activity.Mode.REGULAR, null, null, custom);
        var operator = new Actor("bob", false, false, true);
        var allowed = callsigns.requireOperation(actor, "a", PermissionNode.P02);
        when(callsigns.requireOperation(operator, "a", PermissionNode.P02)).thenReturn(allowed);
        assertStatus(403, () -> service.create(operator, "a", create).block());
        var created = service.create(actor, "a", create).block();
        assertThat(created.regularPreset()).isEqualTo(custom);
        assertThat(service.create(actor, "a", create).block().id()).isEqualTo(created.id());

        var differentCreate = new ActivityModels.Input(create.requestId(), null, create.name(), null, null, null, null,
            null, null, null, Activity.Mode.REGULAR, null, null, empty);
        assertStatus(409, () -> service.create(actor, "a", differentCreate).block());
        var clear = new ActivityModels.Input(null, created.version(), create.name(), null, null, null, null,
            null, null, null, Activity.Mode.REGULAR, null, null, empty);
        assertStatus(403, () -> service.edit(operator, "a", created.id(), clear).block());
        var cleared = service.edit(actor, "a", created.id(), clear).block();
        assertThat(cleared.regularPreset().fields()).hasSize(5)
            .allMatch(field -> field.type() == ContestPreset.Type.SYSTEM);
        assertThat(records.get(cleared.id()).details().regularPreset()).isEqualTo(empty);
        var legacyEdit = new ActivityModels.Input(null, cleared.version(), "更正名称", null, null, null, null, null);
        var updated = service.edit(operator, "a", created.id(), legacyEdit).block();
        assertThat(updated.regularPreset()).isEqualTo(cleared.regularPreset());
        assertThat(service.state(actor, "a", created.id(), new ActivityModels.State(updated.version(), true))
            .block().regularPreset()).isEqualTo(cleared.regularPreset());
    }

    @Test
    void invalidWidthAndInexactRowCannotBecomeActivityDefaults() {
        var invalidWidth = new ContestPreset.Field("通联地点", "QTH", ContestPreset.Type.TEXT,
            false, null, null, null, null, List.of(), 1L, "1/5");
        var inexactRow = new ContestPreset.Field("通联地点", "QTH", ContestPreset.Type.TEXT,
            false, null, null, null, null, List.of(), 9_007_199_254_740_992L, "1/2");
        var withDefault = new ContestPreset.Field("频率", "FREQ", ContestPreset.Type.SYSTEM,
            true, "14.250", null, null, null, List.of(), 1L, "1");
        var nonSystem = new ContestPreset.Field("通联地点", "QTH", ContestPreset.Type.SYSTEM,
            true, null, null, null, null, List.of(), 1L, "1");
        for (var invalid : List.of(invalidWidth, inexactRow, withDefault, nonSystem)) {
            assertStatus(400, () -> ContestPreset.validated(new ContestPreset(1, List.of(invalid))));
        }
    }

    @Test
    void hiddenPresetFieldsRequireAValidDefaultAndUseAutomaticLayout() {
        var hidden = new ContestPreset.Field("发射功率", "TX_PWR", ContestPreset.Type.NUMBER,
            false, "15", null, "0", "100", List.of(), 2L, "1/2", true);
        var saved = ContestPreset.validatedRegularPreset(new ContestPreset(1, List.of(hidden))).fields().getFirst();
        assertThat(saved.hidden()).isTrue();
        assertThat(saved.defaultValue()).isEqualTo("15");
        assertThat(saved.row()).isNull();
        assertThat(saved.width()).isNull();

        for (var invalidDefault : new String[] {null, " ", "101"}) {
            var invalid = new ContestPreset.Field("发射功率", "TX_PWR", ContestPreset.Type.NUMBER,
                false, invalidDefault, null, "0", "100", List.of(), null, null, true);
            assertStatus(400, () -> ContestPreset.validated(new ContestPreset(1, List.of(invalid))));
        }
        var core = new ContestPreset.Field("模式", "MODE", ContestPreset.Type.SYSTEM,
            true, null, null, null, null, List.of(), null, null, true);
        assertStatus(400, () -> ContestPreset.validated(new ContestPreset(1, List.of(core))));
    }

    @Test
    void fixedLayoutDoesNotAddAnotherInputRuleOrAdifDefinition() {
        var frequency = new ContestPreset.Field("频率", "FREQ", ContestPreset.Type.SYSTEM,
            true, null, null, null, null, List.of(), 0L, "1/4");
        var preset = ContestPreset.validated(new ContestPreset(1, List.of(frequency)));
        assertThat(preset.fields()).containsExactly(frequency);
        assertThat(preset.validateValues(Map.of(), Map.of())).isEmpty();
        assertThat(frequency.definition(1)).isNull();
        assertStatus(400, () -> preset.validateValues(Map.of("FREQ", "14.250"), Map.of()));
    }

    @Test
    void regularPresetRejectsFixedFieldsAndCannotBeWrittenToContestActivities() {
        var fixed = new ContestPreset(1, List.of(new ContestPreset.Field(
            "默认波段", "BAND", ContestPreset.Type.TEXT, false, null, null, null, null, List.of())));
        var forbiddenField = new ActivityModels.Input(UUID.randomUUID().toString(), null, "常规活动", null, null, null,
            null, null, null, null, Activity.Mode.REGULAR, null, null, fixed);
        assertStatus(400, () -> service.create(actor, "a", forbiddenField).block());
        var empty = new ContestPreset(1, List.of());
        var forbiddenMode = new ActivityModels.Input(UUID.randomUUID().toString(), null, "竞赛活动", null, null, null,
            null, null, null, null, Activity.Mode.CONTEST, null, empty, empty);
        assertStatus(400, () -> service.create(actor, "a", forbiddenMode).block());
    }

    @Test
    void regularFixedDefaultsNormalizeAndRemainPartOfTheOriginalCreateCommand() {
        var input = new ActivityModels.Input(UUID.randomUUID().toString(), null, "常规活动", null, null, null,
            null, null, null, null, Activity.Mode.REGULAR, new Activity.RegularDefaults("bi1abc/p", "14.2500", "20M", "ssb"), null);
        var created = service.create(actor, "a", input).block();
        assertThat(created.regularDefaults()).isEqualTo(new Activity.RegularDefaults("BI1ABC/P", "14.25", "20m", "SSB"));
        var different = new ActivityModels.Input(input.requestId(), null, input.name(), null, null, null,
            null, null, null, null, Activity.Mode.REGULAR, new Activity.RegularDefaults(null, null, null, "CW"), null);
        assertStatus(409, () -> service.create(actor, "a", different).block());
    }

    @Test
    void deployedLegacyTemplateReadsAsCandidatesAndOldCreationReplayKeepsItsDigest() {
        var command = input("P", new Activity.Template("旧设备", "旧天线", null, "5.0", "北京", "OM89"));
        String id = RequestIdentity.name("activity", "a:alice", command.requestId());
        var value = new Activity();
        value.setMetadata(RequestIdentity.metadata(id));
        value.getMetadata().setVersion(1L);
        value.setSpec(new Activity.Spec("a", command.name(), false, "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        value.setDetails(new Activity.Details(command.description(), null, null, "/P", command.template(), false));
        value.setCreationDigest(RequestIdentity.digest(command.name(), command.description(), null, null,
            "/P", "旧设备", "旧天线", null, "5", "北京", "OM89"));
        records.put(id, value);

        var view = service.get(actor, "a", id).block();
        assertThat(view.candidates().rigs()).containsExactly("旧设备");
        assertThat(view.candidates().antennas()).containsExactly("旧天线");
        assertThat(view.candidates().powers()).containsExactly("5.0");
        assertThat(records.get(id).details().template()).isNotNull();
        assertThat(service.create(actor, "a", command).block()).isEqualTo(view);
        assertThat(records.get(id).getCreationDigest()).isEqualTo(value.getCreationDigest());
    }

    @Test
    void creationNormalizesSuffixAndPowerButAllowsIncompleteTemplate() {
        var value = service.create(actor, "a", input("custom/12", new Activity.Template(null, "天线", null,
            "005.500", null, "OM89"))).block();
        assertThat(value.callsignSuffix()).isEqualTo("/CUSTOM/12");
        assertThat(value.candidates().powers()).containsExactly("5.5");
        assertThat(value.candidates().rigs()).isEmpty();
        assertThat(value.defaultActivity()).isFalse();
        assertThat(events.values()).allSatisfy(event -> {
            assertThat(event.callsignId()).isEqualTo("a");
            assertThat(event.resource()).isEqualTo("Activity");
        });
    }

    @Test
    void candidatesReplaceLegacyFactsAndAuditEachChangedItem() {
        var command = input(null, new Activity.Template("设备A", null, null, null, null, null));
        var created = service.create(actor, "a", command).block();
        assertThat(records.get(created.id()).details().template()).isNull();
        assertThat(created.candidates().rigs()).containsExactly("设备A");
        var edited = service.edit(actor, "a", created.id(), new ActivityModels.Input(null, created.version(),
            command.name(), command.description(), null, null, null, null,
            new Activity.Candidates(List.of("设备A", "设备B"), List.of(), List.of(), List.of(), List.of(), List.of()))).block();
        assertThat(lastEvent(created.id(), "MANUAL_UPDATE").changes()).containsExactly(
            new AuditEvent.Change("candidates.rigs[1]", null, "设备B"));
        assertThat(edited.candidates().rigs()).containsExactly("设备A", "设备B");
    }

    @Test
    void removingCandidatesAuditsEachRemovedValueAndPersistsEmptyArrays() {
        var created = service.create(actor, "a", new ActivityModels.Input(UUID.randomUUID().toString(), null,
            "野外活动", null, null, null, null, null,
            new Activity.Candidates(List.of("设备A", "设备B"), List.of("天线"), List.of(),
                List.of("0"), List.of(), List.of("OM89")))).block();
        var edited = service.edit(actor, "a", created.id(), new ActivityModels.Input(null, created.version(),
            created.name(), null, null, null, null, null, Activity.Candidates.empty())).block();
        assertThat(edited.candidates()).isEqualTo(Activity.Candidates.empty());
        assertThat(records.get(created.id()).details().template()).isNull();
        assertThat(records.get(created.id()).details().candidates()).isEqualTo(Activity.Candidates.empty());
        assertThat(lastEvent(created.id(), "MANUAL_UPDATE").changes()).contains(
            new AuditEvent.Change("candidates.rigs[0]", "设备A", null),
            new AuditEvent.Change("candidates.rigs[1]", "设备B", null),
            new AuditEvent.Change("candidates.antennas[0]", "天线", null),
            new AuditEvent.Change("candidates.powers[0]", "0", null),
            new AuditEvent.Change("candidates.gridsquares[0]", "OM89", null));
    }

    @Test
    void candidateInputsRejectBlankDuplicatesAndCategoryLimits() {
        var base = input(null, null);
        assertStatus(400, () -> createWithCandidates(base,
            new Activity.Candidates(List.of("设备", "  "), List.of(), List.of(), List.of(), List.of(), List.of())));
        assertStatus(400, () -> createWithCandidates(base,
            new Activity.Candidates(List.of("设备", " 设备 "), List.of(), List.of(), List.of(), List.of(), List.of())));
        assertStatus(400, () -> createWithCandidates(base,
            new Activity.Candidates(List.of(), List.of(), List.of(), List.of("5", "5.0"), List.of(), List.of())));
        assertStatus(400, () -> createWithCandidates(base,
            new Activity.Candidates(List.of(), List.of(), List.of(), List.of("-1"), List.of(), List.of())));
        assertStatus(400, () -> createWithCandidates(base,
            new Activity.Candidates(List.of(), List.of(), List.of(), List.of(), List.of(), List.of("OM89ABCDE"))));
        assertStatus(400, () -> createWithCandidates(base,
            new Activity.Candidates(List.of(), List.of(), List.of(), List.of(), List.of(), List.of("om89", "OM89"))));
        assertStatus(400, () -> createWithCandidates(base,
            new Activity.Candidates(java.util.Collections.nCopies(51, "设备"), List.of(), List.of(),
                List.of(), List.of(), List.of())));
        assertStatus(400, () -> service.create(actor, "a", new ActivityModels.Input(base.requestId(), null,
            base.name(), base.description(), null, null, null,
            new Activity.Template("旧设备", null, null, null, null, null),
            new Activity.Candidates(List.of("新设备"), List.of(), List.of(), List.of(), List.of(), List.of()))).block());
        assertStatus(400, () -> service.create(actor, "a", new ActivityModels.Input(UUID.randomUUID().toString(), null,
            base.name(), base.description(), null, null, null,
            new Activity.Template("旧设备", null, null, null, null, null), Activity.Candidates.empty())).block());
        assertThat(service.create(actor, "a", new ActivityModels.Input(UUID.randomUUID().toString(), null,
            base.name(), base.description(), null, null, null, null,
            new Activity.Candidates(List.of(), List.of(), List.of(), List.of(), List.of(), List.of("om89"))))
            .block().candidates().gridsquares()).containsExactly("OM89");
    }

    @Test
    void defaultsAreDerivedForSingleCandidatesAndExplicitForMultipleCandidates() {
        var candidates = new Activity.Candidates(List.of("Rig A", "Rig B"), List.of("Antenna"),
            List.of(), List.of("5.0", "10"), List.of(), List.of("om89", "om90"));
        var defaults = new Activity.Defaults(" Rig B ", "Antenna", null, "005.00", null, "om89");
        var input = new ActivityModels.Input(UUID.randomUUID().toString(), null, "Defaults", null,
            null, null, null, null, candidates, defaults);
        var created = service.create(actor, "a", input).block();
        assertThat(created.defaults()).isEqualTo(new Activity.Defaults("Rig B", "Antenna", null, "5", null, "OM89"));
        assertThat(records.get(created.id()).details().defaults().antennas()).isNull();
        assertThat(service.create(actor, "a", input).block()).isEqualTo(created);
        var withoutDefaults = service.create(actor, "a", new ActivityModels.Input(UUID.randomUUID().toString(),
            null, "Unselected", null, null, null, null, null, candidates, null)).block();
        assertThat(withoutDefaults.defaults()).isEqualTo(new Activity.Defaults(null, "Antenna", null, null, null, null));
        assertThat(withoutDefaults.defaults().feedlines()).isNull();
        assertStatus(409, () -> service.create(actor, "a", new ActivityModels.Input(input.requestId(), null,
            input.name(), null, null, null, null, null, candidates,
            new Activity.Defaults("Rig A", "Antenna", null, "5", null, "OM89"))).block());
    }

    @Test
    void defaultsMustBelongToCurrentCandidatesIncludingWhenRemovingTheirCandidate() {
        var candidates = new Activity.Candidates(List.of("Rig A", "Rig B"), List.of(), List.of(),
            List.of(), List.of(), List.of());
        var invalid = new Activity.Defaults("Rig C", null, null, null, null, null);
        assertStatus(400, () -> service.create(actor, "a", new ActivityModels.Input(UUID.randomUUID().toString(),
            null, "Invalid", null, null, null, null, null, candidates, invalid)).block());
        var defaults = new Activity.Defaults("Rig B", null, null, null, null, null);
        var created = service.create(actor, "a", new ActivityModels.Input(UUID.randomUUID().toString(), null,
            "Default", null, null, null, null, null, candidates, defaults)).block();
        assertStatus(400, () -> service.edit(actor, "a", created.id(), new ActivityModels.Input(null,
            created.version(), created.name(), null, null, null, null, null, Activity.Candidates.empty(), defaults)).block());
        var cleared = service.edit(actor, "a", created.id(), new ActivityModels.Input(null, created.version(),
            created.name(), null, null, null, null, null, Activity.Candidates.empty(), null)).block();
        assertThat(cleared.defaults()).isEqualTo(Activity.Defaults.empty());
        assertThat(lastEvent(created.id(), "MANUAL_UPDATE").changes()).contains(
            new AuditEvent.Change("defaults.rigs", "Rig B", null));
    }

    @Test
    void changingOnlyDefaultsIsAuditedAndStateChangesRetainTheSelection() {
        var candidates = new Activity.Candidates(List.of("Rig A", "Rig B"), List.of(), List.of(),
            List.of(), List.of(), List.of());
        var created = service.create(actor, "a", new ActivityModels.Input(UUID.randomUUID().toString(), null,
            "Default", null, null, null, null, null, candidates, null)).block();
        var edited = service.edit(actor, "a", created.id(), new ActivityModels.Input(null, created.version(),
            created.name(), null, null, null, null, null, candidates,
            new Activity.Defaults("Rig B", null, null, null, null, null))).block();
        assertThat(edited.version()).isGreaterThan(created.version());
        assertThat(lastEvent(created.id(), "MANUAL_UPDATE").changes()).containsExactly(
            new AuditEvent.Change("defaults.rigs", null, "Rig B"));
        var deleted = service.state(actor, "a", edited.id(), new ActivityModels.State(edited.version(), true)).block();
        assertThat(deleted.defaults()).isEqualTo(edited.defaults());
        var restored = service.state(actor, "a", edited.id(), new ActivityModels.State(deleted.version(), false)).block();
        assertThat(restored.defaults()).isEqualTo(edited.defaults());
    }

    @Test
    void singletonDefaultsKeepThePublishedDigestAndLegacyReadingDoesNotWriteDefaults() {
        var command = input(null, new Activity.Template("Rig", null, null, null, null, null));
        var created = service.create(actor, "a", command).block();
        var same = new ActivityModels.Input(command.requestId(), null, command.name(), command.description(),
            command.startsAt(), command.endsAt(), command.callsignSuffix(), command.template(), null,
            new Activity.Defaults("Rig", null, null, null, null, null));
        assertThat(service.create(actor, "a", same).block()).isEqualTo(created);
        var stored = records.get(created.id());
        stored.setDetails(new Activity.Details(null, null, null, null,
            new Activity.Template("Old rig", null, null, null, null, null), false));
        assertThat(ActivityModels.View.from(stored).defaults().rigs()).isEqualTo("Old rig");
        assertThat(stored.details().defaults()).isNull();
    }

    private AuditEvent lastEvent(String objectId, String action) {
        return events.values().stream().filter(event -> event.objectId().equals(objectId)
            && event.action().equals(action)).toList().getLast();
    }

    private void createWithCandidates(ActivityModels.Input base, Activity.Candidates candidates) {
        service.create(actor, "a", new ActivityModels.Input(UUID.randomUUID().toString(), null, base.name(),
            base.description(), null, null, null, null, candidates)).block();
    }

    @Test
    void publishedSingleValueTemplateDigestStaysUnchanged() {
        var command = input("p", new Activity.Template("设备", "天线", "馈线", "005.500", "北京", "OM89"));
        var created = service.create(actor, "a", command).block();
        String oldDigest = RequestIdentity.digest(command.name(), command.description(), null, null,
            "/P", "设备", "天线", "馈线", "5.5", "北京", "OM89");
        assertThat(records.get(created.id()).getCreationDigest()).isEqualTo(oldDigest);
        assertThat(created.candidates().rigs()).containsExactly("设备");
        assertThat(service.create(actor, "a", command).block()).isEqualTo(created);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/P", "/M", "/QRP", "/自定义", "A//B", "/A/", "A B", "Ａ", "/ß"})
    void validatesAsciiSegmentsWithoutCounterpartSuffixWhitelist(String suffix) {
        if (suffix.equals("/P") || suffix.equals("/M") || suffix.equals("/QRP")) {
            assertThat(service.create(actor, "a", input(suffix, null)).block().callsignSuffix()).isEqualTo(suffix);
        } else {
            assertStatus(400, () -> service.create(actor, "a", input(suffix, null)).block());
        }
    }

    @Test
    void validatesDateOrderingAndTemplateGridAndPower() {
        var base = input(null, null);
        assertStatus(400, () -> service.create(actor, "a", new ActivityModels.Input(base.requestId(), null,
            base.name(), null, Instant.parse("2026-10-22T00:00:00Z"), Instant.parse("2026-10-21T00:00:00Z"),
            null, null)).block());
        assertStatus(400, () -> service.create(actor, "a", input(null,
            new Activity.Template(null, null, null, "-1", null, null))).block());
        assertStatus(400, () -> service.create(actor, "a", input(null,
            new Activity.Template(null, null, null, null, null, "ZZ00"))).block());
        assertThat(service.create(actor, "a", input(null, Activity.Template.empty())).block().candidates())
            .isEqualTo(Activity.Candidates.empty());
    }

    @Test
    void replayRetainsCurrentEditedDataAndRejectsDifferentCreationCommand() {
        var command = input("X", null);
        var original = service.create(actor, "a", command).block();
        var edited = service.edit(actor, "a", original.id(), edit(original.version(), "更正名称")).block();
        assertThat(service.create(actor, "a", command).block()).isEqualTo(edited);
        assertStatus(409, () -> service.create(actor, "a", new ActivityModels.Input(command.requestId(), null,
            "另一名称", null, null, null, "X", null)).block());
        assertThat(records).hasSize(1);
        assertThat(events).hasSize(2);
    }

    @Test
    void deletionPreservesTemplateAndRequiresManagementWhileOperationCanEdit() {
        var original = service.create(actor, "a", input("X", new Activity.Template("设备", null, null,
            "10", "地点", null))).block();
        when(callsigns.requireManagement(actor, "a", PermissionNode.P02)).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "需要管理权限")));
        assertStatus(403, () -> service.state(actor, "a", original.id(), new ActivityModels.State(original.version(), true)).block());
        var edited = service.edit(actor, "a", original.id(), edit(original.version(), "可编辑")).block();
        assertThat(edited.name()).isEqualTo("可编辑");
        var instance = callsigns.requireAccessible(actor, "a");
        when(callsigns.requireManagement(actor, "a", PermissionNode.P02)).thenReturn(instance);
        var deleted = service.state(actor, "a", original.id(), new ActivityModels.State(edited.version(), true)).block();
        assertThat(deleted.deleted()).isTrue();
        assertThat(deleted.template()).isEqualTo(edited.template());
        assertStatus(409, () -> service.useForQso(actor, "a", original.id(), Mono::just).block());
        assertStatus(409, () -> service.edit(actor, "a", original.id(), edit(deleted.version(), "不能编辑")).block());
        var restored = service.state(actor, "a", original.id(), new ActivityModels.State(deleted.version(), false)).block();
        assertThat(restored.deleted()).isFalse();
        assertThat(restored.id()).isEqualTo(original.id());
    }

    @Test
    void foreignActivityCannotBeReadEditedOrSelectedEvenWithInstancePermission() {
        var value = new Activity();
        value.setMetadata(RequestIdentity.metadata("foreign"));
        value.getMetadata().setVersion(1L);
        value.setSpec(new Activity.Spec("b", "外实例", false, "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        records.put("foreign", value);
        assertStatus(404, () -> service.get(actor, "a", "foreign").block());
        assertStatus(404, () -> service.edit(actor, "a", "foreign", edit(1L, "修改")).block());
        assertStatus(404, () -> service.state(actor, "a", "foreign", new ActivityModels.State(1L, true)).block());
        assertStatus(404, () -> service.useForQso(actor, "a", "foreign", Mono::just).block());
        assertThat(events).isEmpty();
    }

    @Test
    void auditFailureIsRecoverableWithoutChangingActorAndStaleVersionNeverWrites() {
        when(writer.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("offline")));
        var command = input("X", null);
        assertStatus(503, () -> service.create(actor, "a", command).block());
        var stored = records.values().iterator().next();
        String id = stored.getMetadata().getName();
        var originalAudit = stored.getPendingAudit();
        assertStatus(409, () -> service.edit(actor, "a", id, edit(stored.getMetadata().getVersion(), "修改")).block());
        assertStatus(409, () -> service.useForQso(actor, "a", id, Mono::just).block());
        auditWorks();
        var recovered = service.retryAudit(actor, "a", id).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.values()).containsExactly(originalAudit);
        assertThat(recovered.updatedAt()).isEqualTo(originalAudit.occurredAt());
        assertStatus(409, () -> service.edit(actor, "a", id, edit(0L, "过期")).block());
        assertThat(service.create(actor, "a", command).block()).isEqualTo(recovered);
    }

    @Test
    void qsoSelectionHoldsQueueUntilCreationCompletesSoDeletionCannotInterleave() {
        var value = service.create(actor, "a", input("X", null)).block();
        var released = Sinks.<String>one();
        var selected = new AtomicBoolean();
        var deleted = new AtomicBoolean();
        service.useForQso(actor, "a", value.id(), activity -> {
            selected.set(true);
            return released.asMono();
        }).subscribe();
        service.state(actor, "a", value.id(), new ActivityModels.State(value.version(), true))
            .doOnNext(ignored -> deleted.set(true)).subscribe();
        assertThat(selected).isTrue();
        assertThat(deleted).isFalse();
        assertThat(records.get(value.id()).details().deleted()).isFalse();
        released.tryEmitValue("saved");
        assertThat(deleted).isTrue();
    }

    private Activity persist(Activity source, boolean create) {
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
        when(writer.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            var event = (AuditEvent) call.getArgument(0);
            events.putIfAbsent(event.id(), event);
        }));
    }

    private static ActivityModels.Input input(String suffix, Activity.Template template) {
        return new ActivityModels.Input(UUID.randomUUID().toString(), null, "野外活动", "中文说明",
            null, null, suffix, template);
    }

    private static ActivityModels.Input edit(Long version, String name) {
        return new ActivityModels.Input(null, version, name, null, null, null, null, null);
    }

    private static ActivityModels.Input tagged(String requestId, Long version, List<String> tags) {
        return new ActivityModels.Input(requestId, version, "野外活动", null, null, null, null, null, null, null, null,
            null, null, null, tags);
    }

    private static Activity copy(Activity value) {
        return value == null ? null : JSON.readValue(JSON.writeValueAsString(value), Activity.class);
    }

    private static void assertStatus(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
