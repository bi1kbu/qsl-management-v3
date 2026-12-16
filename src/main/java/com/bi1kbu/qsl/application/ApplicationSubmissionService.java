package com.bi1kbu.qsl.application;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.CardApplication.Kind;
import com.bi1kbu.qsl.application.CardApplication.Route;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

/** Persists the original request before preparing its optional bureau proposal. Notification runs only after the complete saved submission. */
@Component
public class ApplicationSubmissionService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client;
    private final ApplicationOperations operations;
    private final ApplicationSettingsService settings;
    private final ApplicationSelectionReader selections;
    private final BureauProposalService proposals;
    private final AuditWriter audit;
    private final CallsignService callsigns;
    private final ApplicationReservations reservations;
    private final StockService stock;
    private final ApplicationNotificationService notifications;
    private final ApplicationEmailVerification verification;
    private final ApplicationCooldown cooldown;

    public ApplicationSubmissionService(ReactiveExtensionClient client, ApplicationOperations operations,
                                         ApplicationSettingsService settings, ApplicationSelectionReader selections,
                                         BureauProposalService proposals, AuditWriter audit, CallsignService callsigns,
                                         ApplicationReservations reservations, StockService stock,
                                         ApplicationNotificationService notifications, ApplicationEmailVerification verification) {
        this.client = client;
        this.operations = operations;
        this.settings = settings;
        this.selections = selections;
        this.proposals = proposals;
        this.audit = audit;
        this.callsigns = callsigns;
        this.reservations = reservations;
        this.stock = stock;
        this.notifications = notifications;
        this.verification = verification;
        this.cooldown = new ApplicationCooldown(client, Clock.systemUTC());
    }

    public record Receipt(String applicationId, Instant submittedAt, CardApplication.State state,
                          boolean preparationPending, boolean auditPending) {
        static Receipt from(CardApplication value) {
            return new Receipt(value.getMetadata().getName(), value.getSpec().submittedAt(), value.getState(),
                value.getPreparationPending(), value.getPendingAudit() != null);
        }
    }

    record Accepted(CardApplication application, boolean newlyCreated, ApplicationSettings.ReviewMode mode) {
        Receipt receipt() { return Receipt.from(application); }
    }

    private static final class Admission {
        private boolean created;
        private ApplicationSettings.ReviewMode mode = ApplicationSettings.ReviewMode.MANUAL;
    }

    Mono<Accepted> accept(String callsignId, ApplicationSubmission input) {
        return Mono.defer(() -> {
            var admission = new Admission();
            return notifications.complete(attempt -> operations.run(() -> {
            String instanceId = InputText.required(callsignId, "实例编号", 128);
            if (input == null) { throw InputText.invalid("须填写申请资料"); }
            String id = RequestIdentity.name("application", instanceId, input.requestId());
            return client.fetch(CardApplication.class, id).flatMap(existing -> replay(instanceId, input, existing))
                .switchIfEmpty(Mono.defer(() -> {
                if (input.kind() == null) { throw InputText.invalid("须明确申请类型"); }
                var kind = input.kind() == Kind.EYEBALL ? ApplicationSettingsService.Kind.EYEBALL
                    : ApplicationSettingsService.Kind.QSL;
                return settings.openWithinOperation(instanceId, kind).flatMap(open -> saveNew(instanceId, id,
                    ApplicationSubmission.validate(input, open.maxEyeballDesigns()), open, Map.of(), attempt, admission));
            }));
            })).map(value -> new Accepted(value, admission.created, admission.mode));
        });
    }

    /** The page binds an explicit instance. Existing requests are resolved before any current-source lookup. */
    Mono<Accepted> acceptPublic(String callsignId, PublicModels.Submission input, String verificationProof) {
        return Mono.defer(() -> {
            var admission = new Admission();
            return notifications.complete(attempt -> operations.run(() -> {
            String scope = InputText.required(callsignId, "实例编号", 128);
            if (input == null) { throw InputText.invalid("须填写申请资料"); }
            String id = RequestIdentity.name("application", scope, input.requestId());
            return client.fetch(CardApplication.class, id).flatMap(saved -> {
                if (!scope.equals(saved.getSpec().callsignId()) || !sameToken(saved, input.progressToken())) {
                    return Mono.error(conflict("此请求编号已使用，不能覆盖原申请"));
                }
                var normalized = input.normalized(saved.getSpec().selections().size());
                return replay(scope, PublicReferences.replay(saved, normalized), saved);
            }).switchIfEmpty(Mono.defer(() -> {
                if (input.kind() == null) { throw InputText.invalid("须明确申请类型"); }
                var kind = input.kind() == Kind.EYEBALL ? ApplicationSettingsService.Kind.EYEBALL
                    : ApplicationSettingsService.Kind.QSL;
                return settings.openWithinOperation(scope, kind).flatMap(open -> {
                    var normalized = input.normalized(open.maxEyeballDesigns());
                    Mono<Void> verified = open.verifyEmailEnabled()
                        ? verification.assertVerifiedWithinOperation(scope, normalized.requestId(), normalized.email(),
                            normalized.progressToken(), verificationProof) : Mono.empty();
                    return verified.then(Mono.defer(() -> selections.resolvePublic(scope, normalized)))
                        .flatMap(resolved -> saveNew(scope, id, resolved.command(), open, resolved.revisions(), attempt, admission));
                });
            }));
            })).map(value -> new Accepted(value, admission.created, admission.mode));
        });
    }

    private Mono<CardApplication> replay(String scope, ApplicationSubmission input, CardApplication saved) {
        // Current entry settings, source changes and quantity policy cannot rewrite a saved request.
        var normalized = ApplicationSubmission.validate(input, saved.getSpec().selections().size());
        if (!scope.equals(saved.getSpec().callsignId()) || !sameToken(saved, normalized.progressToken())
            || !digest(normalized).equals(saved.getSpec().submissionDigest())) {
            return Mono.error(conflict("此请求编号已使用，不能覆盖原申请"));
        }
        return Mono.just(saved);
    }

    private Mono<CardApplication> saveNew(String scope, String id, ApplicationSubmission normalized,
                                          ApplicationSettingsService.OpenInstance open,
                                          Map<String, String> expectedRevisions, ApplicationNotificationService.Attempt attempt, Admission admission) {
        return requireNoDuplicate(scope, normalized)
            .then(cooldown.requireReady(scope, normalized, open.cooldownMinutes())).then(requireBureau(normalized))
            .then(Mono.defer(() -> expectedRevisions.isEmpty() ? selections.read(scope, normalized)
                : selections.read(scope, normalized, expectedRevisions)))
            .flatMap(choices -> reservations.plan(scope, normalized.kind(), choices).flatMap(allocations -> {
                var quantities = allocations.stream().collect(Collectors.groupingBy(
                    ApplicationAllocation::cardDesignId, Collectors.counting()));
                return stock.requireReservationCapacityWithinOperation(scope, quantities).then(Mono.defer(() -> {
                    var value = new CardApplication();
                    value.setAllocations(allocations);
                    value.setMetadata(RequestIdentity.metadata(id));
                    value.setSpec(new CardApplication.Spec(scope, normalized.kind(),
                        open.instance().getSpec().callsign(), normalized.call(), Instant.now(), choices,
                        normalized.delivery(), normalized.email(), normalized.message(), digest(normalized)));
                    value.setConfirmedCallSubject(normalized.callSubject());
                    value.setProgressToken(normalized.progressToken());
                    value.setPreparationPending(normalized.delivery().route() == Route.PROPOSED_BUREAU);
                    var changes = new ArrayList<>(List.of(
                            new AuditEvent.Change("kind", null, normalized.kind().name()),
                            new AuditEvent.Change("call", null, normalized.call()),
                            new AuditEvent.Change("selections", null, JSON.writeValueAsString(choices)),
                            new AuditEvent.Change("allocations", null, JSON.writeValueAsString(allocations)),
                            new AuditEvent.Change("route", null, normalized.delivery().route().name())));
                    if (normalized.callSubject() != null) {
                        changes.add(new AuditEvent.Change("callSubject", null, normalized.callSubject()));
                    }
                    value.setPendingAudit(new AuditEvent(id + ":submit", value.getSpec().submittedAt(),
                        "anonymous", scope, "CardApplication", id, "SUBMIT", changes));
                    notifications.plan(value);
                    return operations.write(client.create(value)).doOnNext(saved -> {
                        admission.created = true;
                        admission.mode = open.reviewMode(normalized.kind());
                    }).flatMap(saved -> completeSaved(saved, attempt));
                }));
            }));
    }

    /** Continues only the saved submission; the visitor's request retry remains read-only. */
    public Mono<Receipt> resume(Actor actor, String callsignId, String applicationId) {
        return notifications.complete(attempt -> operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .then(client.fetch(CardApplication.class, InputText.required(applicationId, "申请编号", 128)))
            .filter(value -> callsignId.equals(value.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此申请")))
            .flatMap(value -> completeSaved(value, attempt)))).map(Receipt::from);
    }

    private Mono<Void> requireNoDuplicate(String callsignId, ApplicationSubmission input) {
        if (input.kind() == Kind.EYEBALL) {
            String subject = input.requiredEyeballSubject();
            // ApplicationOperations serializes this check through creation. The subject index is non-unique so
            // existing applications for different suffixes can retain their independent reservations.
            return client.listAll(CardApplication.class, ListOptions.builder()
                    .andQuery(equal("spec.callsignId", callsignId)).andQuery(equal("spec.kind", Kind.EYEBALL.name()))
                    .andQuery(equal("callSubject", subject)).build(), Sort.unsorted())
                .any(CardApplication::retainsRequestKey)
                .flatMap(duplicate -> duplicate ? Mono.error(conflict("此呼号已有待审核或待办理的眼球申请"))
                    : Mono.empty());
        }
        Set<String> keys = input.selections().stream().map(choice -> CardApplication.qsoKey(callsignId, choice.qsoId()))
            .collect(Collectors.toSet());
        return client.listAll(CardApplication.class, ListOptions.builder()
                .andQuery(in("currentRequestKeys", new ArrayList<>(keys)))
                .build(), Sort.unsorted()).hasElements().flatMap(duplicate -> duplicate
                ? Mono.error(conflict("所选通联已有待审核或待办理的申请")) : Mono.empty());
    }

    private Mono<Void> requireBureau(ApplicationSubmission input) {
        if (input.delivery().route() != Route.BUREAU) { return Mono.empty(); }
        return client.fetch(Bureau.class, input.delivery().bureauId())
            .filter(value -> value.getSpec().enabled() && !value.getSpec().deleted() && value.getPendingAudit() == null)
            .switchIfEmpty(Mono.error(conflict("所选卡片局当前不可用，请重新选择"))).then();
    }

    private Mono<CardApplication> prepareBureau(CardApplication value) {
        if (!value.getPreparationPending()) { return Mono.just(value); }
        var spec = value.getSpec();
        var submitted = value.latestCorrectionSubmission();
        var proposal = submitted == null
            ? proposals.submit(spec.callsignId(), value.getMetadata().getName(), spec.delivery().proposedBureau(), spec.submittedAt())
            : proposals.submit(spec.callsignId(), value.getMetadata().getName(), value.getCorrections().stream()
                .filter(round -> round.submission() == submitted).findFirst().orElseThrow().id(),
                submitted.delivery().proposedBureau(), submitted.submittedAt());
        return proposal
            .then(Mono.defer(() -> {
                value.setPreparationPending(false);
                return operations.write(client.update(value));
            })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "申请已保存，卡片局提报尚未完成；请保留进度链接并联系办理人员继续处理", error));
    }

    /** Caller already holds ApplicationOperations; all saved transitions share audit/preparation recovery. */
    Mono<CardApplication> completeSaved(CardApplication value) {
        return finishAudit(value).flatMap(this::prepareBureau);
    }

    Mono<CardApplication> completeSaved(CardApplication value, ApplicationNotificationService.Attempt attempt) {
        String eventId = notifications.waitingEvent(value);
        return completeSaved(value).flatMap(saved -> notifications.ready(saved, eventId, attempt));
    }

    Mono<CardApplication> finishAudit(CardApplication value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "申请已保存，审计尚未完成；请保留进度链接，勿重复申请", error));
    }

    static boolean sameToken(CardApplication value, String token) {
        return token != null && value.publicAccessAvailable()
            && MessageDigest.isEqual(value.getProgressToken().getBytes(StandardCharsets.UTF_8),
            token.getBytes(StandardCharsets.UTF_8));
    }

    private static String digest(ApplicationSubmission input) {
        return RequestIdentity.digest(JSON.writeValueAsString(input));
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
