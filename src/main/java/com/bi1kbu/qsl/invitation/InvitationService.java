package com.bi1kbu.qsl.invitation;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.greaterThan;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.reference.ProfileClaimService;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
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
public class InvitationService {
    static final int MAX_ACTIVE = 5;
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final SelfProfileAccounts accounts;
    private final ProfileClaimService claims;
    private final AuditWriter audit;
    private final InvitationRevocationCommands revocations;
    private final Clock clock;

    @Autowired
    public InvitationService(ReactiveExtensionClient client, ReferenceOperations operations,
                             SelfProfileAccounts accounts, ProfileClaimService claims, AuditWriter audit, InvitationRevocationCommands revocations) {
        this(client, operations, accounts, claims, audit, revocations, Clock.systemUTC());
    }
    InvitationService(ReactiveExtensionClient client, ReferenceOperations operations, SelfProfileAccounts accounts,
                      ProfileClaimService claims, AuditWriter audit, InvitationRevocationCommands revocations, Clock clock) {
        this.client = client; this.operations = operations; this.accounts = accounts;
        this.claims = claims; this.audit = audit; this.revocations = revocations; this.clock = clock;
    }

    public Mono<InvitationModels.Listing> list(Account account, int page, int size) {
        if (page < 1 || size < 1 || size > 100) { return Mono.error(InputText.invalid("分页须从1开始，每页1至100条")); }
        return operations.run(() -> accounts.require(account).then(claims.hasApprovedWithinGate(account))
            .flatMap(eligible -> revocations.pendingWithinGate(account).flatMap(pending -> client.listBy(RegistrationInvitation.class, ownOptions(account), PageRequestImpl.of(page, size,
                    Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name"))))
                .flatMap(values -> Flux.fromIterable(values.getItems()).filter(value -> account.equals(value.getSpec().sponsor()))
                    .concatMap(value -> view(value).map(view -> pendingView(view, value, pending))).collectList().flatMap(views -> activeCount(account).map(count ->
                        new InvitationModels.Listing(eligible && !pending.blocked(), views, page, size, values.getTotal(), count, MAX_ACTIVE,
                            pending.blocked() ? "此账号有待完成的撤码任务，请等待办理或联系管理员继续原任务" : null)))))));
    }

    public Mono<InvitationModels.View> issue(Account account, InvitationModels.Issue input) {
        return operations.run(() -> {
            Instant issuedAt = clock.instant();
            return accounts.require(account).then(Mono.defer(() -> {
            if (input == null) { throw InputText.invalid("须提供邀请码创建请求"); }
            String digest = InvitationTokens.digest(input.token());
            String id = RequestIdentity.name("invitation", account.username() + ":" + account.createdAt(), input.requestId());
            return client.fetch(RegistrationInvitation.class, id).flatMap(existing -> {
                if (!account.equals(existing.getSpec().sponsor()) || !digest.equals(existing.getSpec().tokenDigest())) {
                    throw conflict("此请求编号已用于其他邀请码");
                }
                return existing.getPendingAudit() == null || "ISSUE".equals(existing.getPendingAudit().action())
                    ? finish(existing) : Mono.just(existing);
            }).switchIfEmpty(Mono.defer(() -> requireEligible(account).then(requireNoPending(account)).then(activeCount(account))
                .flatMap(count -> {
                    if (count >= MAX_ACTIVE) { throw conflict("同时最多保留5个未用且未过期的邀请码，请先撤销或等待失效"); }
                    return byDigest(digest).hasElements().flatMap(exists -> {
                        if (exists) { throw conflict("邀请码已存在，请重新生成随机邀请码"); }
                        var invitation = new RegistrationInvitation();
                        invitation.setMetadata(RequestIdentity.metadata(id));
                        invitation.setSpec(new RegistrationInvitation.Spec(account, digest, input.requestId(), issuedAt,
                            issuedAt.plus(Duration.ofDays(7))));
                        invitation.setBusinessRevision(UUID.randomUUID().toString());
                        invitation.setPendingAudit(event(invitation, account.username(), "ISSUE", "issue", null));
                        return operations.write(client.create(invitation)).flatMap(this::finish);
                    });
                }))).flatMap(value -> revocations.pendingWithinGate(account)
                    .flatMap(pending -> view(value).map(result -> pendingView(result, value, pending))));
        }));
        });
    }

    public Mono<InvitationModels.View> revoke(Account account, String id, InvitationModels.Revision input) {
        return operations.run(() -> owned(account, id).flatMap(value -> {
            revision(value, input);
            if (value.getUsedAt() != null || value.getRegistrationId() != null) {
                throw conflict("邀请码已使用或注册结果待核对，不能撤销");
            }
            if (value.getRevokedAt() != null) { return view(value); }
            value.setRevokedAt(clock.instant());
            value.setRevokedReason("邀请人主动撤销");
            return change(value, account.username(), "REVOKE", UUID.randomUUID().toString(), null).flatMap(this::view);
        }));
    }

    public Mono<InvitationModels.View> retryAudit(Account account, String id) {
        return operations.run(() -> owned(account, id).flatMap(this::finish).flatMap(this::view));
    }

    public Mono<InvitationModels.Validity> inspect(String token) {
        return operations.run(() -> requireToken(token).flatMap(value -> {
            var spec = value.getSpec();
            return available(value).thenReturn(new InvitationModels.Validity(spec.createdAt(), spec.expiresAt()));
        }));
    }

    /** Caller holds ReferenceOperations, including the original sponsor identity check. */
    Mono<RegistrationInvitation> requireToken(String token) {
        return byDigest(InvitationTokens.digest(token)).collectList().flatMap(found -> {
            if (found.size() != 1) { return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "邀请链接无效")); }
            var invitation = found.getFirst();
            if (invitation.getMetadata().getDeletionTimestamp() != null) {
                return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "邀请链接无效"));
            }
            return Mono.just(invitation);
        });
    }

    Mono<Void> available(RegistrationInvitation value) {
        if (!active(value)) { return Mono.error(conflict("邀请码已使用、撤销或过期")); }
        if (value.getRegistrationId() != null) { return Mono.error(conflict("邀请码已有注册请求，请核对原请求结果")); }
        if (value.getPendingAudit() != null) { return Mono.error(conflict("邀请码有审计待补记，请联系邀请人")); }
        return requireEligible(value.getSpec().sponsor()).then(requireNoPending(value.getSpec().sponsor()));
    }

    Mono<RegistrationInvitation> reserve(RegistrationInvitation value, String commandId) {
        value.setRegistrationId(commandId);
        value.setBusinessRevision(UUID.randomUUID().toString());
        return operations.write(client.update(value));
    }

    Mono<RegistrationInvitation> conclude(RegistrationInvitation value, InvitationRegistration command) {
        String commandId = command.getMetadata().getName();
        if (!Objects.equals(value.getRegistrationId(), commandId)) {
            // A later command may already own this invitation; replaying a failed command cannot release it.
            if (command.getState() == InvitationRegistration.State.FAILED) {
                return Mono.just(value);
            }
            return Mono.error(conflict("邀请码与注册命令关联不符，请联系管理员核对"));
        }
        if (command.getState() == InvitationRegistration.State.COMPLETED) {
            if (value.getUsedAt() != null) { return finish(value); }
            value.setUsedBy(command.getSpec().username());
            value.setUsedAt(command.getCompletedAt());
            return change(value, command.getSpec().username(), "REGISTER", commandId, commandId);
        }
        if (command.getState() == InvitationRegistration.State.FAILED) {
            value.setRegistrationId(null);
            return change(value, value.getSpec().sponsor().username(), "REGISTRATION_FAILED", commandId, commandId);
        }
        return Mono.just(value);
    }

    private Mono<Void> requireEligible(Account account) {
        return claims.hasApprovedWithinGate(account).flatMap(eligible -> eligible ? Mono.empty()
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "邀请人须为正常账号且至少有一个有效认领")));
    }
    private Mono<Void> requireNoPending(Account account) {
        return revocations.pendingWithinGate(account).flatMap(pending -> pending.blocked()
            ? Mono.error(InvitationService.conflict("此账号有待完成的撤码任务，请等待办理或联系管理员继续原任务")) : Mono.empty());
    }
    private static InvitationModels.View pendingView(InvitationModels.View view, RegistrationInvitation value, InvitationRevocationCommands.Pending pending) {
        if (!pending.blocked() || value.getSpec().createdAt().isAfter(pending.cutoff()) || !"AVAILABLE".equals(view.state())) { return view; }
        return new InvitationModels.View(view.id(), view.version(), view.businessRevision(), "REVOKING", view.createdAt(), view.expiresAt(),
            view.usedBy(), view.usedAt(), "账号资格撤码任务待完成，此邀请码不可使用", view.auditPending());
    }
    private Mono<Long> activeCount(Account account) {
        return client.countBy(RegistrationInvitation.class, activeOptions(account, clock.instant()));
    }
    static ListOptions activeOptions(Account account, Instant at) {
        return ListOptions.builder().andQuery(equal("spec.sponsor.username", account.username()))
            .andQuery(equal("spec.sponsor.createdAt", account.createdAt().toString()))
            .andQuery(equal("unused", "true")).andQuery(greaterThan("expiresAtEpochMilli", at.toEpochMilli())).build();
    }
    private static ListOptions ownOptions(Account account) {
        return ListOptions.builder().andQuery(equal("spec.sponsor.username", account.username()))
            .andQuery(equal("spec.sponsor.createdAt", account.createdAt().toString())).build();
    }
    private Flux<RegistrationInvitation> byDigest(String digest) {
        return client.listAll(RegistrationInvitation.class, ListOptions.builder()
            .andQuery(equal("spec.tokenDigest", digest)).build(), Sort.unsorted())
            .filter(value -> digest.equals(value.getSpec().tokenDigest()));
    }
    private Mono<RegistrationInvitation> owned(Account account, String id) {
        return accounts.require(account).then(client.fetch(RegistrationInvitation.class, id))
            .filter(value -> value.getMetadata().getDeletionTimestamp() == null && account.equals(value.getSpec().sponsor()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "不存在本人的邀请码")));
    }
    private boolean active(RegistrationInvitation value) {
        return value.getRevokedAt() == null && value.getUsedAt() == null && clock.instant().isBefore(value.getSpec().expiresAt());
    }
    private Mono<InvitationModels.View> view(RegistrationInvitation value) {
        String state = value.getUsedAt() != null ? "USED" : value.getRevokedAt() != null ? "REVOKED"
            : !clock.instant().isBefore(value.getSpec().expiresAt()) ? "EXPIRED" : "AVAILABLE";
        Mono<InvitationRegistration> command = value.getRegistrationId() == null ? Mono.empty()
            : client.fetch(InvitationRegistration.class, value.getRegistrationId());
        return command.map(registration -> new InvitationModels.View(value.getMetadata().getName(),
                value.getMetadata().getVersion(), value.getBusinessRevision(), value.getUsedAt() != null ? "USED"
                    : registration.getState() == InvitationRegistration.State.UNKNOWN ? "UNKNOWN" : "REGISTERING",
                value.getSpec().createdAt(), value.getSpec().expiresAt(), value.getUsedBy(), value.getUsedAt(),
                registration.getReason(), value.getPendingAudit() != null))
            .defaultIfEmpty(new InvitationModels.View(value.getMetadata().getName(), value.getMetadata().getVersion(),
                value.getBusinessRevision(), state, value.getSpec().createdAt(), value.getSpec().expiresAt(),
                value.getUsedBy(), value.getUsedAt(), value.getRevokedReason(), value.getPendingAudit() != null));
    }
    private Mono<RegistrationInvitation> change(RegistrationInvitation value, String actor, String action,
                                               String command, String registrationId) {
        value.setBusinessRevision(UUID.randomUUID().toString());
        value.setPendingAudit(event(value, actor, action, command, registrationId));
        return operations.write(client.update(value)).flatMap(this::finish);
    }
    private AuditEvent event(RegistrationInvitation value, String actor, String action, String command, String registrationId) {
        return new AuditEvent(value.getMetadata().getName() + ":" + command, clock.instant(), actor, null,
            "RegistrationInvitation", value.getMetadata().getName(), action,
            List.of(new AuditEvent.Change("registrationId", null, registrationId),
                new AuditEvent.Change("sponsor", null, value.getSpec().sponsor().username())));
    }
    private Mono<RegistrationInvitation> finish(RegistrationInvitation value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "邀请码已保存，审计待补记；请查询原请求结果，不要另建邀请码", error));
    }
    private static void revision(RegistrationInvitation value, InvitationModels.Revision input) {
        if (input == null || input.version() == null || input.businessRevision() == null) {
            throw InputText.invalid("须提供当前邀请码版本");
        }
        if (!Objects.equals(value.getMetadata().getVersion(), input.version())
            || !Objects.equals(value.getBusinessRevision(), input.businessRevision())) {
            throw conflict("邀请码已修改，请重新读取");
        }
        if (value.getPendingAudit() != null) { throw conflict("邀请码有审计待补记，请先补记"); }
    }
    static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
