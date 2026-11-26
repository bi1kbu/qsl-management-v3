package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import run.halo.app.infra.utils.JsonUtils;

class SelfProfileServiceTest extends ProfileClaimFixture {
    @Test void approvedNormalAccountCanEditAllowedDataButCannotAddressAnotherClaimOrEquipmentCandidate() {
        var shared = profile("existing", "BI1KBU", false);
        shared.setSpec(new SharedProfile.Spec("BI1KBU", "后台内部说明", "original@example.test", false,
            List.of(new SharedProfile.Candidate("rig", SharedProfile.Field.RIG, "IC-7300", "model", "私密来源", false, "manager", NOW, "manager", NOW),
                new SharedProfile.Candidate("qth", SharedProfile.Field.QTH, "北京", null, "内部来源", false, "manager", NOW, "manager", NOW)),
            List.of(new SharedProfile.Address("address", "收件人", "中国", "通信地址", "100000", "123", "address@example.test", "投递说明",
                "地址内部来源", NOW, false, "manager", NOW, "manager", NOW)), "address", "manager", NOW, "manager", NOW));
        objects.put("existing", copy(shared)); var approved = approve(apply(alice, "BI1KBU"));
        var view = self.get(alice, approved.claimId()).block();
        assertThat(view.candidates()).extracting(SelfProfileModels.Candidate::field).containsExactly(SharedProfile.Field.QTH);
        assertThat(JsonUtils.objectToJson(view)).doesNotContain("note", "source", "verifiedAt", "createdBy", "updatedBy", "modelId", "IC-7300", "私密来源");
        var changed = self.email(alice, approved.claimId(), new SelfProfileModels.Email(view.version(), "new@example.test")).block();
        assertThat(changed.email()).isEqualTo("new@example.test");
        assertThat(((SharedProfile) objects.get("existing")).getSpec().note()).isEqualTo("后台内部说明");
        assertThatThrownBy(() -> self.get(bob, approved.claimId()).block()).hasMessageContaining("404");
        assertThatThrownBy(() -> self.candidate(alice, approved.claimId(), "rig", new SelfProfileModels.CandidateInput(changed.version(), null, "Other")).block()).hasMessageContaining("400");
        assertThatThrownBy(() -> self.candidateState(alice, approved.claimId(), "rig", new ReferenceModels.State(changed.version(), true)).block()).hasMessageContaining("400");
        assertThat(((SharedProfile) objects.get("existing")).getSpec().candidates().getFirst().value()).isEqualTo("IC-7300");
    }
    @Test void contactWritesPreserveSnapshotsAndAuditFailuresBlockFurtherWritesUntilRecovered() {
        var approved = approve(apply(alice, "BI1KBU")); var view = self.get(alice, approved.claimId()).block();
        failAuditAction = "MANUAL_UPDATE";
        assertThatThrownBy(() -> self.email(alice, approved.claimId(), new SelfProfileModels.Email(view.version(), "new@example.test")).block()).hasMessageContaining("503");
        var pending = self.get(alice, approved.claimId()).block(); assertThat(pending.email()).isEqualTo("new@example.test"); assertThat(pending.auditPending()).isTrue();
        assertThatThrownBy(() -> self.email(alice, approved.claimId(), new SelfProfileModels.Email(pending.version(), "other@example.test")).block()).hasMessageContaining("409");
        failAuditAction = null;
        assertThat(self.retryAudit(alice, approved.claimId()).block().auditPending()).isFalse();
        assertThat(events.values()).filteredOn(event -> "SharedProfile".equals(event.resource())).extracting(event -> event.actor()).contains("alice");
        assertThat(objects.values()).allMatch(value -> value instanceof SharedProfile || value instanceof ProfileClaim || value instanceof SelfProfileSettings || value instanceof run.halo.app.core.extension.User);
    }
    @Test void approvedClaimCannotMaintainSoftDeletedProfile() {
        var approved = approve(apply(alice, "BI1KBU")); var shared = (SharedProfile) objects.get(approved.profileId()); var old = shared.getSpec();
        shared.setSpec(new SharedProfile.Spec(old.subject(), old.note(), old.email(), true, old.candidates(), old.addresses(), old.defaultAddressId(), old.createdBy(), old.createdAt(), old.updatedBy(), old.updatedAt()));
        assertThatThrownBy(() -> self.get(alice, approved.claimId()).block()).hasMessageContaining("403");
        assertThat(claims.hasApproved(alice).block()).isFalse();
    }
}
