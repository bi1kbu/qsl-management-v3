package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationAllocation;
import com.bi1kbu.qsl.application.ApplicationReservations;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.application.PublicQsoFields;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

/** Isolated Halo stock/audit fault checks; excluded from the ordinary plugin JAR. */
@Component
public class M1StockProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M1StockProbeEndpoint(AccessControl access, ReactiveExtensionClient client, CallsignService callsigns) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslstockprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "库存平台探针正在运行"));
                }
                return Mono.fromCallable(() -> verify(actor)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class, failure -> json(HttpStatus.INTERNAL_SERVER_ERROR, failure.report));
            }))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前进程尚无库存探针结果"))
                : json(HttpStatus.OK, lastReport)))
            .build();
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "平台探针仅允许超管执行和查看")));
    }

    private Report verify(Actor actor) {
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        for (String mutation : List.of("create", "quantity-update")) {
            for (boolean afterCommit : new boolean[] {false, true}) {
                String timing = afterCommit ? "after-commit" : "before-write";
                for (String phase : List.of("audit", "ack", "business")) {
                    check(checks, started, mutation + "-" + phase + "-" + timing,
                        () -> failure(actor, mutation, phase, afterCommit));
                }
            }
        }
        check(checks, started, "stock-list-scope-pagination-and-design-selection", () -> listing(actor));
        check(checks, started, "physical-stock-and-total-lower-bound", () -> physicalStock(actor));
        check(checks, started, "application-reservation-real-indexes", () -> applicationReservations(actor));
        check(checks, started, "stock-without-pending-keeps-history", () -> withoutPending(actor));
        check(checks, started, "restart-pending-stock-fixture", this::restartFixture);
        lastReport = new Report(started, Instant.now(), true, List.copyOf(checks));
        return lastReport;
    }

    private void check(List<Check> checks, Instant started, String name, Supplier<Map<String, Object>> operation) {
        try {
            checks.add(new Check(name, true, operation.get(), null));
        } catch (RuntimeException failure) {
            checks.add(new Check(name, false, failureEvidence(failure), failure.getClass().getName() + ": " + failure.getMessage()));
            lastReport = new Report(started, Instant.now(), false, List.copyOf(checks));
            throw new ProbeFailure(lastReport, failure);
        }
    }

    @SuppressWarnings({"removal", "deprecation"})
    private static Map<String, Object> failureEvidence(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (!(current instanceof ResponseStatusException status)) { continue; }
            var properties = status.getBody().getProperties();
            if (properties == null || properties.isEmpty()) { continue; }
            var violations = new ArrayList<Map<String, String>>();
            collectViolationPaths(JsonUtils.mapper().valueToTree(properties), violations);
            return Map.of("problemPropertyNames", List.copyOf(properties.keySet()), "violations", List.copyOf(violations));
        }
        return Map.of();
    }

    // Only schema paths/codes are evidence: never emit values, messages, tokens or the rejected object.
    private static void collectViolationPaths(JsonNode node, List<Map<String, String>> violations) {
        if (node.isArray()) {
            node.forEach(item -> collectViolationPaths(item, violations));
            return;
        }
        if (!node.isObject()) { return; }
        var item = new LinkedHashMap<String, String>();
        for (String key : List.of("path", "field", "dataPath", "schemaPath", "instancePath", "evaluationPath",
            "code", "keyword", "severity")) {
            var value = node.get(key);
            if (value != null && value.isValueNode() && !value.isNull()) {
                item.put(key, value.asText().replaceAll("(?<![A-Za-z0-9_-])[A-Za-z0-9_-]{43}(?![A-Za-z0-9_-])", "[redacted]"));
            }
        }
        if (!item.isEmpty()) { violations.add(Map.copyOf(item)); }
        for (String key : List.of("violations", "errors", "validationResults", "items", "results")) {
            var nested = node.get(key);
            if (nested != null) { collectViolationPaths(nested, violations); }
        }
    }

    private Map<String, Object> failure(Actor actor, String mutation, String phase, boolean afterCommit) {
        String instanceId = instance(actor);
        boolean updating = mutation.equals("quantity-update");
        String action = updating ? "UPDATE" : "CREATE";
        var command = design("M1 库存故障卡款", 20);
        String id = RequestIdentity.name("card-design", instanceId + ":" + actor.username(), command.requestId());
        var original = updating ? await(service(client).createDesign(actor, instanceId, command)) : null;
        var update = updating ? edit(original, 18) : null;
        Predicate<Object> match = value -> {
            if (phase.equals("audit")) {
                return value instanceof DailyAudit day && day.getSpec().entries().stream()
                    .anyMatch(event -> event.objectId().equals(id) && event.action().equals(action));
            }
            if (value instanceof CardDesign item && item.getMetadata().getName().equals(id)) {
                return phase.equals("business") ? item.getPendingAudit() != null : item.getPendingAudit() == null;
            }
            return false;
        };
        var broken = service(failing(match, afterCommit));
        expectStatus(503, () -> {
            if (updating) await(broken.updateDesign(actor, instanceId, id, update));
            else await(broken.createDesign(actor, instanceId, command));
        });
        var stored = await(client.fetch(CardDesign.class, id));
        boolean mutationSaved = stored != null && (!updating || stored.getSpec().totalQuantity() == 18);
        ensure(mutationSaved == !(phase.equals("business") && !afterCommit), "业务提交结果与注入阶段不一致");
        ensure(updating || (stored == null) == !mutationSaved, "创建失败留下了错误业务对象");
        AuditEvent pending = stored == null ? null : stored.getPendingAudit();
        if (mutationSaved) {
            ensure((pending == null) == (phase.equals("ack") && afterCommit), "持久待补事件状态不符合注入阶段");
        } else if (updating) {
            ensure(stored.getSpec().totalQuantity() == 20 && pending == null, "失败的数量更改覆盖了原库存");
        }
        if (!phase.equals("audit")) {
            expectStatus(503, () -> await(broken.listDesigns(actor, instanceId, 1, 20)));
            expectStatus(503, () -> await(broken.summaries(actor, instanceId, List.of(id))));
        } else {
            ensure(await(broken.pendingDesigns(actor, instanceId, 1, 20)).items().stream()
                .anyMatch(item -> item.cardDesignId().equals(id)), "卡款待补项不可发现");
            var current = await(broken.getDesign(actor, instanceId, id));
            expectStatus(409, () -> await(broken.updateDesign(actor, instanceId, id, edit(current, 30))));
            ensure(inventory(broken, actor, instanceId, id).creatable() == 0, "审计待补库存仍可用于新建");
        }
        // These injected failures occur before calling storage or after its completed commit.
        // A fresh local queue is safe here; actual-process restart is verified with the retained fixture below.
        var resumed = service(client);
        if (updating) {
            if (!mutationSaved) await(resumed.updateDesign(actor, instanceId, id, update));
            await(resumed.retryDesignAudit(actor, instanceId, id));
            await(resumed.retryDesignAudit(actor, instanceId, id));
        } else {
            await(resumed.createDesign(actor, instanceId, command));
            await(resumed.createDesign(actor, instanceId, command));
        }
        var current = await(resumed.retryDesignAudit(actor, instanceId, id));
        var stock = inventory(resumed, actor, instanceId, id);
        long expectedTotal = updating ? 18 : 20;
        ensure(!current.auditPending() && current.totalQuantity() == expectedTotal
            && stock.available() == expectedTotal && stock.occupied() == 0 && stock.reserved() == 0,
            "恢复更改了库存总数或占用");
        ensure(await(resumed.listDesigns(actor, instanceId, 1, 20)).total() == 1, "恢复重复创建卡款");
        Instant eventAt = updating ? current.updatedAt() : current.createdAt();
        var entries = events(id, eventAt).stream().filter(event -> event.action().equals(action)).toList();
        ensure(entries.size() == 1 && entries.getFirst().actor().equals(actor.username()), "审计丢失或重复");
        ensure(pending == null || entries.getFirst().withRecordedAt(null).equals(pending.withRecordedAt(null)), "补记改变了原事件的身份、时间或内容");
        ensure(!updating || current.createdAt().equals(original.createdAt()), "数量修改覆盖了原创建时间");
        return Map.of("callsignId", instanceId, "objectId", id, "mutation", mutation, "phase", phase,
            "afterCommit", afterCommit, "businessSavedBeforeRecovery", mutationSaved,
            "eventCountAfterTwoRetries", entries.size(), "eventId", entries.getFirst().id(), "totalQuantity", expectedTotal);
    }

    private Map<String, Object> listing(Actor actor) {
        String own = instance(actor);
        String other = instance(actor);
        var stock = service(client);
        var first = await(stock.createDesign(actor, own, design("第一页卡款", 20)));
        var second = await(stock.createDesign(actor, own, design("第二页卡款", 0)));
        var foreign = await(stock.createDesign(actor, other, design("其他实例卡款", 40)));
        var firstPage = await(stock.listDesigns(actor, own, 1, 1));
        var secondPage = await(stock.listDesigns(actor, own, 2, 1));
        ensure(firstPage.total() == 2 && secondPage.total() == 2 && firstPage.items().size() == 1
            && secondPage.items().size() == 1
            && !firstPage.items().getFirst().cardDesignId().equals(secondPage.items().getFirst().cardDesignId()),
            "卡款分页总数或边界不正确");
        var selected = await(stock.summaries(actor, own, List.of(first.cardDesignId(), second.cardDesignId())));
        ensure(selected.items().size() == 2 && selected.items().getFirst().totalQuantity() == 20
            && selected.items().getFirst().available() == 20 && selected.items().getLast().totalQuantity() == 0
            && selected.items().getLast().available() == 0, "卡款库存选择或总数不正确");
        ensure(await(stock.summaries(actor, own, List.of(first.cardDesignId()))).items().size() == 1,
            "指定卡款库存混入其他卡款");
        expectStatus(404, () -> await(stock.summaries(actor, own, List.of(foreign.cardDesignId()))));
        expectStatus(404, () -> await(stock.forCardBuild(actor, own, foreign.cardDesignId())));
        ensure(await(stock.pendingDesigns(actor, own, 1, 20)).total() == 0, "已完成事件残留待补索引");
        var outsider = new Actor("m1-stock-unassigned-" + key(), false, false, true);
        expectStatus(403, () -> await(stock.summaries(outsider, own, List.of(first.cardDesignId()))));
        expectStatus(403, () -> await(stock.updateDesign(outsider, own, first.cardDesignId(), edit(first, 30))));
        return Map.of("callsignId", own, "otherCallsignId", other, "designTotal", 2,
            "selectedInventoryTotal", 2, "pageSize", 1, "foreignDesignStatus", 404, "unauthorizedStatus", 403);
    }

    private Map<String, Object> physicalStock(Actor actor) {
        String scope = instance(actor);
        var stock = service(client);
        var design = await(stock.createDesign(actor, scope, design("实卡库存探针", 4)));
        var other = await(stock.createDesign(actor, scope, design("其他卡款实卡探针", 2)));
        var active = physicalCard(actor, scope, design);
        var deleted = physicalCard(actor, scope, design);
        deleted.setSpec(deleted.getSpec().deletedBy(actor.username(), Instant.now()));
        await(client.update(deleted));
        var voided = physicalCard(actor, scope, design);
        Instant madeAt = Instant.now();
        voided.setSpec(voided.getSpec().completedBy(actor.username(), madeAt));
        voided.setProduction(new Card.Production(Card.ProductionMethod.HANDWRITTEN, actor.username(), madeAt));
        voided = await(client.update(voided));
        voided.setVoiding(new Card.Voiding(voided.getMetadata().getVersion(), "库存探针作废样本", actor.username(), Instant.now()));
        await(client.update(voided));
        var released = physicalCard(actor, scope, design);
        released.setSpec(released.getSpec().releasedBy(actor.username(), Instant.now()));
        await(client.update(released));
        physicalCard(actor, scope, other);
        var counted = inventory(stock, actor, scope, design.cardDesignId());
        ensure(counted.occupied() == 3 && counted.qslOccupied() == 3 && counted.available() == 1
            && counted.reserved() == 0, "实卡索引未按未释放状态计量，或混入其他卡款");
        ensure(inventory(stock, actor, scope, other.cardDesignId()).occupied() == 1, "其他卡款实卡占用丢失");
        expectStatus(409, () -> await(stock.updateDesign(actor, scope, design.cardDesignId(), edit(design, 2))));
        var equal = await(stock.updateDesign(actor, scope, design.cardDesignId(), edit(design, 3)));
        ensure(inventory(stock, actor, scope, design.cardDesignId()).available() == 0, "总数等于占用时仍显示可用库存");
        active.setSpec(active.getSpec().releasedBy(actor.username(), Instant.now()));
        await(client.update(active));
        var afterRelease = inventory(stock, actor, scope, design.cardDesignId());
        ensure(afterRelease.occupied() == 2 && afterRelease.available() == 1, "释放未恢复一张可用库存");
        ensure(await(stock.getDesign(actor, scope, design.cardDesignId())).totalQuantity() == equal.totalQuantity(),
            "释放擅自更改了卡款总数");
        return Map.of("callsignId", scope, "cardDesignId", design.cardDesignId(), "totalQuantity", 3,
            "occupiedBeforeRelease", 3, "occupiedAfterRelease", 2, "availableAfterRelease", 1,
            "softDeletedStillOccupied", true, "voidedStillOccupied", true, "belowOccupiedStatus", 409);
    }

    // Persisted index fixtures only: this does not invoke or claim an application-to-card workflow.
    private Map<String, Object> applicationReservations(Actor actor) {
        var convertedCases = new ArrayList<Map<String, Object>>();
        for (String history : List.of("released", "soft-deleted", "voided")) {
            String scope = instance(actor);
            var stock = service(client);
            var design = await(stock.createDesign(actor, scope, design("申请预占索引-" + history, 2)));
            var application = reservationApplication(scope, design);
            var before = inventory(stock, actor, scope, design.cardDesignId());
            ensure(before.reserved() == 2 && before.occupied() == 0 && before.available() == 0,
                "真实申请预占索引未计入两张计划卡");
            expectStatus(409, () -> await(stock.updateDesign(actor, scope, design.cardDesignId(), edit(design, 1))));
            application.decide(new CardApplication.Decision(CardApplication.State.APPROVED,
                actor.username(), Instant.now(), "平台索引样本批准"));
            application = await(client.update(application));
            var card = applicationCard(actor, application, design);
            var converted = inventory(stock, actor, scope, design.cardDesignId());
            ensure(converted.reserved() == 1 && converted.occupied() == 1 && converted.available() == 0,
                "已保存的申请来源未把一张预占转为实卡占量");
            expectStatus(409, () -> await(stock.updateDesign(actor, scope, design.cardDesignId(), edit(design, 1))));
            if (history.equals("released")) {
                card.setSpec(card.getSpec().releasedBy(actor.username(), Instant.now()));
            } else if (history.equals("soft-deleted")) {
                card.setSpec(card.getSpec().deletedBy(actor.username(), Instant.now()));
            } else {
                Instant at = Instant.now();
                card.setSpec(card.getSpec().completedBy(actor.username(), at));
                card.setProduction(new Card.Production(Card.ProductionMethod.HANDWRITTEN, actor.username(), at));
                card = await(client.update(card));
                card.setVoiding(new Card.Voiding(card.getMetadata().getVersion(), "申请来源索引作废样本",
                    actor.username(), Instant.now()));
            }
            card = await(client.update(card));
            var historical = inventory(stock, actor, scope, design.cardDesignId());
            long occupied = history.equals("released") ? 0 : 1;
            ensure(historical.reserved() == 1 && historical.occupied() == occupied
                && historical.available() == 1 - occupied, "历史卡片恢复了已转换预占或错误释放实体占量");
            ensure(await(client.get(CardApplication.class, application.getMetadata().getName()))
                .getAllocations().size() == 2, "统计修改了申请原始计划");
            convertedCases.add(Map.of("history", history, "callsignId", scope,
                "cardDesignId", design.cardDesignId(), "applicationId", application.getMetadata().getName(),
                "cardId", card.getMetadata().getName(), "reservedBefore", 2, "reservedAfter", historical.reserved(),
                "occupiedAfter", historical.occupied(), "availableAfter", historical.available()));
        }

        // Rejection uses a separate unstarted application; created-card applications cannot be rejected.
        String scope = instance(actor);
        var stock = service(client);
        var design = await(stock.createDesign(actor, scope, design("拒绝待审计预占索引", 2)));
        var rejected = reservationApplication(scope, design);
        String id = rejected.getMetadata().getName();
        ensure(inventory(stock, actor, scope, design.cardDesignId()).reserved() == 2, "拒绝前预占缺失");
        Instant at = Instant.now();
        String reason = "平台索引拒绝样本";
        rejected.decide(new CardApplication.Decision(CardApplication.State.REJECTED, actor.username(), at, reason));
        var event = new AuditEvent(id + ":reject", at, actor.username(), scope, "CardApplication", id, "REJECT",
            List.of(new AuditEvent.Change("reason", null, reason)));
        rejected.setPendingAudit(event);
        rejected = await(client.update(rejected));
        ensure(inventory(stock, actor, scope, design.cardDesignId()).reserved() == 2,
            "拒绝待补审计提前释放预占");
        await(new AuditWriter(client,
            new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())).append(event));
        ensure(inventory(stock, actor, scope, design.cardDesignId()).reserved() == 2,
            "审计未确认即释放预占");
        rejected.setPendingAudit(null);
        rejected = await(client.update(rejected));
        var cleared = inventory(stock, actor, scope, design.cardDesignId());
        ensure(cleared.reserved() == 0 && cleared.occupied() == 0 && cleared.available() == 2,
            "拒绝审计清理后未释放剩余预占");
        ensure(rejected.getAllocations().size() == 2 && rejected.getDecisions().size() == 1,
            "释放预占删除了原计划或审核历史");
        return Map.of("fixtureOnly", true, "conversionCases", List.copyOf(convertedCases),
            "rejection", Map.of("callsignId", scope, "cardDesignId", design.cardDesignId(), "applicationId", id,
                "reservedWhileAuditPending", 2, "reservedAfterAuditCleared", 0, "availableAfterAuditCleared", 2));
    }

    private CardApplication reservationApplication(String scope, StockModels.DesignView design) {
        var choices = new ArrayList<CardApplication.Selection>();
        var plan = new ArrayList<ApplicationAllocation>();
        for (int number = 1; number <= 2; number++) {
            String qsoId = "m1-stock-qso-" + key();
            String revision = key();
            var fields = new PublicQsoFields("TEST-M102", "BG1TEST/P", "2026-11-11", "12:00:00",
                "CW", "20m", "14.050", null);
            choices.add(new CardApplication.Selection(qsoId, revision, fields,
                design.cardDesignId(), design.name(), design.designVersion()));
            plan.add(new ApplicationAllocation(number, design.cardDesignId(), List.of(new CardBuildTask.QsoHint(
                qsoId, revision, fields.stationCallsign(), fields.call(), fields.qsoDate(), fields.timeOn(),
                fields.mode(), fields.band(), fields.freq()))));
        }
        var application = new CardApplication();
        application.setMetadata(RequestIdentity.metadata("m1-stock-application-" + key()));
        application.setSpec(new CardApplication.Spec(scope, CardApplication.Kind.QSL, "TEST-M102", "BG1TEST/P",
            Instant.now(), choices, new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("平台探针", null, "隔离测试地址", null, null, null), null, null),
            null, "仅用于真实平台索引核验的持久样本", RequestIdentity.digest(scope, design.cardDesignId(), key())));
        byte[] token = new byte[32];
        new SecureRandom().nextBytes(token);
        application.setProgressToken(Base64.getUrlEncoder().withoutPadding().encodeToString(token));
        application.setAllocations(plan);
        return await(client.create(application));
    }

    private Card applicationCard(Actor actor, CardApplication application, StockModels.DesignView design) {
        var allocation = application.getAllocations().getFirst();
        var qso = allocation.qsos().getFirst();
        var fields = new QsoFields(LocalDate.parse(qso.qsoDate()), qso.timeOn(), qso.stationCallsign(), qso.call(),
            qso.mode(), qso.band(), new BigDecimal(qso.freq()), null, null, null, null, null, null,
            null, null, null, null, null, null, null, null);
        Instant now = Instant.now();
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata("m1-stock-application-card-" + key()));
        card.setSpec(new Card.Spec(application.getSpec().callsignId(), design.cardDesignId(), design.name(),
            List.of(new Card.QsoSnapshot(qso.qsoId(), null, fields, null)), Card.Stage.CREATION,
            false, false, null, null, actor.username(), now, actor.username(), now));
        String applicationId = application.getMetadata().getName();
        card.setApplicationSource(new Card.ApplicationSource(applicationId,
            allocation.commandId(applicationId), allocation.number()));
        return await(client.create(card));
    }

    private Map<String, Object> withoutPending(Actor actor) {
        String instanceId = instance(actor);
        Instant now = Instant.now();
        var design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata("m1-complete-design-" + key()));
        design.setSpec(new CardDesign.Spec(instanceId, "既有无待补卡款", new CardDesign.Usages(true, false, false), null,
            true, false, 1L, 2, actor.username(), now, actor.username(), now));
        design.setBusinessRevision(key());
        design = await(client.create(design));
        var stock = service(client);
        var currentDesign = await(stock.retryDesignAudit(actor, instanceId, design.getMetadata().getName()));
        ensure(currentDesign.version().equals(design.getMetadata().getVersion()), "无待补对象被写入");
        ensure(currentDesign.totalQuantity() == 2 && inventory(stock, actor, instanceId, currentDesign.cardDesignId()).available() == 2,
            "无待补恢复修改了库存");
        ensure(events(currentDesign.cardDesignId(), now).isEmpty(), "为无待补对象虚构了创建历史");
        return Map.of("callsignId", instanceId, "cardDesignId", currentDesign.cardDesignId(),
            "totalQuantity", 2, "fabricatedEvents", 0, "versionsUnchanged", true);
    }

    private Map<String, Object> restartFixture() {
        var owner = new Actor("m701-probe-owner", false, true, true);
        String instanceId = instance(owner);
        var ready = service(client);
        var quantityDesign = await(ready.createDesign(owner, instanceId, design("重启数量更改卡款", 20)));
        var heldCard = physicalCard(owner, instanceId, quantityDesign);
        var design = design("M1 重启待补卡款", 20);
        String designId = RequestIdentity.name("card-design", instanceId + ":" + owner.username(), design.requestId());
        var brokenDesign = service(failing(value -> value instanceof DailyAudit day
            && day.getSpec().entries().stream().anyMatch(event -> event.objectId().equals(designId)), false));
        expectStatus(503, () -> await(brokenDesign.createDesign(owner, instanceId, design)));
        var brokenQuantity = service(failing(value -> value instanceof DailyAudit day
            && day.getSpec().entries().stream().anyMatch(event -> event.objectId().equals(quantityDesign.cardDesignId())
                && event.action().equals("UPDATE")), false));
        expectStatus(503, () -> await(brokenQuantity.updateDesign(owner, instanceId, quantityDesign.cardDesignId(), edit(quantityDesign, 18))));
        var designPending = await(client.get(CardDesign.class, designId)).getPendingAudit();
        var quantityPending = await(client.get(CardDesign.class, quantityDesign.cardDesignId())).getPendingAudit();
        ensure(designPending != null && quantityPending != null, "重启待补样本未保存");
        ensure(await(ready.pendingDesigns(owner, instanceId, 1, 20)).total() == 2, "持久样本无法列出");
        var inventory = inventory(ready, owner, instanceId, quantityDesign.cardDesignId());
        ensure(inventory.totalQuantity() == 18 && inventory.occupied() == 1 && inventory.available() == 17
            && inventory.creatable() == 0, "待补数量修改未保留总数、实卡占用或不可新建状态");
        return Map.of("callsignId", instanceId, "ownerUsername", owner.username(),
            "design", pendingEvidence(designPending), "quantityUpdate", pendingEvidence(quantityPending),
            "quantityDesignId", quantityDesign.cardDesignId(), "cardId", heldCard.getMetadata().getName(),
            "expectedTotalQuantity", 18, "expectedOccupied", 1, "expectedAvailable", 17,
            "pendingLeftForActualRestart", true);
    }

    private static Map<String, Object> pendingEvidence(AuditEvent event) {
        return Map.of("objectId", event.objectId(), "resource", event.resource(), "eventId", event.id(),
            "actor", event.actor(), "occurredAt", event.occurredAt().toString(),
            "eventDate", AuditWriter.dayOf(event.occurredAt()).toString());
    }

    private static StockModels.CreateDesign design(String name, long quantity) {
        return new StockModels.CreateDesign(key(), name, null, new CardDesign.Usages(true, false, false), null, true, 1L, quantity);
    }

    private static StockModels.UpdateDesign edit(StockModels.DesignView design, long quantity) {
        return new StockModels.UpdateDesign(design.version(), design.name(), design.usages(), design.designVersion(),
            design.enabled(), null, design.qsoCapacity(), quantity);
    }

    private static StockModels.DesignInventory inventory(StockService stock, Actor actor, String scope, String designId) {
        return await(stock.summaries(actor, scope, List.of(designId))).items().getFirst();
    }

    // These isolated persisted fixtures exercise Halo's real Card indexes, not a mocked occupancy count.
    private Card physicalCard(Actor actor, String scope, StockModels.DesignView design) {
        Instant now = Instant.now();
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata("m1-stock-card-" + key()));
        card.setSpec(new Card.Spec(scope, design.cardDesignId(), design.name(), List.of(), Card.Stage.CREATION,
            false, false, null, null, actor.username(), now, actor.username(), now));
        return await(client.create(card));
    }

    private String instance(Actor actor) {
        return await(callsigns.create(actor, new ApiModels.CreateInstance(key(), "TEST-M102"))).callsignId();
    }

    private StockService service(ReactiveExtensionClient target) {
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return new StockService(target, callsigns, operations, new AuditWriter(target,
            new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())),
            new CardImageService(target), new ApplicationReservations(target));
    }

    private ReactiveExtensionClient failing(Predicate<Object> match, boolean afterCommit) {
        var fail = new AtomicBoolean(true);
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                try {
                    var result = method.invoke(client, args);
                    if ((method.getName().equals("create") || method.getName().equals("update"))
                        && match.test(args[0]) && fail.getAndSet(false)) {
                        var error = Mono.error(new IllegalStateException("M1 stock injected "
                            + (afterCommit ? "after commit" : "before write")));
                        return afterCommit ? ((Mono<?>) result).then(error) : error;
                    }
                    return result;
                } catch (InvocationTargetException error) {
                    throw error.getCause();
                }
            });
    }

    private List<AuditEvent> events(String objectId, Instant time) {
        return await(AuditProbeSupport.entries(client, AuditWriter.dayOf(time))
            .map(auditEvents -> auditEvents.stream().filter(event -> event.objectId().equals(objectId)).toList()));
    }

    private static void ensure(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static void expectStatus(int expected, Runnable action) {
        try {
            action.run();
        } catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == expected, "预期 HTTP " + expected + "，实际 " + error.getStatusCode());
            return;
        }
        throw new IllegalStateException("预期 HTTP " + expected + " 未发生");
    }

    private static <T> T await(Mono<T> value) {
        return value.block(WAIT);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(value);
    }

    public record Check(String name, boolean passed, Map<String, Object> evidence, String failure) {
    }

    public record Report(Instant startedAt, Instant finishedAt, boolean passed, List<Check> checks) {
    }

    private static final class ProbeFailure extends RuntimeException {
        private final Report report;
        private ProbeFailure(Report report, RuntimeException cause) {
            super(cause);
            this.report = report;
        }
    }
}
