package com.bi1kbu.qsl.parcel;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.eyeball.EyeballModels;
import com.bi1kbu.qsl.eyeball.EyeballService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

/** Fresh BI1M601P fixtures only; packaged exclusively in the explicit halo-test artifact. */
@Component
public class M6ParcelProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final com.bi1kbu.qsl.qso.QsoService qsos;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;
    public M6ParcelProbeEndpoint(AccessControl access, ReactiveExtensionClient client, CallsignService callsigns,
                                 com.bi1kbu.qsl.qso.QsoService qsos) {
        this.access = access; this.client = client; this.callsigns = callsigns; this.qsos = qsos;
    }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qslm6parcelprobe.halo.run", "v1alpha1"); }
    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route().POST("/verify", request -> administrator(request).flatMap(actor -> {
            if (!running.compareAndSet(false, true)) { return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "包裹探针正在执行")); }
            return Mono.fromCallable(() -> verify(actor)).subscribeOn(Schedulers.boundedElastic())
                .doFinally(signal -> running.set(false)).cache().flatMap(M6ParcelProbeEndpoint::response);
        })).GET("/result", request -> administrator(request).flatMap(actor -> lastReport == null
            ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无包裹探针结果")) : response(lastReport))).build();
    }
    private Mono<Actor> administrator(ServerRequest request) {
        if (request.uri().getPort() != 8091 && request.uri().getPort() != 8092) { return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "此探针仅在8091/8092测试实例可用")); }
        return access.currentActor().flatMap(callsigns::requireParcelAdministrator);
    }
    private Report verify(Actor actor) {
        Instant started = Instant.now(); var checks = new ArrayList<Check>();
        check(checks, "whole-multi-card-unique-index-rejects-overlap-without-partial-membership", () -> unique(actor));
        check(checks, "nullable-group-mail-and-multi-instance-index-persist", () -> schema(actor));
        check(checks, "legacy-single-contact-mail-migrates-without-cross-instance-disclosure", () -> legacyMail(actor));
        check(checks, "first-recipient-matches-certain-main-and-complex-selection-remains-manual", () -> firstRecipient(actor));
        check(checks, "real-parcel-version-conflict-preserves-newer-contact", () -> version(actor));
        for (boolean after : List.of(false, true)) {
            check(checks, "create-" + (after ? "acknowledgement-lost-after-real-commit" : "failure-before-write"), () -> failedWrite(actor, false, after));
            check(checks, "dispatch-" + (after ? "acknowledgement-lost-after-real-commit" : "failure-before-write"), () -> failedWrite(actor, true, after));
        }
        check(checks, "mixed-instance-pending-events-survive-audit-acknowledgement-loss", () -> auditLoss(actor));
        check(checks, "concurrent-group-confirmations-retain-independent-original-times", () -> confirmations(actor));
        check(checks, "confirmed-other-group-cannot-acknowledge-pending-confirmation", () -> confirmationAuditIsolation(actor));
        check(checks, "consecutive-single-card-returns-preserve-other-members-and-old-replay", () -> returns(actor));
        check(checks, "m603-partial-original-card-resending-independent-confirmations", () -> resending(actor));
        check(checks, "m603-cancel-wrong-recall-before-ever-repacking", () -> cancelRecall(actor));
        check(checks, "m603-remove-real-audit-ack-loss-holds-current-membership", () -> movementAuditLoss(actor, false));
        check(checks, "m603-recall-real-audit-ack-loss-holds-current-membership", () -> movementAuditLoss(actor, true));
        check(checks, "m603-void-real-audit-ack-loss-holds-qso-and-retains-stock", () -> voiding(actor));
        lastReport = new Report(UUID.randomUUID().toString(), started, Instant.now(),
            "Real Halo storage on fresh BI1M601P instances; fault recovery rebuilds local services/gates in the same JVM, not process restart",
            checks.stream().allMatch(Check::passed), List.copyOf(checks)); return lastReport;
    }
    private void check(List<Check> checks, String name, Supplier<Map<String, Object>> test) {
        try { checks.add(new Check(name, true, test.get(), null, null)); }
        catch (RuntimeException error) { checks.add(new Check(name, false, Map.of(), error.getClass().getName(),
            error instanceof ProbeFailure ? error.getMessage() : "Isolated Halo operation failed; private diagnostics remain local")); }
    }
    private Map<String, Object> unique(Actor actor) {
        var f = fixture(actor); var s = services(client);
        var first = await(s.service().create(actor, null, command(f)));
        var raw = await(client.get(Parcel.class, first.parcelId()));
        var a = raw.getSpec().groups().getFirst();
        var duplicate = new Parcel(); duplicate.setMetadata(RequestIdentity.metadata("m6-overlap-" + UUID.randomUUID()));
        duplicate.setSpec(new Parcel.Spec(raw.getSpec().contact(), "isolated-index-test", List.of(
            new Parcel.ConfirmationGroup(UUID.randomUUID().toString(), f.a(), "BI1M601P", "BG4Z", List.of(f.cardsA().getFirst(), f.cardsA().get(1)), "x".repeat(43), null)),
            null, actor.username(), Instant.now(), actor.username(), Instant.now()));
        expect(DuplicateKeyException.class, () -> await(client.create(duplicate)));
        ensure(!await(client.fetch(Parcel.class, duplicate.getMetadata().getName()).hasElement()), "失败整包不能持久化");
        ensure(await(client.countBy(Parcel.class, ListOptions.builder().andQuery(equal("spec.currentCardIds", f.cardsA().get(1))).build())) == 0,
            "失败整包不能留下未重复卡片的部分索引");
        ensure(await(client.countBy(Parcel.class, ListOptions.builder().andQuery(equal("spec.currentCardIds", a.cardIds().getFirst())).build())) == 1,
            "原包成员索引必须保持唯一");
        return Map.of("duplicateRejected", true, "orphanMemberships", 0, "originalMembership", 1);
    }
    private Map<String, Object> schema(Actor actor) {
        var f = fixture(actor); var value = await(services(client).service().create(actor, null, command(f)));
        var raw = await(client.get(Parcel.class, value.parcelId()));
        ensure(raw.getGroupContacts().size() == 2 && raw.groupEmail(raw.getSpec().groups().getFirst().groupId()) == null,
            "可选组邮箱必须以缺省形式持久保存");
        ensure(await(client.countBy(Parcel.class, ListOptions.builder().andQuery(equal("callsignIds", f.b())).build())) == 1,
            "第二实例也必须索引到同一物理包裹");
        ensure(JsonUtils.objectToJson(raw).contains("groupContacts"), "原始JSON缺少组联系快照");
        return Map.of("groups", 2, "secondInstanceIndexed", true, "nullableMailPersisted", true);
    }
    private Map<String, Object> legacyMail(Actor actor) {
        var f = fixture(actor); var service = services(client).service();
        String mail = "legacy-m601-a@example.invalid";
        var single = await(service.create(actor, f.a(), new ParcelModels.CreateParcel(requestId(), Parcel.Route.DIRECT, null, null,
            "隔离旧包", null, "隔离旧地址", null, null, null, List.of(new ParcelModels.GroupInput(f.a(), "BG4X", mail,
                List.of(reference(f.cardsA().getFirst())))))));
        // Only this new isolated fixture is converted into the exact published single-group storage shape.
        var raw = await(client.get(Parcel.class, single.parcelId())); var before = raw.getSpec();
        String token = before.groups().getFirst().token();
        raw.setRoute(null); raw.setGroupContacts(List.of()); raw.setAssignments(List.of());
        raw.setSpec(new Parcel.Spec(new Parcel.Contact(before.contact().recipient(), before.contact().addressLine1(), before.contact().addressLine2(), null, null, null, mail),
            before.creationDigest(), before.groups(), before.dispatch(), before.createdBy(), before.createdAt(), before.updatedBy(), before.updatedAt()));
        raw = await(client.update(raw));
        var expanded = await(service.addCards(actor, null, single.parcelId(), new ParcelModels.AddCards(requestId(), raw.getMetadata().getVersion(),
            List.of(new ParcelModels.GroupInput(f.b(), "BG4X", "chosen-m601-b@example.invalid", List.of(reference(f.cardsB().getFirst())))))));
        var ownA = await(service.get(actor, f.a(), single.parcelId())); var ownB = await(service.get(actor, f.b(), single.parcelId()));
        ensure(ownA.groups().size() == 1 && mail.equals(ownA.groups().getFirst().email()), "A旧唯一组邮箱迁移后丢失");
        ensure(ownB.email() == null && !JsonUtils.objectToJson(ownB).contains(mail), "B分域DTO泄露A旧邮箱");
        var saved = await(client.get(Parcel.class, single.parcelId()));
        ensure(saved.getSpec().contact().email() == null && saved.getGroupContacts().size() == 2, "旧邮箱仍在物理联系快照重复持久化");
        ensure(saved.getSpec().groups().getFirst().token().equals(token), "邮箱迁移改变旧组令牌");
        var auditEntries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(expanded.updatedAt())));
        var aEvents = auditEntries.stream().filter(event -> event.objectId().equals(single.parcelId())
            && event.action().equals("ADD_CARDS") && event.callsignId().equals(f.a())).toList();
        ensure(aEvents.size() == 1 && aEvents.getFirst().changes().contains(new AuditEvent.Change("contact.email", mail, null)), "A旧邮箱迁移缺少精确审计");
        ensure(auditEntries.stream().filter(event -> event.objectId().equals(single.parcelId()) && event.callsignId().equals(f.b()))
            .noneMatch(event -> JsonUtils.objectToJson(event).contains(mail)), "B审计泄露A旧邮箱");
        return Map.of("legacyGroupMailRetained", true, "otherScopeLegacyMailExposed", false, "duplicatePhysicalMailRemoved", true, "tokenRetained", true);
    }

    private Map<String, Object> firstRecipient(Actor actor) {
        for (boolean qsl : List.of(false, true)) {
            var simple = qsl ? qslScope(actor, "JA1M601/P") : scope(actor, "JA1M601/P");
            var service = services(client).service();
            var wrong = new ParcelModels.CreateParcel(requestId(), Parcel.Route.DIRECT, null, null, "主体核对", null, "测试地址", null, null, null,
                List.of(new ParcelModels.GroupInput(simple.id(), "JA9WRONG", null, List.of(reference(simple.cards().getFirst())))));
            expectStatus(409, () -> await(service.create(actor, simple.id(), wrong)));
            ensure(await(client.countBy(Parcel.class, ListOptions.builder().andQuery(equal("callsignIds", simple.id())).build())) == 0,
                "可确定主体不一致仍创建了包裹");
            var correct = new ParcelModels.CreateParcel(requestId(), Parcel.Route.DIRECT, null, null, "主体核对", null, "测试地址", null, null, null,
                List.of(new ParcelModels.GroupInput(simple.id(), "JA1M601", null, List.of(reference(simple.cards().getFirst())))));
            var made = await(service.create(actor, simple.id(), correct));
            expectStatus(409, () -> await(service.addCards(actor, simple.id(), made.parcelId(), new ParcelModels.AddCards(requestId(), made.version(),
                List.of(new ParcelModels.GroupInput(simple.id(), "JA9WRONG", null, List.of(reference(simple.cards().get(1)))))))));
            ensure(await(client.get(Parcel.class, made.parcelId())).getMetadata().getVersion().equals(made.version()), "追加校验失败仍改写了原包裹");
            await(service.addCards(actor, simple.id(), made.parcelId(), new ParcelModels.AddCards(requestId(), made.version(),
                List.of(new ParcelModels.GroupInput(simple.id(), "JA1M601", null, List.of(reference(simple.cards().get(1))))))));
            var complex = qsl ? qslScope(actor, "JA1/BI1M601/P") : scope(actor, "JA1/BI1M601/P");
            var manual = await(service.create(actor, complex.id(), new ParcelModels.CreateParcel(requestId(), Parcel.Route.DIRECT, null, null,
                "复杂人工核对", null, "测试地址", null, null, null, List.of(new ParcelModels.GroupInput(complex.id(), "MANUAL9", null,
                    List.of(reference(complex.cards().getFirst())))))));
            await(service.addCards(actor, complex.id(), manual.parcelId(), new ParcelModels.AddCards(requestId(), manual.version(),
                List.of(new ParcelModels.GroupInput(complex.id(), "MANUAL9", null, List.of(reference(complex.cards().get(1))))))));
        }
        return Map.of("businessTypes", List.of("QSL", "EYEBALL_ONLINE"), "certainMainMismatchRejectedOnCreateAndAdd", true,
            "complexManualSelectionsAccepted", true, "noExtraResolveRule", true);
    }

    private Map<String, Object> version(Actor actor) {
        var f = fixture(actor); var service = services(client).service(); var made = await(service.create(actor, null, command(f)));
        var stale = await(client.get(Parcel.class, made.parcelId()));
        var edited = await(service.edit(actor, null, made.parcelId(), new ParcelModels.EditParcel(made.version(), Parcel.Route.DIRECT,
            null, null, "本次更正", null, "本次更正地址", null, null, null, List.of())));
        stale.setSpec(stale.getSpec().edited(new Parcel.Contact("过期", null, "过期", null, null, null, null), actor.username(), Instant.now()));
        expect(OptimisticLockingFailureException.class, () -> await(client.update(stale)));
        ensure(await(client.get(Parcel.class, made.parcelId())).getSpec().contact().addressLine2().equals(edited.addressLine2()), "版本冲突覆盖了新资料");
        return Map.of("staleRejected", true, "newerContactPreserved", true);
    }
    private Map<String, Object> failedWrite(Actor actor, boolean dispatch, boolean after) {
        var f = fixture(actor); var input = command(f); String id;
        ParcelModels.DispatchParcel posting = null;
        if (dispatch) {
            var made = await(services(client).service().create(actor, null, input)); id = made.parcelId();
            posting = new ParcelModels.DispatchParcel(made.version(), "人工邮政", null);
        } else { id = RequestIdentity.name("parcel", "site:" + actor.username(), input.requestId()); }
        var broken = services(failing(dispatch ? "update" : "create", Parcel.class, after));
        var frozen = posting;
        expectStatus(503, () -> { if (dispatch) { await(broken.service().dispatch(actor, null, id, frozen)); }
            else { await(broken.service().create(actor, null, input)); } });
        expectStatus(503, () -> await(broken.service().list(actor, null, 1, 20)));
        var persisted = await(client.fetch(Parcel.class, id).hasElement());
        ensure(persisted == (dispatch || after), "未知写入后的真实对象存在性与注入点不一致");
        Instant originalAt = dispatch && after ? await(client.get(Parcel.class, id)).getSpec().dispatch().at() : null;
        var fresh = services(client);
        var recovered = dispatch ? await(fresh.service().dispatch(actor, null, id, posting)) : await(fresh.service().create(actor, null, input));
        ensure(!recovered.auditPending(), "重建局部门控后原请求未恢复完整审计");
        if (originalAt != null) { ensure(recovered.dispatch().at().equals(originalAt), "恢复改变原投递时间"); }
        return Map.of("afterCommit", after, "objectExistedBeforeRetry", persisted, "localGatePaused", true,
            "sameJvmRecovery", true, "auditPending", false);
    }
    private Map<String, Object> auditLoss(Actor actor) {
        var f = fixture(actor); var input = command(f); var broken = services(failing("audit", DailyAudit.class, true));
        expectStatus(503, () -> await(broken.service().create(actor, null, input)));
        String id = RequestIdentity.name("parcel", "site:" + actor.username(), input.requestId());
        var stored = await(client.get(Parcel.class, id)); var pending = stored.pendingEvents();
        ensure(pending.size() == 2 && !pending.getFirst().callsignId().equals(pending.get(1).callsignId()), "跨实例待补事件未分别保存");
        String spec = JsonUtils.objectToJson(stored.getSpec());
        await(services(client).service().retryAudit(actor, null, id));
        ensure(!await(client.get(Parcel.class, id)).auditPending(), "跨实例待补未全部恢复");
        ensure(spec.equals(JsonUtils.objectToJson(await(client.get(Parcel.class, id)).getSpec())), "补记修改了包裹业务或令牌");
        var auditEntries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(pending.getFirst().occurredAt())));
        for (var event : pending) { ensure(auditEntries.stream().filter(value -> value.id().equals(event.id())).map(value -> value.withRecordedAt(null)).toList().equals(List.of(event.withRecordedAt(null))),
            "原事件身份、内容、操作者或时间未精确保留"); }
        return Map.of("durableInstanceEvents", 2, "exactOriginalEvents", true, "specAndTokensUnchanged", true, "sameJvmRecovery", true);
    }
    private Map<String, Object> confirmations(Actor actor) {
        var f = fixture(actor); var service = services(client).service(); var made = await(service.create(actor, null, command(f)));
        var sent = await(service.dispatch(actor, null, made.parcelId(), new ParcelModels.DispatchParcel(made.version(), "人工邮政", null)));
        var raw = await(client.get(Parcel.class, sent.parcelId())); var groups = raw.getSpec().groups();
        var a = publicAccess(raw, groups.getFirst()); var b = publicAccess(raw, groups.get(1));
        var both = await(Mono.zip(service.confirm(a).subscribeOn(Schedulers.parallel()), service.confirm(b).subscribeOn(Schedulers.parallel())));
        ensure(both.getT1().cards().size() == 1 && both.getT2().cards().size() == 1, "组确认泄露其他卡片");
        ensure(await(service.confirm(a)).confirmedAt().equals(both.getT1().confirmedAt()), "重放刷新了确认时间");
        ensure(await(client.get(Parcel.class, made.parcelId())).getSpec().groups().stream().allMatch(group -> group.receipt() != null), "并发确认丢失其他组结果");
        return Map.of("groupsConfirmed", 2, "groupCardCounts", List.of(1, 1), "originalReplayTimeRetained", true);
    }
    private Map<String, Object> confirmationAuditIsolation(Actor actor) {
        var f = fixture(actor); var service = services(client).service(); var made = await(service.create(actor, null, command(f)));
        var sent = await(service.dispatch(actor, null, made.parcelId(), new ParcelModels.DispatchParcel(made.version(), "人工邮政", null)));
        var raw = await(client.get(Parcel.class, sent.parcelId()));
        var a = publicAccess(raw, raw.getSpec().groups().getFirst()); var b = publicAccess(raw, raw.getSpec().groups().get(1));
        Instant originalB = await(service.confirm(b)).confirmedAt();
        var broken = services(failing("audit", DailyAudit.class, true));
        expectStatus(503, () -> await(broken.service().confirm(a)));
        var pendingParcel = await(client.get(Parcel.class, sent.parcelId())); var pending = pendingParcel.getPendingAudit();
        ensure(pending != null && pending.callsignId().equals(f.a()), "A确认未保留自己的待补审计");
        Instant originalA = pendingParcel.getSpec().groups().getFirst().receipt().at();
        expectStatus(404, () -> await(service.publicView(b)));
        expectStatus(404, () -> await(service.confirm(b)));
        ensure(pending.equals(await(client.get(Parcel.class, sent.parcelId())).getPendingAudit()), "B旧确认重放补记或清除了A事件");
        var fresh = services(client).service();
        ensure(await(fresh.confirm(a)).confirmedAt().equals(originalA), "A自身恢复改变原确认时间");
        ensure(await(fresh.confirm(b)).confirmedAt().equals(originalB), "B恢复后重放改变原确认时间");
        var auditEntries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(pending.occurredAt())));
        ensure(auditEntries.stream().filter(event -> event.id().equals(pending.id())).map(event -> event.withRecordedAt(null)).toList().equals(List.of(pending.withRecordedAt(null))), "A事件未精确保留或重复追加");
        return Map.of("otherConfirmedGroupReplayRejected", true, "pendingEventUnchanged", true,
            "originalGroupTimesRetained", true, "originalEventCount", 1, "sameJvmRecovery", true);
    }

    private Map<String, Object> resending(Actor actor) {
        var f = fixture(actor); var service = services(client).service();
        var first = await(service.create(actor, null, command(f)));
        first = await(service.dispatch(actor, null, first.parcelId(), new ParcelModels.DispatchParcel(first.version(), "POST", "M603-FIRST")));
        var original = await(client.get(Parcel.class, first.parcelId()));
        var access = publicAccess(original, original.getSpec().groups().getFirst());
        String cardId = f.cardsA().getFirst();
        var cardBefore = await(client.get(Card.class, cardId));
        var recalled = await(service.recallCard(actor, null, first.parcelId(), new ParcelModels.RecallCard(requestId(), first.version(), cardId, cardBefore.getMetadata().getVersion(), "实际取回")));
        var stored = await(client.get(Parcel.class, first.parcelId()));
        ensure(stored.getSpec().groups().equals(original.getSpec().groups()) && stored.getSpec().dispatch().equals(original.getSpec().dispatch()), "取回改写了原寄送事实");
        ensure(!stored.relatedCardIds().contains(cardId), "取回完成后未解除当前包裹占用");
        var next = await(service.create(actor, f.a(), single(f, f.cardsA())));
        ensure(next.resendOrigins().size() == 1, "新包丢失原卡重寄来源或错误标记新卡");
        ensure(await(service.publicView(access)).hasSubsequentShipment(), "旧公开组未提示后续寄送安排");
        ensure(await(service.confirm(access)).confirmedAt() != null, "旧确认链接失效");
        next = await(service.dispatch(actor, f.a(), next.parcelId(), new ParcelModels.DispatchParcel(next.version(), "POST", "M603-SECOND")));
        ensure(next.groups().getFirst().receipt() == null, "旧确认越界确认了新包");
        var nextRaw = await(client.get(Parcel.class, next.parcelId()));
        await(service.confirm(publicAccess(nextRaw, nextRaw.getSpec().groups().getFirst())));
        ensure(await(client.countBy(Parcel.class, ListOptions.builder().andQuery(equal("relatedCardIds", cardId)).build())) == 1, "当前包裹索引不唯一");
        ensure(await(client.countBy(Parcel.class, ListOptions.builder().andQuery(equal("spec.currentCardIds", cardId)).build())) == 2, "旧新寄送成员未分别保留");
        ensure(await(service.forCard(actor, f.a(), cardId)).history().size() == 2, "卡片寄送历史未保留两次寄送");
        ensure(JsonUtils.objectToJson(cardBefore).equals(JsonUtils.objectToJson(await(client.get(Card.class, cardId)))), "重寄更改了原卡、库存或卡面");
        return Map.of("originalAndNewConfirmationsIndependent", true, "historicalMemberships", 2, "currentMemberships", 1, "cardUnchanged", true);
    }

    private Map<String, Object> cancelRecall(Actor actor) {
        var f = fixture(actor); var service = services(client).service();
        var first = await(service.create(actor, null, command(f)));
        first = await(service.dispatch(actor, null, first.parcelId(), new ParcelModels.DispatchParcel(first.version(), "POST", null)));
        String cardId = f.cardsA().getFirst();
        var recalled = await(service.recallCard(actor, null, first.parcelId(), new ParcelModels.RecallCard(requestId(), first.version(), cardId, reference(cardId).cardVersion(), null)));
        var cancelled = await(service.cancelRecall(actor, null, first.parcelId(), new ParcelModels.CancelRecall(requestId(), recalled.version(), recalled.recalls().getFirst().requestId(), "误选")));
        ensure(await(client.get(Parcel.class, first.parcelId())).relatedCardIds().contains(cardId), "撤销未恢复当前寄送关联");
        var again = await(service.recallCard(actor, null, first.parcelId(), new ParcelModels.RecallCard(requestId(), cancelled.version(), cardId, reference(cardId).cardVersion(), null)));
        var next = await(service.create(actor, f.a(), single(f, List.of(cardId))));
        var removed = await(service.removeCard(actor, f.a(), next.parcelId(), new ParcelModels.MoveCard(requestId(), next.version(), cardId, reference(cardId).cardVersion())));
        ensure(removed.terminated(), "移出后空包未终结");
        String parcelId = first.parcelId();
        expectStatus(409, () -> await(service.cancelRecall(actor, null, parcelId, new ParcelModels.CancelRecall(requestId(), again.version(), again.recalls().getLast().requestId(), "已曾重新入包"))));
        return Map.of("wrongRecallCancellationRestoresRelation", true, "everRepackedCancellationRejected", true, "removedCardStillMade", await(client.get(Card.class, cardId)).getSpec().stage() == Card.Stage.MADE);
    }

    private Map<String, Object> movementAuditLoss(Actor actor, boolean recall) {
        var f = fixture(actor); var normal = services(client).service();
        var first = await(normal.create(actor, null, command(f)));
        if (recall) { first = await(normal.dispatch(actor, null, first.parcelId(), new ParcelModels.DispatchParcel(first.version(), "POST", null))); }
        String parcelId = first.parcelId(); String cardId = f.cardsA().getFirst();
        var move = new ParcelModels.MoveCard(requestId(), first.version(), cardId, reference(cardId).cardVersion());
        var take = new ParcelModels.RecallCard(move.requestId(), move.version(), cardId, move.cardVersion(), null);
        var broken = services(failing("audit", DailyAudit.class, true)).service();
        expectStatus(503, () -> await(recall ? broken.recallCard(actor, null, parcelId, take) : broken.removeCard(actor, null, parcelId, move)));
        var pending = await(client.get(Parcel.class, parcelId));
        ensure(pending.auditPending() && pending.relatedCardIds().contains(cardId), "审计未完成却释放了包裹占用");
        expectStatus(409, () -> await(normal.create(actor, f.a(), single(f, List.of(cardId)))));
        var recovered = await(recall ? normal.recallCard(actor, null, parcelId, take) : normal.removeCard(actor, null, parcelId, move));
        ensure(!recovered.auditPending() && !await(client.get(Parcel.class, parcelId)).relatedCardIds().contains(cardId), "原命令恢复未完成审计或释放占用");
        var event = pending.pendingEvents().getFirst();
        var auditEntries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(event.occurredAt())));
        ensure(auditEntries.stream().filter(value -> value.id().equals(event.id())).count() == 1, "恢复重复写入同次事件");
        return Map.of("membershipHeldUntilAuditComplete", true, "originalCommandRecovered", true, "eventCount", 1);
    }

    private Map<String, Object> voiding(Actor actor) {
        var f = qslScope(actor, "BG4X"); String cardId = f.cards().getFirst();
        var original = await(client.get(Card.class, cardId)); String qsoId = original.getSpec().qsoSnapshots().getFirst().qsoId();
        var gate = gate(); var audit = new AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())); var images = new CardImageService(client);
        var stock = new StockService(client, callsigns, gate, audit, images, new com.bi1kbu.qsl.application.ApplicationReservations(client));
        var before = await(stock.summaries(actor, f.id(), List.of(original.getSpec().cardDesignId())).map(inventoryPage -> inventoryPage.items().getFirst()));
        var target = failing("audit", DailyAudit.class, true);
        var broken = new CardService(target, callsigns, stock, gate, new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), images,
            com.bi1kbu.qsl.qso.QsoProbeSupport.readyOperations(), com.bi1kbu.qsl.received.ReceivedProbeSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
        var normal = new CardService(client, callsigns, stock, gate, audit, images,
            com.bi1kbu.qsl.qso.QsoProbeSupport.readyOperations(), com.bi1kbu.qsl.received.ReceivedProbeSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
        var command = new CardModels.VoidCard(original.getMetadata().getVersion(), "印错作废");
        expectStatus(503, () -> await(broken.voidCard(actor, f.id(), cardId, command)));
        ensure(await(client.countBy(Card.class, ListOptions.builder().andQuery(equal("spec.currentQsoIds", qsoId)).build())) == 1, "作废审计未完成却释放了QSO占用");
        var newCommand = new CardModels.CreateCard(requestId(), original.getSpec().cardDesignId(), List.of(qsoId));
        expectStatus(409, () -> await(normal.create(actor, f.id(), newCommand)));
        await(normal.voidCard(actor, f.id(), cardId, command));
        ensure(await(client.countBy(Card.class, ListOptions.builder().andQuery(equal("spec.currentQsoIds", qsoId)).build())) == 0, "作废完成未结束QSO当前关联");
        ensure(await(stock.summaries(actor, f.id(), List.of(original.getSpec().cardDesignId())).map(inventoryPage -> inventoryPage.items().getFirst())).available() == before.available(), "作废错误地返还了空白库存");
        await(normal.create(actor, f.id(), newCommand));
        ensure(await(stock.summaries(actor, f.id(), List.of(original.getSpec().cardDesignId())).map(inventoryPage -> inventoryPage.items().getFirst())).available() == before.available() - 1, "新实物未额外占量");
        ensure(await(client.get(Card.class, cardId)).getSpec().qsoSnapshots().equals(original.getSpec().qsoSnapshots()), "作废改写了原卡历史快照");
        return Map.of("voidedConsumptionRetained", true, "qsoSlotHeldUntilAuditComplete", true, "newPhysicalCardConsumesOneMore", true, "snapshotUnchanged", true);
    }

    private ParcelModels.CreateParcel single(Fixture f, List<String> ids) {
        return new ParcelModels.CreateParcel(requestId(), Parcel.Route.DIRECT, null, null, "M603隔离收件", null, "M603隔离地址", null, null, null,
            List.of(new ParcelModels.GroupInput(f.a(), "BG4X", null, ids.stream().map(this::reference).toList())));
    }

    private Map<String, Object> returns(Actor actor) {
        var f = fixture(actor); var service = services(client).service(); var made = await(service.create(actor, null, command(f)));
        var first = new ParcelModels.MoveCard(requestId(), made.version(), f.cardsA().getFirst(), await(client.get(Card.class, f.cardsA().getFirst())).getMetadata().getVersion());
        var one = await(service.removeCard(actor, null, made.parcelId(), first));
        ensure(!one.terminated() && one.groups().stream().filter(ParcelModels.GroupView::active).count() == 1, "单卡退回改变了另组进度");
        var two = await(service.removeCard(actor, null, made.parcelId(), new ParcelModels.MoveCard(requestId(), one.version(), f.cardsB().getFirst(),
            await(client.get(Card.class, f.cardsB().getFirst())).getMetadata().getVersion())));
        ensure(two.terminated(), "退空未终结");
        var replay = await(service.removeCard(actor, null, made.parcelId(), first));
        ensure(replay.version().equals(two.version()) && replay.terminated(), "旧退回请求重放改变了后来事实");
        return Map.of("consecutiveReturns", 2, "terminatedAfterLast", true, "oldReplayWrites", 0);
    }
    private Fixture fixture(Actor actor) {
        var a = scope(actor); var b = scope(actor);
        return new Fixture(a.id(), b.id(), a.cards(), b.cards());
    }
    private Scope scope(Actor actor) { return scope(actor, "BG4X"); }
    private Scope scope(Actor actor, String fullCall) {
        String id = await(callsigns.create(actor, new ApiModels.CreateInstance(requestId(), "BI1M601P"))).callsignId();
        var gate = gate(); var audit = new AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())); var images = new CardImageService(client);
        var stock = new StockService(client, callsigns, gate, audit, images, new com.bi1kbu.qsl.application.ApplicationReservations(client));
        var design = await(stock.createDesign(actor, id, new StockModels.CreateDesign(requestId(), "M601隔离卡款", null, new CardDesign.Usages(true, true, true), null, true, 1L, 10L)));

        var eye = new EyeballService(client, callsigns, gate, audit,
            new com.bi1kbu.qsl.eyeball.EyeballActivityService(client, callsigns, gate, audit));
        var exchange = await(eye.create(actor, id, new EyeballModels.Create(requestId(), "M601 isolated probe",
            new EyeballFields("BI1M601P", fullCall, "2026-10-28", "00:00", null, null))));
        var cards = new CardService(client, callsigns, stock, gate, audit, images,
            com.bi1kbu.qsl.qso.QsoProbeSupport.readyOperations(), com.bi1kbu.qsl.received.ReceivedProbeSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
        var ids = new ArrayList<String>();
        for (int i = 0; i < 2; i++) {
            var created = await(cards.createEyeball(actor, id, new CardModels.CreateEyeball(requestId(), design.cardDesignId(), exchange.id(), exchange.version(), design.version())));
            ids.add(await(cards.complete(actor, id, created.cardId(), new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN))).cardId());
        }
        return new Scope(id, List.copyOf(ids));
    }
    private Scope qslScope(Actor actor, String fullCall) {
        String id = await(callsigns.create(actor, new ApiModels.CreateInstance(requestId(), "BI1M601P"))).callsignId();
        var gate = gate(); var audit = new AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())); var images = new CardImageService(client);
        var stock = new StockService(client, callsigns, gate, audit, images, new com.bi1kbu.qsl.application.ApplicationReservations(client));
        var design = await(stock.createDesign(actor, id, new StockModels.CreateDesign(requestId(), "M601 QSL主体核对", null, new CardDesign.Usages(true, false, false), null, true, 1L, 10L)));

        var cards = new CardService(client, callsigns, stock, gate, audit, images,
            com.bi1kbu.qsl.qso.QsoProbeSupport.readyOperations(), com.bi1kbu.qsl.received.ReceivedProbeSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
        var ids = new ArrayList<String>();
        for (int i = 0; i < 2; i++) {
            var qso = await(qsos.create(actor, id, new ApiModels.CreateQso(requestId(), "2026-10-28", "00:00", "BI1M601P", fullCall, "SSB", "20m", "14.25", "北京", null, "东京", null, null, fullCall.startsWith("JA1/") ? "BI1M601" : null, null, null, null, null, null, null, null, null, null)));
            var created = await(cards.create(actor, id, new CardModels.CreateCard(requestId(), design.cardDesignId(), List.of(qso.qsoId()))));
            ids.add(await(cards.complete(actor, id, created.cardId(), new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN))).cardId());
        }
        return new Scope(id, List.copyOf(ids));
    }

    private Services services(ReactiveExtensionClient target) {
        var gate = gate(); return new Services(new ParcelService(target, callsigns, gate, new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new CardPacking(target), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty()), gate);
    }
    private ReactiveExtensionClient failing(String writeMethod, Class<?> type, boolean after) {
        var armed = new AtomicBoolean(true);
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(), new Class<?>[]{ReactiveExtensionClient.class},
            (proxy, method, args) -> {
                boolean intercept = (method.getName().equals(writeMethod) || writeMethod.equals("audit") && (method.getName().equals("create") || method.getName().equals("update")))
                    && args != null && args.length == 1 && type.isInstance(args[0]) && armed.compareAndSet(true, false);
                if (intercept && !after) { return Mono.error(new IllegalStateException("M601 isolated failure before write")); }
                Object result; try { result = method.invoke(client, args); } catch (InvocationTargetException error) { throw error.getCause(); }
                return intercept ? ((Mono<?>) result).flatMap(saved -> Mono.error(new IllegalStateException("M601 isolated acknowledgement lost after real commit"))) : result;
            });
    }
    private ParcelModels.CreateParcel command(Fixture f) {
        return new ParcelModels.CreateParcel(requestId(), Parcel.Route.DIRECT, null, null, "隔离探针", null, "隔离测试地址", null, null, null,
            List.of(new ParcelModels.GroupInput(f.a(), "BG4X", null, List.of(reference(f.cardsA().getFirst()))),
                new ParcelModels.GroupInput(f.b(), "BG4X", "probe@example.invalid", List.of(reference(f.cardsB().getFirst())))));
    }
    private ParcelModels.CardReference reference(String id) { return new ParcelModels.CardReference(id, await(client.get(Card.class, id)).getMetadata().getVersion()); }
    private static ParcelModels.PublicAccess publicAccess(Parcel p, Parcel.ConfirmationGroup g) { return new ParcelModels.PublicAccess(p.getMetadata().getName(), g.groupId(), g.token(), "ALL_RECEIVED"); }
    private static CardOperations gate() { var gate = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance()); gate.indexesReady(); return gate; }
    private static String requestId() { return UUID.randomUUID().toString(); }
    private static <T> T await(Mono<T> operation) { var value = operation.block(WAIT); if (value == null) { throw new ProbeFailure("平台操作未返回预期结果"); } return value; }
    private static void expectStatus(int code, Runnable action) { try { action.run(); } catch (ResponseStatusException error) { ensure(error.getStatusCode().value() == code, "服务拒绝状态与故障预期不一致"); return; } throw new ProbeFailure("预期服务拒绝但操作成功"); }
    private static void expect(Class<? extends RuntimeException> type, Runnable action) { try { action.run(); } catch (RuntimeException error) { ensure(type.isInstance(error), "平台冲突类型与预期不一致"); return; } throw new ProbeFailure("预期平台拒绝但操作成功"); }
    private static void ensure(boolean value, String message) { if (!value) { throw new ProbeFailure(message); } }
    private static Mono<ServerResponse> response(Report value) { return ServerResponse.status(value.passed() ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR).contentType(MediaType.APPLICATION_JSON).bodyValue(value); }
    private record Fixture(String a, String b, List<String> cardsA, List<String> cardsB) { }
    private record Scope(String id, List<String> cards) { }
    private record Services(ParcelService service, CardOperations gate) { }
    private static final class ProbeFailure extends IllegalStateException { ProbeFailure(String message) { super(message); } }
    public record Check(String name, boolean passed, Map<String, Object> evidence, String errorType, String error) { }
    public record Report(String runId, Instant startedAt, Instant finishedAt, String scope, boolean passed, List<Check> checks) { }
}
