package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.invitation.InvitationRegistration;
import com.bi1kbu.qsl.invitation.InvitationRevocationCommand;
import com.bi1kbu.qsl.invitation.RegistrationInvitation;
import run.halo.app.extension.Extension;

/** Restore preserves sponsorship evidence but never recreates an account or revives an unused bearer code. */
final class InvitationRestore {
    private InvitationRestore() { }
    static void normalize(Extension value, BackupJob job) {
        if (value instanceof InvitationRevocationCommand command) {
            command.archiveAfterRestore("备份恢复已统一使未用邀请码失效，不在目标站重放原账号治理");
        }
        if (value instanceof RegistrationInvitation invitation && invitation.getUsedAt() == null && invitation.getRevokedAt() == null) {
            invitation.setRevokedAt(job.getSpec().createdAt());
            invitation.setRevokedReason("备份恢复后邀请码失效");
            invitation.setBusinessRevision(RequestIdentity.digest("restore-invitation", job.getMetadata().getName(), invitation.getBusinessRevision()));
        }
        if (value instanceof InvitationRegistration registration && registration.getState() == InvitationRegistration.State.STARTED) {
            registration.setState(InvitationRegistration.State.UNKNOWN);
            registration.setReason("备份恢复前注册结果未确认；未重新注册，请人工核对原请求及账号创建证明");
        }
    }
}
