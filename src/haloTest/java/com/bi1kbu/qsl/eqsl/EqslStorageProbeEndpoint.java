package com.bi1kbu.qsl.eqsl;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplate;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.Alignment;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.BackgroundFit;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.VerticalAlignment;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.bi1kbu.qsl.eqsl.send.EqslSendStore;
import com.bi1kbu.qsl.eqsl.send.EqslSendTask;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateModels;
import com.bi1kbu.qsl.security.AccessControl;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

/** Synthetic storage fixtures only: opt-in isolated Halo artifact, never confirms or sends mail. */
@Component
public class EqslStorageProbeEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final EqslOperations operations;
    private final EqslSendStore store;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public EqslStorageProbeEndpoint(AccessControl access, ReactiveExtensionClient client,
                                    EqslOperations operations, EqslSendStore store) {
        this.access = access;
        this.client = client;
        this.operations = operations;
        this.store = store;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsleqslprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "电子卡存储探针正在运行"));
                }
                return verify(actor.username()).doOnNext(report -> lastReport = report)
                    .doFinally(signal -> running.set(false)).cache().flatMap(EqslStorageProbeEndpoint::json);
            }))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前进程尚无电子卡存储探针结果"))
                : json(lastReport)))
            .build();
    }

    private Mono<AccessControl.Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "平台探针仅允许超管执行和查看")));
    }

    private Mono<Report> verify(String actor) {
        String id = "eqsl-probe-" + UUID.randomUUID();
        Instant started = Instant.now();
        var task = fixture(id, actor, started);
        var expectedAudit = task.getPendingAudit();
        return operations.run(() -> store.createTask(task)).flatMap(saved ->
            client.fetch(EqslSendTask.class, id).switchIfEmpty(Mono.error(new IllegalStateException("fixture readback absent")))
                .flatMap(readback -> client.listAllNames(EqslSendTask.class, ListOptions.builder()
                        .andQuery(equal("spec.callsignId", id)).andQuery(equal("imageAttachmentNames", "eqsl-probe-background")).build(), Sort.unsorted())
                    .collectList().map(names -> {
                        if (readback.getState() != EqslSendTask.State.DRAFT || readback.getPendingAudit() != null
                            || !task.getSpec().equals(readback.getSpec()) || !names.contains(id)) {
                            throw new IllegalStateException("fixture content, audit or index readback differs");
                        }
                        return readback;
                    })))
            .flatMap(readback -> verifyAudit(expectedAudit).then(Mono.defer(() -> verifyCardAndAttempt(readback))))
            .then(Mono.fromSupplier(() -> new Report(started, Instant.now(), id, true, List.of())))
            .onErrorResume(failure -> Mono.just(new Report(started, Instant.now(), id, false, causes(failure))));
    }

    private Mono<Void> verifyCardAndAttempt(EqslSendTask task) {
        String id = task.getMetadata().getName();
        var plan = task.getSpec().plan().getFirst();
        var snapshot = new EqslCard.Snapshot(EqslSendStore.snapshotId(id, 1), "probe-snapshot-digest", plan.qso(),
            plan.imageTemplate(), new EqslCard.Png(new CardImage("eqsl-probe-png", "/upload/eqsl-probe.png"), "a".repeat(64), 1),
            task.getSpec().createdBy(), task.getSpec().createdAt());
        var card = new EqslCard();
        card.setMetadata(RequestIdentity.metadata(EqslSendStore.cardId(id, 1)));
        card.setSpec(new EqslCard.Spec(id, plan.qso().qsoId(), task.getSpec().createdBy(), task.getSpec().createdAt()));
        card.setCurrentSnapshot(snapshot);
        card.setBusinessRevision(UUID.randomUUID().toString());
        var attempt = new EqslSendAttempt();
        attempt.setMetadata(RequestIdentity.metadata(EqslSendStore.attemptId(id, 1)));
        attempt.setSpec(new EqslSendAttempt.Spec(id, card.getMetadata().getName(), id, 1, snapshot, plan.mailTemplate(),
            plan.recipientAddress(), plan.subject(), plan.body(), "sender@example.test", "Storage probe",
            task.getSpec().createdBy(), task.getSpec().createdAt()));
        // This terminal fixture never represents an actual SMTP attempt.
        attempt.setState(EqslSendAttempt.State.FAILED);
        attempt.setCompletedAt(Instant.now());
        attempt.setReason("Synthetic storage fixture; SMTP was not invoked");
        var audit = EqslSendStore.attemptEvent(attempt, "PROBE_STORAGE", "storage", null, "FAILED");
        attempt.setPendingAudit(audit);
        return operations.run(() -> operations.write(client.create(card)))
            .then(client.get(EqslCard.class, card.getMetadata().getName())).flatMap(readback -> {
                if (!card.getSpec().equals(readback.getSpec()) || !snapshot.equals(readback.getCurrentSnapshot())) {
                    throw new IllegalStateException("card fixture readback differs");
                }
                return client.listAllNames(EqslCard.class, ListOptions.builder()
                    .andQuery(equal("activeQsoKey", id + ":" + plan.qso().qsoId()))
                    .andQuery(equal("imageAttachmentNames", "eqsl-probe-png")).build(), Sort.unsorted())
                    .hasElement(card.getMetadata().getName());
            }).flatMap(indexed -> {
                if (!indexed) { throw new IllegalStateException("card fixture index differs"); }
                return operations.run(() -> store.createAttempt(attempt));
            }).then(client.get(EqslSendAttempt.class, attempt.getMetadata().getName())).flatMap(readback -> {
                if (!attempt.getSpec().equals(readback.getSpec()) || readback.getState() != EqslSendAttempt.State.FAILED
                    || readback.getPendingAudit() != null) { throw new IllegalStateException("attempt fixture readback differs"); }
                return client.listAllNames(EqslSendAttempt.class, ListOptions.builder()
                    .andQuery(equal("spec.taskId", id)).andQuery(equal("spec.cardId", card.getMetadata().getName()))
                    .andQuery(equal("imageAttachmentNames", "eqsl-probe-png")).build(), Sort.unsorted())
                    .hasElement(attempt.getMetadata().getName());
            }).flatMap(indexed -> {
                if (!indexed) { throw new IllegalStateException("attempt fixture index differs"); }
                return verifyAudit(audit);
            });
    }

    private Mono<Void> verifyAudit(AuditEvent expected) {
        return client.listAll(DailyAudit.class, ListOptions.builder().andQuery(equal("eventIds", expected.id())).build(), Sort.unsorted())
            .flatMapIterable(day -> day.getSpec().entries()).filter(event -> expected.equals(event.withRecordedAt(null)))
            .count().doOnNext(count -> {
                if (count != 1) { throw new IllegalStateException("fixture audit readback differs"); }
            }).then();
    }

    private static EqslSendTask fixture(String id, String actor, Instant now) {
        var data = JsonUtils.jsonToObject("""
            {"qsoId":"eqsl-probe-qso","callsignId":"%s","stationCallsign":"AA1AA","call":"BB2BB",
             "qsoDate":"2026-11-25","timeOn":"08:00:00","band":"20m","version":1,
             "createdBy":"eqsl-probe","createdAt":"2026-11-25T08:00:00Z",
             "updatedBy":"eqsl-probe","updatedAt":"2026-11-25T08:00:00Z","referenceWarnings":[]}
            """.formatted(id), ApiModels.QsoView.class);
        var qso = new EqslCard.QsoSnapshot("eqsl-probe-qso", "qso-revision", data);
        var elements = new ArrayList<EqslTemplateModels.Element>();
        for (var vertical : VerticalAlignment.values()) {
            for (var horizontal : Alignment.values()) {
                elements.add(new EqslTemplateModels.Element(vertical.name() + "-" + horizontal.name(), "QSL",
                    horizontal.ordinal() * 120L, vertical.ordinal() * 90L, 100L, 70L,
                    "noto-sans-sc", 20.0, "#123456", false, false, horizontal, vertical));
            }
        }
        elements.add(new EqslTemplateModels.Element("legacy-top", "QSL", 0L, 300L, 100L, 70L,
            "noto-sans-sc", 20.0, "#123456", false, false, Alignment.LEFT, null));
        var image = new EqslTemplate.Snapshot("eqsl-probe-image", "image-revision", "存储探针卡图",
            new EqslTemplateModels.Layout(400L, 400L, BackgroundFit.COVER, List.copyOf(elements)),
            new CardImage("eqsl-probe-background", "/upload/eqsl-probe-background.png"));
        var mail = new EqslMailTemplate.Snapshot("eqsl-probe-mail", "mail-revision", "存储探针邮件", "QSL", "");
        var plan = new EqslSendTask.Plan(1, qso, image, mail, "recipient@example.test", "QSL", "",
            List.of(), null, null, false);
        var task = new EqslSendTask();
        task.setMetadata(RequestIdentity.metadata(id));
        task.setSpec(new EqslSendTask.Spec(id, "probe-digest", List.of(plan), actor, now));
        task.setBusinessRevision(UUID.randomUUID().toString());
        task.setPendingAudit(EqslSendStore.taskEvent(task, actor, "PREPARE", "prepare", null));
        return task;
    }

    // Never return exception messages or rejected objects, which can contain mail content.
    private static List<String> causes(Throwable failure) {
        var result = new ArrayList<String>();
        for (Throwable current = failure; current != null && result.size() < 8; current = current.getCause()) {
            result.add(current.getClass().getName());
        }
        return List.copyOf(result);
    }

    private static Mono<ServerResponse> json(Report report) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(report);
    }

    public record Report(Instant startedAt, Instant completedAt, String taskId, boolean passed, List<String> causes) { }
}
