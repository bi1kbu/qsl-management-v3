package com.bi1kbu.qsl.reference;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.invitation.InvitationRegistration;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class ProfileClaimService {
    private static final String INVITED_APPROVAL = "邀请注册免审";
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final SelfProfileAccounts accounts;
    private final AccessControl access;
    private final ReferenceAudit profileAudit;
    private final SharedProfileService profiles;
    private final SelfProfileSettingsService settings;
    private final ProfileClaimLifecycle lifecycle;
    public ProfileClaimService(ReactiveExtensionClient client, ReferenceOperations operations, SelfProfileAccounts accounts,
                               AccessControl access, ReferenceAudit profileAudit,
                               SharedProfileService profiles, SelfProfileSettingsService settings, ProfileClaimLifecycle lifecycle) {
        this.client = client; this.operations = operations; this.accounts = accounts; this.access = access;
        this.profileAudit = profileAudit; this.profiles = profiles; this.settings = settings;
        this.lifecycle = lifecycle;
    }

    public Mono<SelfProfileModels.ClaimView> apply(Account account, SelfProfileModels.Apply input) {
        return operations.run(() -> accounts.require(account).then(Mono.defer(() -> {
            if (input == null) { throw InputText.invalid("须填写认领申请"); }
            String subject = CallsignSubject.resolve(input.subject(), input.subject());
            String reason = InputText.optional(input.reason(), "申请说明", 2000);
            String id = RequestIdentity.name("profile-claim", account.username() + ":" + account.createdAt(), input.requestId());
            String digest = RequestIdentity.digest(subject, reason);
            return client.fetch(ProfileClaim.class, id).flatMap(existing -> {
                if (!account.equals(existing.getSpec().account()) || !digest.equals(existing.getSpec().requestDigest())) {
                    throw ReferenceAudit.conflict("此请求编号已用于其他认领申请");
                }
                return existing.getPendingAudit() == null || "APPLY".equals(existing.getPendingAudit().action())
                    ? finish(existing) : Mono.just(existing);
            }).switchIfEmpty(Mono.defer(() -> settings.requireReviewEmailWithinGate().then(noActiveSubject(subject, null))
                .then(noInvitationReservation(subject))
                .then(client.listAll(ProfileClaim.class, ListOptions.builder().andQuery(equal("spec.account.username", account.username()))
                    .andQuery(equal("spec.subject", subject)).andQuery(equal("state", ProfileClaim.State.PENDING.name())).build(), Sort.unsorted())
                    .filter(value -> account.equals(value.getSpec().account()) && subject.equals(value.getSpec().subject()) && value.getState() == ProfileClaim.State.PENDING)
                    .hasElements().flatMap(pending -> pending ? Mono.error(ReferenceAudit.conflict("此呼号已有待审核申请，请查看原申请")) : Mono.empty()))
                .then(Mono.defer(() -> {
                    var claim = new ProfileClaim(); claim.setMetadata(RequestIdentity.metadata(id));
                    claim.setSpec(new ProfileClaim.Spec(account, subject, digest, reason, Instant.now()));
                    claim.setBusinessRevision(UUID.randomUUID().toString());
                    claim.setPendingAudit(event(claim, account.username(), "APPLY", "apply", null));
                    return operations.write(client.create(claim)).flatMap(this::finish);
                })))).flatMap(this::ownView);
        })));
    }

    public Mono<SelfProfileModels.OwnClaimsPage> ownList(Account account, int page, int size) {
        page(page, size);
        var own = ListOptions.builder().andQuery(equal("spec.account.username", account.username()))
            .andQuery(equal("spec.account.createdAt", account.createdAt().toString())).build();
        return operations.run(() -> accounts.require(account).then(Mono.defer(() ->
                client.listBy(ProfileClaim.class, own, PageRequestImpl.of(page, size, order()))))
            .flatMap(result -> Flux.fromIterable(result.getItems()).filter(value -> account.equals(value.getSpec().account()))
                .concatMap(this::ownView).collectList().flatMap(items -> {
                    long total = result.getTotal();
                    var withoutSelection = new SelfProfileModels.OwnClaimsPage(items, page, size, total, null);
                    if (page != 1) { return Mono.just(withoutSelection); }
                    return soleMaintainable(account, own, items, total, size)
                        .map(selection -> new SelfProfileModels.OwnClaimsPage(items, page, size, total, selection))
                        .defaultIfEmpty(withoutSelection);
                })));
    }

    private Mono<SelfProfileModels.SoleMaintainable> soleMaintainable(Account account, ListOptions own,
            List<SelfProfileModels.ClaimView> firstPage, long total, int size) {
        var maintainable = firstPage.stream().filter(SelfProfileModels.ClaimView::canMaintain).limit(2).toList();
        if (maintainable.size() > 1) { return Mono.empty(); }
        if (total == firstPage.size()) {
            return maintainable.isEmpty() ? Mono.empty()
                : Mono.just(new SelfProfileModels.SoleMaintainable(maintainable.getFirst().claimId(), 1));
        }
        return client.listAll(ProfileClaim.class, own, order()).index()
            .filter(entry -> account.equals(entry.getT2().getSpec().account()) && approved(entry.getT2()))
            .concatMap(entry -> availableProfile(entry.getT2()).map(profile -> new SelfProfileModels.SoleMaintainable(
                entry.getT2().getMetadata().getName(), Math.toIntExact(entry.getT1() / size + 1))))
            .take(2).collectList().filter(items -> items.size() == 1).map(List::getFirst);
    }
    public Mono<SelfProfileModels.ClaimView> ownGet(Account account, String id) {
        return operations.run(() -> ownWithinGate(account, id).flatMap(this::ownView));
    }
    public Mono<SelfProfileModels.ClaimView> ownRetryAudit(Account account, String id) {
        return operations.run(() -> ownWithinGate(account, id).flatMap(claim -> {
            if (claim.getPendingAudit() != null && !"APPLY".equals(claim.getPendingAudit().action())) {
                throw ReferenceAudit.conflict("审核结果审计待补，请联系审核管理员");
            }
            return finish(claim);
        }).flatMap(this::ownView));
    }

    public Mono<SelfProfileModels.Page<SelfProfileModels.ReviewView>> reviews(Account account, String state, int page, int size) {
        page(page, size);
        var options = ListOptions.builder();
        if (state != null && !state.isBlank()) {
            try { options.andQuery(equal("state", ProfileClaim.State.valueOf(state).name())); }
            catch (IllegalArgumentException error) { throw InputText.invalid("认领状态无效"); }
        }
        return operations.run(() -> reviewer(account).then(client.listBy(ProfileClaim.class, options.build(), PageRequestImpl.of(page, size, order())))
            .map(result -> new SelfProfileModels.Page<>(result.getItems().stream().map(ProfileClaimService::reviewView).toList(), page, size, result.getTotal())));
    }
    public Mono<SelfProfileModels.ReviewView> reviewGet(Account account, String id) {
        return operations.run(() -> reviewer(account).then(require(id)).map(ProfileClaimService::reviewView));
    }
    public Mono<SelfProfileModels.ReviewView> approve(Account account, String id, SelfProfileModels.Decision input) {
        return decide(account, id, ProfileClaim.State.APPROVED, input);
    }
    public Mono<SelfProfileModels.ReviewView> reject(Account account, String id, SelfProfileModels.Decision input) {
        return decide(account, id, ProfileClaim.State.REJECTED, input);
    }
    public Mono<SelfProfileModels.ReviewView> revoke(Account account, String id, SelfProfileModels.Decision input) {
        return decide(account, id, ProfileClaim.State.REVOKED, input);
    }
    private Mono<SelfProfileModels.ReviewView> decide(Account account, String id, ProfileClaim.State target, SelfProfileModels.Decision input) {
        return operations.run(() -> reviewer(account).then(require(id)).flatMap(claim -> {
            if (input == null || input.version() == null || input.version() < 0 || input.businessRevision() == null || input.businessRevision().isBlank()) {
                throw InputText.invalid("须提供申请版本和业务修订标识");
            }
            String reason = target == ProfileClaim.State.APPROVED ? InputText.optional(input.reason(), "审核说明", 2000)
                : InputText.required(input.reason(), "审核理由", 2000);
            var command = new ProfileClaim.DecisionReceipt(input.version(), input.businessRevision(), target, reason, account);
            if (command.equals(claim.getDecisionReceipt())) { return finishDecision(claim); }
            ReferenceAudit.editable(input.version(), claim.getMetadata().getVersion(), claim.getPendingAudit());
            if (!input.businessRevision().equals(claim.getBusinessRevision())) { throw ReferenceAudit.conflict("认领申请已改变，请重新读取"); }
            var expected = target == ProfileClaim.State.REVOKED ? ProfileClaim.State.APPROVED : ProfileClaim.State.PENDING;
            if (claim.getState() != expected) { throw ReferenceAudit.conflict("此认领状态不允许当前审核操作"); }
            Mono<ProfileClaim> ready = target == ProfileClaim.State.APPROVED
                ? accounts.require(claim.getSpec().account()).then(noIncompleteRevocation(claim.getSpec().account()))
                    .then(noActiveSubject(claim.getSpec().subject(), id))
                    .then(noInvitationReservation(claim.getSpec().subject()))
                    .then(ensureProfile(claim, account.username())).map(profile -> { claim.setProfileId(profile.getMetadata().getName()); return claim; })
                : Mono.just(claim);
            return ready.flatMap(value -> {
                String before = value.getState().name(); value.setState(target); value.setReviewedBy(account.username());
                value.setReviewedAt(Instant.now()); value.setReviewReason(reason); value.setDecisionReceipt(command);
                value.setBusinessRevision(UUID.randomUUID().toString());
                value.setPendingAudit(event(value, account.username(), target == ProfileClaim.State.APPROVED ? "APPROVE"
                    : target == ProfileClaim.State.REJECTED ? "REJECT" : "REVOKE", value.getBusinessRevision(), before));
                return operations.write(client.update(value)).flatMap(this::finishDecision);
            });
        }).map(ProfileClaimService::reviewView));
    }
    public Mono<SelfProfileModels.ReviewView> retryReviewAudit(Account account, String id) {
        return operations.run(() -> reviewer(account).then(require(id)).flatMap(this::finishDecision).map(ProfileClaimService::reviewView));
    }

    public Mono<Boolean> hasApproved(Account account) {
        return operations.run(() -> accounts.require(account).thenMany(approvedProfiles(account)).hasElements());
    }
    public record Sponsorship(boolean eligible, boolean superuser) { }

    /** An invitation can be sponsored by a current superuser or through an active claim. Caller holds ReferenceOperations. */
    public Mono<Sponsorship> sponsorshipWithinGate(Account account) {
        return accounts.require(account).then(Mono.defer(() -> access.actorFor(account.username())))
            .flatMap(actor -> actor.superuser() ? Mono.just(new Sponsorship(true, true))
                : approvedProfiles(account).hasElements().map(eligible -> new Sponsorship(eligible, false)));
    }

    public Mono<Boolean> canSponsorWithinGate(Account account) {
        return sponsorshipWithinGate(account).map(Sponsorship::eligible);
    }

    /** Invitation signup checks the claim and contact record before creating a Halo account. */
    public Mono<Void> requireInvitableWithinGate(String subject) {
        return noActiveSubject(subject, null).then(noInvitationReservation(subject))
            .then(client.listAll(ProfileClaim.class, ListOptions.builder().andQuery(equal("spec.subject", subject))
                    .andQuery(equal("state", ProfileClaim.State.PENDING.name())).build(), Sort.unsorted())
                .any(claim -> claim.getState() == ProfileClaim.State.PENDING && subject.equals(claim.getSpec().subject()))
                .flatMap(pending -> pending ? Mono.error(ReferenceAudit.conflict("此呼号已有待审核认领，请联系管理员核实")) : Mono.empty()))
            .then(profiles.bySubject(subject).doOnNext(profile -> {
                if (profile.getSpec().deleted() || profile.getPendingAudit() != null) {
                    throw ReferenceAudit.conflict("此呼号档案暂不能认领，请联系管理员核实");
                }
            }).then());
    }

    /** Caller holds ReferenceOperations. Repeating the same completed registration never creates a second claim. */
    public Mono<Void> approveInvitedWithinGate(Account account, String subject, String registrationId) {
        String id = "invited-claim-" + UUID.nameUUIDFromBytes(registrationId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String digest = RequestIdentity.digest(registrationId, subject);
        return accounts.require(account).then(client.fetch(ProfileClaim.class, id)).flatMap(existing -> {
            if (!account.equals(existing.getSpec().account()) || !digest.equals(existing.getSpec().requestDigest())
                || !subject.equals(existing.getSpec().subject())) {
                throw ReferenceAudit.conflict("邀请注册与原认领记录不符，请联系管理员核实");
            }
            return finishDecision(existing);
        }).switchIfEmpty(noActiveSubject(subject, null).then(Mono.defer(() -> {
            Instant now = Instant.now();
            var claim = new ProfileClaim();
            claim.setMetadata(RequestIdentity.metadata(id));
            claim.setSpec(new ProfileClaim.Spec(account, subject, digest, null, now));
            claim.setState(ProfileClaim.State.APPROVED);
            claim.setReviewedBy("system");
            claim.setReviewedAt(now);
            claim.setReviewReason(INVITED_APPROVAL);
            claim.setBusinessRevision(UUID.randomUUID().toString());
            claim.setPendingAudit(event(claim, "system", "APPROVE_INVITED", "approve-invited", null));
            return ensureProfile(claim, account.username()).flatMap(profile -> {
                claim.setProfileId(profile.getMetadata().getName());
                return operations.write(client.create(claim)).flatMap(this::finish);
            });
        }))).then();
    }
    private Flux<SharedProfile> approvedProfiles(Account account) {
        return client.listAll(ProfileClaim.class, ListOptions.builder()
                .andQuery(equal("spec.account.username", account.username())).andQuery(equal("state", ProfileClaim.State.APPROVED.name())).build(), Sort.unsorted())
            .filter(value -> account.equals(value.getSpec().account()) && approved(value))
            .concatMap(this::availableProfile);
    }
    /** Caller holds the shared reference gate; the claim is the only grant for a normal account. */
    Mono<SharedProfile> requireProfileWithinGate(Account account, String claimId) {
        return ownWithinGate(account, claimId).filter(ProfileClaimService::approved)
            .switchIfEmpty(Mono.error(forbidden())).flatMap(this::availableProfile).switchIfEmpty(Mono.error(forbidden()));
    }
    private Mono<ProfileClaim> ownWithinGate(Account account, String id) {
        return accounts.require(account).then(require(id)).filter(value -> account.equals(value.getSpec().account()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "不存在本人的认领申请")));
    }
    private Mono<ProfileClaim> require(String id) {
        return client.fetch(ProfileClaim.class, id).switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "不存在此认领申请")));
    }
    private Mono<Void> reviewer(Account account) {
        return accounts.require(account).then(access.actorFor(account.username())).flatMap(actor -> actor.callsignAdmin() || actor.superuser() ? Mono.empty()
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "只有呼号管理员或超级管理员可以审核认领")));
    }
    private Mono<Void> noActiveSubject(String subject, String exceptId) {
        return client.listAll(ProfileClaim.class, ListOptions.builder().andQuery(equal("activeSubject", subject)).build(), Sort.unsorted())
            .filter(value -> value.getState() == ProfileClaim.State.APPROVED && subject.equals(value.getSpec().subject())
                && !Objects.equals(exceptId, value.getMetadata().getName())).hasElements()
            .flatMap(exists -> exists ? Mono.error(ReferenceAudit.conflict("此呼号已有有效认领，请联系管理员核实")) : Mono.empty());
    }
    private Mono<Void> noInvitationReservation(String subject) {
        return client.countBy(InvitationRegistration.class, ListOptions.builder().andQuery(equal("reservedCallsign", subject)).build())
            .flatMap(count -> count == 0 ? Mono.empty()
                : Mono.error(ReferenceAudit.conflict("此呼号已有邀请注册在办理，请稍后核对")));
    }
    private Mono<Void> noIncompleteRevocation(Account account) {
        return client.listAll(ProfileClaim.class, ListOptions.builder()
                .andQuery(equal("spec.account.username", account.username()))
                .andQuery(equal("spec.account.createdAt", account.createdAt().toString()))
                .andQuery(equal("state", ProfileClaim.State.REVOKED.name())).build(), Sort.unsorted())
            .filter(value -> account.equals(value.getSpec().account()) && value.getState() == ProfileClaim.State.REVOKED
                && value.getPendingAudit() != null).hasElements()
            .flatMap(pending -> pending ? Mono.error(ReferenceAudit.conflict("此账号有尚未完成的认领撤销，请先补完原撤销及审计后再批准新认领")) : Mono.empty());
    }
    private Mono<SharedProfile> ensureProfile(ProfileClaim claim, String actor) {
        String id = "profile-" + UUID.nameUUIDFromBytes(("claim:" + claim.getMetadata().getName()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String command = "claim-create:" + claim.getMetadata().getName();
        return profiles.bySubject(claim.getSpec().subject()).flatMap(profile -> {
            if (profile.getSpec().deleted()) { throw ReferenceAudit.conflict("同主体档案已软删除，请先由后台人工恢复原档案"); }
            if (profile.getPendingAudit() != null && !(id.equals(profile.getMetadata().getName())
                && (id + ":" + command).equals(profile.getPendingAudit().id()))) {
                throw ReferenceAudit.conflict("共享档案审计待补，请先在后台补记原档案");
            }
            return profileAudit.finish(profile);
        }).switchIfEmpty(Mono.defer(() -> {
            Instant now = Instant.now(); var profile = profiles.newProfile(claim.getSpec().subject(), id, actor, now);
            profile.setCreationDigest(RequestIdentity.digest("claim", claim.getMetadata().getName()));
            return profiles.save(profile, null, actor, now, "CREATE", command);
        }));
    }
    private Mono<SharedProfile> availableProfile(ProfileClaim claim) {
        if (claim.getProfileId() == null) { return Mono.empty(); }
        return client.fetch(SharedProfile.class, claim.getProfileId())
            .filter(profile -> !profile.getSpec().deleted() && profile.getSpec().subject().equals(claim.getSpec().subject()));
    }
    private Mono<ProfileClaim> finish(ProfileClaim claim) { return lifecycle.finishAudit(claim); }
    private Mono<ProfileClaim> finishDecision(ProfileClaim claim) {
        if (claim.getState() == ProfileClaim.State.APPROVED && claim.getPendingAudit() != null) {
            // Replaying an earlier approval must not restore invitation eligibility while a later
            // revocation still has unprocessed invitations or pending audit.
            return noIncompleteRevocation(claim.getSpec().account()).then(Mono.defer(() -> finish(claim)));
        }
        return claim.getState() == ProfileClaim.State.REVOKED ? lifecycle.finishRevoked(claim) : finish(claim);
    }
    private Mono<SelfProfileModels.ClaimView> ownView(ProfileClaim claim) {
        return Mono.zip(settings.publicWithinGate(), approved(claim) ? availableProfile(claim).hasElement() : Mono.just(false))
            .map(pair -> new SelfProfileModels.ClaimView(claim.getMetadata().getName(), claim.getSpec().subject(), claim.getState(),
                claim.getMetadata().getVersion(), claim.getBusinessRevision(), claim.getSpec().reason(), claim.getSpec().createdAt(),
                claim.getReviewedAt(), claim.getReviewReason(), claim.getPendingAudit() != null, pair.getT2(), pair.getT1().reviewEmail(),
                "呼号认领 " + claim.getSpec().subject() + " [" + claim.getMetadata().getName() + "]"));
    }
    private static boolean approved(ProfileClaim claim) { return claim.getState() == ProfileClaim.State.APPROVED && claim.getPendingAudit() == null; }
    private static SelfProfileModels.ReviewView reviewView(ProfileClaim claim) {
        return new SelfProfileModels.ReviewView(claim.getMetadata().getName(), claim.getSpec().subject(), claim.getState(),
            claim.getMetadata().getVersion(), claim.getBusinessRevision(), claim.getSpec().account().username(), claim.getSpec().account().createdAt(),
            claim.getSpec().reason(), claim.getSpec().createdAt(), claim.getProfileId(), claim.getReviewedBy(), claim.getReviewedAt(), claim.getReviewReason(), claim.getPendingAudit() != null);
    }
    private static AuditEvent event(ProfileClaim claim, String actor, String action, String command, String before) {
        return new AuditEvent(claim.getMetadata().getName() + ":" + command, Instant.now(), actor, null, "ProfileClaim", claim.getMetadata().getName(), action,
            List.of(new AuditEvent.Change("state", before, claim.getState().name()), new AuditEvent.Change("subject", null, claim.getSpec().subject()),
                new AuditEvent.Change("reviewReason", null, claim.getReviewReason())));
    }
    private static Sort order() { return Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name")); }
    private static void page(int page, int size) { if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("页码须大于0，每页最多100项"); } }
    private static ResponseStatusException forbidden() { return new ResponseStatusException(HttpStatus.FORBIDDEN, "此认领尚未生效或档案不可用，无权维护联系资料"); }
}
