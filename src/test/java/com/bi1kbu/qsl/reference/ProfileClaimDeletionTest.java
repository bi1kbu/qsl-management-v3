package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.invitation.RegistrationInvitation;
import com.bi1kbu.qsl.reference.ReferenceModels.State;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProfileClaimDeletionTest extends ProfileClaimFixture {
    private final Actor admin = new Actor("manager", false, true, true);
    private final Actor root = new Actor("root", true, true, true);

    @Test void ordinaryAdminCannotDeleteClaimedProfileAndSuperDeletionReleasesItsClaim() {
        var claim = approve(apply(alice, "BI1KBU")); var invitation = invitation();
        var profile = profiles.get(admin, claim.profileId()).block();
        assertThat(profile.claimed()).isTrue(); assertThat(profile.canDelete()).isFalse();
        assertThatThrownBy(() -> profiles.state(admin, profile.id(), new State(profile.version(), true)).block()).hasMessageContaining("403");
        assertThat(((SharedProfile) objects.get(profile.id())).getSpec().deleted()).isFalse();
        var deleted = profiles.state(root, profile.id(), new State(profile.version(), true)).block();
        assertThat(deleted.deleted()).isTrue(); assertThat(deleted.claimed()).isFalse(); assertThat(deleted.auditPending()).isFalse();
        assertThat(((ProfileClaim) objects.get(claim.claimId())).getState()).isEqualTo(ProfileClaim.State.REVOKED);
        assertThat(((RegistrationInvitation) objects.get(invitation.getMetadata().getName())).getRevokedAt()).isNotNull();
        assertThatThrownBy(() -> self.get(alice, claim.claimId()).block()).hasMessageContaining("403");
        var restored = profiles.state(admin, profile.id(), new State(deleted.version(), false)).block();
        assertThat(restored.claimed()).isFalse(); assertThat(restored.canDelete()).isTrue();
        assertThat(claims.hasApproved(alice).block()).isFalse();
    }

    @Test void deletingOneOfSeveralApprovedProfilesDoesNotRevokeUnusedInvitations() {
        var claim = approve(apply(alice, "BI1KBU")); approve(apply(alice, "BG2ABC")); var invitation = invitation();
        var profile = profiles.get(root, claim.profileId()).block();
        profiles.state(root, profile.id(), new State(profile.version(), true)).block();
        assertThat(claims.hasApproved(alice).block()).isTrue();
        assertThat(((RegistrationInvitation) objects.get(invitation.getMetadata().getName())).getRevokedAt()).isNull();
    }

    @ParameterizedTest @ValueSource(strings = {"REVOKE", "REVOKE_ELIGIBILITY", "SOFT_DELETE_CLAIMED"})
    void failedReleaseOrAuditRetainsDeletionProgressAndOnlySuperCanFinishIt(String action) {
        var claim = approve(apply(alice, "BI1KBU")); var invitation = invitation();
        var before = profiles.get(root, claim.profileId()).block(); failAuditAction = action;
        assertThatThrownBy(() -> profiles.state(root, before.id(), new State(before.version(), true)).block()).hasMessageContaining("503");
        var pending = profiles.get(admin, before.id()).block();
        assertThat(pending.deleted()).isTrue(); assertThat(pending.auditPending()).isTrue(); assertThat(pending.canRetryAudit()).isFalse();
        assertThat(profiles.get(root, before.id()).block().canRetryAudit()).isTrue();
        assertThatThrownBy(() -> profiles.retryAudit(admin, before.id()).block()).hasMessageContaining("403");
        assertThatThrownBy(() -> profiles.state(admin, before.id(), new State(pending.version(), false)).block()).hasMessageContaining("409");
        failAuditAction = null;
        var finished = profiles.retryAudit(root, before.id()).block();
        assertThat(finished.auditPending()).isFalse(); assertThat(finished.claimed()).isFalse();
        assertThat(((ProfileClaim) objects.get(claim.claimId())).getPendingAudit()).isNull();
        assertThat(((RegistrationInvitation) objects.get(invitation.getMetadata().getName())).getPendingAudit()).isNull();
        assertThat(((RegistrationInvitation) objects.get(invitation.getMetadata().getName())).getRevokedAt()).isNotNull();
        long eventsBeforeReplay = events.size(); profiles.retryAudit(root, before.id()).block();
        assertThat(events).hasSize((int) eventsBeforeReplay);
    }

    private RegistrationInvitation invitation() {
        var invitation = new RegistrationInvitation(); invitation.setMetadata(RequestIdentity.metadata("invite")); invitation.getMetadata().setVersion(1L);
        Instant issued = Instant.now();
        invitation.setSpec(new RegistrationInvitation.Spec(alice, "a".repeat(64), UUID.randomUUID().toString(), issued, issued.plusSeconds(604800)));
        invitation.setBusinessRevision("original"); objects.put("invite", copy(invitation)); return invitation;
    }
}
