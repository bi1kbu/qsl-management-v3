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
import java.util.ArrayList;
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
    private static final Duration DEFAULT_VALIDITY = Duration.ofDays(7);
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
        return operations.run(() -> claims.sponsorshipWithinGate(account)
            .flatMap(sponsorship -> revocations.pendingWithinGate(account).flatMap(pending -> client.listBy(RegistrationInvitation.class, ownOptions(account), PageRequestImpl.of(page, size,
                    Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name"))))
                .flatMap(values -> Flux.fromIterable(values.getItems()).filter(value -> account.equals(value.getSpec().sponsor()))
                    .concatMap(value -> view(value).map(view -> pendingView(view, value, pending))).collectList().flatMap(views -> activeCount(account).map(count ->
                        new InvitationModels.Listing(sponsorship.eligible() && !pending.blocked(), views, page, size, values.getTotal(), count, MAX_ACTIVE,
                            pending.blocked() ? "此账号有待完成的撤码任务，请等待办理或联系管理员继续原任务" : null,
                            sponsorship.superuser())))))));
    }

    public Mono<InvitationModels.View> issue(Account account, InvitationModels.Issue input) {
        return operations.run(() -> {
            Instant issuedAt = clock.instant();
            return accounts.require(account).then(Mono.defer(() -> {
                if (input == null) { throw InputText.invalid("请填写邀请码"); }
                String digest = InvitationTokens.digest(input.token());
                String id = RequestIdentity.name("invitation", account.username() + ":" + account.createdAt(), input.requestId());
                int maxUses = issueUseLimit(input.maxUses());
                return client.fetch(RegistrationInvitation.class, id).flatMap(existing -> {
                    var spec = existing.getSpec();
                    if (!account.equals(spec.sponsor()) || !digest.equals(spec.tokenDigest())
                        || spec.useLimit() != maxUses || !spec.expiresAt().equals(issueExpiry(input, spec.createdAt()))) {
                        throw conflict("无法重试此邀请码，请重新读取列表");
                    }
                    return existing.getPendingAudit() == null || "ISSUE".equals(existing.getPendingAudit().action())
                        ? finish(existing) : Mono.just(existing);
                }).switchIfEmpty(Mono.defer(() -> {
                    if (!InvitationTokens.isShortCode(input.token())) { throw InvitationTokens.invalid(); }
                    Instant expiresAt = issueExpiry(input, issuedAt);
                    if (!issuedAt.isBefore(expiresAt)) { throw InputText.invalid("失效时间须晚于当前时间"); }
                    var allowed = input.maxUses() != null || input.expiresAt() != null
                        ? claims.sponsorshipWithinGate(account).flatMap(sponsorship -> sponsorship.superuser() ? Mono.<Void>empty()
                            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "仅超级管理员可设置邀请码使用次数和失效时间")))
                        : requireEligible(account);
                    return allowed.then(requireNoPending(account)).then(activeCount(account))
                        .flatMap(count -> {
                            if (count >= MAX_ACTIVE) { throw conflict("同时最多保留5个还有使用次数且未过期的邀请码，请先撤销或等待失效"); }
                            return byDigest(digest).hasElements().flatMap(exists -> {
                                if (exists) { throw conflict("邀请码已存在，请重新生成邀请码"); }
                                var invitation = new RegistrationInvitation();
                                invitation.setMetadata(RequestIdentity.metadata(id));
                                invitation.setSpec(new RegistrationInvitation.Spec(account, digest, input.requestId(), issuedAt,
                                    expiresAt, maxUses));
                                invitation.setBusinessRevision(UUID.randomUUID().toString());
                                invitation.setPendingAudit(event(invitation, account.username(), "ISSUE", "issue", null));
                                return operations.write(client.create(invitation)).flatMap(this::finish);
                            });
                        });
                })).flatMap(value -> revocations.pendingWithinGate(account)
                    .flatMap(pending -> view(value).map(result -> pendingView(result, value, pending))));
            }));
        });
    }

    private static int issueUseLimit(Long maxUses) {
        if (maxUses == null) { return 1; }
        if (maxUses < 1 || maxUses > Integer.MAX_VALUE) { throw InputText.invalid("使用次数须为正整数且不超过2147483647"); }
        return maxUses.intValue();
    }

    private static Instant issueExpiry(InvitationModels.Issue input, Instant createdAt) {
        if (input.expiresAt() == null) { return createdAt.plus(DEFAULT_VALIDITY); }
        try { return Instant.ofEpochMilli(input.expiresAt().toEpochMilli()); }
        catch (ArithmeticException error) { throw InputText.invalid("失效时间超出支持范围"); }
    }

    public Mono<InvitationModels.View> revoke(Account account, String id, InvitationModels.Revision input) {
        return operations.run(() -> owned(account, id).flatMap(value -> {
            revision(value, input);
            if (!value.hasRemainingUses() || value.getRegistrationId() != null) {
                throw conflict("邀请码使用次数已用完或注册结果待核对，不能撤销");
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
        return Mono.defer(() -> {
            requireAvailableSlot(value);
            return requireEligible(value.getSpec().sponsor()).then(requireNoPending(value.getSpec().sponsor()));
        });
    }

    void requireAvailableSlot(RegistrationInvitation value) {
        if (!value.hasRemainingUses()) { throw conflict("邀请码使用次数已用完"); }
        if (value.getRevokedAt() != null) { throw conflict("邀请码已撤销"); }
        if (!clock.instant().isBefore(value.getSpec().expiresAt())) { throw conflict("邀请码已过期"); }
        if (value.getRegistrationId() != null) { throw conflict("邀请码已有注册请求，请核对原请求结果"); }
        if (value.getPendingAudit() != null) { throw conflict("邀请码有审计待补记，请联系邀请人"); }
    }

    Mono<RegistrationInvitation> reserve(RegistrationInvitation value, String commandId) {
        value.setRegistrationId(commandId);
        value.setBusinessRevision(UUID.randomUUID().toString());
        return operations.write(client.update(value));
    }

    Mono<RegistrationInvitation> conclude(RegistrationInvitation value, InvitationRegistration command) {
        String commandId = command.getMetadata().getName();
        if (!Objects.equals(value.getRegistrationId(), commandId)) {
            // Consuming a use and releasing its reservation share one write. Previous results cannot affect a later registration.
            if (command.getState() == InvitationRegistration.State.FAILED
                || (command.getState() == InvitationRegistration.State.COMPLETED && value.usedCount() > 0)) {
                var pending = value.getPendingAudit();
                return pending != null && pending.id().equals(value.getMetadata().getName() + ":" + commandId)
                    ? finish(value) : Mono.just(value);
            }
            return Mono.error(conflict("邀请码与注册命令关联不符，请联系管理员核对"));
        }
        if (command.getState() == InvitationRegistration.State.COMPLETED) {
            if (!value.hasRemainingUses()) { return finish(value); }
            value.setCompletedUses(value.usedCount() + 1);
            value.setUsedBy(command.getSpec().username());
            value.setUsedAt(command.getCompletedAt());
            value.setRegistrationId(null);
            return change(value, command.getSpec().username(), "REGISTER", commandId, commandId);
        }
        if (command.getState() == InvitationRegistration.State.FAILED) {
            value.setRegistrationId(null);
            return change(value, value.getSpec().sponsor().username(), "REGISTRATION_FAILED", commandId, commandId);
        }
        return Mono.just(value);
    }

    private Mono<Void> requireEligible(Account account) {
        return claims.canSponsorWithinGate(account).flatMap(eligible -> eligible ? Mono.empty()
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                "邀请人须为正常账号，且为超级管理员或拥有有效呼号认领")));
    }
    private Mono<Void> requireNoPending(Account account) {
        return revocations.pendingWithinGate(account).flatMap(pending -> pending.blocked()
            ? Mono.error(InvitationService.conflict("此账号有待完成的撤码任务，请等待办理或联系管理员继续原任务")) : Mono.empty());
    }
    private static InvitationModels.View pendingView(InvitationModels.View view, RegistrationInvitation value, InvitationRevocationCommands.Pending pending) {
        if (!pending.blocked() || value.getSpec().createdAt().isAfter(pending.cutoff()) || !"AVAILABLE".equals(view.state())) { return view; }
        return new InvitationModels.View(view.id(), view.version(), view.businessRevision(), "REVOKING", view.createdAt(), view.expiresAt(),
            view.maxUses(), view.usedCount(), view.usedBy(), view.usedAt(), "账号资格撤码任务待完成，此邀请码不可使用", view.auditPending());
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
    private Mono<InvitationModels.View> view(RegistrationInvitation value) {
        String state = !value.hasRemainingUses() ? "USED" : value.getRevokedAt() != null ? "REVOKED"
            : !clock.instant().isBefore(value.getSpec().expiresAt()) ? "EXPIRED" : "AVAILABLE";
        if (!"AVAILABLE".equals(state) || value.getRegistrationId() == null) {
            return Mono.just(viewOf(value, state, value.getRevokedReason()));
        }
        return client.fetch(InvitationRegistration.class, value.getRegistrationId())
            .map(registration -> viewOf(value, registration.getState() == InvitationRegistration.State.UNKNOWN
                ? "UNKNOWN" : "REGISTERING", registration.getReason()))
            .defaultIfEmpty(viewOf(value, "UNKNOWN", "注册结果待核对，请联系管理员"));
    }
    private static InvitationModels.View viewOf(RegistrationInvitation value, String state, String reason) {
        var spec = value.getSpec();
        return new InvitationModels.View(value.getMetadata().getName(), value.getMetadata().getVersion(),
            value.getBusinessRevision(), state, spec.createdAt(), spec.expiresAt(), spec.useLimit(), value.usedCount(),
            value.getUsedBy(), value.getUsedAt(), reason, value.getPendingAudit() != null);
    }
    private Mono<RegistrationInvitation> change(RegistrationInvitation value, String actor, String action,
                                               String command, String registrationId) {
        value.setBusinessRevision(UUID.randomUUID().toString());
        value.setPendingAudit(event(value, actor, action, command, registrationId));
        return operations.write(client.update(value)).flatMap(this::finish);
    }
    private AuditEvent event(RegistrationInvitation value, String actor, String action, String command, String registrationId) {
        var changes = new ArrayList<>(List.of(new AuditEvent.Change("registrationId", null, registrationId),
            new AuditEvent.Change("sponsor", null, value.getSpec().sponsor().username())));
        if ("ISSUE".equals(action)) {
            changes.add(new AuditEvent.Change("maxUses", null, Integer.toString(value.getSpec().useLimit())));
            changes.add(new AuditEvent.Change("expiresAt", null, value.getSpec().expiresAt().toString()));
        } else if ("REGISTER".equals(action)) {
            changes.add(new AuditEvent.Change("usedCount", Integer.toString(value.usedCount() - 1), Integer.toString(value.usedCount())));
        }
        return new AuditEvent(value.getMetadata().getName() + ":" + command, clock.instant(), actor, null,
            "RegistrationInvitation", value.getMetadata().getName(), action, changes);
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
