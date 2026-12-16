package com.bi1kbu.qsl.teammail;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.reference.SharedProfileService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Instant;
import java.util.List;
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

/** Team templates and explicit, immutable, single-attempt manual messages. */
@Component
public class TeamMailService {
    private static final Sort TEMPLATES = Sort.by(Sort.Order.desc("spec.updatedAt"), Sort.Order.asc("metadata.name"));
    private static final Sort MESSAGES = Sort.by(Sort.Order.desc("spec.createdAt"), Sort.Order.asc("metadata.name"));
    private final ReactiveExtensionClient client;
    private final SelfProfileAccounts accounts;
    private final AccessControl access;
    private final SharedProfileService profiles;
    private final TeamMailOperations operations;
    private final AuditWriter audit;
    private final TeamMailGateway gateway;

    public TeamMailService(ReactiveExtensionClient client, SelfProfileAccounts accounts, AccessControl access,
                           SharedProfileService profiles, TeamMailOperations operations, AuditWriter audit, TeamMailGateway gateway) {
        this.client = client; this.accounts = accounts; this.access = access; this.profiles = profiles;
        this.operations = operations; this.audit = audit; this.gateway = gateway;
    }

    public Mono<TeamMailModels.Capabilities> capabilities(Account account) {
        return operations.run(() -> authorized(account)
            .map(actor -> new TeamMailModels.Capabilities(true, actor.superuser(), TeamMailText.actorKey(account))));
    }

    public Mono<List<TeamMailModels.Recipient>> recipients(Account account, String query) {
        return operations.run(() -> authorized(account).flatMap(actor -> {
            String subject = CallsignSubject.query(query);
            if (subject == null) { return Mono.just(List.of()); }
            return profiles.subjectSuggestions(subject, 20).flatMapMany(Flux::fromIterable)
                .concatMap(value -> profiles.contact(actor, value)
                    .filter(contact -> contact.email() != null && !contact.email().isBlank())
                    .map(contact -> new TeamMailModels.Recipient(contact.profileId(), value, contact.email())))
                .collectList().flatMap(results -> readAudit(account, "SharedProfile", "team-mail-recipients", "READ_MAIL_RECIPIENTS", results.size())
                    .thenReturn(results));
        }));
    }

    public Mono<TeamMailModels.Page<TeamMailModels.TemplateView>> templates(Account account, int page, int size, Boolean enabled) {
        return operations.run(() -> authorized(account).then(Mono.defer(() -> {
            page(page, size);
            var options = ListOptions.builder();
            if (enabled != null) { options.andQuery(equal("spec.enabled", enabled.toString())); }
            return client.listBy(TeamMailTemplate.class, options.build(), PageRequestImpl.of(page, size, TEMPLATES))
                .map(result -> new TeamMailModels.Page<>(result.getItems().stream().map(TeamMailService::templateView).toList(),
                    page, size, result.getTotal()));
        })));
    }

    public Mono<TeamMailModels.TemplateView> template(Account account, String id) {
        return operations.run(() -> authorized(account).then(requireTemplate(id)).map(TeamMailService::templateView));
    }

    public Mono<TeamMailModels.TemplateView> createTemplate(Account account, TeamMailModels.TemplateInput input) {
        return operations.run(() -> authorized(account).then(Mono.defer(() -> {
            var content = templateCommand(input);
            String id = RequestIdentity.name("team-mail-template", TeamMailText.actorKey(account), input.requestId());
            String digest = RequestIdentity.digest(content.name(), content.subject(), content.body(), Boolean.toString(content.enabled()));
            return client.fetch(TeamMailTemplate.class, id).flatMap(existing -> {
                if (!digest.equals(existing.getCreationDigest())) { throw conflict("此请求编号已用于其他模板内容"); }
                return existing.getPendingAudit() != null && "CREATE".equals(existing.getPendingAudit().action())
                    ? finishTemplateAudit(existing) : Mono.just(existing);
            }).switchIfEmpty(Mono.defer(() -> {
                Instant now = Instant.now();
                var value = new TeamMailTemplate();
                value.setMetadata(RequestIdentity.metadata(id));
                value.setSpec(new TeamMailTemplate.Spec(content.name(), content.subject(), content.body(), content.enabled(),
                    account.username(), now, account.username(), now));
                value.setCreationDigest(digest); value.setBusinessRevision(UUID.randomUUID().toString());
                value.setPendingAudit(event(id + ":create", account, "TeamMailTemplate", id, "CREATE", now,
                    List.of(new AuditEvent.Change("name", null, content.name()),
                        new AuditEvent.Change("enabled", null, Boolean.toString(content.enabled())))));
                return operations.write(client.create(value)).flatMap(this::finishTemplateAudit);
            })).map(TeamMailService::templateView);
        })));
    }

    public Mono<TeamMailModels.TemplateView> updateTemplate(Account account, String id, TeamMailModels.TemplateInput input) {
        return operations.run(() -> authorized(account).then(requireTemplate(id)).flatMap(value -> {
            var content = templateCommand(input);
            if (input.version() == null || input.version() < 0 || input.businessRevision() == null) {
                throw InputText.invalid("须提供模板当前版本和业务修订标识");
            }
            if (!input.version().equals(value.getMetadata().getVersion())
                || !input.businessRevision().equals(value.getBusinessRevision())) { throw conflict("模板已改变，请重新读取后编辑"); }
            if (value.getPendingAudit() != null) { throw conflict("模板有待补审计，请先补记"); }
            var before = value.getSpec();
            if (before.name().equals(content.name()) && before.subject().equals(content.subject())
                && before.body().equals(content.body()) && before.enabled() == content.enabled()) { return Mono.just(value); }
            Instant now = Instant.now();
            value.setSpec(new TeamMailTemplate.Spec(content.name(), content.subject(), content.body(), content.enabled(),
                before.createdBy(), before.createdAt(), account.username(), now));
            value.setBusinessRevision(UUID.randomUUID().toString());
            value.setPendingAudit(event(id + ":update:" + value.getBusinessRevision(), account, "TeamMailTemplate", id, "UPDATE", now,
                List.of(new AuditEvent.Change("name", before.name(), content.name()),
                    new AuditEvent.Change("enabled", Boolean.toString(before.enabled()), Boolean.toString(content.enabled())),
                    new AuditEvent.Change("contentDigest", RequestIdentity.digest(before.subject(), before.body()),
                        RequestIdentity.digest(content.subject(), content.body())))));
            return operations.write(client.update(value)).flatMap(this::finishTemplateAudit);
        }).map(TeamMailService::templateView));
    }

    public Mono<TeamMailModels.TemplateView> retryTemplateAudit(Account account, String id) {
        return operations.run(() -> authorized(account).then(requireTemplate(id)).flatMap(this::finishTemplateAudit).map(TeamMailService::templateView));
    }

    public Mono<TeamMailModels.Preview> preview(Account account, TeamMailModels.PreviewInput input) {
        return operations.run(() -> authorized(account).then(Mono.defer(() -> {
            if (input == null) { throw InputText.invalid("须提供邮件预览内容"); }
            String recipient = TeamMailText.mailbox(input.recipient());
            var rendered = TeamMailText.render(input.subject(), input.body(), input.variables());
            return gateway.prepare().map(sender -> {
                TeamMailText.mailbox(sender.senderAddress()); TeamMailText.senderName(sender.senderName());
                return new TeamMailModels.Preview(recipient, rendered.subject(), rendered.body(),
                    sender.senderAddress(), sender.senderName(), TeamMailText.previewDigest(account, recipient, rendered.subject(),
                        rendered.body(), sender.senderAddress(), sender.senderName()));
            });
        })));
    }

    public Mono<TeamMailModels.MessageView> send(Account account, TeamMailModels.SendInput input) {
        return operations.run(() -> authorized(account).then(Mono.defer(() -> {
            if (input == null) { throw InputText.invalid("须提供已确认的邮件内容"); }
            String id = TeamMailText.messageId(account, input.requestId());
            String recipient = TeamMailText.mailbox(input.recipient());
            TeamMailText.validateContent(input.subject(), input.body());
            String senderAddress = TeamMailText.mailbox(input.senderAddress());
            TeamMailText.senderName(input.senderName());
            if (input.previewDigest() == null || !input.previewDigest().matches("[0-9a-f]{64}")) {
                throw InputText.invalid("请先预览并确认邮件内容");
            }
            if (!TeamMailText.previewDigest(account, recipient, input.subject(), input.body(), senderAddress, input.senderName())
                .equals(input.previewDigest())) { throw conflict("邮件内容或发件身份与预览不一致，请重新预览并确认"); }
            String digest = TeamMailText.requestDigest(recipient, input.subject(), input.body(), input.previewDigest());
            return client.fetch(TeamMailMessage.class, id).flatMap(existing -> {
                if (!account.equals(existing.getSpec().creator()) || !digest.equals(existing.getSpec().requestDigest())) {
                    throw conflict("此请求编号已用于其他邮件内容，请查询原记录");
                }
                // Replayed requests never resume a submission, including when its start audit failed.
                return finishMessageAudit(existing);
            }).switchIfEmpty(Mono.defer(() -> gateway.prepare().map(sender -> new Ready(sender, null))
                .onErrorResume(ResponseStatusException.class, error -> error.getStatusCode().value() == 503
                    ? Mono.just(new Ready(null, "MAIL_CONFIGURATION_UNAVAILABLE")) : Mono.error(error))
                .flatMap(ready -> {
                if (ready.sender() != null && (!senderAddress.equals(ready.sender().senderAddress())
                    || !input.senderName().equals(ready.sender().senderName()))) {
                    throw conflict("发件身份已改变，请重新预览并确认");
                }
                Instant now = Instant.now();
                var message = new TeamMailMessage();
                message.setMetadata(RequestIdentity.metadata(id));
                message.setSpec(new TeamMailMessage.Spec(account, input.requestId(), digest, recipient, input.subject(), input.body(),
                    senderAddress, input.senderName(), now));
                boolean configured = ready.sender() != null;
                message.setState(configured ? TeamMailMessage.State.STARTED : TeamMailMessage.State.FAILED);
                message.setStartedAt(configured ? now : null); message.setFinishedAt(configured ? null : now);
                message.setFailure(ready.failure());
                message.setPendingAudit(event(id + ":start", account, "TeamMailMessage", id, configured ? "START_SEND" : "SEND_FAILED", now,
                    List.of(new AuditEvent.Change("state", null, message.getState().name()))));
                return operations.write(client.create(message)).flatMap(this::finishMessageAudit)
                    .flatMap(started -> !configured ? Mono.just(started) : authorized(account)
                        .then(Mono.defer(() -> ready.sender().send(started.getSpec()))
                            .onErrorReturn(new EqslSmtpSender.Result(EqslSmtpSender.Outcome.UNKNOWN,
                                EqslSmtpSender.Reason.SEND_OUTCOME_UNKNOWN, null, null, false)))
                        .flatMap(result -> finishSend(account, started, result)));
            }))).map(TeamMailService::messageView);
        })));
    }
    private record Ready(TeamMailGateway.Prepared sender, String failure) { }

    public Mono<TeamMailModels.Page<TeamMailModels.MessageSummary>> messages(Account account, int page, int size) {
        return operations.run(() -> authorized(account).flatMap(actor -> {
            page(page, size);
            var options = ListOptions.builder();
            if (!actor.superuser()) {
                options.andQuery(equal("spec.creator.username", account.username()))
                    .andQuery(equal("spec.creator.createdAt", account.createdAt().toString()));
            }
            return client.listBy(TeamMailMessage.class, options.build(), PageRequestImpl.of(page, size, MESSAGES))
                .flatMap(result -> readAudit(account, "TeamMailMessage", "team-mail-records", "READ_LIST", result.getItems().size())
                    .thenReturn(new TeamMailModels.Page<>(result.getItems().stream().map(TeamMailService::messageSummary).toList(),
                        page, size, result.getTotal())));
        }));
    }

    public Mono<TeamMailModels.MessageView> message(Account account, String id) {
        return operations.run(() -> authorized(account).flatMap(actor -> requireMessage(account, actor, id))
            .flatMap(value -> readAudit(account, "TeamMailMessage", value.getMetadata().getName(), "READ_CONTENT", 1)
                .thenReturn(messageView(value))));
    }

    public Mono<TeamMailModels.MessageView> request(Account account, String requestId) {
        return message(account, TeamMailText.messageId(account, requestId));
    }

    public Mono<TeamMailModels.MessageView> retryMessageAudit(Account account, String id) {
        return operations.run(() -> authorized(account).flatMap(actor -> requireMessage(account, actor, id))
            .flatMap(this::finishMessageAudit).map(TeamMailService::messageView));
    }

    private Mono<TeamMailMessage> finishSend(Account account, TeamMailMessage message, EqslSmtpSender.Result result) {
        var state = switch (result.outcome()) {
            case ACCEPTED -> TeamMailMessage.State.SUBMITTED_TO_SMTP;
            case FAILED -> TeamMailMessage.State.FAILED;
            case UNKNOWN -> TeamMailMessage.State.UNKNOWN;
        };
        message.setState(state); message.setFinishedAt(Instant.now());
        message.setFailure(state == TeamMailMessage.State.SUBMITTED_TO_SMTP ? null : result.reason().name());
        message.setPendingAudit(event(message.getMetadata().getName() + ":finish", account, "TeamMailMessage",
            message.getMetadata().getName(), "FINISH_SEND", message.getFinishedAt(),
            List.of(new AuditEvent.Change("state", "STARTED", state.name()))));
        return operations.write(client.update(message)).flatMap(this::finishMessageAudit);
    }

    private Mono<Actor> authorized(Account account) {
        return accounts.require(account).then(access.actorFor(account.username()))
            .filter(actor -> actor.callsignAdmin() || actor.superuser())
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "仅呼号管理员和超级管理员可以使用邮件发送")));
    }
    private Mono<TeamMailTemplate> requireTemplate(String id) {
        return client.fetch(TeamMailTemplate.class, InputText.required(id, "模板编号", 253))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "邮件模板不存在")));
    }
    private Mono<TeamMailMessage> requireMessage(Account account, Actor actor, String id) {
        return client.fetch(TeamMailMessage.class, InputText.required(id, "邮件编号", 253))
            .filter(value -> actor.superuser() || account.equals(value.getSpec().creator()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "邮件记录不存在或无权查看")));
    }
    private Mono<TeamMailTemplate> finishTemplateAudit(TeamMailTemplate value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null); return operations.write(client.update(value));
        }));
    }
    private Mono<TeamMailMessage> finishMessageAudit(TeamMailMessage value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null); return operations.write(client.update(value));
        }));
    }
    private Mono<Void> readAudit(Account account, String kind, String id, String action, int count) {
        return audit.append(event(id + ":read:" + UUID.randomUUID(), account, kind, id, action, Instant.now(),
            List.of(new AuditEvent.Change("count", null, Integer.toString(count)))));
    }
    private static AuditEvent event(String key, Account account, String kind, String id, String action, Instant now, List<AuditEvent.Change> changes) {
        return new AuditEvent(key, now, account.username(), null, kind, id, action, changes);
    }
    private static TemplateCommand templateCommand(TeamMailModels.TemplateInput input) {
        if (input == null || input.enabled() == null) { throw InputText.invalid("须提供完整邮件模板及启用状态"); }
        String name = InputText.required(input.name(), "模板名称", 100);
        if (name.codePoints().anyMatch(Character::isISOControl)) { throw InputText.invalid("模板名称不能包含控制字符"); }
        TeamMailText.variables(input.subject(), input.body());
        return new TemplateCommand(name, input.subject(), input.body(), input.enabled());
    }
    private record TemplateCommand(String name, String subject, String body, boolean enabled) { }
    private static TeamMailModels.TemplateView templateView(TeamMailTemplate value) {
        var spec = value.getSpec();
        return new TeamMailModels.TemplateView(value.getMetadata().getName(), value.getMetadata().getVersion(), value.getBusinessRevision(),
            spec.name(), spec.subject(), spec.body(), spec.enabled(), TeamMailText.variables(spec.subject(), spec.body()), spec.createdBy(),
            spec.createdAt(), spec.updatedBy(), spec.updatedAt(), value.getPendingAudit() != null);
    }
    private static TeamMailModels.MessageSummary messageSummary(TeamMailMessage value) {
        var spec = value.getSpec();
        return new TeamMailModels.MessageSummary(value.getMetadata().getName(), spec.requestId(), spec.recipient(), spec.subject(),
            spec.senderAddress(), spec.senderName(), value.visibleState(), failure(value), spec.creator().username(), spec.createdAt(),
            value.getStartedAt(), value.getFinishedAt(), value.getPendingAudit() != null);
    }
    private static TeamMailModels.MessageView messageView(TeamMailMessage value) {
        var spec = value.getSpec();
        return new TeamMailModels.MessageView(value.getMetadata().getName(), spec.requestId(), spec.recipient(), spec.subject(), spec.body(),
            spec.senderAddress(), spec.senderName(), value.visibleState(), failure(value), spec.creator().username(), spec.createdAt(),
            value.getStartedAt(), value.getFinishedAt(), value.getPendingAudit() != null);
    }
    private static String failure(TeamMailMessage value) {
        if (value.visibleState() == TeamMailMessage.State.UNKNOWN && value.getFailure() == null) { return "提交中断，发送结果未知，不再重试"; }
        if (value.getFailure() == null) { return null; }
        return switch (value.getFailure()) {
            case "MAIL_CONFIGURATION_UNAVAILABLE" -> "Halo 邮件配置不可用，本次未提交 SMTP，不再重试";
            case "PREPARATION_FAILED" -> "发送准备失败，不再重试";
            case "CONNECTION_FAILED" -> "SMTP 连接或认证失败，不再重试";
            case "SMTP_REJECTED" -> "SMTP 服务器拒绝本次邮件，不再重试";
            case "SEND_OUTCOME_UNKNOWN" -> "SMTP 提交结果未知，不再重试";
            default -> "发送结果待核对，不再重试";
        };
    }
    private static void page(int page, int size) {
        if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("页码须大于 0，每页条数须为 1–100"); }
    }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
