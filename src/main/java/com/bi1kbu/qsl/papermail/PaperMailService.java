package com.bi1kbu.qsl.papermail;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.net.URI;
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
import run.halo.app.infra.ExternalUrlSupplier;

/** Durable, single-attempt notifications. No background scan and no retry of failed/unknown attempts. */
@Component
public class PaperMailService implements PaperMailRecorder {
    private static final Sort ORDER = Sort.by(Sort.Order.desc("spec.event.occurredAt"), Sort.Order.asc("metadata.name"));
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final AccessControl access;
    private final PaperMailOperations operations;
    private final AuditWriter audit;
    private final PaperMailGateway gateway;
    private final ExternalUrlSupplier urls;
    private final String session;

    @Autowired
    public PaperMailService(ReactiveExtensionClient client, CallsignService callsigns, AccessControl access,
                            PaperMailOperations operations, AuditWriter audit, PaperMailGateway gateway,
                            ExternalUrlSupplier urls) {
        this(client, callsigns, access, operations, audit, gateway, urls, PaperMailEvent.currentSession());
    }
    PaperMailService(ReactiveExtensionClient client, CallsignService callsigns, AccessControl access,
                     PaperMailOperations operations, AuditWriter audit, PaperMailGateway gateway,
                     ExternalUrlSupplier urls, String session) {
        this.client = client; this.callsigns = callsigns; this.access = access; this.operations = operations;
        this.audit = audit; this.gateway = gateway;
        this.urls = urls; this.session = session;
    }

    @Override public Mono<Void> recordEvent(Actor actor, PaperMailEvent event) {
        return operations.run(() -> requireEventOperator(actor, event, false)
            .flatMap(current -> recordWithinOperation(current, event))).then().onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "业务已完成，邮件记录待处理；请核对原业务记录并重试原操作，勿重复新增业务", error));
    }
    private Mono<PaperMailNotice> recordWithinOperation(Actor current, PaperMailEvent event) {
        String id = idFor(event);
        return client.fetch(PaperMailNotice.class, id).flatMap(existing -> {
            if (!existing.getSpec().event().equals(event) || existing.getSpec().test()) {
                return Mono.error(conflict("邮件事件编号已对应其他业务内容，请核对原记录"));
            }
            // An original command replay only recovers its record/audit, never triggers another send.
            return finishAudit(existing);
        }).switchIfEmpty(Mono.defer(() -> settings(event.callsignId()).flatMap(settings -> {
            if (settings.getPendingAudit() != null) { throw conflict("纸卡邮件策略有待补审计，请先补记"); }
            var policy = settings.getSpec().policy(event.scene());
            return siteSettings().flatMap(site -> {
                if (site.getPendingAudit() != null) { throw conflict("团队邮件开关有待补审计，请先补记"); }
                boolean sameSession = session.equals(event.originSession());
                var state = !sameSession || policy == PaperMailSettings.Policy.AUTO_SKIP
                    ? PaperMailNotice.State.SKIPPED : PaperMailNotice.State.WAITING;
                String reason = !sameSession ? "INTERRUPTED_BEFORE_NOTICE"
                    : policy == PaperMailSettings.Policy.AUTO_SKIP ? "POLICY_SKIP"
                    : policy == PaperMailSettings.Policy.AUTO_SEND && !site.getSpec().autoEnabled() ? "TEAM_AUTO_DISABLED" : null;
                return createNotice(current, event, policy, false, state, reason).flatMap(notice ->
                    sameSession && policy == PaperMailSettings.Policy.AUTO_SEND && site.getSpec().autoEnabled()
                        ? sendWithinOperation(current, notice) : Mono.just(notice));
            });
        })));
    }

    public static String idFor(PaperMailEvent event) {
        return "paper-mail-" + RequestIdentity.digest(event.callsignId(), event.eventId());
    }

    public Mono<PaperMailModels.SettingsView> getSettings(Actor actor, String scope) {
        return operations.run(() -> requireOperator(actor, scope).then(settings(scope)).map(PaperMailService::settingsView));
    }
    public Mono<PaperMailModels.SettingsView> saveSettings(Actor actor, String scope, PaperMailModels.SettingsInput input) {
        return operations.run(() -> requireManager(actor, scope).flatMap(current -> settings(scope).flatMap(value -> {
            if (input == null || input.produced() == null || input.dispatched() == null || input.received() == null) {
                throw InputText.invalid("须明确制卡、投递和收卡三个邮件策略");
            }
            checkVersion(value.getMetadata().getVersion(), input.version());
            if (value.getPendingAudit() != null) { throw conflict("邮件策略有审计待补记，请先补记"); }
            var old = value.getSpec();
            if (value.getMetadata().getVersion() != 0 && old.produced() == input.produced()
                && old.dispatched() == input.dispatched() && old.received() == input.received()) { return Mono.just(value); }
            Instant now = Instant.now();
            value.setSpec(new PaperMailSettings.Spec(scope, input.produced(), input.dispatched(), input.received(), current.username(), now));
            value.setPendingAudit(event(value.getMetadata().getName(), scope, current.username(), "PaperMailSettings", "UPDATE", now,
                List.of(new AuditEvent.Change("produced", old.produced().name(), input.produced().name()),
                    new AuditEvent.Change("dispatched", old.dispatched().name(), input.dispatched().name()),
                    new AuditEvent.Change("received", old.received().name(), input.received().name()))));
            boolean fresh = value.getMetadata().getVersion() == 0;
            if (fresh) { value.getMetadata().setVersion(null); }
            return operations.write(fresh ? client.create(value) : client.update(value)).flatMap(this::finishSettingsAudit);
        })).map(PaperMailService::settingsView));
    }
    public Mono<PaperMailModels.SettingsView> retrySettingsAudit(Actor actor, String scope) {
        return operations.run(() -> requireManager(actor, scope).then(settings(scope))
            .flatMap(this::finishSettingsAudit).map(PaperMailService::settingsView));
    }
    public Mono<PaperMailModels.SiteView> getSiteSettings(Actor actor) {
        return operations.run(() -> access.requireSuperuser(actor).then(siteSettings()).map(PaperMailService::siteView));
    }
    public Mono<PaperMailModels.SiteView> saveSiteSettings(Actor actor, PaperMailModels.SiteInput input) {
        return operations.run(() -> access.requireSuperuser(actor).flatMap(current -> siteSettings().flatMap(value -> {
            if (input == null || input.autoEnabled() == null) { throw InputText.invalid("须明确团队自动通知开关"); }
            checkVersion(value.getMetadata().getVersion(), input.version());
            if (value.getPendingAudit() != null) { throw conflict("团队邮件开关有审计待补记，请先补记"); }
            if (value.getMetadata().getVersion() != 0 && value.getSpec().autoEnabled() == input.autoEnabled()) { return Mono.just(value); }
            Instant now = Instant.now();
            boolean old = value.getSpec().autoEnabled();
            value.setSpec(new PaperMailSiteSettings.Spec(input.autoEnabled(), current.username(), now));
            value.setPendingAudit(event(PaperMailSiteSettings.ID, null, current.username(), "PaperMailSiteSettings", "UPDATE", now,
                List.of(new AuditEvent.Change("autoEnabled", Boolean.toString(old), input.autoEnabled().toString()))));
            boolean fresh = value.getMetadata().getVersion() == 0;
            if (fresh) { value.getMetadata().setVersion(null); }
            return operations.write(fresh ? client.create(value) : client.update(value)).flatMap(this::finishSiteAudit);
        })).map(PaperMailService::siteView));
    }
    public Mono<PaperMailModels.SiteView> retrySiteAudit(Actor actor) {
        return operations.run(() -> access.requireSuperuser(actor).then(siteSettings())
            .flatMap(this::finishSiteAudit).map(PaperMailService::siteView));
    }

    public Mono<PaperMailModels.Page> list(Actor actor, String scope, int page, int size, String sourceId) {
        return operations.run(() -> {
            if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("页码须大于 0，每页条数须为 1–100"); }
            String source = InputText.optional(sourceId, "业务记录编号", 253);
            return (source == null ? requireOperator(actor, scope) : requireSourceOperator(actor, scope, source)).flatMap(current -> {
                var options = ListOptions.builder().andQuery(equal("spec.event.callsignId", scope));
                if (source != null) { options.andQuery(equal("spec.event.sourceId", source)); }
                return client.listBy(PaperMailNotice.class, options.build(), PageRequestImpl.of(page, size, ORDER))
                    .flatMap(result -> audit.append(event("paper-mail-list", scope, current.username(), "PaperMailNotice", "READ", Instant.now(), List.of()))
                        .thenReturn(new PaperMailModels.Page(result.getItems().stream().map(this::view).toList(), page, size, result.getTotal())));
            });
        });
    }
    public Mono<PaperMailModels.View> get(Actor actor, String scope, String id) {
        return operations.run(() -> requireNotice(scope, id).flatMap(notice ->
            requireEventOperator(actor, notice.getSpec().event(), notice.getSpec().test())
                .flatMap(current -> audit.append(event(id, scope, current.username(), "PaperMailNotice", "READ", Instant.now(), List.of()))
                    .thenReturn(view(notice)))));
    }
    public Mono<PaperMailModels.View> send(Actor actor, String scope, String id, PaperMailModels.Change input) {
        return operations.run(() -> requireNotice(scope, id).flatMap(notice ->
            requireEventOperator(actor, notice.getSpec().event(), notice.getSpec().test()).flatMap(current -> {
            if (notice.getPendingAudit() != null) { throw conflict("邮件记录有审计待补记，请先补记"); }
            if (notice.getState() != PaperMailNotice.State.WAITING) { return Mono.just(notice); }
            checkVersion(notice.getMetadata().getVersion(), input == null ? null : input.version());
            return sendWithinOperation(current, notice);
        })).map(this::view));
    }
    public Mono<PaperMailModels.View> skip(Actor actor, String scope, String id, PaperMailModels.Change input) {
        return operations.run(() -> requireNotice(scope, id).flatMap(notice ->
            requireEventOperator(actor, notice.getSpec().event(), notice.getSpec().test()).flatMap(current -> {
            if (notice.getPendingAudit() != null) { throw conflict("邮件记录有审计待补记，请先补记"); }
            if (notice.getState() != PaperMailNotice.State.WAITING) { return Mono.just(notice); }
            checkVersion(notice.getMetadata().getVersion(), input == null ? null : input.version());
            return finish(notice, current.username(), PaperMailNotice.State.SKIPPED, "MANUAL_SKIP");
        })).map(this::view));
    }
    public Mono<PaperMailModels.View> retryAudit(Actor actor, String scope, String id) {
        return operations.run(() -> requireNotice(scope, id).flatMap(notice ->
            requireEventOperator(actor, notice.getSpec().event(), notice.getSpec().test())
                .then(Mono.defer(() -> finishAudit(notice)))).map(this::view));
    }
    public Mono<Void> recover(Actor actor, String scope, PaperMailModels.RecoverInput input) {
        return operations.run(() -> {
            if (input == null) { throw InputText.invalid("须提供原业务记录编号"); }
            String id = InputText.required(input.sourceId(), "业务记录编号", 253);
            return requireSourceOperator(actor, scope, id).flatMap(current -> client.fetch(Card.class, id).filter(card -> scope.equals(card.getSpec().callsignId()))
                .map(card -> card.getPaperMailEvent() == null ? List.<PaperMailEvent>of() : List.of(card.getPaperMailEvent()))
                .switchIfEmpty(client.fetch(ReceivedItem.class, id).filter(item -> scope.equals(item.getSpec().callsignId()))
                    .map(item -> item.getPaperMailEvent() == null ? List.<PaperMailEvent>of() : List.of(item.getPaperMailEvent())))
                .switchIfEmpty(client.fetch(Parcel.class, id).filter(parcel -> parcel.callsignIds().contains(scope))
                    .map(parcel -> parcel.getPaperMailEvents().stream().filter(event -> scope.equals(event.callsignId())).toList()))
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前实例中不存在此业务记录")))
                .flatMap(events -> Flux.fromIterable(events).concatMap(event -> requireCurrentSource(event)
                    .then(recordWithinOperation(current, event))).then()));
        });
    }
    public Mono<PaperMailModels.BatchResult> batchSend(Actor actor, String scope, PaperMailModels.BatchInput input) {
        return Mono.defer(() -> {
            if (input == null || input.ids() == null || input.ids().isEmpty() || input.ids().size() > 100) {
                throw InputText.invalid("每次须选择 1–100 封待发送邮件");
            }
            var ids = input.ids().stream().map(id -> InputText.required(id, "邮件编号", 253)).distinct().toList();
            return Flux.fromIterable(ids).concatMap(id ->
                operations.run(() -> requireNotice(scope, id).flatMap(notice ->
                    requireEventOperator(actor, notice.getSpec().event(), notice.getSpec().test())
                    .flatMap(current -> notice.getPendingAudit() != null ? Mono.error(conflict("邮件有待补审计"))
                        : notice.getState() == PaperMailNotice.State.WAITING ? sendWithinOperation(current, notice) : Mono.just(notice))))
                    .map(notice -> new PaperMailModels.BatchItem(id, notice.visibleState(), failureText(notice.getFailure())))
                    .onErrorResume(error -> Mono.just(new PaperMailModels.BatchItem(id, null,
                        error instanceof ResponseStatusException status ? status.getReason() : "邮件办理失败，请核对原记录"))))
                .collectList().map(items -> new PaperMailModels.BatchResult(items, items.size(),
                    items.stream().filter(item -> item.state() == PaperMailNotice.State.SUBMITTED_TO_SMTP).count(),
                    items.stream().filter(item -> item.state() == PaperMailNotice.State.SKIPPED).count(),
                    items.stream().filter(item -> item.state() == null || item.state() == PaperMailNotice.State.FAILED
                        || item.state() == PaperMailNotice.State.UNKNOWN).count()));
        }).cache();
    }
    public Mono<PaperMailModels.View> test(Actor actor, String scope, PaperMailModels.TestInput input) {
        return operations.run(() -> requireOperator(actor, scope).flatMap(current -> callsigns.requireOperation(current, scope, PermissionNode.P03)
            .flatMap(instance -> {
                if (input == null || input.scene() == null) { throw InputText.invalid("须选择测试邮件场景"); }
                String email = PaperMailEvent.normalizeEmail(input.email());
                if (email == null) { throw InputText.invalid("须填写测试收件邮箱"); }
                String id = RequestIdentity.name("paper-mail-test", scope + ":" + current.username(), input.requestId());
                String noticeId = "paper-mail-" + RequestIdentity.digest(scope, id);
                return client.fetch(PaperMailNotice.class, noticeId).flatMap(existing -> {
                    if (!existing.getSpec().test() || !existing.getSpec().createdBy().equals(current.username())
                        || existing.getSpec().event().scene() != input.scene() || !existing.getSpec().event().email().equals(email)) {
                        throw conflict("此请求编号已用于其他测试邮件，请重新核对");
                    }
                    return finishAudit(existing);
                }).switchIfEmpty(Mono.defer(() -> {
                    Instant now = Instant.now();
                    var event = new PaperMailEvent(id, scope, input.scene(), "TEST", instance.getSpec().callsign(),
                        instance.getSpec().callsign(), input.scene() == PaperMailEvent.Scene.RECEIVED ? List.of() : List.of("C-TEST"), email, now,
                        input.scene() == PaperMailEvent.Scene.RECEIVED ? now.atOffset(java.time.ZoneOffset.UTC).toLocalDate().toString() : null,
                        input.scene() == PaperMailEvent.Scene.RECEIVED ? "R-TEST" : null,
                        input.scene() == PaperMailEvent.Scene.DISPATCHED ? "/receipt#test" : null, session);
                    return createNotice(current, event, PaperMailSettings.Policy.MANUAL, true, PaperMailNotice.State.WAITING, null)
                        .flatMap(notice -> sendWithinOperation(current, notice));
                }));
            })).map(this::view));
    }

    public Mono<PaperMailText.Rendered> preview(Actor actor, String scope, PaperMailEvent.Scene scene) {
        return operations.run(() -> requireOperator(actor, scope).flatMap(current ->
            callsigns.requireOperation(current, scope, PermissionNode.P03).map(instance -> {
                if (scene == null) { throw InputText.invalid("须选择邮件场景"); }
                Instant now = Instant.now();
                var sample = new PaperMailEvent("preview", scope, scene, "TEST", instance.getSpec().callsign(),
                    instance.getSpec().callsign(), scene == PaperMailEvent.Scene.RECEIVED ? List.of() : List.of("C-TEST"), "preview@example.invalid", now,
                    scene == PaperMailEvent.Scene.RECEIVED ? now.atOffset(java.time.ZoneOffset.UTC).toLocalDate().toString() : null,
                    scene == PaperMailEvent.Scene.RECEIVED ? "R-TEST" : null,
                    scene == PaperMailEvent.Scene.DISPATCHED ? "/receipt#test" : null, session);
                return PaperMailText.render(sample, null, true);
            })));
    }

    private Mono<PaperMailNotice> createNotice(Actor actor, PaperMailEvent event, PaperMailSettings.Policy policy,
                                              boolean test, PaperMailNotice.State state, String reason) {
        var text = PaperMailText.render(event, event.scene() == PaperMailEvent.Scene.DISPATCHED && !test ? siteUrl() : null, test);
        var notice = new PaperMailNotice();
        notice.setMetadata(RequestIdentity.metadata(idFor(event)));
        notice.setSpec(new PaperMailNotice.Spec(event, policy, text.subject(), text.body(), text.receiptUrl(), actor.username(), Instant.now(), test));
        notice.setState(state); notice.setOriginSession(session); notice.setFailure(reason);
        if (state == PaperMailNotice.State.SKIPPED) { notice.setFinishedAt(Instant.now()); }
        notice.setPendingAudit(event(notice.getMetadata().getName(), event.callsignId(), actor.username(), "PaperMailNotice", "CREATE", Instant.now(),
            List.of(new AuditEvent.Change("state", null, state.name()))));
        return operations.write(client.create(notice)).flatMap(this::finishAudit);
    }

    private Mono<PaperMailNotice> sendWithinOperation(Actor actor, PaperMailNotice notice) {
        if (notice.getState() != PaperMailNotice.State.WAITING) { return Mono.just(notice); }
        Mono<Void> source = notice.getSpec().test() ? Mono.empty() : requireCurrentSource(notice.getSpec().event());
        return source.then(Mono.defer(() -> gateway.prepare()
            .map(sender -> new Ready(sender, null)).onErrorResume(error -> Mono.just(new Ready(null, "MAIL_CONFIGURATION_UNAVAILABLE")))
            .flatMap(ready -> {
                if (ready.failure() != null) { return finish(notice, actor.username(), PaperMailNotice.State.FAILED, ready.failure()); }
                notice.setState(PaperMailNotice.State.STARTED); notice.setOriginSession(session);
                notice.setStartedAt(Instant.now()); notice.setFailure(null);
                notice.setPendingAudit(event(notice.getMetadata().getName(), notice.getSpec().event().callsignId(), actor.username(),
                    "PaperMailNotice", "START_SEND", notice.getStartedAt(), List.of(new AuditEvent.Change("state", "WAITING", "STARTED"))));
                return operations.write(client.update(notice)).flatMap(this::finishAudit).flatMap(started ->
                    Mono.defer(() -> ready.sender().send(started))
                        .onErrorReturn(new EqslSmtpSender.Result(EqslSmtpSender.Outcome.UNKNOWN,
                            EqslSmtpSender.Reason.SEND_OUTCOME_UNKNOWN, null, null, false))
                        .flatMap(result -> finish(started, actor.username(), switch (result.outcome()) {
                            case ACCEPTED -> PaperMailNotice.State.SUBMITTED_TO_SMTP;
                            case FAILED -> PaperMailNotice.State.FAILED;
                            case UNKNOWN -> PaperMailNotice.State.UNKNOWN;
                        }, result.outcome() == EqslSmtpSender.Outcome.ACCEPTED ? null : result.reason().name())));
            })));
    }
    private record Ready(PaperMailGateway.Prepared sender, String failure) { }
    private Mono<PaperMailNotice> finish(PaperMailNotice notice, String actor, PaperMailNotice.State state, String failure) {
        var before = notice.getState();
        notice.setState(state); notice.setFailure(failure); notice.setFinishedAt(Instant.now());
        notice.setPendingAudit(event(notice.getMetadata().getName(), notice.getSpec().event().callsignId(), actor,
            "PaperMailNotice", "FINISH", notice.getFinishedAt(), List.of(new AuditEvent.Change("state", before.name(), state.name()))));
        return operations.write(client.update(notice)).flatMap(this::finishAudit);
    }
    private Mono<PaperMailNotice> finishAudit(PaperMailNotice value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null); return operations.write(client.update(value));
        }));
    }
    private Mono<PaperMailSettings> finishSettingsAudit(PaperMailSettings value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null); return operations.write(client.update(value));
        }));
    }
    private Mono<PaperMailSiteSettings> finishSiteAudit(PaperMailSiteSettings value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null); return operations.write(client.update(value));
        }));
    }
    private Mono<Actor> requireOperator(Actor actor, String scope) {
        return access.actorFor(actor.username()).flatMap(current -> callsigns.requireOperation(current, scope, PermissionNode.P03).thenReturn(current));
    }
    private Mono<Actor> requireEventOperator(Actor actor, PaperMailEvent event, boolean test) {
        return !test && event.scene() != PaperMailEvent.Scene.RECEIVED
            ? requireContinuation(actor, event.callsignId()) : requireOperator(actor, event.callsignId());
    }
    private Mono<Actor> requireContinuation(Actor actor, String scope) {
        return access.actorFor(actor.username()).flatMap(current -> callsigns.requireCardContinuation(current, scope).thenReturn(current));
    }
    private Mono<Actor> requireSourceOperator(Actor actor, String scope, String id) {
        return client.fetch(Card.class, id).filter(card -> scope.equals(card.getSpec().callsignId()))
            .flatMap(card -> requireContinuation(actor, scope))
            .switchIfEmpty(client.fetch(ReceivedItem.class, id).filter(item -> scope.equals(item.getSpec().callsignId()))
                .flatMap(item -> requireOperator(actor, scope)))
            .switchIfEmpty(client.fetch(Parcel.class, id).filter(parcel -> parcel.callsignIds().contains(scope))
                .flatMap(parcel -> requireContinuation(actor, scope)))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前实例中不存在此业务记录")));
    }
    private Mono<Actor> requireManager(Actor actor, String scope) {
        return access.actorFor(actor.username()).flatMap(current -> callsigns.requireManagement(current, scope, PermissionNode.P03).thenReturn(current));
    }
    private Mono<PaperMailNotice> requireNotice(String scope, String id) {
        return client.fetch(PaperMailNotice.class, InputText.required(id, "邮件编号", 253))
            .filter(value -> scope.equals(value.getSpec().event().callsignId()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前实例中不存在此邮件记录")));
    }
    private Mono<Void> requireCurrentSource(PaperMailEvent event) {
        Mono<Boolean> valid = switch (event.scene()) {
            case PRODUCED -> client.fetch(Card.class, event.sourceId()).map(card ->
                event.callsignId().equals(card.getSpec().callsignId()) && !card.getSpec().deleted()
                    && !card.getSpec().released() && !card.voided() && card.getSpec().stage() == Card.Stage.MADE
                    && card.getProduction() != null && card.getPendingAudit() == null
                    && event.equals(card.getPaperMailEvent()));
            case RECEIVED -> client.fetch(ReceivedItem.class, event.sourceId()).map(item ->
                event.callsignId().equals(item.getSpec().callsignId()) && !item.isSoftDeleted()
                    && item.getPendingAudit() == null && event.equals(item.getPaperMailEvent()));
            case DISPATCHED -> client.fetch(Parcel.class, event.sourceId()).map(parcel ->
                parcel.getSpec().dispatch() != null && !parcel.auditPending()
                    && parcel.getPaperMailEvents().contains(event)
                    && parcel.relatedCardIds().containsAll(event.cardIds())
                    && parcel.getSpec().groups().stream().anyMatch(group ->
                        group.callsignId().equals(event.callsignId()) && group.receipt() == null && !group.cardIds().isEmpty()
                            && event.receiptPath().endsWith("/" + group.groupId() + "/" + group.token())
                            && group.cardIds().containsAll(event.cardIds())));
        };
        return valid.defaultIfEmpty(false).flatMap(allowed -> allowed ? Mono.empty()
            : Mono.error(conflict("原业务状态已改变或仍有审计待处理，本次邮件不能发送；请核对原记录")));
    }
    private Mono<PaperMailSettings> settings(String scope) {
        return client.fetch(PaperMailSettings.class, PaperMailSettings.idFor(scope)).switchIfEmpty(Mono.fromSupplier(() -> {
            var value = new PaperMailSettings(); value.setMetadata(RequestIdentity.metadata(PaperMailSettings.idFor(scope)));
            value.getMetadata().setVersion(0L);
            value.setSpec(new PaperMailSettings.Spec(scope, PaperMailSettings.Policy.MANUAL, PaperMailSettings.Policy.MANUAL,
                PaperMailSettings.Policy.MANUAL, "", Instant.EPOCH)); return value;
        }));
    }
    private Mono<PaperMailSiteSettings> siteSettings() {
        return client.fetch(PaperMailSiteSettings.class, PaperMailSiteSettings.ID).switchIfEmpty(Mono.fromSupplier(() -> {
            var value = new PaperMailSiteSettings(); value.setMetadata(RequestIdentity.metadata(PaperMailSiteSettings.ID));
            value.getMetadata().setVersion(0L); value.setSpec(new PaperMailSiteSettings.Spec(false, "", Instant.EPOCH)); return value;
        }));
    }
    private static PaperMailModels.SettingsView settingsView(PaperMailSettings value) {
        var spec = value.getSpec(); return new PaperMailModels.SettingsView(value.getMetadata().getVersion(),
            spec.produced(), spec.dispatched(), spec.received(), value.getPendingAudit() != null);
    }
    private static PaperMailModels.SiteView siteView(PaperMailSiteSettings value) {
        return new PaperMailModels.SiteView(value.getMetadata().getVersion(), value.getSpec().autoEnabled(), value.getPendingAudit() != null);
    }
    private PaperMailModels.View view(PaperMailNotice notice) {
        var spec = notice.getSpec(); var event = spec.event(); var state = notice.visibleState();
        boolean pending = notice.getPendingAudit() != null;
        boolean available = state == PaperMailNotice.State.WAITING && !pending;
        return new PaperMailModels.View(notice.getMetadata().getName(), notice.getMetadata().getVersion(), event.callsignId(), event.scene(),
            event.sourceId(), event.senderCallsign(), event.recipientCallsign(), event.cardIds(), event.email(), event.occurredAt(),
            event.receivedDate(), spec.receiptUrl(), spec.subject(), spec.body(), spec.policy(), state,
            failureText(state == PaperMailNotice.State.UNKNOWN && notice.getFailure() == null ? "INTERRUPTED_DURING_SEND" : notice.getFailure()),
            notice.getStartedAt(), notice.getFinishedAt(), spec.createdBy(), spec.test(), pending, available, available);
    }
    private URI siteUrl() {
        try {
            var raw = urls.getRaw();
            if (raw == null) { throw new IllegalArgumentException(); }
            URI uri = raw.toURI();
            if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) { throw new IllegalArgumentException(); }
            return uri;
        } catch (java.net.URISyntaxException | IllegalArgumentException error) {
            throw InputText.invalid("站点外部地址无效，无法生成收件确认链接");
        }
    }
    private static void checkVersion(Long actual, Long requested) {
        if (requested == null || requested < 0) { throw InputText.invalid("须提供记录当前版本"); }
        if (!Objects.equals(actual, requested)) { throw conflict("记录已改变，请重新读取后操作"); }
    }
    private static AuditEvent event(String id, String scope, String actor, String type, String action, Instant at,
                                    List<AuditEvent.Change> changes) {
        return new AuditEvent(id + ":" + action + ":" + UUID.randomUUID(), at, actor, scope, type, id, action, changes);
    }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private static String failureText(String reason) {
        if (reason == null) { return null; }
        return switch (reason) {
            case "TEAM_AUTO_DISABLED" -> "团队自动通知已关闭，可人工发送本次邮件";
            case "POLICY_SKIP" -> "本次事件按场景策略跳过";
            case "MANUAL_SKIP" -> "操作员已跳过本次邮件";
            case "INTERRUPTED_BEFORE_NOTICE" -> "业务事件发生后进程已中断，本次不补发历史通知";
            case "MAIL_CONFIGURATION_UNAVAILABLE" -> "邮件发件配置不可用，本次未提交且不重发";
            case "PREPARATION_FAILED" -> "邮件准备失败，本次未提交且不重发";
            case "CONNECTION_FAILED" -> "未能连接 SMTP 服务器，本次未提交且不重发";
            case "SMTP_REJECTED" -> "SMTP 服务器已明确拒绝本次邮件，不重发";
            case "SEND_OUTCOME_UNKNOWN" -> "SMTP 提交结果未知，不重发";
            case "INTERRUPTED_DURING_SEND" -> "发送流程中断，结果未知，不重发";
            default -> "邮件结果需核对，不重发";
        };
    }
}
