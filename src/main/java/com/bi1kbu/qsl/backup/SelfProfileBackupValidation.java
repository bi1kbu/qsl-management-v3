package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.invitation.InvitationRegistration;
import com.bi1kbu.qsl.invitation.InvitationRevocationCommand;
import com.bi1kbu.qsl.invitation.RegistrationInvitation;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.reference.ProfileClaim;
import com.bi1kbu.qsl.reference.ReferenceText;
import com.bi1kbu.qsl.reference.SelfProfileSettings;
import com.bi1kbu.qsl.reference.SharedProfile;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.extension.Extension;

/** Validates stored facts and links without deciding whether an account may retain a restored claim. */
final class SelfProfileBackupValidation {
    private final Map<String, SharedProfile> profiles = new HashMap<>();
    private final Map<String, ProfileClaim> claims = new HashMap<>();
    private final Map<String, RegistrationInvitation> invitations = new HashMap<>();
    private final Map<String, InvitationRegistration> registrations = new HashMap<>();
    private final Map<String, String> activeSubjects = new HashMap<>();
    private final Map<String, String> reservedCallsigns = new HashMap<>();
    private final Map<String, String> digests = new HashMap<>();

    void accept(Extension value) {
        String id = value.getMetadata().getName();
        if (value instanceof SharedProfile profile) { profiles.put(id, profile); }
        if (value instanceof ProfileClaim claim) {
            var spec = claim.getSpec();
            require(spec != null && spec.createdAt() != null && claim.getState() != null, "认领申请缺少状态或创建资料");
            account(spec.account()); subject(spec.subject()); digest(spec.requestDigest());
            require(text(claim.getBusinessRevision()), "认领申请缺少业务修订标识");
            limited(spec.reason(), 2000); limited(claim.getReviewReason(), 2000);
            if (claim.getState() != ProfileClaim.State.PENDING) {
                require(text(claim.getReviewedBy()) && claim.getReviewedAt() != null, "认领申请缺少审核事实");
            }
            if (claim.getState() == ProfileClaim.State.APPROVED || claim.getState() == ProfileClaim.State.REVOKED) {
                require(text(claim.getProfileId()), "已批准或撤销的认领缺少关联档案");
            }
            if (claim.getState() == ProfileClaim.State.APPROVED) {
                require(activeSubjects.putIfAbsent(spec.subject(), id) == null, "备份中存在同呼号的多个有效认领");
            }
            var receipt = claim.getDecisionReceipt();
            if (receipt != null) {
                require(receipt.version() != null && receipt.version() >= 0 && text(receipt.businessRevision())
                    && receipt.state() != null && receipt.state() != ProfileClaim.State.PENDING, "认领审核回执无效");
                account(receipt.reviewer()); limited(receipt.reason(), 2000);
            }
            audit(claim.getPendingAudit(), "ProfileClaim", id); claims.put(id, claim);
        }
        if (value instanceof SelfProfileSettings settings) {
            var spec = settings.getSpec();
            require(SelfProfileSettings.NAME.equals(id) && spec != null && spec.updatedAt() != null && text(spec.updatedBy()) && text(spec.reviewEmail()), "认领审核邮箱设置无效");
            try { require(Objects.equals(spec.reviewEmail(), ReferenceText.email(spec.reviewEmail())), "审核邮箱未规范保存"); }
            catch (ResponseStatusException invalid) { throw invalid("认领审核邮箱无效"); }
            audit(settings.getPendingAudit(), "SelfProfileSettings", id);
        }
        if (value instanceof RegistrationInvitation invitation) {
            var spec = invitation.getSpec();
            require(spec != null && spec.createdAt() != null && spec.expiresAt() != null && spec.expiresAt().isAfter(spec.createdAt()), "邀请码缺少有效时间");
            account(spec.sponsor()); digest(spec.tokenDigest()); requestId(spec.issueRequestId());
            require(text(invitation.getBusinessRevision()), "邀请码缺少业务修订标识");
            require(digests.putIfAbsent(spec.tokenDigest(), id) == null, "备份中邀请码摘要重复");
            require((invitation.getUsedAt() == null) == (invitation.getUsedBy() == null), "邀请码使用事实不完整");
            int used = invitation.usedCount();
            require(spec.useLimit() > 0 && used >= 0 && used <= spec.useLimit(), "邀请码使用次数无效");
            require(used == 0 ? invitation.getUsedAt() == null : invitation.getUsedAt() != null && text(invitation.getUsedBy()),
                "邀请码使用次数与登记事实不一致");
            limited(invitation.getRevokedReason(), 2000); audit(invitation.getPendingAudit(), "RegistrationInvitation", id);
            invitations.put(id, invitation);
        }
        if (value instanceof InvitationRegistration registration) {
            var spec = registration.getSpec();
            require(spec != null && text(spec.invitationId()) && text(spec.username()) && spec.startedAt() != null && registration.getState() != null, "邀请注册命令不完整");
            requestId(spec.requestId()); digest(spec.inputDigest()); limited(registration.getReason(), 2000);
            if (spec.callsign() != null) { subject(spec.callsign()); }
            if (registration.reservedCallsign() != null) {
                require(reservedCallsigns.putIfAbsent(spec.callsign(), id) == null, "备份中存在同呼号的多个未完成邀请注册");
            }
            if (registration.getState() == InvitationRegistration.State.CLAIM_PENDING) {
                require(spec.callsign() != null && registration.getUserCreatedAt() != null, "邀请注册待认领记录缺少账号身份或呼号");
            }
            if (registration.getState() == InvitationRegistration.State.COMPLETED) {
                require(registration.getCompletedAt() != null && registration.getUserCreatedAt() != null, "邀请注册完成记录缺少账号身份或完成时间");
            }
            if (registration.getState() == InvitationRegistration.State.FAILED) {
                require(registration.getCompletedAt() != null && registration.getUserCreatedAt() == null, "注册失败记录存在矛盾的账号事实");
            }
            registrations.put(id, registration);
        }
        if (value instanceof InvitationRevocationCommand command) {
            var spec = command.getSpec();
            require(spec != null && spec.source() != null && text(spec.requestKey()) && spec.cutoff() != null
                && spec.createdAt() != null && command.getState() != null, "邀请码撤销命令缺少来源或时间事实");
            account(spec.account()); digest(spec.requestDigest()); limited(spec.reason(), 2000); limited(command.getError(), 2000);
            if (spec.source() == InvitationRevocationCommand.Source.MANUAL || spec.actor() != null) { account(spec.actor()); }
            if (command.getContinuedBy() != null) { account(command.getContinuedBy()); }
            if (command.getState() == InvitationRevocationCommand.State.COMPLETED) {
                require(command.getCompletedAt() != null, "邀请码撤销命令缺少完成时间");
            }
            audit(command.getPendingAudit(), "InvitationRevocationCommand", id);
            audit(command.getSourcePendingAudit(), "InvitationRevocationCommand", id);
            if (command.getSourcePendingAudit() != null) {
                require(command.getPendingAudit() == null && (command.getState() == InvitationRevocationCommand.State.ARCHIVED
                    || command.getState() == InvitationRevocationCommand.State.COMPLETED), "归档命令的源端待补审计不得成为目标待办");
            }
        }
    }
    void finish() {
        for (var claim : claims.values()) {
            if (claim.getProfileId() == null) { continue; }
            var profile = profiles.get(claim.getProfileId());
            require(profile != null && profile.getSpec() != null && Objects.equals(profile.getSpec().subject(), claim.getSpec().subject()), "认领关联档案缺失或主体不一致");
        }
        var completedUses = new HashMap<String, List<InvitationRegistration>>();
        for (var registration : registrations.values()) {
            var invitation = invitations.get(registration.getSpec().invitationId());
            require(invitation != null, "邀请注册命令缺少原邀请码记录");
            if (registration.getState() == InvitationRegistration.State.COMPLETED) {
                // Legacy single-use codes held the completed registration in the same field as a reservation.
                boolean stillReserved = registration.getMetadata().getName().equals(invitation.getRegistrationId())
                    && !legacyUse(invitation);
                if (!stillReserved) {
                    completedUses.computeIfAbsent(registration.getSpec().invitationId(), ignored -> new ArrayList<>()).add(registration);
                }
            }
        }
        for (var invitation : invitations.values()) {
            String id = invitation.getMetadata().getName();
            if (invitation.getRegistrationId() != null || legacyUse(invitation)) {
                var reserved = registrations.get(invitation.getRegistrationId());
                require(reserved != null && id.equals(reserved.getSpec().invitationId()), "邀请码注册关联缺失或相互不一致");
                if (legacyUse(invitation)) {
                    require(reserved.getState() == InvitationRegistration.State.COMPLETED && matchesUse(invitation, reserved),
                        "邀请码担保历史与注册结果不一致");
                }
            }
            var uses = completedUses.getOrDefault(id, List.of());
            require(invitation.usedCount() == uses.size(), "邀请码使用次数与已计入的注册结果不一致");
            if (invitation.getUsedAt() != null) {
                require(uses.stream().anyMatch(registration -> matchesUse(invitation, registration)), "邀请码担保历史与注册结果不一致");
            }
        }
    }
    private static boolean legacyUse(RegistrationInvitation invitation) {
        return invitation.getCompletedUses() == null && invitation.getUsedAt() != null;
    }
    private static boolean matchesUse(RegistrationInvitation invitation, InvitationRegistration registration) {
        return invitation.getUsedBy().equals(registration.getSpec().username()) && invitation.getUsedAt().equals(registration.getCompletedAt());
    }
    private static void subject(String value) {
        try { require(text(value) && value.equals(CallsignSubject.resolve(value, value)), "认领呼号主体无效"); }
        catch (ResponseStatusException invalid) { throw invalid("认领呼号主体无效"); }
    }
    private static void account(Account value) { require(value != null && text(value.username()) && value.createdAt() != null, "认领或担保记录缺少账号身份"); }
    private static void digest(String value) { require(value != null && value.matches("[a-f0-9]{64}"), "认领或邀请记录摘要无效"); }
    private static void requestId(String value) {
        try { require(value != null && UUID.fromString(value).toString().equals(value), "邀请请求编号无效"); }
        catch (IllegalArgumentException invalid) { throw invalid("邀请请求编号无效"); }
    }
    private static void audit(AuditEvent event, String resource, String id) {
        if (event != null) { require(resource.equals(event.resource()) && id.equals(event.objectId()) && text(event.id()) && event.occurredAt() != null, "待补审计与所属资料不一致"); }
    }
    private static void limited(String value, int max) { require(value == null || value.length() <= max, "认领或邀请文字超过长度限制"); }
    private static boolean text(String value) { return value != null && !value.isBlank(); }
    private static void require(boolean condition, String message) { if (!condition) { throw invalid(message); } }
    private static ResponseStatusException invalid(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
