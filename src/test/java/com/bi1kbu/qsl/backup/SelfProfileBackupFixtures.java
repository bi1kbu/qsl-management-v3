package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.invitation.InvitationRegistration;
import com.bi1kbu.qsl.invitation.InvitationRevocationCommand;
import com.bi1kbu.qsl.invitation.RegistrationInvitation;
import com.bi1kbu.qsl.reference.ProfileClaim;
import com.bi1kbu.qsl.reference.SelfProfileSettings;
import com.bi1kbu.qsl.reference.SharedProfile;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.Extension;

final class SelfProfileBackupFixtures {
    static final Instant AT = Instant.parse("2026-11-24T00:00:00Z");
    final SharedProfile profile = new SharedProfile();
    final ProfileClaim claim = new ProfileClaim();
    final SelfProfileSettings settings = new SelfProfileSettings();
    final RegistrationInvitation invitation = new RegistrationInvitation();
    final InvitationRegistration registration = new InvitationRegistration();
    final InvitationRevocationCommand revocation = new InvitationRevocationCommand();
    SelfProfileBackupFixtures() {
        profile.setMetadata(RequestIdentity.metadata("sample"));
        profile.setSpec(new SharedProfile.Spec("BI1KBU", "内部资料", "owner@example.test", false, List.of(), List.of(), null, "operator", AT, "operator", AT));
        claim.setMetadata(RequestIdentity.metadata("sample"));
        claim.setSpec(new ProfileClaim.Spec(new Account("owner", AT), "BI1KBU", RequestIdentity.digest("claim"), "申请说明", AT));
        claim.setState(ProfileClaim.State.APPROVED); claim.setBusinessRevision("claim-revision"); claim.setProfileId("sample");
        claim.setReviewedBy("reviewer"); claim.setReviewedAt(AT); claim.setReviewReason("已核实");
        settings.setMetadata(RequestIdentity.metadata(SelfProfileSettings.NAME));
        settings.setSpec(new SelfProfileSettings.Spec("review@example.test", "admin", AT));
        invitation.setMetadata(RequestIdentity.metadata("sample")); invitation.setBusinessRevision("invitation-revision");
        invitation.setSpec(new RegistrationInvitation.Spec(new Account("owner", AT), "b".repeat(64),
            "11111111-1111-4111-8111-111111111111", AT, AT.plusSeconds(604800))); invitation.setRegistrationId("sample");
        registration.setMetadata(RequestIdentity.metadata("sample")); registration.setState(InvitationRegistration.State.STARTED);
        registration.setSpec(new InvitationRegistration.Spec("sample", "22222222-2222-4222-8222-222222222222", "invited", "c".repeat(64), AT, null));
        revocation.setMetadata(RequestIdentity.metadata("sample")); revocation.setState(InvitationRevocationCommand.State.PENDING);
        revocation.setSpec(new InvitationRevocationCommand.Spec(new Account("owner", AT), InvitationRevocationCommand.Source.ACCOUNT_DISABLED,
            "user-version-event", "d".repeat(64), AT, "账号停用", null, AT));
    }
    void completed(boolean concluded) {
        registration.setState(InvitationRegistration.State.COMPLETED); registration.setUserCreatedAt(AT.plusSeconds(1)); registration.setCompletedAt(AT.plusSeconds(2));
        if (concluded) { invitation.setUsedBy("invited"); invitation.setUsedAt(registration.getCompletedAt()); }
    }
    List<Extension> all() { return List.of(profile, claim, settings, invitation, registration, revocation); }
}
