package com.bi1kbu.qsl.invitation;

import static run.halo.app.extension.index.query.Queries.and;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.greaterThan;
import static run.halo.app.extension.index.query.Queries.or;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Explicit revocation action shared by claim and account lifecycle owners; it does not query claims. */
@Component
public class InvitationRevocation {
    public enum Reason {
        NO_APPROVED_CLAIM("邀请人已无有效呼号认领"), SPONSOR_DISABLED("邀请人账号已停用"), SPONSOR_DELETED("邀请人账号已删除");
        private final String message;
        Reason(String message) { this.message = message; }
    }
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final AuditWriter audit;
    public InvitationRevocation(ReactiveExtensionClient client, ReferenceOperations operations, AuditWriter audit) {
        this.client = client; this.operations = operations; this.audit = audit;
    }

    /** Caller owns ReferenceOperations and has established the specific loss of qualification. */
    public Mono<Void> revokeSponsorWithinGate(Account account, Reason reason) {
        if (account == null || account.createdAt() == null || reason == null) {
            return Mono.error(new IllegalArgumentException("Sponsor identity and revocation reason are required"));
        }
        return revoke(account, Instant.now(), reason.message, "eligibility:" + reason.name(), "REVOKE_ELIGIBILITY", "system");
    }

    Mono<Void> revokeCommandWithinGate(InvitationRevocationCommand command) {
        var actor = command.getContinuedBy() != null ? command.getContinuedBy() : command.getSpec().actor();
        return revoke(command.getSpec().account(), command.getSpec().cutoff(), command.getSpec().reason(),
            "command:" + command.getMetadata().getName(), command.getSpec().source() == InvitationRevocationCommand.Source.MANUAL
                ? "REVOKE_ADMIN" : "REVOKE_ELIGIBILITY", actor == null ? "system" : actor.username());
    }

    private Mono<Void> revoke(Account account, Instant cutoff, String reason, String command, String action, String actor) {
        var options = ListOptions.builder().andQuery(equal("spec.sponsor.username", account.username()))
            .andQuery(equal("spec.sponsor.createdAt", account.createdAt().toString()))
            .andQuery(or(and(equal("unused", "true"), greaterThan("expiresAtEpochMilli", Instant.now().toEpochMilli())),
                equal("pendingAudit.action", "REVOKE_ELIGIBILITY"), equal("pendingAudit.action", "REVOKE_ADMIN"))).build();
        return client.listAll(RegistrationInvitation.class, options, Sort.unsorted())
            .filter(value -> account.equals(value.getSpec().sponsor()) && value.getUsedAt() == null && !value.getSpec().createdAt().isAfter(cutoff))
            .concatMap(value -> finish(value).flatMap(current -> {
                if (current.getRevokedAt() != null) { return Mono.just(current); }
                current.setRevokedAt(Instant.now());
                current.setRevokedReason(reason);
                current.setBusinessRevision(UUID.randomUUID().toString());
                String id = current.getMetadata().getName();
                current.setPendingAudit(new AuditEvent(id + ":" + command, current.getRevokedAt(),
                    actor, null, "RegistrationInvitation", id, action, List.of(
                        new AuditEvent.Change("reason", null, reason),
                        new AuditEvent.Change("sponsor", null, account.username()))));
                return operations.write(client.update(current)).flatMap(this::finish);
            })).then();
    }

    private Mono<RegistrationInvitation> finish(RegistrationInvitation value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "邀请码资格撤销或审计待完成，请核对后继续原操作", error));
    }
}
