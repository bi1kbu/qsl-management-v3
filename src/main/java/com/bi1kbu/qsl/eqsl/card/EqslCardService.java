package com.bi1kbu.qsl.eqsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.bi1kbu.qsl.eqsl.send.EqslSendHistory;
import com.bi1kbu.qsl.eqsl.send.EqslSendModels;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateService;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.reference.SharedProfileService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

@Component
public class EqslCardService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final EqslOperations operations;
    private final AuditWriter audit;
    private final EqslSendHistory history;
    private final EqslImages pngs;
    private final CardImageService images;
    private final EqslTemplateService templates;
    private final EqslQsoSource sources;
    private final SharedProfileService profiles;

    public EqslCardService(ReactiveExtensionClient client, CallsignService callsigns, EqslOperations operations,
                           AuditWriter audit, EqslSendHistory history, EqslImages pngs, CardImageService images,
                           EqslTemplateService templates, EqslQsoSource sources, SharedProfileService profiles) {
        this.client = client; this.callsigns = callsigns; this.operations = operations; this.audit = audit;
        this.history = history; this.pngs = pngs; this.images = images; this.templates = templates; this.sources = sources;
        this.profiles = profiles;
    }

    public Mono<EqslCardModels.CardView> get(Actor actor, String scope, String id) {
        return operations.run(() -> callsigns.requireCardAccessible(actor, scope).then(require(scope, id)).flatMap(card -> view(actor, card)));
    }

    /** Internal query: caller owns current authorization and the Eqsl gate. */
    public Mono<EqslCard> find(String scope, String id) {
        return client.fetch(EqslCard.class, id).filter(card -> scope.equals(card.getSpec().callsignId()));
    }
    public Mono<EqslCard> require(String scope, String id) {
        return find(scope, id).switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此电子卡")));
    }
    public Mono<Void> requireNoCurrent(String scope, String qsoId) {
        return client.listAll(EqslCard.class, ListOptions.builder().andQuery(equal("activeQsoKey", scope + ":" + qsoId)).build(), Sort.unsorted())
            .filter(card -> scope.equals(card.getSpec().callsignId()) && qsoId.equals(card.getSpec().qsoId()) && !card.getVoided())
            .hasElements().flatMap(exists -> exists ? Mono.error(new CurrentCardExists()) : Mono.empty());
    }

    /** Caller holds QsoOperations then EqslOperations. The already-rendered PNG is saved before this short commit. */
    public Mono<EqslCard> commitNew(Actor actor, String scope, String id, EqslCard.Snapshot snapshot) {
        return find(scope, id).flatMap(card -> {
            if (!snapshot.requestDigest().equals(card.getCurrentSnapshot().requestDigest())
                || !snapshot.qso().qsoId().equals(card.getSpec().qsoId())) {
                return Mono.error(conflict("电子卡创建回执与原计划不一致"));
            }
            return flushAudit(card);
        }).switchIfEmpty(Mono.defer(() -> callsigns.requireOperation(actor, scope, PermissionNode.P03)
            .then(requireNoCurrent(scope, snapshot.qso().qsoId())).then(Mono.defer(() -> {
                var card = new EqslCard(); card.setMetadata(RequestIdentity.metadata(id));
                card.setSpec(new EqslCard.Spec(scope, snapshot.qso().qsoId(), actor.username(), snapshot.createdAt()));
                card.setCurrentSnapshot(snapshot); card.setBusinessRevision(UUID.randomUUID().toString());
                card.setPendingAudit(event(card, actor.username(), "CREATE", "create", List.of(
                    new AuditEvent.Change("snapshotId", null, snapshot.snapshotId()),
                    new AuditEvent.Change("qsoId", null, snapshot.qso().qsoId()),
                    new AuditEvent.Change("imageAttachmentName", null, snapshot.png().image().attachmentName()))));
                return operations.write(client.create(card)).flatMap(this::flushAudit);
            }))));
    }

    public Mono<EqslCardModels.CardView> rebuild(Actor actor, String scope, String id, EqslCardModels.Rebuild input) {
        if (input == null) { return Mono.error(InputText.invalid("须提供电子卡更正内容")); }
        String templateId = InputText.required(input.imageTemplateId(), "卡图模板", 128);
        String snapshotId = RequestIdentity.name("eqsl-snapshot", scope + ":" + id + ":" + actor.username(), input.requestId());
        String digest = RequestIdentity.digest(id, templateId);
        // Idempotency lookup precedes source reads: replaying a completed rebuild never adopts later QSO changes.
        return operations.run(() -> callsigns.requireOperation(actor, scope, PermissionNode.P03).then(require(scope, id))
            .flatMap(card -> {
                var previous = java.util.stream.Stream.concat(card.getRetainedSnapshots().stream(), java.util.stream.Stream.of(card.getCurrentSnapshot()))
                    .filter(snapshot -> snapshotId.equals(snapshot.snapshotId())).findFirst();
                if (previous.isPresent()) {
                    if (!digest.equals(previous.get().requestDigest())) { throw conflict("此请求编号已用于其他电子卡更正内容"); }
                    return flushAudit(card).flatMap(saved -> view(actor, saved)).map(view -> new RebuildStart(null, view));
                }
                version(card, input.version(), input.businessRevision());
                return requireRebuildable(card).thenReturn(new RebuildStart(card.getSpec().qsoId(), null));
            })).flatMap(start -> start.replay() != null ? Mono.just(start.replay()) : sources.read(actor, scope, start.qsoId())
                .flatMap(qso -> templates.snapshot(actor, scope, templateId).flatMap(template -> templates.renderSnapshot(template, qso.data())
                    .flatMap(bytes -> operations.run(() -> pngs.save(actor, attachmentName(snapshotId), qso, bytes)))
                    .flatMap(png -> sources.verifyAndCommit(actor, scope, qso, () -> operations.run(() ->
                        callsigns.requireOperation(actor, scope, PermissionNode.P03).then(require(scope, id)).flatMap(card -> {
                            version(card, input.version(), input.businessRevision());
                            return requireRebuildable(card).flatMap(ignored -> {
                                String old = card.getCurrentSnapshot().snapshotId(); card.retainCurrentSnapshot();
                                card.setCurrentSnapshot(new EqslCard.Snapshot(snapshotId, digest, qso, template, png, actor.username(), Instant.now()));
                                card.setBusinessRevision(UUID.randomUUID().toString());
                                card.setPendingAudit(event(card, actor.username(), "REBUILD", snapshotId,
                                    List.of(new AuditEvent.Change("snapshotId", old, snapshotId))));
                                return operations.write(client.update(card)).flatMap(this::flushAudit).flatMap(saved -> view(actor, saved));
                            });
                        })))))));
    }

    private record RebuildStart(String qsoId, EqslCardModels.CardView replay) { }

    public Mono<EqslCardModels.CardView> voidCard(Actor actor, String scope, String id, EqslCardModels.Void input) {
        return operations.run(() -> callsigns.requireCardManagement(actor, scope).then(require(scope, id)).flatMap(card -> {
            if (input == null) { throw InputText.invalid("须提供作废内容"); }
            version(card, input.version(), input.businessRevision());
            String reason = InputText.required(input.reason(), "作废原因", 2000);
            if (card.getVoided()) { throw conflict("电子卡已作废"); }
            return history.forCard(scope, id).collectList().flatMap(attempts -> {
                requireSettled(attempts);
                card.setVoided(true); card.setVoidReason(reason); card.setVoidedBy(actor.username()); card.setVoidedAt(Instant.now());
                card.setBusinessRevision(UUID.randomUUID().toString());
                card.setPendingAudit(event(card, actor.username(), "VOID", "void", List.of(new AuditEvent.Change("voidReason", null, reason))));
                return operations.write(client.update(card)).flatMap(this::flushAudit).flatMap(saved -> view(actor, saved));
            });
        }));
    }

    public Mono<EqslCardModels.CardView> retryAudit(Actor actor, String scope, String id) {
        return operations.run(() -> callsigns.requireCardAuditRecovery(actor, scope).then(require(scope, id))
            .flatMap(this::flushAudit).flatMap(saved -> view(actor, saved)));
    }

    /** Internal continuation contract; never reacquires EqslOperations. */
    public Mono<EqslCard> forSend(Actor actor, String scope, String id) {
        return callsigns.requireCardContinuation(actor, scope).then(require(scope, id)).flatMap(card -> {
            editable(card);
            if (card.getVoided()) { throw conflict("作废电子卡不能发送，请重新制卡"); }
            return history.forCard(scope, id).collectList().map(attempts -> { requireSettled(attempts); return card; });
        });
    }

    /** Caller holds EqslOperations and current continuation authority; recheck immediately before SEND_BEGIN. */
    public Mono<Void> requireDuplicateRisk(EqslCard card, boolean confirmed) {
        return history.forCard(card.getSpec().callsignId(), card.getMetadata().getName())
            .any(attempt -> attempt.getState() == EqslSendAttempt.State.UNKNOWN)
            .flatMap(unknown -> unknown && !confirmed
                ? Mono.error(conflict("此卡有发送结果未知的尝试，请明确确认可能重复后再重发")) : Mono.empty());
    }

    public Mono<EqslCard> flushAudit(EqslCard card) {
        if (card.getPendingAudit() == null) { return Mono.just(card); }
        return audit.append(card.getPendingAudit()).then(Mono.defer(() -> {
            card.setPendingAudit(null); return operations.write(client.update(card));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "电子卡已保存，审计追加或确认失败，请补记原记录，不要重新制卡", error));
    }

    private Mono<EqslCard> requireRebuildable(EqslCard card) {
        editable(card);
        if (card.getVoided()) { return Mono.error(conflict("作废电子卡不能覆盖，请重新制卡")); }
        return history.forCard(card.getSpec().callsignId(), card.getMetadata().getName()).collectList().map(attempts -> {
            requireSettled(attempts);
            if (attempts.stream().anyMatch(attempt -> attempt.getState() == EqslSendAttempt.State.ACCEPTED || attempt.getState() == EqslSendAttempt.State.UNKNOWN)) {
                throw conflict("已接受或结果未知的电子卡不能覆盖原图；请保留原卡办理重发或作废重建");
            }
            return card;
        });
    }
    private static void requireSettled(List<EqslSendAttempt> attempts) {
        if (attempts.stream().anyMatch(attempt -> attempt.getState() == EqslSendAttempt.State.SENDING || attempt.getPendingAudit() != null)) {
            throw conflict("电子卡仍有发送在途或审计待补，请先查看并处理对应任务");
        }
    }

    record SendSelection(Long version, String businessRevision, String suggestedRecipientAddress,
                         boolean duplicateRiskRequired, String unavailableReason,
                         String recipientSubject, String recipientProfileId) { }

    /** Caller holds the Eqsl gate and has checked the current card continuation permission. */
    Mono<SendSelection> sendSelection(Actor actor, EqslCard card) {
        return history.forCard(card.getSpec().callsignId(), card.getMetadata().getName()).collectList()
            .flatMap(attempts -> {
                String unavailable = sendUnavailable(card, attempts);
                if (unavailable != null) {
                    return Mono.just(new SendSelection(card.getMetadata().getVersion(), card.getBusinessRevision(),
                        null, false, unavailable, null, null));
                }
                var snapshot = card.getCurrentSnapshot();
                String subject = recipientSubject(snapshot.qso());
                return imageView(snapshot.png()).flatMap(image -> contact(actor, subject)
                    .map(Optional::of).defaultIfEmpty(Optional.empty()).map(profile ->
                        new SendSelection(card.getMetadata().getVersion(), card.getBusinessRevision(),
                            profile.map(SharedProfileService.Contact::email).orElse(null),
                            attempts.stream().anyMatch(attempt -> attempt.getState() == EqslSendAttempt.State.UNKNOWN),
                            image.url() == null ? image.unavailableReason() : null, subject,
                            profile.map(SharedProfileService.Contact::profileId).orElse(null))));
            });
    }

    private static String sendUnavailable(EqslCard card, List<EqslSendAttempt> attempts) {
        if (card.getVoided()) { return "电子卡已作废"; }
        if (auditPending(card, attempts)) { return "审计待补记"; }
        if (sending(attempts)) { return "电子卡正在发送"; }
        return null;
    }

    private static boolean auditPending(EqslCard card, List<EqslSendAttempt> attempts) {
        return card.getPendingAudit() != null || attempts.stream().anyMatch(attempt -> attempt.getPendingAudit() != null);
    }

    private static boolean sending(List<EqslSendAttempt> attempts) {
        return attempts.stream().anyMatch(attempt -> attempt.getState() == EqslSendAttempt.State.SENDING);
    }
    private static void editable(EqslCard card) { if (card.getPendingAudit() != null) { throw conflict("电子卡审计待补，请先补记"); } }
    public static void version(EqslCard card, Long version, String revision) {
        if (version == null || version < 0 || revision == null || revision.isBlank()) { throw InputText.invalid("须提供电子卡版本和业务修订标识"); }
        editable(card);
        if (!version.equals(card.getMetadata().getVersion()) || !revision.equals(card.getBusinessRevision())) { throw conflict("电子卡已改变，请重新读取"); }
    }

    private Mono<EqslCardModels.CardView> view(Actor actor, EqslCard card) {
        String scope = card.getSpec().callsignId();
        return callsigns.requireCardAccessible(actor, scope).flatMap(instance -> callsigns.cardPermissions(actor, instance))
            .flatMap(permissions -> history.forCard(scope, card.getMetadata().getName()).collectList().flatMap(attempts ->
                Flux.fromIterable(permissions.canContinueCards() ? attempts : List.<EqslSendAttempt>of()).concatMap(this::attemptView).collectList().flatMap(views ->
                    imageView(card.getCurrentSnapshot().png()).flatMap(image -> {
                        boolean pending = auditPending(card, attempts);
                        boolean sending = sending(attempts);
                        boolean protectedImage = attempts.stream().anyMatch(attempt -> attempt.getState() == EqslSendAttempt.State.ACCEPTED || attempt.getState() == EqslSendAttempt.State.UNKNOWN);
                        var snapshot = card.getCurrentSnapshot(); var template = snapshot.template();
                        boolean canSend = permissions.canContinueCards() && !card.getVoided() && !pending && !sending;
                        var recipient = canSend ? contact(actor, recipientSubject(snapshot.qso()))
                            .mapNotNull(SharedProfileService.Contact::email) : Mono.<String>empty();
                        return recipient.map(Optional::of).defaultIfEmpty(Optional.empty()).map(email ->
                            new EqslCardModels.CardView(card.getMetadata().getName(), scope, card.getMetadata().getVersion(), card.getBusinessRevision(),
                            "ELECTRONIC", EqslSendModels.QsoSummary.from(snapshot.qso()), new EqslCardModels.SnapshotView(snapshot.snapshotId(),
                            template.templateId(), template.name(), template.businessRevision(), template.layout(), image), card.getVoided(),
                            card.getVoidReason(), card.getVoidedBy(), card.getVoidedAt(), card.getSpec().createdBy(), card.getSpec().createdAt(), pending, views,
                            permissions.p03Operate() && !card.getVoided() && !pending && !sending && !protectedImage,
                            canSend, permissions.canManageExistingCards() && !card.getVoided() && !pending && !sending,
                            email.orElse(null)));
                    }))));
    }
    private static String recipientSubject(EqslCard.QsoSnapshot snapshot) {
        var qso = snapshot.data();
        return qso.callSubject() == null ? CallsignSubject.suggestion(qso.call()) : qso.callSubject();
    }
    private Mono<SharedProfileService.Contact> contact(Actor actor, String subject) {
        return subject == null ? Mono.empty() : profiles.contact(actor, subject);
    }
    public Mono<EqslSendModels.AttemptView> attemptView(EqslSendAttempt attempt) {
        var spec = attempt.getSpec();
        return imageView(spec.cardSnapshot().png()).map(image -> new EqslSendModels.AttemptView(attempt.getMetadata().getName(), spec.taskId(),
            spec.itemNumber(), spec.cardSnapshot().snapshotId(), attempt.getState(), spec.recipientAddress(), spec.subject(), spec.body(),
            spec.senderAddress(), spec.senderDisplayName(), spec.startedAt(), attempt.getCompletedAt(), attempt.getAcceptedAt(), attempt.getSmtpCode(),
            attempt.getReason(), attempt.getCloseFailed(), image, spec.actor()));
    }
    public Mono<CardImageService.ImageView> imageView(EqslCard.Png png) {
        return images.view(png.image()).defaultIfEmpty(new CardImageService.ImageView(png.image().attachmentName(), png.image().path(), null, "电子卡图片不可用"));
    }
    public static String attachmentName(String snapshotId) {
        return "eqsl-png-" + UUID.nameUUIDFromBytes(snapshotId.getBytes(StandardCharsets.UTF_8));
    }
    public static String snapshotDigest(EqslCard.QsoSnapshot qso, com.bi1kbu.qsl.eqsl.template.EqslTemplate.Snapshot template) {
        return RequestIdentity.digest(JSON.writeValueAsString(qso), JSON.writeValueAsString(template));
    }
    private static AuditEvent event(EqslCard card, String actor, String action, String suffix, List<AuditEvent.Change> changes) {
        return new AuditEvent(card.getMetadata().getName() + ":" + suffix, Instant.now(), actor, card.getSpec().callsignId(),
            "EqslCard", card.getMetadata().getName(), action, changes);
    }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    /** A positively observed active association, distinct from storage/version/image conflicts. */
    public static final class CurrentCardExists extends ResponseStatusException {
        public CurrentCardExists() { super(HttpStatus.CONFLICT, "此通联已有有效电子卡，请从卡片记录查看或办理重发"); }
    }
}
