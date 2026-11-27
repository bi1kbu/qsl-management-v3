package com.bi1kbu.qsl.application;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.springframework.data.domain.Sort;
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

/** Real application service/schema/index checks, packaged only in the explicit Halo test JAR. */
@Component
public class Fut08ApplicationProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private static final Duration BUILD_WAIT = Duration.ofSeconds(30);
    private static final String STATION = "TEST-FUT08";
    private static final String CALL = "BG0TEST";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final QsoService qsos;
    private final StockService stock;
    private final ApplicationSettingsService settings;
    private final ApplicationSubmissionService submissions;
    private final ApplicationReviewService reviews;
    private final ApplicationSourceChanges sources;
    private final ApplicationFulfilmentService fulfilment;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public Fut08ApplicationProbeEndpoint(AccessControl access, ReactiveExtensionClient client,
        CallsignService callsigns, QsoService qsos, StockService stock, ApplicationSettingsService settings,
        ApplicationSubmissionService submissions, ApplicationReviewService reviews, ApplicationSourceChanges sources,
        ApplicationFulfilmentService fulfilment) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
        this.qsos = qsos;
        this.stock = stock;
        this.settings = settings;
        this.submissions = submissions;
        this.reviews = reviews;
        this.sources = sources;
        this.fulfilment = fulfilment;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslfut08applicationprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator(request).flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "FUT08 申请探针正在运行"));
                }
                return Mono.fromCallable(() -> verify(actor)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(report.passed() ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR, report));
            }))
            .GET("/result", request -> administrator(request).flatMap(actor -> {
                var report = lastReport;
                return report == null
                    ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无 FUT08 申请探针结果"))
                    : json(report.passed() ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR, report);
            })).build();
    }

    private Mono<Actor> administrator(ServerRequest request) {
        if (request.uri().getPort() != 8096) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "此探针仅在8096测试实例可用"));
        }
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "申请探针仅允许超级管理员执行和查看")));
    }

    private Report verify(Actor actor) {
        String runId = UUID.randomUUID().toString();
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        boolean passed = check(checks, "empty-quota-rejects-submission", evidence -> emptyQuota(actor, evidence))
            && check(checks, "pending-source-change-rejects-and-releases", evidence -> sourceChanged(actor, false, evidence))
            && check(checks, "approved-source-change-rejects-and-preserves-review", evidence -> sourceChanged(actor, true, evidence))
            && check(checks, "eyeball-reservation-becomes-real-card", evidence -> build(actor, CardApplication.Kind.EYEBALL, evidence))
            && check(checks, "qsl-reservation-becomes-real-card", evidence -> build(actor, CardApplication.Kind.QSL, evidence));
        lastReport = new Report(runId, started, Instant.now(), passed, List.copyOf(checks));
        return lastReport;
    }

    private boolean check(List<Check> checks, String name, Consumer<Map<String, Object>> operation) {
        var evidence = new LinkedHashMap<String, Object>();
        try {
            operation.accept(evidence);
            checks.add(new Check(name, true, Map.copyOf(evidence), null));
            return true;
        } catch (RuntimeException failure) {
            // Exception messages can include an Extension payload; never publish its credentials.
            var types = new ArrayList<String>();
            Throwable current = failure;
            while (current != null && types.size() < 8) {
                types.add(current.getClass().getName());
                current = current.getCause();
            }
            String explanation = failure instanceof ProbeMismatch ? failure.getMessage() : null;
            Integer status = failure instanceof ResponseStatusException response ? response.getStatusCode().value() : null;
            checks.add(new Check(name, false, Map.copyOf(evidence), new Failure(status, explanation, List.copyOf(types))));
            return false;
        }
    }

    private void emptyQuota(Actor actor, Map<String, Object> evidence) {
        var fixture = fixture(actor, CardApplication.Kind.EYEBALL, 0, evidence);
        var input = submission(fixture, CardApplication.Kind.EYEBALL);
        String id = applicationId(fixture, input);
        evidence.put("applicationId", id);
        evidence.put("step", "submit-with-zero-quota");
        expectStatus(409, () -> await(submissions.submit(fixture.scope(), input)));
        ensure(await(client.fetch(CardApplication.class, id)) == null, "额度不足的申请仍被保存");
        var inventory = inventory(actor, fixture);
        ensure(inventory.occupied() == 0 && inventory.reserved() == 0 && inventory.available() == 0,
            "拒绝提交改变了零额度库存");
        ensure(applications(fixture.scope()).isEmpty(), "额度不足仍留下申请对象");
        evidence.put("status", 409);
        evidence.put("inventory", inventory);
        evidence.put("step", "verified");
    }

    private void sourceChanged(Actor actor, boolean approved, Map<String, Object> evidence) {
        var fixture = fixture(actor, CardApplication.Kind.QSL, 1, evidence);
        var input = submission(fixture, CardApplication.Kind.QSL);
        var before = submit(fixture, input, evidence);
        String id = before.getMetadata().getName();
        ensure(inventory(actor, fixture).reserved() == 1 && inventory(actor, fixture).available() == 0,
            "已受理申请未形成真实预占");
        ensure(requestOwners(CardApplication.qsoKey(fixture.scope(), fixture.qsoId())).equals(List.of(id)),
            "待审申请未进入当前QSO申请索引");
        if (approved) {
            evidence.put("step", "approve-before-source-change");
            await(reviews.approve(actor, fixture.scope(), id,
                new ApplicationReviewService.Approve(before.getMetadata().getVersion())));
            before = application(id);
            ensure(before.getState() == CardApplication.State.APPROVED && before.getPendingAudit() == null,
                "申请批准未持久完成");
        }
        var history = before.getDecisions();
        var originalQso = await(client.get(Qso.class, fixture.qsoId()));
        evidence.put("step", "edit-qso-through-service");
        await(qsos.edit(actor, fixture.scope(), fixture.qsoId(), edit(originalQso.getMetadata().getVersion())));
        var changedQso = await(client.get(Qso.class, fixture.qsoId()));
        ensure(!originalQso.getBusinessRevision().equals(changedQso.getBusinessRevision()), "QSO编辑没有改变业务修订");
        evidence.put("step", "detect-changed-source");
        await(sources.rejectChanged(id));
        var rejected = application(id);
        ensure(rejected.getState() == CardApplication.State.REJECTED && rejected.getPendingAudit() == null,
            "来源变化未完成拒绝及审计");
        ensure(rejected.currentDecision().actor().equals("system:qsl-applications")
            && rejected.currentDecision().reason().equals(ApplicationSourceChanges.REASON), "自动拒绝身份或原因不正确");
        ensure(rejected.getDecisions().size() == history.size() + 1
            && rejected.getDecisions().subList(0, history.size()).equals(history), "自动拒绝覆盖了原审核历史");
        ensure(requestOwners(CardApplication.qsoKey(fixture.scope(), fixture.qsoId())).isEmpty(),
            "拒绝后当前申请索引未释放");
        var inventory = inventory(actor, fixture);
        ensure(inventory.reserved() == 0 && inventory.occupied() == 0 && inventory.available() == 1,
            "自动拒绝没有归还预占额度");
        ensure(actualCards(fixture.scope(), id).isEmpty(), "自动拒绝意外创建了实体卡");
        var events = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(rejected.currentDecision().at()))).stream()
            .filter(event -> event.objectId().equals(id) && event.action().equals("SOURCE_CHANGED")).toList();
        ensure(events.size() == 1 && events.getFirst().actor().equals("system:qsl-applications"),
            "自动拒绝审计缺失、重复或混用真人身份");
        ensure(await(submissions.submit(fixture.scope(), input)).state() == CardApplication.State.REJECTED,
            "原提交重放重新打开已拒绝申请");
        ensure(inventory(actor, fixture).reserved() == 0, "原提交重放重新建立预占");
        evidence.put("state", rejected.getState().name());
        evidence.put("decisions", rejected.getDecisions().size());
        evidence.put("sourceRejectionEventId", events.getFirst().id());
        evidence.put("inventory", inventory);
        evidence.put("step", "verified");
    }

    private void build(Actor actor, CardApplication.Kind kind, Map<String, Object> evidence) {
        var fixture = fixture(actor, kind, 1, evidence);
        var input = submission(fixture, kind);
        var pending = submit(fixture, input, evidence);
        String id = pending.getMetadata().getName();
        var reserved = inventory(actor, fixture);
        ensure(reserved.reserved() == 1 && reserved.occupied() == 0 && reserved.available() == 0,
            "建卡前的申请预占不正确");
        evidence.put("step", "approve-for-card-creation");
        await(reviews.approve(actor, fixture.scope(), id,
            new ApplicationReviewService.Approve(pending.getMetadata().getVersion())));
        evidence.put("step", "preview-and-confirm-build");
        var preview = await(fulfilment.preview(actor, fixture.scope(), id));
        var versions = preview.designs().stream().collect(Collectors.toMap(StockModels.DesignView::cardDesignId,
            StockModels.DesignView::version));
        await(fulfilment.confirm(actor, fixture.scope(), id,
            new ApplicationFulfilmentService.Confirm(preview.application().version(), versions)));
        evidence.put("step", "await-bounded-background-result");
        var finished = await(Mono.defer(() -> client.get(CardApplication.class, id))
            .repeatWhen(repetitions -> repetitions.delayElements(Duration.ofMillis(100)))
            .filter(value -> value.getState() == CardApplication.State.COMPLETED && value.getPendingAudit() == null
                || value.getFulfilment() != null && value.getFulfilment().state() == ApplicationFulfilment.State.PAUSED)
            .next().timeout(BUILD_WAIT));
        evidence.put("applicationState", finished.getState().name());
        evidence.put("buildState", finished.getFulfilment().state().name());
        ensure(finished.getState() == CardApplication.State.COMPLETED && finished.getPendingAudit() == null,
            "后台建卡未完成；请按申请编号核对持久逐卡结果");
        ensure(finished.getFulfilment().runner().equals(actor.username()) && finished.getItemResults().size() == 1,
            "原执行人或逐卡结果未正确保存");
        var cards = actualCards(fixture.scope(), id);
        ensure(cards.size() == 1, "申请来源索引未返回唯一真实卡片");
        var card = cards.getFirst();
        var allocation = finished.getAllocations().getFirst();
        ensure(card.getApplicationSource().commandId().equals(allocation.commandId(id))
            && card.getApplicationSource().item() == allocation.number(), "真实卡片未保存稳定申请来源");
        ensure(card.getSpec().createdBy().equals(actor.username()) && card.getPendingAudit() == null,
            "真实卡片创建人或审计状态不正确");
        ensure(finished.getItemResults().getFirst().state() == ApplicationFulfilment.ItemState.CREATED
            && finished.getItemResults().getFirst().cardId().equals(card.getMetadata().getName()), "逐卡结果不指向真实卡片");
        if (kind == CardApplication.Kind.EYEBALL) {
            ensure(card.type() == Card.Type.EYEBALL_ONLINE && card.getSpec().qsoSnapshots().isEmpty()
                && card.getEyeball().exchangeId() == null, "眼球申请错误附带QSO或交换登记");
            ensure(card.getEyeball().fields().equals(EyeballFields.fromApplication(pending.getSpec().stationCallsign(),
                pending.getSpec().call(), pending.getSpec().submittedAt(), pending.getSpec().message())),
                "眼球卡未使用原申请时间和申请资料");
        } else {
            ensure(card.type() == Card.Type.QSL && card.currentQsoIds().equals(java.util.Set.of(fixture.qsoId())),
                "QSL卡未保存所选QSO独立快照");
            var owners = await(client.listAll(Card.class, ListOptions.builder()
                .andQuery(equal("spec.callsignId", fixture.scope()))
                .andQuery(equal("spec.currentQsoIds", fixture.qsoId())).build(), Sort.unsorted()).collectList());
            ensure(owners.size() == 1 && owners.getFirst().getMetadata().getName().equals(card.getMetadata().getName()),
                "真实QSO当前有效卡索引不正确");
        }
        var occupied = inventory(actor, fixture);
        ensure(occupied.occupied() == 1 && occupied.reserved() == 0 && occupied.available() == 0,
            "申请预占未恰好转换为一张实体卡占用");
        ensure(await(submissions.submit(fixture.scope(), input)).state() == CardApplication.State.COMPLETED,
            "原提交重放未保留完成状态");
        ensure(actualCards(fixture.scope(), id).size() == 1 && inventory(actor, fixture).occupied() == 1,
            "原提交重放重复创建卡片或占量");
        evidence.put("cardId", card.getMetadata().getName());
        evidence.put("runner", finished.getFulfilment().runner());
        evidence.put("item", allocation.number());
        evidence.put("inventory", occupied);
        evidence.put("step", "verified");
    }

    private Fixture fixture(Actor actor, CardApplication.Kind kind, long quantity, Map<String, Object> evidence) {
        evidence.put("step", "create-synthetic-instance");
        var instance = await(callsigns.create(actor, new ApiModels.CreateInstance(key(), STATION)));
        String scope = instance.callsignId();
        evidence.put("callsignId", scope);
        evidence.put("step", "open-application-settings");
        var current = await(settings.get(actor, scope));
        await(settings.save(actor, scope, new ApplicationSettingsService.Edit(current.version(), true, true, 2L, false)));
        evidence.put("step", "create-design-with-total");
        var design = await(stock.createDesign(actor, scope, new StockModels.CreateDesign(key(), "FUT08 合成卡款",
            null, kind == CardApplication.Kind.QSL ? new CardDesign.Usages(true, false, false) : new CardDesign.Usages(false, true, true),
            "FUT08-probe", true, 1L, quantity)));
        evidence.put("cardDesignId", design.cardDesignId());
        String qsoId = null;
        if (kind == CardApplication.Kind.QSL) {
            evidence.put("step", "create-qso-through-service");
            qsoId = await(qsos.create(actor, scope, qsoInput())).qsoId();
            evidence.put("qsoId", qsoId);
        }
        return new Fixture(scope, design.cardDesignId(), qsoId);
    }

    private CardApplication submit(Fixture fixture, ApplicationSubmission input, Map<String, Object> evidence) {
        String id = applicationId(fixture, input);
        evidence.put("applicationId", id);
        evidence.put("step", "submit-application-through-service");
        var receipt = await(submissions.submit(fixture.scope(), input));
        ensure(receipt.applicationId().equals(id) && receipt.state() == CardApplication.State.PENDING
            && !receipt.auditPending() && !receipt.preparationPending(), "申请受理未完成持久保存和审计");
        var stored = application(id);
        ensure(stored.getAllocations().size() == 1 && "fut08-probe@example.invalid".equals(stored.getSpec().email()),
            "真实申请未保存预占计划或合成通知邮箱");
        ensure(applications(fixture.scope()).stream().anyMatch(value -> value.getMetadata().getName().equals(id)),
            "申请实例索引未返回刚保存的申请");
        return stored;
    }

    private static ApplicationSubmission submission(Fixture fixture, CardApplication.Kind kind) {
        byte[] token = new byte[32];
        RANDOM.nextBytes(token);
        return new ApplicationSubmission(key(), Base64.getUrlEncoder().withoutPadding().encodeToString(token), kind, CALL,
            List.of(new ApplicationSubmission.Selection(fixture.qsoId(), fixture.designId())),
            new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("FUT08 合成收件人", "FUT08 合成测试地址", null, null, null), null, null),
            "fut08-probe@example.invalid", "仅用于8096平台验证");
    }

    private static ApiModels.CreateQso qsoInput() {
        return new ApiModels.CreateQso(key(), "2026-11-11", "01:02", STATION + "/P", CALL, "SSB", "20m", "14.25",
            "北京", null, null, "FUT08 合成测试地址", null, null, null, null, null, null, null, null, null, null, null);
    }

    private static ApiModels.EditQso edit(Long version) {
        var input = qsoInput();
        return new ApiModels.EditQso(version, input.qsoDate(), input.timeOn(), input.stationCallsign(), input.call(),
            "CW", input.band(), input.freq(), input.myCity(), input.myGridsquare(), input.qth(), input.address(),
            input.gridsquare(), input.callSubject(), input.myRig(), input.myAntenna(), input.myFeedline(), input.txPwr(),
            input.rig(), input.antenna(), input.feedline(), input.rxPwr());
    }

    private CardApplication application(String id) { return await(client.get(CardApplication.class, id)); }

    private List<CardApplication> applications(String scope) {
        return await(client.listAll(CardApplication.class, ListOptions.builder()
            .andQuery(equal("spec.callsignId", scope)).build(), Sort.unsorted()).collectList());
    }

    private List<String> requestOwners(String key) {
        return await(client.listAll(CardApplication.class, ListOptions.builder()
                .andQuery(equal("currentRequestKeys", key)).build(), Sort.unsorted())
            .map(value -> value.getMetadata().getName()).collectList());
    }

    private List<Card> actualCards(String scope, String id) {
        return await(client.listAll(Card.class, ListOptions.builder().andQuery(equal("spec.callsignId", scope))
            .andQuery(equal("applicationId", id)).build(), Sort.unsorted()).collectList());
    }

    private StockModels.DesignInventory inventory(Actor actor, Fixture fixture) {
        return await(stock.summaries(actor, fixture.scope(), List.of(fixture.designId()))).items().getFirst();
    }

    private static String applicationId(Fixture fixture, ApplicationSubmission input) {
        return RequestIdentity.name("application", fixture.scope(), input.requestId());
    }

    private static String key() { return UUID.randomUUID().toString(); }
    private static <T> T await(Mono<T> value) { return value.block(WAIT); }

    private static void ensure(boolean condition, String explanation) {
        if (!condition) { throw new ProbeMismatch(explanation); }
    }

    private static void expectStatus(int expected, Runnable action) {
        try { action.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == expected, "业务操作返回了非预期状态");
            return;
        }
        throw new ProbeMismatch("应被拒绝的业务操作意外成功");
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }

    private record Fixture(String scope, String designId, String qsoId) { }
    public record Failure(Integer status, String explanation, List<String> types) { }
    public record Check(String name, boolean passed, Map<String, Object> evidence, Failure failure) { }
    public record Report(String runId, Instant startedAt, Instant finishedAt, boolean passed, List<Check> checks) { }

    private static final class ProbeMismatch extends RuntimeException {
        private ProbeMismatch(String message) { super(message); }
    }
}
