package com.bi1kbu.qsl.application;

import static com.bi1kbu.qsl.reference.ReferenceAudit.conflict;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationCorrectionModels.*;
import com.bi1kbu.qsl.application.CardApplication.State;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.reference.ReferenceAudit;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

/** Correction credentials grant one round only; originals, selections and identity remain unchanged. */
@Component
public class ApplicationCorrectionService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final ReactiveExtensionClient client;
    private final ApplicationOperations operations;
    private final CallsignService callsigns;
    private final ApplicationSubmissionService submissions;
    private final AuditWriter audit;
    private final ApplicationProgressService progress;
    private final Clock clock;
    private final ApplicationCardRelations cards;
    private final ApplicationNotificationService notifications;

    @Autowired
    public ApplicationCorrectionService(ReactiveExtensionClient client, ApplicationOperations operations,
                                         CallsignService callsigns, ApplicationSubmissionService submissions,
                                         AuditWriter audit, ApplicationProgressService progress,
                                         ApplicationNotificationService notifications) {
        this(client, operations, callsigns, submissions, audit, progress, notifications, Clock.systemUTC());
    }

    ApplicationCorrectionService(ReactiveExtensionClient client, ApplicationOperations operations,
                                  CallsignService callsigns, ApplicationSubmissionService submissions,
                                  AuditWriter audit, ApplicationProgressService progress,
                                  ApplicationNotificationService notifications, Clock clock) {
        this.client = client;
        this.operations = operations;
        this.callsigns = callsigns;
        this.submissions = submissions;
        this.audit = audit;
        this.progress = progress;
        this.clock = clock;
        this.cards = new ApplicationCardRelations(client);
        this.notifications = notifications;
    }

    public Mono<Link> request(Actor actor, String scope, String id, Request input) {
        return notifications.complete(attempt -> operations.run(() -> staff(actor, scope, id).flatMap(cards::requireUnstarted).flatMap(value -> {
            if (input == null) { throw InputText.invalid("请填写补正要求和期限"); }
            String roundId = RequestIdentity.name("correction", id, input.requestId());
            String instructions = InputText.required(input.instructions(), "补正要求", 2000);
            String digest = RequestIdentity.digest(actor.username(), instructions,
                input.deadline() == null ? null : input.deadline().toString());
            var prior = value.getCorrections().stream().filter(round -> round.id().equals(roundId)).findFirst();
            if (prior.isPresent()) {
                if (!digest.equals(prior.get().commandDigest())) { throw conflict("此补正请求编号已使用，不能改变要求"); }
                requireActive(value, prior.get().id(), clock.instant());
                return submissions.completeSaved(value, attempt);
            }
            editable(value, input.version());
            if (value.getState() != State.PENDING && value.getState() != State.APPROVED) {
                throw conflict("仅待审核或通过但未建卡的申请可以发起补正");
            }
            Instant now = clock.instant();
            Instant deadline = input.deadline() == null ? now.plus(Duration.ofDays(7)) : input.deadline();
            if (!deadline.isAfter(now)) { throw InputText.invalid("补正截止时间须晚于当前时间"); }
            var round = new ApplicationCorrection(roundId, digest, value.publicAccessAvailable() ? token() : null,
                actor.username(), now, deadline, instructions, null);
            var rounds = new ArrayList<>(value.getCorrections());
            rounds.add(round);
            value.setCorrections(rounds);
            value.setState(State.WAITING_CORRECTION);
            return save(value, actor.username(), now, "REQUEST_CORRECTION", roundId,
                List.of(new AuditEvent.Change("instructions", null, instructions),
                    new AuditEvent.Change("deadline", null, deadline.toString())), attempt);
        }))).map(saved -> link(saved, saved.getCorrections().stream()
            .filter(round -> round.id().equals(RequestIdentity.name("correction", id, input.requestId())))
            .findFirst().orElseThrow()));
    }

    public Mono<Link> link(Actor actor, String scope, String id) {
        return operations.run(() -> staff(actor, scope, id).flatMap(value -> {
            if (!value.publicAccessAvailable()) { throw unavailable(); }
            var round = requireActive(value, null, clock.instant());
            if (round.token() == null) { throw unavailable(); }
            return audit.append(new AuditEvent(id + ":correction-link:" + UUID.randomUUID(), clock.instant(),
                    actor.username(), scope, "CardApplication", id, "READ_CORRECTION_LINK", List.of()))
                .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "读取审计未完成，本次未返回补正链接", error))
                .thenReturn(link(value, round));
        }));
    }

    public Mono<View> view(Access access) {
        return operations.run(() -> authorized(access).map(value -> {
            var round = requireActive(value, access.correctionId(), clock.instant());
            return new View(value.getSpec().stationCallsign(), value.getSpec().call(), value.getSpec().kind(),
                round.deadline(), round.instructions(), value.currentDelivery(), value.getSpec().email());
        }));
    }

    public Mono<ApplicationProgress> submit(PublicSubmit input) {
        return Mono.defer(() -> {
            if (input == null) { return Mono.error(InputText.invalid("请填写补正资料")); }
            Content content = validate(input.content());
            return operations.runTimed(clock, receivedAt -> authorized(input.access())
                .flatMap(value -> accept(value, input.access().correctionId(), content, "anonymous", receivedAt))
                .flatMap(progress::progress));
        });
    }

    public Mono<ApplicationReadModels.Summary> submit(Actor actor, String scope, String id, StaffSubmit input) {
        return Mono.defer(() -> {
            if (input == null) { return Mono.error(InputText.invalid("请填写补正资料")); }
            String roundId = InputText.required(input.correctionId(), "补正编号", 128);
            Content content = validate(input.content());
            return operations.runTimed(clock, receivedAt -> staff(actor, scope, id).flatMap(value -> {
                var round = value.lastCorrection();
                // A retry of this round's saved submission returns its result even after its version changed.
                if (round == null || round.submission() == null) { editable(value, input.version()); }
                return accept(value, roundId, content, actor.username(), receivedAt);
            }).map(ApplicationReadModels.Summary::from));
        });
    }

    public Mono<ApplicationReadModels.Summary> reject(Actor actor, String scope, String id, Reject input) {
        return notifications.complete(attempt -> operations.run(() -> staff(actor, scope, id).flatMap(cards::requireUnstarted).flatMap(value -> {
            if (input == null) { throw InputText.invalid("请填写拒绝原因"); }
            editable(value, input.version());
            if (value.getState() != State.PENDING && value.getState() != State.WAITING_CORRECTION
                && value.getState() != State.APPROVED) {
                throw conflict("仅待审核、待补正或通过但未建卡的申请可以拒绝");
            }
            String reason = InputText.required(input.reason(), "拒绝原因", 2000);
            Instant now = clock.instant();
            value.decide(new CardApplication.Decision(State.REJECTED, actor.username(), now, reason));
            return save(value, actor.username(), now, "REJECT", UUID.randomUUID().toString(),
                List.of(new AuditEvent.Change("reason", null, reason)), attempt);
        }))).map(ApplicationReadModels.Summary::from);
    }

    /** Called by the deadline sweep. Fetch again inside the same queue as submissions. */
    Mono<Boolean> expire(String id) {
        return notifications.complete(attempt -> operations.run(() -> client.fetch(CardApplication.class, id).flatMap(value -> {
            var round = value.lastCorrection();
            if (value.getState() != State.WAITING_CORRECTION || round == null || !round.overdue(clock.instant())) {
                return Mono.empty();
            }
            return submissions.completeSaved(value).flatMap(saved -> {
                Instant now = clock.instant();
                saved.decide(new CardApplication.Decision(State.REJECTED, "system:qsl-applications", now,
                    "补正期限已过，未按时提交有效补正"));
                return save(saved, "system:qsl-applications", now, "CORRECTION_EXPIRED", round.id() + ":expired",
                    List.of(new AuditEvent.Change("deadline", round.deadline().toString(), null)), attempt);
            });
        }))).map(value -> true).defaultIfEmpty(false);
    }

    private Mono<CardApplication> accept(CardApplication value, String roundId, Content content,
                                          String actor, Instant receivedAt) {
        var round = value.lastCorrection();
        String digest = RequestIdentity.digest(actor, JSON.writeValueAsString(content));
        if (round != null && round.id().equals(roundId) && round.submission() != null) {
            if (!digest.equals(round.submission().digest())) { throw conflict("本轮已提交补正，不能覆盖已保存资料"); }
            return Mono.just(value);
        }
        round = requireActive(value, roundId, receivedAt);
        if (value.getPendingAudit() != null) { throw conflict("申请审计待完成，请联系办理人员继续处理"); }
        var active = round;
        return cards.requireUnstarted(value)
            .then("anonymous".equals(actor) ? requireWritableInstance(value) : Mono.<Void>empty())
            .then(requireBureau(content.delivery())).then(Mono.defer(() -> {
                var current = value;
                var submission = new ApplicationCorrection.Submission(content.requestId(), digest, actor, receivedAt,
                    content.delivery(), content.explanation());
                var rounds = new ArrayList<>(current.getCorrections());
                rounds.set(rounds.size() - 1, active.submitted(submission));
                var before = current.currentDelivery();
                current.setCorrections(rounds);
                current.setState(State.PENDING);
                current.setPreparationPending(content.delivery().route() == CardApplication.Route.PROPOSED_BUREAU);
                return save(current, actor, receivedAt, "SUBMIT_CORRECTION", active.id() + ":submitted",
                    List.of(new AuditEvent.Change("delivery", JSON.writeValueAsString(before), JSON.writeValueAsString(content.delivery())),
                        new AuditEvent.Change("explanation", null, content.explanation())));
            }));
    }

    private Mono<Void> requireWritableInstance(CardApplication value) {
        return client.fetch(CallsignInstance.class, value.getSpec().callsignId())
            .filter(instance -> instance.getSpec().ready() && !instance.getSpec().blocked()
                && instance.getPendingAudit() == null)
            .switchIfEmpty(Mono.error(conflict("当前呼号暂停办理申请，请联系台站"))).then();
    }

    private Mono<Void> requireBureau(CardApplication.Delivery delivery) {
        if (delivery.route() != CardApplication.Route.BUREAU) { return Mono.empty(); }
        return client.fetch(Bureau.class, delivery.bureauId())
            .filter(value -> value.getSpec().enabled() && !value.getSpec().deleted() && value.getPendingAudit() == null)
            .switchIfEmpty(Mono.error(conflict("所选正式卡片局当前不可用"))).then();
    }

    private Mono<CardApplication> authorized(Access access) {
        if (access == null || access.applicationId() == null || access.applicationId().length() > 128
            || access.correctionId() == null || access.token() == null || !access.token().matches("[A-Za-z0-9_-]{43}")) {
            return Mono.error(unavailable());
        }
        return client.fetch(CardApplication.class, access.applicationId()).filter(value -> {
            var round = value.lastCorrection();
            return value.publicAccessAvailable() && round != null && round.token() != null
                && round.id().equals(access.correctionId())
                && MessageDigest.isEqual(round.token().getBytes(StandardCharsets.UTF_8), access.token().getBytes(StandardCharsets.UTF_8));
        }).switchIfEmpty(Mono.error(unavailable()));
    }

    private Mono<CardApplication> staff(Actor actor, String scope, String id) {
        return callsigns.requireOperation(actor, scope, PermissionNode.P03)
            .then(client.fetch(CardApplication.class, InputText.required(id, "申请编号", 128)))
            .filter(value -> scope.equals(value.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(unavailable()));
    }

    private static Content validate(Content content) {
        if (content == null) { throw InputText.invalid("请填写补正资料"); }
        RequestIdentity.name("correction-submission", "validation", content.requestId());
        return new Content(content.requestId(), ApplicationSubmission.delivery(content.delivery()),
            InputText.optional(content.explanation(), "补充说明", 2000));
    }

    private static ApplicationCorrection requireActive(CardApplication value, String id, Instant now) {
        var round = value.lastCorrection();
        if (value.getState() != State.WAITING_CORRECTION || round == null || round.submission() != null
            || id != null && !round.id().equals(id) || round.overdue(now)) {
            throw conflict("本轮补正已结束或超过截止时间，请查询申请进度");
        }
        return round;
    }

    private static void editable(CardApplication value, Long version) {
        ReferenceAudit.editable(version, value.getMetadata().getVersion(), value.getPendingAudit());
        if (value.getPreparationPending()) { throw conflict("申请受理尚未完成，请先继续受理"); }
    }

    private Mono<CardApplication> save(CardApplication value, String actor, Instant at, String action,
                                       String command, List<AuditEvent.Change> changes) {
        return save(value, actor, at, action, command, changes, null);
    }

    private Mono<CardApplication> save(CardApplication value, String actor, Instant at, String action,
                                       String command, List<AuditEvent.Change> changes,
                                       ApplicationNotificationService.Attempt attempt) {
        value.setPendingAudit(new AuditEvent(value.getMetadata().getName() + ":" + command, at, actor,
            value.getSpec().callsignId(), "CardApplication", value.getMetadata().getName(), action, changes));
        notifications.plan(value);
        return operations.write(client.update(value)).flatMap(saved -> attempt == null
            ? submissions.completeSaved(saved) : submissions.completeSaved(saved, attempt));
    }

    private static Link link(CardApplication value, ApplicationCorrection round) {
        return new Link(value.getMetadata().getName(), round.id(),
            value.publicAccessAvailable() ? round.token() : null, round.deadline());
    }

    private static String token() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "此补正入口不可用");
    }
}
