package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.invitation.InvitationRegistration;
import com.bi1kbu.qsl.invitation.RegistrationInvitation;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.infra.utils.JsonUtils;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;

class ProfileClaimServiceTest extends ProfileClaimFixture {
    @Test void invitedApprovalMakesTheExistingProfileAvailableWithoutReviewEmailOrDuplicateClaim() {
        objects.remove(SelfProfileSettings.NAME);
        profile("existing", "BI1KBU", false);
        operations.run(() -> claims.requireInvitableWithinGate("BI1KBU")).block();
        operations.run(() -> claims.approveInvitedWithinGate(alice, "BI1KBU", "registration-one")).block();
        operations.run(() -> claims.approveInvitedWithinGate(alice, "BI1KBU", "registration-one")).block();
        var claim = objects.values().stream().filter(ProfileClaim.class::isInstance).map(ProfileClaim.class::cast).findFirst().orElseThrow();
        assertThat(claim.getState()).isEqualTo(ProfileClaim.State.APPROVED);
        assertThat(claim.getSpec().account()).isEqualTo(alice);
        assertThat(claim.getProfileId()).isEqualTo("existing");
        assertThat(claim.getReviewedBy()).isEqualTo("system");
        assertThat(self.get(alice, claim.getMetadata().getName()).block().subject()).isEqualTo("BI1KBU");
        assertThatThrownBy(() -> self.get(bob, claim.getMetadata().getName()).block()).hasMessageContaining("404");
        assertThatThrownBy(() -> operations.run(() -> claims.requireInvitableWithinGate("BI1KBU")).block())
            .hasMessageContaining("409");
        assertThat(events.values()).singleElement().satisfies(event -> assertThat(event.action()).isEqualTo("APPROVE_INVITED"));
    }

    @Test void unresolvedInvitationHoldsTheCallsignAcrossOrdinaryClaims() {
        var registration = new InvitationRegistration();
        registration.setSpec(new InvitationRegistration.Spec("invitation", "request", bob.username(), "digest", NOW, "BI1KBU"));
        registration.setState(InvitationRegistration.State.UNKNOWN);
        objects.put("registration", registration);
        assertThatThrownBy(() -> apply(alice, "BI1KBU")).hasMessageContaining("409");
        assertThatThrownBy(() -> operations.run(() -> claims.requireInvitableWithinGate("BI1KBU")).block())
            .hasMessageContaining("409");
        assertThat(apply(alice, "BG2ABC").state()).isEqualTo(ProfileClaim.State.PENDING);
        registration.setState(InvitationRegistration.State.FAILED);
        assertThat(apply(alice, "BI1KBU").state()).isEqualTo(ProfileClaim.State.PENDING);
    }

    @Test void pendingManualReviewPreventsInvitedSignupForThatSubject() {
        var application = apply(alice, "BI1KBU");
        assertThatThrownBy(() -> operations.run(() -> claims.requireInvitableWithinGate("BI1KBU")).block())
            .hasMessageContaining("待审核认领");
        claims.reject(manager, application.claimId(), new SelfProfileModels.Decision(application.version(),
            application.businessRevision(), "资料无法核实")).block();
        operations.run(() -> claims.requireInvitableWithinGate("BI1KBU")).block();
    }

    @Test void superuserCanSponsorWithoutAClaimButOtherRolesNeedAnApprovedProfile() {
        assertThat(operations.run(() -> claims.canSponsorWithinGate(superuser)).block()).isTrue();
        assertThat(operations.run(() -> claims.canSponsorWithinGate(manager)).block()).isFalse();
        assertThat(operations.run(() -> claims.canSponsorWithinGate(alice)).block()).isFalse();
        assertThat(objects.values()).noneMatch(value -> value instanceof ProfileClaim || value instanceof SharedProfile);

        var claim = apply(alice, "BI1KBU");
        assertThat(operations.run(() -> claims.canSponsorWithinGate(alice)).block()).isFalse();
        approve(claim);
        assertThat(operations.run(() -> claims.canSponsorWithinGate(alice)).block()).isTrue();

        ((User) objects.get(superuser.username())).getSpec().setDisabled(true);
        assertThatThrownBy(() -> operations.run(() -> claims.canSponsorWithinGate(superuser)).block())
            .hasMessageContaining("403");
    }

    @Test void normalAccountAppliesWithoutCreatingProfileOrGrantingConsoleAccess() {
        var input = new SelfProfileModels.Apply(UUID.randomUUID().toString(), "bi1kbu", "本人申请");
        var claim = claims.apply(alice, input).block();
        assertThat(claim.subject()).isEqualTo("BI1KBU"); assertThat(claim.state()).isEqualTo(ProfileClaim.State.PENDING);
        assertThat(claim.canMaintain()).isFalse(); assertThat(claim.mailSubject()).contains(claim.claimId(), "BI1KBU");
        assertThat(claim.reviewEmail()).isEqualTo("review@example.test");
        assertThat(objects.values().stream().filter(SharedProfile.class::isInstance)).isEmpty();
        assertThatThrownBy(() -> self.get(alice, claim.claimId()).block()).hasMessageContaining("403");
        assertThatThrownBy(() -> claims.reviewGet(alice, claim.claimId()).block()).hasMessageContaining("403");
        assertThat(claims.apply(alice, input).block()).isEqualTo(claim); assertThat(events).hasSize(1);
        assertThatThrownBy(() -> claims.apply(alice, new SelfProfileModels.Apply(input.requestId(), "BG2ABC", input.reason())).block()).hasMessageContaining("409");
        assertThatThrownBy(() -> apply(alice, "BI1KBU")).hasMessageContaining("409");
    }
    @Test void approvalCreatesMissingSharedProfileAndOneAccountCanOwnMultipleSubjects() {
        var first = approve(apply(alice, "BI1KBU")); var second = approve(apply(alice, "BG2ABC"));
        assertThat(first.profileId()).isNotEqualTo(second.profileId());
        assertThat(self.get(alice, first.claimId()).block().subject()).isEqualTo("BI1KBU");
        assertThat(self.get(alice, second.claimId()).block().subject()).isEqualTo("BG2ABC");
        assertThat(claims.hasApproved(alice).block()).isTrue();
        assertThat(objects.values().stream().filter(SharedProfile.class::isInstance)).hasSize(2);
        assertThat(events.values()).noneMatch(event -> "CallsignInstance".equals(event.resource()));
        assertThatThrownBy(() -> profiles.get(new com.bi1kbu.qsl.security.AccessControl.Actor("alice", false, false, false), first.profileId()).block())
            .hasMessageContaining("403");
    }
    @Test void competingPendingClaimsApproveOnlyOneAccountAndDoNotRevealOtherOwner() {
        var one = apply(alice, "BI1KBU"); var two = apply(bob, "BI1KBU");
        var results = Flux.merge(claims.approve(manager, one.claimId(), decision(one)).materialize(),
            claims.approve(manager, two.claimId(), decision(two)).materialize()).collectList().block();
        assertThat(results.stream().filter(reactor.core.publisher.Signal::isOnNext)).hasSize(1);
        assertThat(results.stream().filter(reactor.core.publisher.Signal::isOnError)).hasSize(1);
        assertThat(objects.values().stream().filter(ProfileClaim.class::isInstance).map(ProfileClaim.class::cast)
            .filter(value -> value.getState() == ProfileClaim.State.APPROVED)).hasSize(1);
        assertThat(objects.values().stream().filter(SharedProfile.class::isInstance)).hasSize(1);
        assertThatThrownBy(() -> claims.ownGet(bob, one.claimId()).block()).hasMessageContaining("404").hasMessageNotContaining("alice");
    }
    @Test void preexistingProfileIsReusedButSoftDeletedProfileCannotBeTakenOver() {
        profile("existing", "BI1KBU", false); profile("deleted", "BG2ABC", true);
        var approved = approve(apply(alice, "BI1KBU"));
        assertThat(approved.profileId()).isEqualTo("existing");
        assertThat(self.get(alice, approved.claimId()).block().email()).isEqualTo("original@example.test");
        var blocked = apply(bob, "BG2ABC");
        assertThatThrownBy(() -> approve(blocked)).hasMessageContaining("409");
        assertThat(((SharedProfile) objects.get("deleted")).getSpec().deleted()).isTrue();
        assertThat(((ProfileClaim) objects.get(blocked.claimId())).getState()).isEqualTo(ProfileClaim.State.PENDING);
    }
    @Test void approvalAuditFailureReservesSubjectWithoutGrantingAccessAndOnlyAdminCanCompleteIt() {
        var input = new SelfProfileModels.Apply(UUID.randomUUID().toString(), "BI1KBU", null);
        var applicant = claims.apply(alice, input).block(); var command = decision(applicant);
        failAuditAction = "APPROVE";
        assertThatThrownBy(() -> claims.approve(manager, applicant.claimId(), command).block()).hasMessageContaining("503");
        assertThat(claims.ownGet(alice, applicant.claimId()).block().canMaintain()).isFalse();
        assertThat(claims.hasApproved(alice).block()).isFalse();
        assertThatThrownBy(() -> self.get(alice, applicant.claimId()).block()).hasMessageContaining("403");
        assertThatThrownBy(() -> apply(bob, "BI1KBU")).hasMessageContaining("409");
        failAuditAction = null;
        assertThat(claims.apply(alice, input).block().auditPending()).isTrue();
        assertThatThrownBy(() -> claims.ownRetryAudit(alice, applicant.claimId()).block()).hasMessageContaining("409");
        var approved = claims.approve(manager, applicant.claimId(), command).block();
        assertThat(approved.auditPending()).isFalse(); assertThat(claims.hasApproved(alice).block()).isTrue();
        assertThat(objects.values().stream().filter(SharedProfile.class::isInstance)).hasSize(1);
        assertThat(claims.approve(manager, applicant.claimId(), command).block()).isEqualTo(approved);
    }
    @Test void applyingAuditFailureCanBeRetriedByOwnerWithoutDuplicatingRequest() {
        failAuditAction = "APPLY"; var input = new SelfProfileModels.Apply(UUID.randomUUID().toString(), "BI1KBU", null);
        assertThatThrownBy(() -> claims.apply(alice, input).block()).hasMessageContaining("503");
        var claim = objects.values().stream().filter(ProfileClaim.class::isInstance).map(ProfileClaim.class::cast).findFirst().orElseThrow();
        failAuditAction = null;
        assertThat(claims.ownRetryAudit(alice, claim.getMetadata().getName()).block().auditPending()).isFalse();
        assertThat(claims.apply(alice, input).block().claimId()).isEqualTo(claim.getMetadata().getName());
        assertThat(events).hasSize(1);
    }
    @Test void interruptedProfileCreationAuditResumesSameProfileBeforeApproval() {
        var draft = apply(alice, "BI1KBU"); failAuditAction = "CREATE"; failAuditResource = "SharedProfile";
        assertThatThrownBy(() -> approve(draft)).hasMessageContaining("503");
        assertThat(((ProfileClaim) objects.get(draft.claimId())).getState()).isEqualTo(ProfileClaim.State.PENDING);
        assertThat(objects.values().stream().filter(SharedProfile.class::isInstance)).hasSize(1);
        failAuditAction = null;
        var approved = approve(draft);
        assertThat(approved.state()).isEqualTo(ProfileClaim.State.APPROVED);
        assertThat(objects.values().stream().filter(SharedProfile.class::isInstance)).hasSize(1);
    }
    @Test void unknownClaimWriteAfterProfileCreationFencesWritesUntilReinitializationThenReplays() {
        var draft = apply(alice, "BI1KBU"); var fail = new AtomicBoolean(true);
        when(client.update(any(ProfileClaim.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            ProfileClaim value = call.getArgument(0); var saved = persist(value, false);
            if (value.getState() == ProfileClaim.State.APPROVED && fail.getAndSet(false)) { throw new IllegalStateException("response lost after persistence"); }
            return saved;
        }));
        assertThatThrownBy(() -> approve(draft)).hasMessageContaining("503");
        assertThatThrownBy(() -> claims.ownGet(alice, draft.claimId()).block()).hasMessageContaining("503");
        operations.indexesReady(); var approved = approve(draft);
        assertThat(approved.state()).isEqualTo(ProfileClaim.State.APPROVED); assertThat(approved.auditPending()).isFalse();
        assertThat(objects.values().stream().filter(SharedProfile.class::isInstance)).hasSize(1);
    }
    @Test void disabledOrRecreatedAccountAndRevokedClaimLoseMaintenanceImmediately() {
        var approved = approve(apply(alice, "BI1KBU"));
        ((User) objects.get("alice")).getSpec().setDisabled(true);
        assertThatThrownBy(() -> self.get(alice, approved.claimId()).block()).hasMessageContaining("403");
        ((User) objects.get("alice")).getSpec().setDisabled(false);
        ((User) objects.get("alice")).getMetadata().setCreationTimestamp(NOW.plusSeconds(1));
        var replacement = new Account("alice", NOW.plusSeconds(1));
        assertThatThrownBy(() -> self.get(replacement, approved.claimId()).block()).hasMessageContaining("404");
        assertThat(claims.hasApproved(replacement).block()).isFalse();
        claims.revoke(manager, approved.claimId(), new SelfProfileModels.Decision(approved.version(), approved.businessRevision(), "绑定身份已变化")).block();
        assertThatThrownBy(() -> self.get(alice, approved.claimId()).block()).hasMessageContaining("403");
        assertThat(apply(replacement, "BI1KBU").state()).isEqualTo(ProfileClaim.State.PENDING);
    }
    @Test void reviewerRevocationStaleVersionsAndUnavailableApplicantPreventApproval() {
        var draft = apply(alice, "BI1KBU"); managerRevoked = true;
        assertThatThrownBy(() -> approve(draft)).hasMessageContaining("403"); managerRevoked = false;
        assertThatThrownBy(() -> claims.approve(manager, draft.claimId(), new SelfProfileModels.Decision(draft.version() - 1, draft.businessRevision(), null)).block()).hasMessageContaining("409");
        ((User) objects.get("alice")).getSpec().setDisabled(true);
        assertThatThrownBy(() -> approve(draft)).hasMessageContaining("403");
        assertThat(objects.values().stream().filter(SharedProfile.class::isInstance)).isEmpty();
        var rejected = claims.reject(manager, draft.claimId(), new SelfProfileModels.Decision(draft.version(), draft.businessRevision(), "账号已停用")).block();
        assertThat(rejected.state()).isEqualTo(ProfileClaim.State.REJECTED);
    }
    @Test void ownerSummaryExcludesAccountIdentityReviewerAndProfileData() {
        profile("existing", "BI1KBU", false); var approved = approve(apply(alice, "BI1KBU"));
        String json = JsonUtils.objectToJson(claims.ownGet(alice, approved.claimId()).block());
        assertThat(json).doesNotContain("accountCreatedAt", "reviewedBy", "profileId", "original@example.test", "内部说明", "createdBy", "username");
        assertThatThrownBy(() -> claims.ownGet(bob, approved.claimId()).block()).isInstanceOf(ResponseStatusException.class);
    }
    @Test void ownListQueriesCurrentAccountIdentityAndDoesNotReadAllSubjects() {
        var own = apply(alice, "BI1KBU"); var claim = (ProfileClaim) objects.get(own.claimId());
        var options = ListOptions.builder().andQuery(equal("spec.account.username", "alice"))
            .andQuery(equal("spec.account.createdAt", NOW.toString())).build();
        when(client.listBy(eq(ProfileClaim.class), eq(options), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(2, 5, 7, List.of(claim))));
        var page = claims.ownList(alice, 2, 5).block();
        assertThat(page.total()).isEqualTo(7); assertThat(page.page()).isEqualTo(2);
        assertThat(page.items()).singleElement().extracting(SelfProfileModels.ClaimView::claimId).isEqualTo(own.claimId());
        verify(client).listBy(eq(ProfileClaim.class), eq(options), any(PageRequest.class));
        when(client.listBy(eq(ProfileClaim.class), eq(options), any(PageRequest.class)))
            .thenReturn(Mono.error(new IllegalStateException("storage unavailable")));
        assertThatThrownBy(() -> claims.ownList(alice, 1, 20).block()).hasMessage("storage unavailable");
    }
    @Test void ownListIdentifiesTheSoleMaintainableClaimAcrossPages() {
        var active = approve(apply(alice, "BI1KBU"));
        var history = apply(alice, "BG2ABC");
        var approved = (ProfileClaim) objects.get(active.claimId());
        var pending = (ProfileClaim) objects.get(history.claimId());
        var options = ListOptions.builder().andQuery(equal("spec.account.username", alice.username()))
            .andQuery(equal("spec.account.createdAt", alice.createdAt().toString())).build();
        when(client.listBy(eq(ProfileClaim.class), eq(options), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 2, List.of(pending))));
        when(client.listAll(eq(ProfileClaim.class), eq(options), any(Sort.class)))
            .thenReturn(Flux.just(pending, approved));

        var page = claims.ownList(alice, 1, 1).block();
        assertThat(page.soleMaintainable()).isEqualTo(new SelfProfileModels.SoleMaintainable(active.claimId(), 2));
        assertThat(page.items()).singleElement().extracting(SelfProfileModels.ClaimView::claimId).isEqualTo(history.claimId());
    }
    @Test void revokingLastClaimPermanentlyRevokesUnusedInvitationsAndAuditRetryCompletesBoth() {
        var first = approve(apply(alice, "BI1KBU")); var last = approve(apply(alice, "BG2ABC"));
        var unused = invitation("unused", alice, false); var used = invitation("used", alice, true);
        claims.revoke(manager, first.claimId(), new SelfProfileModels.Decision(first.version(), first.businessRevision(), "撤销第一项认领")).block();
        assertThat(((com.bi1kbu.qsl.invitation.RegistrationInvitation) objects.get("unused")).getRevokedAt()).isNull();
        failAuditAction = "REVOKE_ELIGIBILITY";
        var command = new SelfProfileModels.Decision(last.version(), last.businessRevision(), "撤销最后一项认领");
        assertThatThrownBy(() -> claims.revoke(manager, last.claimId(), command).block()).hasMessageContaining("503");
        assertThat(((ProfileClaim) objects.get(last.claimId())).getState()).isEqualTo(ProfileClaim.State.REVOKED);
        assertThat(((ProfileClaim) objects.get(last.claimId())).getPendingAudit()).isNotNull();
        assertThat(((com.bi1kbu.qsl.invitation.RegistrationInvitation) objects.get("unused")).getRevokedAt()).isNotNull();
        assertThat(JsonUtils.objectToJson(objects.get("used"))).isEqualTo(JsonUtils.objectToJson(used));
        var replacement = apply(alice, "BG3XYZ");
        assertThatThrownBy(() -> approve(replacement)).hasMessageContaining("先补完原撤销");
        failAuditAction = null;
        assertThat(claims.revoke(manager, last.claimId(), command).block().auditPending()).isFalse();
        var revoked = (com.bi1kbu.qsl.invitation.RegistrationInvitation) objects.get(unused.getMetadata().getName());
        assertThat(revoked.getPendingAudit()).isNull(); assertThat(revoked.getRevokedReason()).contains("无有效呼号认领");
        approve(replacement);
        assertThat(claims.hasApproved(alice).block()).isTrue();
        assertThat(((com.bi1kbu.qsl.invitation.RegistrationInvitation) objects.get("unused")).getRevokedAt()).isNotNull();
    }
    @Test void replayingAnEarlierPendingApprovalCannotBypassAnUnfinishedLastClaimRevocation() {
        var active = approve(apply(alice, "BI1KBU")); var waiting = apply(alice, "BG2ABC"); invitation("unused", alice, false);
        failAuditAction = "APPROVE";
        assertThatThrownBy(() -> approve(waiting)).hasMessageContaining("503");
        failAuditAction = "REVOKE_ELIGIBILITY";
        var revoke = new SelfProfileModels.Decision(active.version(), active.businessRevision(), "撤销最后有效认领");
        assertThatThrownBy(() -> claims.revoke(manager, active.claimId(), revoke).block()).hasMessageContaining("503");
        failAuditAction = null;
        assertThatThrownBy(() -> approve(waiting)).hasMessageContaining("先补完原撤销");
        assertThatThrownBy(() -> claims.retryReviewAudit(manager, waiting.claimId()).block()).hasMessageContaining("先补完原撤销");
        claims.revoke(manager, active.claimId(), revoke).block();
        assertThat(approve(waiting).auditPending()).isFalse();
        assertThat(((com.bi1kbu.qsl.invitation.RegistrationInvitation) objects.get("unused")).getRevokedAt()).isNotNull();
    }
    @Test void revokingSuperusersLastClaimPreservesInvitationsAndDoesNotRestoreProfileAccess() {
        var last = approve(apply(superuser, "BI1KBU"));
        var unused = invitation("unused", superuser, false);
        claims.revoke(manager, last.claimId(), new SelfProfileModels.Decision(last.version(),
            last.businessRevision(), "解除本人档案绑定")).block();

        assertThat(operations.run(() -> claims.canSponsorWithinGate(superuser)).block()).isTrue();
        assertThat(((RegistrationInvitation) objects.get(unused.getMetadata().getName())).getRevokedAt()).isNull();
        assertThatThrownBy(() -> self.get(superuser, last.claimId()).block()).hasMessageContaining("403");
    }

    private RegistrationInvitation invitation(String id, Account sponsor, boolean used) {
        var value = new RegistrationInvitation();
        value.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(id)); value.getMetadata().setVersion(1L);
        var issuedAt = java.time.Instant.now();
        value.setSpec(new RegistrationInvitation.Spec(sponsor, "a".repeat(64), UUID.randomUUID().toString(), issuedAt, issuedAt.plusSeconds(604800)));
        value.setBusinessRevision("revision");
        if (used) { value.setUsedAt(NOW); value.setUsedBy("registered-user"); }
        objects.put(id, copy(value)); return value;
    }
    private static SelfProfileModels.Decision decision(SelfProfileModels.ClaimView value) {
        return new SelfProfileModels.Decision(value.version(), value.businessRevision(), "邮件材料已核实");
    }
}
