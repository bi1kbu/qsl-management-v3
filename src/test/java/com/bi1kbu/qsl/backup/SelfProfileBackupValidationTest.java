package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.invitation.InvitationRegistration;
import com.bi1kbu.qsl.invitation.RegistrationInvitation;
import com.bi1kbu.qsl.reference.ProfileClaim;
import com.bi1kbu.qsl.reference.SharedProfile;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.infra.utils.JsonUtils;

class SelfProfileBackupValidationTest {
    @Test void acceptsInterruptedApprovalAndRegistrationStagesWithoutInventingCompletion() {
        var fixture = new SelfProfileBackupFixtures();
        fixture.claim.setPendingAudit(new AuditEvent("approval", SelfProfileBackupFixtures.AT, "reviewer", null,
            "ProfileClaim", "sample", "APPROVE", List.of()));
        validate(fixture);
        fixture.invitation.setRegistrationId(null); validate(fixture); // command saved before reservation
        fixture.invitation.setRegistrationId("sample"); fixture.completed(false); validate(fixture); // completed before invitation receipt
        fixture.completed(true); validate(fixture);
    }
    @Test void permitsRejectedCommandsReleasedFromInvitationAndUnknownWithCreationEvidence() {
        var fixture = new SelfProfileBackupFixtures(); fixture.invitation.setRegistrationId(null);
        fixture.registration.setState(InvitationRegistration.State.FAILED); fixture.registration.setCompletedAt(SelfProfileBackupFixtures.AT); validate(fixture);
        fixture.registration.setState(InvitationRegistration.State.UNKNOWN); fixture.registration.setCompletedAt(null);
        fixture.registration.setUserCreatedAt(SelfProfileBackupFixtures.AT); validate(fixture);
    }

    @Test void countsCompletedRegistrationsOnlyAfterTheirReservationIsReleased() {
        var fixture = new SelfProfileBackupFixtures(); fixture.completed(true);
        var invitation = fixture.invitation;
        var spec = invitation.getSpec();
        invitation.setSpec(new RegistrationInvitation.Spec(spec.sponsor(), spec.tokenDigest(), spec.issueRequestId(),
            spec.createdAt(), spec.expiresAt(), 2));
        invitation.setCompletedUses(1);
        invitation.setRegistrationId(null);
        validate(fixture);

        var pending = new InvitationRegistration();
        pending.setMetadata(RequestIdentity.metadata("pending"));
        pending.setSpec(new InvitationRegistration.Spec("sample", "33333333-3333-4333-8333-333333333333",
            "another-invited", "a".repeat(64), SelfProfileBackupFixtures.AT, null));
        pending.setState(InvitationRegistration.State.COMPLETED);
        pending.setUserCreatedAt(SelfProfileBackupFixtures.AT.plusSeconds(3));
        pending.setCompletedAt(SelfProfileBackupFixtures.AT.plusSeconds(4));
        invitation.setRegistrationId("pending");
        var validator = new SelfProfileBackupValidation();
        fixture.all().forEach(validator::accept); validator.accept(pending); validator.finish();

        invitation.setRegistrationId(null);
        assertThatThrownBy(validator::finish).hasMessageContaining("使用次数与已计入的注册结果不一致");
        invitation.setCompletedUses(2);
        invitation.setUsedBy(pending.getSpec().username());
        invitation.setUsedAt(pending.getCompletedAt());
        validator.finish();
    }
    @Test void softDeletedProfileRemainsHistoricalReferenceButMissingOrDifferentSubjectDoesNot() {
        var fixture = new SelfProfileBackupFixtures(); var spec = fixture.profile.getSpec();
        fixture.profile.setSpec(new SharedProfile.Spec(spec.subject(), spec.note(), spec.email(), true, spec.candidates(), spec.addresses(), spec.defaultAddressId(),
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt())); validate(fixture);
        fixture.claim.setProfileId("missing");
        assertThatThrownBy(() -> validate(fixture)).hasMessageContaining("关联档案缺失");
    }
    @Test void duplicateApprovedSubjectIsRejectedEvenWhenOneAuditIsPending() {
        var fixture = new SelfProfileBackupFixtures(); var validator = new SelfProfileBackupValidation(); fixture.all().forEach(validator::accept);
        var other = JsonUtils.jsonToObject(JsonUtils.objectToJson(fixture.claim), ProfileClaim.class); other.setMetadata(RequestIdentity.metadata("other"));
        other.setSpec(new ProfileClaim.Spec(new Account("other", SelfProfileBackupFixtures.AT), "BI1KBU", "d".repeat(64), null, SelfProfileBackupFixtures.AT));
        other.setPendingAudit(new AuditEvent("pending", SelfProfileBackupFixtures.AT, "reviewer", null, "ProfileClaim", "other", "APPROVE", List.of()));
        assertThatThrownBy(() -> validator.accept(other)).hasMessageContaining("多个有效认领");
    }
    @ParameterizedTest @ValueSource(strings = {"identity", "digest", "reservation", "completed", "used", "audit"})
    void rejectsMissingIdentityBrokenLinksAndInconsistentReceipts(String invalid) {
        var fixture = new SelfProfileBackupFixtures();
        switch (invalid) {
            case "identity" -> fixture.claim.setSpec(new ProfileClaim.Spec(new Account("owner", null), "BI1KBU", "a".repeat(64), null, SelfProfileBackupFixtures.AT));
            case "digest" -> fixture.invitation.setSpec(new com.bi1kbu.qsl.invitation.RegistrationInvitation.Spec(new Account("owner", SelfProfileBackupFixtures.AT), "bearer-code", "11111111-1111-4111-8111-111111111111", SelfProfileBackupFixtures.AT, SelfProfileBackupFixtures.AT.plusSeconds(1)));
            case "reservation" -> fixture.invitation.setRegistrationId("missing");
            case "completed" -> fixture.registration.setState(InvitationRegistration.State.COMPLETED);
            case "used" -> { fixture.completed(true); fixture.invitation.setUsedBy("another-user"); }
            case "audit" -> fixture.claim.setPendingAudit(new AuditEvent("pending", SelfProfileBackupFixtures.AT, "reviewer", null, "SharedProfile", "sample", "APPROVE", List.of()));
            default -> throw new AssertionError(invalid);
        }
        assertThatThrownBy(() -> validate(fixture)).isInstanceOf(ResponseStatusException.class);
    }
    private static void validate(SelfProfileBackupFixtures fixture) {
        var validator = new SelfProfileBackupValidation(); fixture.all().forEach(validator::accept); validator.finish();
    }
}
