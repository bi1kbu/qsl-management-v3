package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.invitation.InvitationRegistration;
import org.junit.jupiter.api.Test;
import run.halo.app.infra.utils.JsonUtils;

class InvitationRestoreTest {
    @Test void unusedCodeIsPermanentlyRevokedAndInterruptedRegistrationBecomesUnknownIdempotently() {
        var fixture = new SelfProfileBackupFixtures(); var spec = fixture.invitation.getSpec(); var command = fixture.registration.getSpec();
        var job = job(); InvitationRestore.normalize(fixture.invitation, job); InvitationRestore.normalize(fixture.registration, job);
        assertThat(fixture.invitation.getRevokedAt()).isEqualTo(job.getSpec().createdAt());
        assertThat(fixture.invitation.getRevokedReason()).contains("恢复后邀请码失效");
        assertThat(fixture.invitation.getSpec()).isEqualTo(spec); assertThat(fixture.invitation.getRegistrationId()).isEqualTo("sample");
        assertThat(fixture.registration.getState()).isEqualTo(InvitationRegistration.State.UNKNOWN);
        assertThat(fixture.registration.getSpec()).isEqualTo(command); assertThat(fixture.registration.getUserCreatedAt()).isNull();
        String once = JsonUtils.objectToJson(fixture.invitation) + JsonUtils.objectToJson(fixture.registration);
        InvitationRestore.normalize(fixture.invitation, job); InvitationRestore.normalize(fixture.registration, job);
        assertThat(JsonUtils.objectToJson(fixture.invitation) + JsonUtils.objectToJson(fixture.registration)).isEqualTo(once);
    }
    @Test void usedHistoryAndPreviouslyRevokedReasonRemainUnchanged() {
        var fixture = new SelfProfileBackupFixtures(); fixture.completed(true);
        String before = JsonUtils.objectToJson(fixture.invitation) + JsonUtils.objectToJson(fixture.registration);
        InvitationRestore.normalize(fixture.invitation, job()); InvitationRestore.normalize(fixture.registration, job());
        assertThat(JsonUtils.objectToJson(fixture.invitation) + JsonUtils.objectToJson(fixture.registration)).isEqualTo(before);
        fixture.invitation.setUsedBy(null); fixture.invitation.setUsedAt(null); fixture.invitation.setRevokedAt(SelfProfileBackupFixtures.AT);
        fixture.invitation.setRevokedReason("原撤销原因"); String revoked = JsonUtils.objectToJson(fixture.invitation);
        InvitationRestore.normalize(fixture.invitation, job()); assertThat(JsonUtils.objectToJson(fixture.invitation)).isEqualTo(revoked);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(com.bi1kbu.qsl.invitation.InvitationRevocationCommand.State.class)
    void restoredRevocationHistoryCannotReexecuteAndRetainsUnwrittenSourceAudit(
        com.bi1kbu.qsl.invitation.InvitationRevocationCommand.State state) {
        var fixture = new SelfProfileBackupFixtures(); var command = fixture.revocation; command.setState(state);
        if (state == com.bi1kbu.qsl.invitation.InvitationRevocationCommand.State.COMPLETED) { command.setCompletedAt(SelfProfileBackupFixtures.AT); }
        var sourceAudit = new com.bi1kbu.qsl.audit.AuditEvent("source-event", SelfProfileBackupFixtures.AT, "admin", null,
            "InvitationRevocationCommand", "sample", "COMPLETE", java.util.List.of());
        command.setPendingAudit(sourceAudit);
        var spec = command.getSpec(); InvitationRestore.normalize(command, job());
        assertThat(command.getState()).isEqualTo(state == com.bi1kbu.qsl.invitation.InvitationRevocationCommand.State.COMPLETED
            ? state : com.bi1kbu.qsl.invitation.InvitationRevocationCommand.State.ARCHIVED);
        assertThat(command.getSpec()).isEqualTo(spec); assertThat(command.getPendingAudit()).isNull();
        assertThat(command.getSourcePendingAudit()).isEqualTo(sourceAudit);
        String once = JsonUtils.objectToJson(command); InvitationRestore.normalize(command, job());
        assertThat(JsonUtils.objectToJson(command)).isEqualTo(once);
    }
    private static BackupJob job() {
        var value = new BackupJob(); value.setMetadata(RequestIdentity.metadata("restore"));
        value.setSpec(new BackupJob.Spec(BackupJob.Kind.RESTORE, "admin", SelfProfileBackupFixtures.AT, SelfProfileBackupFixtures.AT.plusSeconds(3600)));
        return value;
    }
}
