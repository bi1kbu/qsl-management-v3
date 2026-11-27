package com.bi1kbu.qsl.qso;

import static com.bi1kbu.qsl.reference.EquipmentModel.Category.RIG;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.reference.ReferenceModels.ModelInput;
import com.bi1kbu.qsl.reference.ReferenceServiceTest.Memory;
import com.bi1kbu.qsl.reference.SharedProfile.Field;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.infra.utils.JsonUtils;

class QsoReferencesTest {
    private static final Instant AT = Instant.parse("2026-10-20T12:34:56Z");
    private final Memory store = new Memory();
    private final QsoReferences references = new QsoReferences(store.references);

    @Test
    void subjectResolutionPreservesCompleteCallAndRequiresManualChoiceForComplexCalls() {
        var simple = references.withSubject(fields("BG4ABC/P", null, null, null));
        assertThat(simple.call()).isEqualTo("BG4ABC/P");
        assertThat(simple.callSubject()).isEqualTo("BG4ABC");
        assertThatThrownBy(() -> references.withSubject(fields("F/BG4ABC/P", null, null, null)))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
        assertThat(references.withSubject(fields("F/BG4ABC/P", "BG4ABC", null, null)).callSubject())
            .isEqualTo("BG4ABC");
    }

    @Test
    void prepareIncludesCounterpartLocationsAndPowerWithoutSharingMyLocationOrTransmitPower() {
        var fields = references.withSubject(fields("BG4ABC", null, "我方设备", "对方设备"));
        var plan = references.prepare(null, fields, "qso:create", "alice", AT).block();
        assertThat(plan.values()).containsExactlyInAnyOrderEntriesOf(Map.of(
            Field.QTH, "对方地点", Field.GRID, "PM01", Field.POWER, "0"));
        assertThat(plan.values().values()).doesNotContain("我方地点", "OM89", "5");
        assertThat(plan.equipment()).extracting(item -> item.value()).containsExactly("我方设备", "对方设备");
        assertThat(plan.equipment()).extracting(item -> item.counterpart()).containsExactly(false, true);
        assertThat(plan.actor()).isEqualTo("alice");
        assertThat(plan.occurredAt()).isEqualTo(AT);
    }

    @Test
    void adoptionAfterSaveCannotReclassifyUnchangedEquipmentDuringAnOldQsoEdit() {
        var originalFields = references.withSubject(fields("BG4ABC", null, null, "原文自制电台"));
        var plan = references.prepare(null, originalFields, "old:create", "alice", AT).block();
        var qso = qso(originalFields);
        references.attach(qso, plan);
        references.complete(qso).block();
        var proposal = store.models.values().iterator().next();
        var adopted = store.equipment.adopt(store.bob, proposal.getMetadata().getName(),
            new ModelInput(null, proposal.getMetadata().getVersion(), RIG, null, "Portable",
                List.of(), null, null)).block();
        var editedFields = references.withSubject(fields("BG5XYZ", null, null, "原文自制电台"));
        var edited = references.prepare(qso, editedFields, "old:edit:3", "bob", AT.plusSeconds(10)).block();
        assertThat(edited.equipment().getFirst().modelId()).isNull();
        var oldProfileId = qso.getContactProfileId();
        qso.setSpec(new Qso.Spec("private-instance", "private-activity", editedFields, "alice", AT, "bob", AT.plusSeconds(10)));
        references.attach(qso, edited);
        references.complete(qso).block();
        assertThat(qso.getContactProfileId()).isNotEqualTo(oldProfileId);
        assertThat(store.profile(oldProfileId).getSpec().candidates()).noneMatch(item -> item.field() == Field.RIG);
        assertThat(store.profile(qso.getContactProfileId()).getSpec().candidates()).noneMatch(item -> item.field() == Field.RIG);
        var future = references.prepare(null, editedFields, "new:create", "alice", AT.plusSeconds(20)).block();
        assertThat(future.equipment().getFirst().modelId()).isEqualTo(adopted.id());
        var next = qso(editedFields);
        references.attach(next, future);
        references.complete(next).block();
        assertThat(store.profile(next.getContactProfileId()).getSpec().candidates()).filteredOn(item -> item.field() == Field.RIG)
            .singleElement().satisfies(item -> assertThat(item.modelId()).isEqualTo(adopted.id()));
        assertThat(qso.getSpec().fields().rig()).isEqualTo("原文自制电台");
    }

    @Test
    void clearingAnEquipmentFieldDropsItsCurrentClassificationWithoutWithdrawingOldProfileUsage() {
        var formal = store.model(RIG, "Formal radio");
        var initial = references.withSubject(fields("BG4ABC", null, null, formal.model()));
        var qso = qso(initial);
        references.attach(qso, references.prepare(null, initial, "qso:create", "alice", AT).block());
        references.complete(qso).block();
        String profileId = qso.getContactProfileId();
        var cleared = references.withSubject(fields("BG4ABC", null, null, null));
        var plan = references.prepare(qso, cleared, "qso:edit:3", "bob", AT.plusSeconds(1)).block();
        assertThat(plan.equipment()).isEmpty();
        references.attach(qso, plan);
        assertThat(qso.getEquipmentReferences()).isEmpty();
        references.complete(qso).block();
        assertThat(store.profile(profileId).getSpec().candidates()).filteredOn(item -> item.field() == Field.RIG)
            .singleElement().satisfies(item -> assertThat(item.modelId()).isEqualTo(formal.id()));
    }

    @Test
    void clearedCallAndSubjectKeepEquipmentProcessingWithoutCreatingOrChangingAnyProfile() {
        var formal = store.model(RIG, "Formal radio");
        var initial = references.withSubject(fields("BG4ABC", null, null, formal.model()));
        var qso = qso(initial);
        references.attach(qso, references.prepare(null, initial, "qso:create", "alice", AT).block());
        references.complete(qso).block();
        var originalProfileId = qso.getContactProfileId();
        var originalProfile = store.profile(originalProfileId).getSpec();
        var cleared = references.withSubject(QsoInput.validateHistorical(JsonUtils.jsonToObject(
            JsonUtils.objectToJson(Map.of("myRig", formal.model(), "rig", "未知原文设备", "qth", "仍有地点")),
            ApiModels.CreateQso.class)));
        assertThat(cleared.call()).isNull();
        assertThat(cleared.callSubject()).isNull();
        var plan = references.prepare(qso, cleared, "qso:edit:7", "alice", AT.plusSeconds(1)).block();
        assertThat(plan.subject()).isNull();
        assertThat(plan.equipment()).anySatisfy(item -> assertThat(item.modelId()).isEqualTo(formal.id()));
        qso.setSpec(new Qso.Spec("private-instance", "private-activity", cleared, "alice", AT, "alice", AT.plusSeconds(1)));
        references.attach(qso, plan);
        references.complete(qso).block();

        assertThat(qso.getContactProfileId()).isNull();
        assertThat(qso.getPendingReference()).isNull();
        assertThat(qso.getReferenceWarnings()).singleElement().asString().contains("未知型号未补入曾用");
        assertThat(qso.getSpec().fields()).isEqualTo(cleared);
        assertThat(store.profileRecords).hasSize(1).containsOnlyKeys(originalProfileId);
        assertThat(store.profile(originalProfileId).getSpec()).isEqualTo(originalProfile);
        assertThat(store.models.values()).anySatisfy(model -> {
            assertThat(model.getSpec().originalName()).isEqualTo("未知原文设备");
            assertThat(model.getSpec().review()).isEqualTo(com.bi1kbu.qsl.reference.EquipmentModel.Review.PENDING);
        });
    }

    @Test
    void failedCompletionKeepsFrozenPendingCommandAndRetryDoesNotChangePrivateFacts() {
        var fields = references.withSubject(fields("BG4ABC", null, null, "未知原文设备"));
        var qso = qso(fields);
        var plan = references.prepare(null, fields, "qso:create", "alice", AT).block();
        references.attach(qso, plan);
        store.failAudit = true;
        assertThatThrownBy(() -> references.complete(qso).block()).isInstanceOf(ResponseStatusException.class);
        assertThat(qso.getPendingReference()).isEqualTo(plan);
        assertThat(qso.getContactProfileId()).isNull();
        assertThat(qso.getSpec().fields()).isEqualTo(fields);
        store.failAudit = false;
        var completed = references.complete(qso).block();
        assertThat(completed).isSameAs(qso);
        assertThat(qso.getPendingReference()).isNull();
        assertThat(qso.getReferenceWarnings()).singleElement().asString().contains("未知型号未补入曾用");
        assertThat(qso.getSpec().fields()).isEqualTo(fields);
        assertThat(qso.getSpec().createdBy()).isEqualTo("alice");
        assertThat(qso.getSpec().createdAt()).isEqualTo(AT);
        assertThat(qso.getMetadata().getVersion()).isEqualTo(7L);
        assertThat(store.profile(qso.getContactProfileId()).getSpec().candidates()).noneMatch(item -> item.field() == Field.RIG);
        assertThat(store.events.values()).allSatisfy(event -> {
            assertThat(event.actor()).isEqualTo("alice");
            assertThat(event.occurredAt()).isEqualTo(AT);
        });
    }

    private static Qso qso(QsoFields fields) {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("private-qso"));
        qso.getMetadata().setVersion(7L);
        qso.setSpec(new Qso.Spec("private-instance", "private-activity", fields, "alice", AT, "alice", AT));
        return qso;
    }

    private static QsoFields fields(String call, String subject, String myRig, String rig) {
        return QsoInput.validate(new ApiModels.CreateQso(UUID.randomUUID().toString(), "2026-10-20", "12:34",
            "BI1KBU/P", call, "SSB", "20m", null, "我方地点", "OM89", "对方地点", null, "PM01",
            subject, myRig, null, null, "5", rig, null, null, "0", null));
    }
}
