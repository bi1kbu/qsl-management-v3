package com.bi1kbu.qsl.eqsl.send;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.card.EqslCardService;
import com.bi1kbu.qsl.eqsl.card.EqslImages;
import com.bi1kbu.qsl.eqsl.card.EqslQsoSource;
import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplate;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplateModels;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplateService;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.BackgroundFit;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateModels;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

/** Copies at persistence boundaries, so a failed write cannot mutate the stored receipt. */
class EqslSendFixture {
    static final Instant NOW = Instant.parse("2026-11-24T08:00:00Z");
    final Actor actor = new Actor("alice", false, true, true);
    final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    final CallsignService callsigns = mock(CallsignService.class);
    final AuditWriter audit = mock(AuditWriter.class);
    final AccessControl access = mock(AccessControl.class);
    final EqslCardService cards = mock(EqslCardService.class);
    final EqslQsoSource sources = mock(EqslQsoSource.class);
    final EqslTemplateService templates = mock(EqslTemplateService.class);
    final EqslMailTemplateService mail = mock(EqslMailTemplateService.class);
    final EqslImages images = mock(EqslImages.class);
    final QslMaintenance maintenance = new QslMaintenance();
    final EqslOperations operations = new EqslOperations(maintenance);
    final EqslSendStore store = new EqslSendStore(client, operations, audit);
    final Gateway gateway = new Gateway();
    final EqslSendWorker worker = new EqslSendWorker(client, operations, maintenance, callsigns, access, store, cards, sources, templates, images, gateway);
    final Map<String, AbstractExtension> objects = new HashMap<>();
    final Map<String, AuditEvent> events = new LinkedHashMap<>();
    final Map<String, EqslCard> cardObjects = new HashMap<>();
    boolean auditFails;
    String auditFailAction;
    boolean revoked;
    boolean blocked;
    final EqslTemplate.Snapshot template = new EqslTemplate.Snapshot("image-template", "image-revision", "中文卡图",
        new EqslTemplateModels.Layout(64L, 64L, BackgroundFit.COVER, List.of()), new CardImage("background", "/upload/background.png"));
    final EqslMailTemplate.Snapshot mailTemplate = new EqslMailTemplate.Snapshot("mail-template", "mail-revision", "中文邮件", "通联确认", "谢谢通联");

    @SuppressWarnings({"unchecked", "rawtypes"})
    EqslSendFixture() {
        operations.indexesReady();
        when(client.fetch(any(Class.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> {
            var value = objects.get(call.getArgument(1));
            return value == null || !((Class<?>) call.getArgument(0)).isInstance(value) ? null : copy(value);
        }));
        when(client.get(any(Class.class), anyString())).thenAnswer(call -> client.fetch((Class) call.getArgument(0), (String) call.getArgument(1))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "记录不存在"))));
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> Flux.defer(() ->
            Flux.fromIterable(objects.values().stream().filter(value -> ((Class<?>) call.getArgument(0)).isInstance(value)).map(EqslSendFixture::copy).toList())));
        when(client.create(any(AbstractExtension.class))).thenAnswer(call -> Mono.fromSupplier(() -> save(call.getArgument(0), true)));
        when(client.update(any(AbstractExtension.class))).thenAnswer(call -> Mono.fromSupplier(() -> save(call.getArgument(0), false)));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.defer(() -> {
            AuditEvent event = call.getArgument(0);
            if (auditFails || event.action().equals(auditFailAction)) { return Mono.error(new IllegalStateException("audit unavailable")); }
            events.putIfAbsent(event.id(), event); return Mono.empty();
        }));
        var instance = new CallsignInstance(); instance.setMetadata(RequestIdentity.metadata("scope"));
        when(callsigns.requireCardContinuation(any(Actor.class), anyString())).thenAnswer(call -> revoked ? denied() : Mono.just(instance));
        when(callsigns.requireCardAuditRecovery(any(Actor.class), anyString())).thenAnswer(call -> revoked ? denied() : Mono.just(instance));
        when(callsigns.requireOperation(any(Actor.class), anyString(), any(PermissionNode.class)))
            .thenAnswer(call -> revoked || blocked ? denied() : Mono.just(instance));
        var permissions = mock(ApiModels.InstancePermissions.class);
        when(permissions.p03Operate()).thenAnswer(call -> !blocked && !revoked);
        when(callsigns.cardPermissions(any(Actor.class), any(CallsignInstance.class))).thenReturn(Mono.just(permissions));
        when(access.actorFor("alice")).thenReturn(Mono.just(actor));
        var user = new User(); user.setMetadata(RequestIdentity.metadata("alice")); user.getMetadata().setCreationTimestamp(NOW);
        user.setSpec(new User.UserSpec()); objects.put("alice", user);
        when(cards.find(anyString(), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> cardObjects.get(call.getArgument(1))));
        when(cards.flushAudit(any(EqslCard.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(cards.forSend(any(Actor.class), anyString(), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> cardObjects.get(call.getArgument(2))));
        when(cards.requireNoCurrent(anyString(), anyString())).thenReturn(Mono.empty());
        when(cards.requireDuplicateRisk(any(EqslCard.class), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(Mono.empty());
        when(cards.imageView(any(EqslCard.Png.class))).thenAnswer(call -> {
            EqslCard.Png value = call.getArgument(0);
            return Mono.just(new CardImageService.ImageView(value.image().attachmentName(), value.image().path(), value.image().path(), null));
        });
        when(images.read(any(EqslCard.Png.class))).thenReturn(Mono.just(new byte[]{1, 2, 3}));
        when(templates.snapshot(any(Actor.class), anyString(), anyString())).thenReturn(Mono.just(template));
        when(templates.renderSnapshot(any(EqslTemplate.Snapshot.class), any(ApiModels.QsoView.class))).thenReturn(Mono.just(new byte[]{4, 5, 6}));
        when(mail.snapshot(any(Actor.class), anyString(), anyString())).thenReturn(Mono.just(mailTemplate));
        when(mail.snapshotForContinuation(any(Actor.class), anyString(), anyString())).thenReturn(Mono.just(mailTemplate));
        when(mail.render(any(EqslMailTemplate.Snapshot.class), any(ApiModels.QsoView.class)))
            .thenReturn(new EqslMailTemplateModels.Rendered("通联确认", "谢谢通联", List.of()));
        when(sources.read(any(Actor.class), anyString(), anyString())).thenAnswer(call -> Mono.just(qso(call.getArgument(2))));
        when(sources.verifyAndCommit(any(Actor.class), anyString(), any(EqslCard.QsoSnapshot.class), any(Supplier.class)))
            .thenAnswer(call -> ((Supplier<Mono<Object>>) call.getArgument(3)).get());
    }

    EqslSendService service(EqslSendWorker lifecycle) {
        return new EqslSendService(client, operations, callsigns, store, lifecycle, cards, sources, templates, mail, images);
    }
    AbstractExtension save(AbstractExtension value, boolean create) {
        String id = value.getMetadata().getName(); var old = objects.get(id);
        if (create && old != null) { throw new IllegalStateException("duplicate"); }
        value.getMetadata().setVersion(old == null ? 1L : old.getMetadata().getVersion() + 1);
        objects.put(id, copy(value)); return value;
    }
    static AbstractExtension copy(AbstractExtension value) {
        return JsonUtils.jsonToObject(JsonUtils.objectToJson(value), value.getClass());
    }
    EqslCard.QsoSnapshot qso(String id) {
        return new EqslCard.QsoSnapshot(id, "qso-revision", JsonUtils.jsonToObject("""
            {"qsoId":"%s","callsignId":"scope","stationCallsign":"BI1KBU/P","call":"BG1TEST/M","qsoDate":"2026-11-24","timeOn":"08:00:00","band":"20m","mode":"SSB","version":1}
            """.formatted(id), ApiModels.QsoView.class));
    }
    EqslCard card(String id, String qsoId) {
        var card = new EqslCard(); card.setMetadata(RequestIdentity.metadata(id)); card.getMetadata().setVersion(1L);
        card.setSpec(new EqslCard.Spec("scope", qsoId, "alice", NOW)); card.setBusinessRevision("card-revision");
        card.setCurrentSnapshot(new EqslCard.Snapshot("snapshot-" + id, "digest", qso(qsoId), template,
            new EqslCard.Png(new CardImage("png-" + id, "/upload/" + id + ".png"), "a".repeat(64), 3), "alice", NOW));
        cardObjects.put(id, card); return card;
    }
    EqslSendTask task(String id, int count, boolean existing) {
        var plans = java.util.stream.IntStream.rangeClosed(1, count).mapToObj(number -> {
            var card = card("card-" + number, "qso-" + number);
            return new EqslSendTask.Plan(number, card.getCurrentSnapshot().qso(), template, existing ? mailTemplate : null,
                existing ? "recipient@example.com" : null, existing ? "通联确认" : null, existing ? "谢谢通联" : null, List.<String>of(), existing ? card.getMetadata().getName() : null, existing ? card.getCurrentSnapshot() : null, false);
        }).toList();
        var task = new EqslSendTask(); task.setMetadata(RequestIdentity.metadata(id)); task.getMetadata().setVersion(1L);
        task.setSpec(new EqslSendTask.Spec("scope", "digest", plans, "alice", NOW)); task.setBusinessRevision("task-revision");
        task.setTaskType(existing ? EqslSendTask.Kind.SEND : EqslSendTask.Kind.BUILD);
        task.setRunner("alice"); task.setRunnerIdentity(NOW); task.setConfirmedAt(NOW);
        task.setState(EqslSendTask.State.RUNNING); task.setSession(worker.session()); objects.put(id, copy(task)); return task;
    }
    EqslSendAttempt attempt(EqslSendTask task, int number, EqslSendAttempt.State state) {
        var plan = task.getSpec().plan().get(number - 1); var attempt = new EqslSendAttempt();
        attempt.setMetadata(RequestIdentity.metadata(EqslSendStore.attemptId(task.getMetadata().getName(), number))); attempt.getMetadata().setVersion(1L);
        attempt.setSpec(new EqslSendAttempt.Spec("scope", plan.existingCardId(), task.getMetadata().getName(), number,
            plan.existingSnapshot(), mailTemplate, plan.recipientAddress(), plan.subject(), plan.body(), "sender@example.com", "发送者", "alice", NOW));
        attempt.setState(state); objects.put(attempt.getMetadata().getName(), copy(attempt)); return attempt;
    }
    static <T> Mono<T> denied() { return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问")); }
    static final class Gateway implements EqslDeliveryGateway, EqslDeliveryGateway.Prepared {
        final ArrayDeque<EqslSmtpSender.Result> results = new ArrayDeque<>();
        int preparations;
        int sent;
        EqslSmtpSender.Delivery lastDelivery;
        boolean unavailable;
        Runnable onPrepare = () -> { };
        Runnable onSend = () -> { };
        @Override public Mono<Prepared> prepare() {
            return Mono.defer(() -> { preparations++; onPrepare.run(); return unavailable ? Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "邮件配置不可用")) : Mono.just(this); });
        }
        @Override public String senderAddress() { return "sender@example.com"; }
        @Override public String senderDisplayName() { return "发送者"; }
        @Override public Mono<EqslSmtpSender.Result> send(EqslSmtpSender.Delivery delivery) {
            return Mono.fromSupplier(() -> {
                sent++;
                lastDelivery = delivery;
                onSend.run();
                return results.isEmpty() ? accepted() : results.removeFirst();
            });
        }
        static EqslSmtpSender.Result accepted() { return new EqslSmtpSender.Result(EqslSmtpSender.Outcome.ACCEPTED, EqslSmtpSender.Reason.SERVER_ACCEPTED, null, NOW, false); }
    }
}
