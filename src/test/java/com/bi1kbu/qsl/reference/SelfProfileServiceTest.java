package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static com.bi1kbu.qsl.reference.SharedProfile.ReceivingMethod.*;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.util.List;
import org.junit.jupiter.api.Test;
import run.halo.app.infra.utils.JsonUtils;

class SelfProfileServiceTest extends ProfileClaimFixture {
    @Test void receivingSelectionRetainsAddressesAndOnlyFillsMissingContactFields() {
        var claim = approve(apply(alice, "BI1KBU"));
        var view = self.get(alice, claim.claimId()).block();
        var contact = self.contact(alice, claim.claimId(), new SelfProfileModels.Contact(view.version(), null, "owner@example.test")).block();
        var postal = new SelfProfileModels.PostalAddress("收件人", null, "北京市海淀区", "通信地址", null, "123456", "post@example.test", null);
        var direct = self.receiving(alice, claim.claimId(), new SelfProfileModels.Receiving(contact.version(), DIRECT, null, null, postal)).block();
        assertThat(direct.phone()).isEqualTo("123456");
        assertThat(direct.email()).isEqualTo("owner@example.test");
        assertThat(direct.addresses()).singleElement().satisfies(address -> {
            assertThat(address.id()).isEqualTo(direct.defaultAddressId());
            assertThat(address.addressLine1()).isEqualTo("北京市海淀区");
            assertThat(address.addressLine2()).isEqualTo("通信地址");
            assertThat(address.email()).isEqualTo("post@example.test");
        });
        var noPostal = self.receiving(alice, claim.claimId(), new SelfProfileModels.Receiving(direct.version(), EQSL, null, null, null)).block();
        assertThat(noPostal.receivingMethod()).isEqualTo(EQSL);
        assertThat(noPostal.addresses()).isEqualTo(direct.addresses());
        assertThatThrownBy(() -> self.receiving(alice, claim.claimId(),
            new SelfProfileModels.Receiving(noPostal.version(), NONE, null, null, postal)).block()).hasMessageContaining("400");
        var retained = self.receiving(alice, claim.claimId(), new SelfProfileModels.Receiving(noPostal.version(), DIRECT,
            direct.defaultAddressId(), null, null)).block();
        assertThat(retained.addresses()).isEqualTo(direct.addresses());
        assertThat(retained.defaultAddressId()).isEqualTo(direct.defaultAddressId());
    }

    @Test void selectingBureauRequiresAnAvailableDirectoryEntryAndTheOwnersClaim() {
        var claim = approve(apply(alice, "BI1KBU"));
        var view = self.get(alice, claim.claimId()).block();
        assertThatThrownBy(() -> self.receiving(alice, claim.claimId(),
            new SelfProfileModels.Receiving(view.version(), BURO, null, "test-bureau", null)).block()).hasMessageContaining("400");
        var bureau = new Bureau();
        bureau.setMetadata(RequestIdentity.metadata("test-bureau"));
        bureau.setSpec(new Bureau.Spec("示例卡片局", "中国", "收件人", "北京市海淀区", "通信地址", null, null, null, null,
            null, null, true, false, "manager", NOW, "manager", NOW));
        objects.put("test-bureau", bureau);
        var input = new SelfProfileModels.Receiving(view.version(), BURO, null, "test-bureau", null);
        assertThatThrownBy(() -> self.receiving(bob, claim.claimId(), input).block()).hasMessageContaining("404");
        var preferred = self.receiving(alice, claim.claimId(), input).block();
        assertThat(preferred.receivingMethod()).isEqualTo(BURO);
        assertThat(preferred.receivingBureauName()).isEqualTo("示例卡片局");
        assertThat(preferred.addresses()).isEmpty();
        objects.remove("test-bureau");
        var unavailable = self.get(alice, claim.claimId()).block();
        assertThat(unavailable.receivingBureauId()).isEqualTo("test-bureau");
        assertThat(unavailable.receivingBureauName()).isNull();
    }
    @Test void approvedNormalAccountCanEditAllowedDataButCannotAddressAnotherClaimOrEquipmentCandidate() {
        var shared = profile("existing", "BI1KBU", false);
        shared.setSpec(new SharedProfile.Spec("BI1KBU", "后台内部说明", "original@example.test", false,
            List.of(new SharedProfile.Candidate("rig", SharedProfile.Field.RIG, "IC-7300", "model", "私密来源", false, "manager", NOW, "manager", NOW),
                new SharedProfile.Candidate("qth", SharedProfile.Field.QTH, "北京", null, "内部来源", false, "manager", NOW, "manager", NOW)),
            List.of(new SharedProfile.Address("address", "收件人", "中国", "北京市海淀区", "通信地址", "100000", "123", "address@example.test", "投递说明",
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
