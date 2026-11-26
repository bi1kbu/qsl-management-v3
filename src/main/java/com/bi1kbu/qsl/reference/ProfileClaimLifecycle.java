package com.bi1kbu.qsl.reference;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.invitation.InvitationRevocation;
import com.bi1kbu.qsl.security.AccessControl;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Claim release shared by review and profile deletion; every method requires the reference gate. */
@Component
public class ProfileClaimLifecycle {
    static final String DELETE_CLAIMED = "SOFT_DELETE_CLAIMED";
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final AuditWriter audit;
    private final InvitationRevocation invitations;
    private final AccessControl access;

    public ProfileClaimLifecycle(ReactiveExtensionClient client, ReferenceOperations operations,
                                 AuditWriter audit, InvitationRevocation invitations, AccessControl access) {
        this.client = client; this.operations = operations; this.audit = audit; this.invitations = invitations; this.access = access;
    }

    Mono<Set<String>> claimedProfiles(Collection<String> ids) {
        if (ids.isEmpty()) { return Mono.just(Set.of()); }
        return client.listAll(ProfileClaim.class, ListOptions.builder().andQuery(in("profileId", ids.stream().map(id -> (Object) id).toList()))
                .andQuery(equal("state", ProfileClaim.State.APPROVED.name())).build(), Sort.unsorted())
            .filter(claim -> claim.getState() == ProfileClaim.State.APPROVED && ids.contains(claim.getProfileId()))
            .map(ProfileClaim::getProfileId).collect(java.util.stream.Collectors.toSet());
    }

    Mono<Void> releaseProfile(SharedProfile profile) {
        var event = profile.getPendingAudit();
        if (event == null || !DELETE_CLAIMED.equals(event.action())) { return Mono.empty(); }
        String id = profile.getMetadata().getName();
        return client.listAll(ProfileClaim.class, ListOptions.builder().andQuery(equal("profileId", id)).build(), Sort.unsorted())
            .filter(claim -> id.equals(claim.getProfileId()))
            .concatMap(claim -> {
                if (claim.getState() == ProfileClaim.State.REVOKED && claim.getPendingAudit() != null) {
                    return finishRevoked(claim);
                }
                if (claim.getState() != ProfileClaim.State.APPROVED) { return Mono.just(claim); }
                // An approval audit is part of the historical fact and must finish before its release.
                return finishAudit(claim).flatMap(current -> {
                    current.setState(ProfileClaim.State.REVOKED); current.setReviewedBy(event.actor());
                    current.setReviewedAt(event.occurredAt()); current.setReviewReason("共享档案已由超管软删除，认领已解除");
                    current.setDecisionReceipt(null); current.setBusinessRevision(UUID.randomUUID().toString());
                    current.setPendingAudit(new AuditEvent(current.getMetadata().getName() + ":profile-delete:" + event.id(),
                        event.occurredAt(), event.actor(), null, "ProfileClaim", current.getMetadata().getName(), "REVOKE",
                        List.of(new AuditEvent.Change("state", "APPROVED", "REVOKED"),
                            new AuditEvent.Change("reviewReason", null, current.getReviewReason()))));
                    return operations.write(client.update(current)).flatMap(this::finishRevoked);
                });
            }).then();
    }

    Mono<ProfileClaim> finishRevoked(ProfileClaim claim) {
        var account = claim.getSpec().account();
        return client.listAll(ProfileClaim.class, ListOptions.builder()
                .andQuery(equal("spec.account.username", account.username()))
                .andQuery(equal("spec.account.createdAt", account.createdAt().toString()))
                .andQuery(equal("state", ProfileClaim.State.APPROVED.name())).build(), Sort.unsorted())
            .filter(other -> account.equals(other.getSpec().account()) && other.getState() == ProfileClaim.State.APPROVED
                && other.getPendingAudit() == null && other.getProfileId() != null)
            .concatMap(other -> client.fetch(SharedProfile.class, other.getProfileId())
                .filter(profile -> !profile.getSpec().deleted() && Objects.equals(profile.getSpec().subject(), other.getSpec().subject())))
            .hasElements().flatMap(remaining -> remaining ? Mono.empty()
                : access.actorFor(account.username()).flatMap(actor -> actor.superuser() ? Mono.empty()
                    : invitations.revokeSponsorWithinGate(account, InvitationRevocation.Reason.NO_APPROVED_CLAIM)))
            .then(Mono.defer(() -> finishAudit(claim)));
    }

    Mono<ProfileClaim> finishAudit(ProfileClaim claim) {
        if (claim.getPendingAudit() == null) { return Mono.just(claim); }
        return audit.append(claim.getPendingAudit()).then(Mono.defer(() -> {
            claim.setPendingAudit(null); return operations.write(client.update(claim));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "认领申请或审核结果已保存，审计待补；请查询并补记原记录，勿重复申请或审核", error));
    }
}
