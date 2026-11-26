package com.bi1kbu.qsl.invitation;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import com.bi1kbu.qsl.reference.ProfileClaim;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Instant;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

/** The capture lane persists external account facts during maintenance; only processing enters the business gate. */
@Component
public class InvitationRevocationCommands {
    private static final Logger LOG = LoggerFactory.getLogger(InvitationRevocationCommands.class);
    public record Create(String requestId, String username, Instant accountCreatedAt, String reason) { }
    public record View(String id, InvitationRevocationCommand.State state, Account account,
                       InvitationRevocationCommand.Source source, Instant cutoff, String reason, Instant createdAt,
                       Instant completedAt, String error, boolean auditPending, boolean canContinue) { }
    public record Page(List<View> items, int page, int size, long total) { }
    public record Pending(boolean blocked, Instant cutoff) { }
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final QslMaintenance maintenance;
    private final SelfProfileAccounts accounts;
    private final AccessControl access;
    private final InvitationRevocation revocation;
    private final AuditWriter audit;
    private Mono<Void> captureTail = Mono.empty();
    private final Map<Account, Capture> capturing = new HashMap<>();

    public InvitationRevocationCommands(ReactiveExtensionClient client, ReferenceOperations operations, QslMaintenance maintenance,
                                        SelfProfileAccounts accounts, AccessControl access, InvitationRevocation revocation, AuditWriter audit) {
        this.client = client; this.operations = operations; this.maintenance = maintenance; this.accounts = accounts;
        this.access = access; this.revocation = revocation; this.audit = audit;
    }

    public Mono<View> create(Account actor, Create input) {
        return operations.run(() -> reviewer(actor).then(Mono.defer(() -> {
            if (input == null) { throw InputText.invalid("须提供撤码请求"); }
            var target = target(input.username(), input.accountCreatedAt());
            String reason = InputText.required(input.reason(), "撤销原因", 2000);
            String id = RequestIdentity.name("invite-revoke", actor.username() + ":" + actor.createdAt(), input.requestId());
            String digest = RequestIdentity.digest(target.username(), target.createdAt().toString(), reason);
            return client.fetch(InvitationRevocationCommand.class, id).flatMap(existing -> {
                if (!digest.equals(existing.getSpec().requestDigest()) || !actor.equals(existing.getSpec().actor())) {
                    throw InvitationService.conflict("此请求编号已用于其他撤码操作，请核对原请求");
                }
                return Mono.just(existing);
            }).switchIfEmpty(Mono.defer(() -> pendingWithinGate(target).flatMap(pending -> {
                if (pending.blocked()) { throw InvitationService.conflict("此账号已有待完成的撤码任务，请读取原任务并继续办理"); }
                Instant now = Instant.now();
                return capture(id, new InvitationRevocationCommand.Spec(target, InvitationRevocationCommand.Source.MANUAL,
                    input.requestId(), digest, now, reason, actor, now));
            }))).map(InvitationRevocationCommands::view);
        })));
    }

    public Mono<View> get(Account actor, String id) { return reviewer(actor).then(require(id)).map(InvitationRevocationCommands::view); }
    public Mono<Page> list(Account actor, String username, Instant createdAt, int page, int size) {
        if (page < 1 || size < 1 || size > 100) { return Mono.error(InputText.invalid("分页须从1开始，每页1至100条")); }
        var target = target(username, createdAt);
        var options = ListOptions.builder().andQuery(equal("spec.account.username", target.username()))
            .andQuery(equal("spec.account.createdAt", target.createdAt().toString())).build();
        return reviewer(actor).then(client.listBy(InvitationRevocationCommand.class, options, PageRequestImpl.of(page, size,
                Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name")))))
            .map(result -> new Page(result.getItems().stream().map(InvitationRevocationCommands::view).toList(), page, size, result.getTotal()));
    }
    public Mono<View> continueCommand(Account actor, String id) {
        return operations.run(() -> reviewer(actor).then(require(id)).flatMap(command -> {
            if (command.getState() == InvitationRevocationCommand.State.ARCHIVED || !command.active()) { return Mono.just(command); }
            command.setContinuedBy(actor); command.setError(null);
            if (command.getState() == InvitationRevocationCommand.State.FAILED) { command.setState(InvitationRevocationCommand.State.PENDING); }
            return operations.write(client.update(command));
        })).flatMap(command -> process(command.getMetadata().getName()));
    }

    /** No business gate here: a native User update has already committed, even if QSL is under maintenance. */
    public Mono<Void> captureAccountEvent(Account account, InvitationRevocationCommand.Source source, String eventKey, Instant cutoff) {
        if (source == InvitationRevocationCommand.Source.MANUAL || account == null || cutoff == null || eventKey == null) {
            return Mono.error(new IllegalArgumentException("A native account event identity is required"));
        }
        String digest = RequestIdentity.digest(account.username(), account.createdAt().toString(), source.name(), eventKey);
        String id = "invite-event-" + digest.substring(0, 48);
        String reason = source == InvitationRevocationCommand.Source.ACCOUNT_DISABLED ? "邀请人账号已停用" : "邀请人账号已删除或身份改变";
        return Mono.defer(() -> {
            synchronized (capturing) {
                var current = capturing.computeIfAbsent(account, key -> new Capture()); current.count++;
                if (current.cutoff == null || cutoff.isAfter(current.cutoff)) { current.cutoff = cutoff; }
            }
            return client.fetch(InvitationRevocationCommand.class, id).flatMap(existing -> capture(id, existing.getSpec()))
                .switchIfEmpty(Mono.defer(() -> needsCapture(account, cutoff).flatMap(needed -> needed
                    ? capture(id, new InvitationRevocationCommand.Spec(account, source, eventKey, digest, cutoff, reason, null, Instant.now()))
                    : Mono.empty())))
                .doFinally(signal -> { synchronized (capturing) {
                    var current = capturing.get(account); if (--current.count == 0) { capturing.remove(account); }
                } }).then().cache();
        });
    }
    private Mono<Boolean> needsCapture(Account account, Instant cutoff) {
        // An admitted issue may not have reached its invitation write yet; its approved claim already exists.
        return client.countBy(ProfileClaim.class, ListOptions.builder().andQuery(equal("spec.account.username", account.username()))
                .andQuery(equal("spec.account.createdAt", account.createdAt().toString())).build())
            .flatMap(claimCount -> claimCount > 0 ? Mono.just(true)
                : client.countBy(RegistrationInvitation.class, InvitationService.activeOptions(account, cutoff)).map(count -> count > 0));
    }

    /** One indexed query per account; callers already own ReferenceOperations. */
    Mono<Pending> pendingWithinGate(Account account) {
        return captureLane(() -> client.listAll(InvitationRevocationCommand.class, ListOptions.builder()
                .andQuery(equal("spec.account.username", account.username()))
                .andQuery(equal("spec.account.createdAt", account.createdAt().toString())).andQuery(equal("active", "true")).build(), Sort.unsorted())
            .filter(value -> value.active() && account.equals(value.getSpec().account()))
            .map(value -> value.getSpec().cutoff()).reduce((left, right) -> left.isAfter(right) ? left : right)
            .map(cutoff -> mergeCapture(account, new Pending(true, cutoff)))
            .switchIfEmpty(Mono.fromSupplier(() -> mergeCapture(account, new Pending(false, null)))));
    }

    public Mono<View> process(String id) {
        return Mono.defer(() -> {
            if (maintenance.isMaintaining()) { return require(id).map(InvitationRevocationCommands::view); }
            var admitted = new AtomicBoolean(); var stage = new AtomicReference<>("读取任务");
            return operations.run(() -> {
                admitted.set(true);
                return require(id).flatMap(command -> {
                if (command.getState() == InvitationRevocationCommand.State.ARCHIVED || command.getState() == InvitationRevocationCommand.State.FAILED
                    || !command.active()) { return Mono.just(command); }
                var actor = command.getContinuedBy() != null ? command.getContinuedBy() : command.getSpec().actor();
                stage.set("核验办理权限");
                Mono<Void> permitted = actor == null ? Mono.empty() : reviewer(actor);
                return permitted.then(Mono.defer(() -> {
                    if (command.getState() == InvitationRevocationCommand.State.COMPLETED) { stage.set("补记任务审计"); return finishAudit(command); }
                    stage.set("撤销邀请码及补记逐码审计");
                    return revocation.revokeCommandWithinGate(command).then(Mono.defer(() -> {
                        stage.set("保存撤码任务结果");
                        command.setState(InvitationRevocationCommand.State.COMPLETED); command.setCompletedAt(Instant.now()); command.setError(null);
                        command.setPendingAudit(new AuditEvent(id + ":complete", command.getCompletedAt(), actor == null ? "system" : actor.username(),
                            null, "InvitationRevocationCommand", id, "REVOKE_INVITATIONS", List.of(
                                new AuditEvent.Change("account", null, command.getSpec().account().username()),
                                new AuditEvent.Change("cutoff", null, command.getSpec().cutoff().toString()),
                                new AuditEvent.Change("reason", null, command.getSpec().reason()))));
                        return operations.write(client.update(command)).flatMap(saved -> { stage.set("补记任务审计"); return finishAudit(saved); });
                    }));
                }));
                });
            }).map(InvitationRevocationCommands::view).onErrorResume(error -> {
                if (!admitted.get() && error instanceof ResponseStatusException rejection
                    && "QSL 正在维护，请稍后重试".equals(rejection.getReason())) { return require(id).map(InvitationRevocationCommands::view); }
                return recordFailure(id, error, stage.get());
            });
        });
    }

    Flux<String> pendingNames() {
        return client.listAllNames(InvitationRevocationCommand.class,
            ListOptions.builder().andQuery(equal("state", InvitationRevocationCommand.State.PENDING.name())).build(), Sort.by("metadata.name"));
    }
    private Mono<InvitationRevocationCommand> capture(String id, InvitationRevocationCommand.Spec spec) {
        return captureLane(() -> client.fetch(InvitationRevocationCommand.class, id).flatMap(existing -> {
            if (!Objects.equals(existing.getSpec().requestDigest(), spec.requestDigest())) {
                return Mono.error(InvitationService.conflict("撤码事件编号与原记录不符，请联系管理员"));
            }
            return Mono.just(existing);
        }).switchIfEmpty(Mono.defer(() -> {
            var command = new InvitationRevocationCommand(); command.setMetadata(RequestIdentity.metadata(id));
            command.setSpec(spec); command.setState(InvitationRevocationCommand.State.PENDING);
            return operations.write(client.create(command));
        })));
    }
    private Mono<View> recordFailure(String id, Throwable failure, String stage) {
        String detail = failure instanceof ResponseStatusException response && response.getReason() != null
            ? response.getReason() : "操作失败（" + failure.getClass().getSimpleName() + "）";
        // Exception messages can include supplied values; retain stage, type, and stack location without logging those values.
        LOG.warn("Invitation revocation failed id={} stage={} type={} stack={}", id, stage, failure.getClass().getName(),
            java.util.Arrays.toString(failure.getStackTrace()));
        return captureLane(() -> require(id).flatMap(command -> {
            if (command.getState() == InvitationRevocationCommand.State.ARCHIVED || !command.active()) { return Mono.just(command); }
            if (command.getState() != InvitationRevocationCommand.State.COMPLETED) { command.setState(InvitationRevocationCommand.State.FAILED); }
            String message = stage + "未完成：" + detail + "。请核对后继续原任务；若索引待核对，须先重启 Halo";
            command.setError(message.length() > 2000 ? message.substring(0, 2000) : message);
            return operations.write(client.update(command));
        })).map(InvitationRevocationCommands::view);
    }
    private Mono<InvitationRevocationCommand> finishAudit(InvitationRevocationCommand command) {
        if (command.getPendingAudit() == null) { return Mono.just(command); }
        return audit.append(command.getPendingAudit()).then(Mono.defer(() -> {
            command.setPendingAudit(null); command.setError(null); return operations.write(client.update(command));
        }));
    }
    private <T> Mono<T> captureLane(Supplier<Mono<T>> work) {
        return Mono.defer(() -> {
            var done = Sinks.<Void>one(); Mono<Void> previous;
            synchronized (this) { previous = captureTail; captureTail = done.asMono(); }
            return previous.then(Mono.defer(work)).doFinally(signal -> done.tryEmitEmpty()).cache();
        });
    }
    private Pending mergeCapture(Account account, Pending stored) {
        synchronized (capturing) {
            var current = capturing.get(account);
            if (current == null) { return stored; }
            return new Pending(true, stored.cutoff() == null || current.cutoff.isAfter(stored.cutoff()) ? current.cutoff : stored.cutoff());
        }
    }
    private static final class Capture { private int count; private Instant cutoff; }
    private Mono<Void> reviewer(Account actor) {
        return accounts.require(actor).then(access.actorFor(actor.username())).flatMap(current -> current.callsignAdmin() || current.superuser()
            ? Mono.empty() : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "仅呼号管理员或超级管理员可以办理邀请码撤销")));
    }
    private Mono<InvitationRevocationCommand> require(String id) {
        return client.fetch(InvitationRevocationCommand.class, id).filter(value -> value.getMetadata().getDeletionTimestamp() == null)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "不存在此撤码任务")));
    }
    private static Account target(String username, Instant createdAt) {
        String checked = InputText.required(username, "账号用户名", 63);
        if (createdAt == null) { throw InputText.invalid("须提供原账号创建时间，不能仅凭同名账号撤码"); }
        return new Account(checked, createdAt);
    }
    static View view(InvitationRevocationCommand command) {
        return new View(command.getMetadata().getName(), command.getState(), command.getSpec().account(), command.getSpec().source(),
            command.getSpec().cutoff(), command.getSpec().reason(), command.getSpec().createdAt(), command.getCompletedAt(), command.getError(),
            command.getPendingAudit() != null && command.getState() != InvitationRevocationCommand.State.ARCHIVED,
            command.getState() != InvitationRevocationCommand.State.ARCHIVED && (command.getState() == InvitationRevocationCommand.State.FAILED
                || command.getPendingAudit() != null));
    }
}
