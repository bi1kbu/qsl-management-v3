package com.bi1kbu.qsl.qso;

import static com.bi1kbu.qsl.callsign.CallsignGrant.Level.MANAGE;
import static com.bi1kbu.qsl.callsign.CallsignGrant.Level.OPERATE;
import static com.bi1kbu.qsl.callsign.CallsignGrant.Level.READ;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.ActivityModels;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.GrantModels;
import com.bi1kbu.qsl.callsign.GrantService;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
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
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

/** Only the explicit halo-test artifact contains this administrator-only, real-service probe. */
@Component
public class M3QsoProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private static final long JVM_START = ManagementFactory.getRuntimeMXBean().getStartTime();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final GrantService grants;
    private final ActivityService activities;
    private final QsoService qsos;
    private final StockService stock;
    private final CardService cards;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M3QsoProbeEndpoint(AccessControl access, ReactiveExtensionClient client,
                              CallsignService callsigns, GrantService grants,
                              ActivityService activities, QsoService qsos,
                              StockService stock, CardService cards) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
        this.grants = grants;
        this.activities = activities;
        this.qsos = qsos;
        this.stock = stock;
        this.cards = cards;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslm3qsoprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(administrator -> Mono.defer(() -> {
                String owner = parameter(request, "owner");
                String operator = parameter(request, "operator");
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "M3 QSO探针正在运行"));
                }
                return Mono.fromCallable(() -> verify(owner, operator)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class, error -> json(HttpStatus.INTERNAL_SERVER_ERROR, error.report));
            })))
            .GET("/result", request -> administrator().flatMap(administrator -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无M3 QSO探针结果"))
                : json(HttpStatus.OK, lastReport)))
            .build();
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "M3 QSO探针仅允许超管执行和查看")));
    }

    private Report verify(String ownerName, String operatorName) {
        String runId = key();
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        // Identity is controlled inside the test, while current roles/users are resolved by production Halo services.
        Actor owner = nativeActor(ownerName);
        Actor operator = nativeActor(operatorName);
        ensure(owner.callsignAdmin() && !owner.superuser(), "owner须为真实非超管呼号管理员");
        ensure(operator.operator() && !operator.callsignAdmin(), "operator须为真实纯操作员");
        check(checks, runId, started, "utc-inclusive-unlimited-combined-filters-total-stable-pagination",
            () -> queries(owner, runId));
        check(checks, runId, started, "complete-details-independent-card-activity-and-delete",
            () -> snapshots(owner, runId));
        check(checks, runId, started, "native-p02-read-operate-manage-and-current-grant-downgrade",
            () -> permissions(owner, operator, runId));
        check(checks, runId, started, "frequency-conflict-confirmation-create-edit-and-exact-decimals",
            () -> frequencies(owner, runId));
        lastReport = new Report(runId, started, Instant.now(), JVM_START, true, List.copyOf(checks));
        return lastReport;
    }

    private Map<String, Object> queries(Actor owner, String runId) {
        String instance = instance(owner, runId);
        String otherInstance = instance(owner, runId);
        var activity = activity(owner, instance, runId, "筛选活动");
        var otherActivity = activity(owner, instance, runId, "其他活动");
        String call = "BG3" + runId.substring(0, 8).toUpperCase();
        var expected = new ArrayList<ApiModels.QsoView>();
        expected.add(create(owner, instance, payload(activity.id(), call, "1930-01-01", "00:00")));
        expected.add(create(owner, instance, payload(activity.id(), call, "2026-10-22", "12:00:00")));
        expected.add(create(owner, instance, payload(activity.id(), call, "2026-10-22", "12:00")));
        expected.add(create(owner, instance, payload(activity.id(), call, "2099-12-31", "23:59:59")));
        create(owner, instance, payload(otherActivity.id(), call, "2026-10-22", "13:00"));
        var wrongBand = payload(activity.id(), call, "2026-10-22", "13:00");
        wrongBand.put("band", "40m");
        wrongBand.put("freq", "7.1");
        create(owner, instance, wrongBand);
        var wrongMode = payload(activity.id(), call, "2026-10-22", "13:00");
        wrongMode.put("mode", "CW");
        create(owner, instance, wrongMode);
        create(owner, instance, payload(activity.id(), call + "/P", "2026-10-22", "13:00"));
        create(owner, otherInstance, payload(null, call, "2026-10-22", "13:00"));
        var query = QsoQuery.of("1930-01-01", "2099-12-31", activity.id(), "20M", "ssb", " " + call.toLowerCase() + " ", 1, 2);
        var first = await(qsos.list(owner, instance, query));
        var second = await(qsos.list(owner, instance, QsoQuery.of("1930-01-01", "2099-12-31",
            activity.id(), "20m", "SSB", call, 2, 2)));
        expected.sort(Comparator.comparing((ApiModels.QsoView qso) -> qso.qsoDate() + "T"
            + (qso.timeOn().length() == 5 ? qso.timeOn() + ":00" : qso.timeOn())).reversed()
            .thenComparing(ApiModels.QsoView::qsoId));
        var actual = new ArrayList<>(first.items());
        actual.addAll(second.items());
        ensure(first.total() == 4 && second.total() == 4 && actual.equals(expected), "筛选/总数/UTC排序/同刻稳定分页错误");
        ensure(await(qsos.list(owner, instance, QsoQuery.of("1930-01-01", "2099-12-31",
            activity.id(), "20m", "SSB", call, 3, 2))).items().isEmpty(), "越界页应为空");
        ensure(await(qsos.list(owner, instance, QsoQuery.of("2026-10-22", "2026-10-22",
            activity.id(), "20m", "SSB", call, 1, 100))).total() == 2, "UTC首尾日包含规则错误");
        ensure(await(qsos.list(owner, instance, QsoQuery.of("2099-12-31", null,
            activity.id(), null, null, call, 1, 100))).total() == 1, "仅起始日查询失败");
        ensure(await(qsos.list(owner, instance, QsoQuery.of(null, "1930-01-01",
            activity.id(), null, null, call, 1, 100))).total() == 1, "仅结束日查询失败");
        var modeKeyword = QsoQuery.of(null, null, activity.id(), "20m", null, call, " w ", 1, 1);
        ensure(await(qsos.list(owner, instance, modeKeyword)).total() == 1,
            "关键词命中模式时仍应满足活动、准确呼号和波段筛选");
        var bandKeyword = QsoQuery.of(null, null, activity.id(), "40m", "SSB", null, "0m", 1, 1);
        ensure(await(qsos.list(owner, instance, bandKeyword)).total() == 1, "关键词未命中部分波段");
        var callKeyword = QsoQuery.of(null, null, null, null, null, null, "/p", 1, 1);
        ensure(await(qsos.list(owner, instance, callKeyword)).total() == 1, "关键词未命中对方呼号");
        ensure(await(qsos.deleted(owner, instance, callKeyword)).total() == 0, "已删搜索混入正常通联");
        var keywordSecond = await(qsos.list(owner, instance,
            QsoQuery.of(null, null, activity.id(), "20m", null, call, "sB", 2, 2)));
        ensure(keywordSecond.total() == 4 && keywordSecond.items().equals(second.items()),
            "关键词查询应先筛选再计算总数和第二页");
        var conflicting = QsoQuery.of(null, null, null, "20m", null, null, "40m", 1, 20);
        ensure(await(qsos.list(owner, instance, conflicting)).total() == 0, "关键词绕开了准确筛选");
        ensure(await(qsos.list(owner, instance, QsoQuery.page(1, 100))).total() == 8, "实例索引串入其他实例");
        return Map.of("callsignId", instance, "otherCallsignId", otherInstance, "activityId", activity.id(),
            "utcFrom", "1930-01-01", "utcTo", "2099-12-31", "matchedTotal", 4,
            "orderedQsoIds", expected.stream().map(ApiModels.QsoView::qsoId).toList(), "instanceTotal", 8);
    }

    private Map<String, Object> snapshots(Actor owner, String runId) {
        String instance = instance(owner, runId);
        String otherInstance = instance(owner, runId);
        var source = activity(owner, instance, runId, "原活动");
        var target = activity(owner, instance, runId, "目标活动");
        var foreign = activity(owner, otherInstance, runId, "跨实例活动");
        var data = payload(source.id(), "BG4" + runId.substring(0, 8).toUpperCase(), "2026-10-22", "12:34:56");
        data.put("details", details());
        data.put("myRig", "我方设备");
        data.put("rig", "对方设备");
        data.put("txPwr", "25.123456789");
        var original = create(owner, instance, data);
        var stored = await(client.get(Qso.class, original.qsoId()));
        ensure(original.equals(await(qsos.get(owner, instance, original.qsoId()))), "完整字段读取发生变化");
        ensure(original.details().equals(JSON.readValue(JSON.writeValueAsString(details()), QsoDetails.Input.class)), "完整details未准确回读");
        ensure("我方设备".equals(original.myRig()) && "对方设备".equals(original.rig())
            && "25.123456789".equals(original.txPwr()), "单值设备及功率未准确回读");
        var design = await(stock.createDesign(owner, instance, new StockModels.CreateDesign(key(), "M301 " + runId, null, new com.bi1kbu.qsl.card.CardDesign.Usages(true, false, false), null, true, 1L, 2L)));

        var cardCommand = new CardModels.CreateCard(key(), design.cardDesignId(), List.of(original.qsoId()));
        var card = await(cards.create(owner, instance, cardCommand));
        var cardStored = await(client.get(Card.class, card.cardId()));
        ensure(cardStored.getSpec().qsoSnapshots().getFirst().fields().equals(stored.getSpec().fields()), "新卡没有完整复制QSO字段");
        String cardBefore = JSON.writeValueAsString(cardStored);
        var edit = edit(data, original.version());
        edit.put("qth", "更正后的中文地点");
        var changedDetails = details();
        changedDetails.put("notes", "更正后的笔记");
        edit.put("details", changedDetails);
        edit.put("myRig", "更正我方设备");
        var changed = await(qsos.edit(owner, instance, original.qsoId(), read(edit, ApiModels.EditQso.class)));
        expectStatus(409, () -> await(qsos.edit(owner, instance, original.qsoId(), read(edit, ApiModels.EditQso.class))));
        expectOptimisticLock(() -> await(client.update(stored)));
        expectStatus(404, () -> await(qsos.changeActivity(owner, instance, original.qsoId(),
            new QsoCommands.ChangeActivity(changed.version(), foreign.id()))));
        expectStatus(404, () -> await(qsos.get(owner, otherInstance, original.qsoId())));
        var fieldsBeforeMove = await(client.get(Qso.class, original.qsoId())).getSpec().fields();
        var moved = await(qsos.changeActivity(owner, instance, original.qsoId(), new QsoCommands.ChangeActivity(changed.version(), target.id())));
        ensure(moved.activityId().equals(target.id()) && moved.activityName().equals(target.name()), "活动关联或当时名称错误");
        ensure(await(client.get(Qso.class, original.qsoId())).getSpec().fields().equals(fieldsBeforeMove), "活动调整套用模板或改写QSO字段");
        expectStatus(409, () -> await(qsos.changeActivity(owner, instance, original.qsoId(), new QsoCommands.ChangeActivity(changed.version(), source.id()))));
        ensure(await(qsos.list(owner, instance, QsoQuery.of(null, null, target.id(), null, null, null, 1, 100))).total() == 1
            && await(qsos.list(owner, instance, QsoQuery.of(null, null, source.id(), null, null, null, 1, 100))).total() == 0,
            "活动调整后索引没有更新");
        var deleted = await(qsos.softDelete(owner, instance, original.qsoId(), new QsoCommands.Delete(moved.version())));
        ensure(deleted.deleted() && await(qsos.list(owner, instance, QsoQuery.page(1, 100))).total() == 0
            && await(qsos.deleted(owner, instance, QsoQuery.page(1, 100))).total() == 1, "软删索引未准确切换");
        var hiddenQuery = QsoQuery.of(null, null, target.id(), null, null, null, original.call(), 1, 20);
        ensure(await(qsos.list(owner, instance, hiddenQuery)).total() == 0
            && await(qsos.deleted(owner, instance, hiddenQuery)).total() == 1, "软删后关键词应仅命中已删列表");
        ensure(await(client.get(Qso.class, original.qsoId())).getSpec().fields().equals(fieldsBeforeMove), "软删更改QSO字段");
        ensure(JSON.writeValueAsString(await(client.get(Card.class, card.cardId()))).equals(cardBefore), "QSO更正/活动调整/软删改变已有卡片");
        ensure(await(cards.create(owner, instance, cardCommand)).cardId().equals(card.cardId()), "QSO软删后原建卡请求重试失败");
        expectStatus(409, () -> await(cards.create(owner, instance, new CardModels.CreateCard(key(), design.cardDesignId(), List.of(original.qsoId())))));
        expectStatus(409, () -> await(qsos.edit(owner, instance, original.qsoId(), read(edit(data, deleted.version()), ApiModels.EditQso.class))));
        expectStatus(409, () -> await(qsos.changeActivity(owner, instance, original.qsoId(), new QsoCommands.ChangeActivity(deleted.version(), source.id()))));
        ensure(await(qsos.create(owner, instance, read(data, ApiModels.CreateQso.class))).equals(deleted), "原创建重放没有返回当前软删QSO");
        return Map.of("callsignId", instance, "qsoId", original.qsoId(), "cardId", card.cardId(),
            "originalActivityId", source.id(), "targetActivityId", target.id(), "detailsFieldCount", details().size(),
            "cardUnchanged", true, "staleServiceAndExtensionVersionsRejected", true,
            "deletedQsoKeepsCardAndCreateReplay", true);
    }

    private Map<String, Object> permissions(Actor owner, Actor operator, String runId) {
        String instance = instance(owner, runId);
        String otherInstance = instance(owner, runId);
        var qso = create(owner, instance, payload(null, "BG5" + runId.substring(0, 8).toUpperCase(), "2026-10-22", "12:00"));
        var target = activity(owner, instance, runId, "授权活动");
        var data = payload(null, "BG6" + runId.substring(0, 8).toUpperCase(), "2026-10-22", "12:01");
        expectStatus(403, () -> await(qsos.get(operator, instance, qso.qsoId())));
        var grant = await(grants.create(owner, instance, new GrantModels.Create(key(), operator.username(), READ, READ, READ)));
        await(qsos.get(operator, instance, qso.qsoId()));
        expectStatus(403, () -> await(qsos.create(operator, instance, read(data, ApiModels.CreateQso.class))));
        expectStatus(403, () -> await(qsos.deleted(operator, instance, QsoQuery.page(1, 100))));
        grant = await(grants.edit(owner, instance, grant.grantId(), new GrantModels.Edit(grant.version(), true, READ, OPERATE, READ)));
        var created = create(operator, instance, data);
        var moved = await(qsos.changeActivity(operator, instance, qso.qsoId(), new QsoCommands.ChangeActivity(qso.version(), target.id())));
        expectStatus(403, () -> await(qsos.softDelete(operator, instance, qso.qsoId(), new QsoCommands.Delete(moved.version()))));
        expectStatus(403, () -> await(qsos.deleted(operator, instance, QsoQuery.page(1, 100))));
        expectStatus(403, () -> await(qsos.list(operator, otherInstance, QsoQuery.page(1, 100))));
        grant = await(grants.edit(owner, instance, grant.grantId(), new GrantModels.Edit(grant.version(), true, READ, MANAGE, READ)));
        var deleted = await(qsos.softDelete(operator, instance, qso.qsoId(), new QsoCommands.Delete(moved.version())));
        ensure(await(qsos.get(operator, instance, qso.qsoId())).deleted(), "管理授权不能读软删详情");
        ensure(await(qsos.deleted(operator, instance, QsoQuery.page(1, 100))).total() == 1, "管理授权不能查已软删列表");
        grant = await(grants.edit(owner, instance, grant.grantId(), new GrantModels.Edit(grant.version(), true, READ, OPERATE, READ)));
        expectStatus(403, () -> await(qsos.get(operator, instance, deleted.qsoId())));
        expectStatus(403, () -> await(qsos.deleted(operator, instance, QsoQuery.page(1, 100))));
        expectStatus(403, () -> await(qsos.softDelete(operator, instance, created.qsoId(), new QsoCommands.Delete(created.version()))));
        return Map.of("callsignId", instance, "nativeGrantId", grant.grantId(), "operatorCreatedQsoId", created.qsoId(),
            "deletedQsoId", deleted.qsoId(), "currentRolesResolvedFromHalo", true, "grantDowngradeImmediatelyEnforced", true);
    }

    private Map<String, Object> frequencies(Actor owner, String runId) {
        String instance = instance(owner, runId);
        var data = payload(null, "BG7" + runId.substring(0, 8).toUpperCase(), "2026-10-22", "12:00");
        data.put("band", "40m");
        data.put("freq", "14.1234567890123456789");
        expectStatus(400, () -> create(owner, instance, data));
        ensure(await(qsos.list(owner, instance, QsoQuery.page(1, 100))).total() == 0, "冲突未确认仍保存数据");
        data.put("confirmFrequencyConflict", true);
        var qso = create(owner, instance, data);
        ensure(qso.band().equals("40m") && qso.freq().equals("14.1234567890123456789"), "人工确认未保留频率和波段原值/精度");
        var edit = edit(data, qso.version());
        edit.put("freq", "14.234567890123456789");
        edit.put("confirmFrequencyConflict", false);
        expectStatus(400, () -> await(qsos.edit(owner, instance, qso.qsoId(), read(edit, ApiModels.EditQso.class))));
        ensure(await(qsos.get(owner, instance, qso.qsoId())).equals(qso), "未确认的更正改变了持久数据");
        edit.put("confirmFrequencyConflict", true);
        var changed = await(qsos.edit(owner, instance, qso.qsoId(), read(edit, ApiModels.EditQso.class)));
        ensure(changed.freq().equals("14.234567890123456789") && changed.band().equals("40m"), "确认更正丢失原值");
        var receive = payload(null, "BG8" + runId.substring(0, 8).toUpperCase(), "2026-10-22", "12:01");
        receive.put("details", Map.of("freqRx", "435.123456789", "bandRx", "2m"));
        expectStatus(400, () -> create(owner, instance, receive));
        receive.put("confirmFrequencyConflict", true);
        var rx = create(owner, instance, receive);
        ensure(rx.details().freqRx().equals("435.123456789") && rx.details().bandRx().equals("2m"), "分频确认未保留独立接收值");
        return Map.of("callsignId", instance, "transmitQsoId", qso.qsoId(), "receiveQsoId", rx.qsoId(),
            "unconfirmedCreateAndEditRejected", true, "exactTransmitFrequency", changed.freq(), "independentReceiveFrequency", rx.details().freqRx());
    }

    private Actor nativeActor(String username) {
        var authentication = UsernamePasswordAuthenticationToken.authenticated(username, null, List.of());
        return await(access.currentActor().contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication)));
    }

    private String instance(Actor owner, String runId) {
        return await(callsigns.create(owner, new ApiModels.CreateInstance(key(), "M301" + runId.substring(0, 8).toUpperCase()))).callsignId();
    }

    private ActivityModels.View activity(Actor owner, String instance, String runId, String name) {
        return await(activities.create(owner, instance, new ActivityModels.Input(key(), null, name + " " + runId,
            "M3-01真实Halo探针", null, null, "/P", new Activity.Template("目标模板设备", null, null, "100", "模板地点", "OM89"))));
    }

    private ApiModels.QsoView create(Actor actor, String instance, Map<String, Object> data) {
        return await(qsos.create(actor, instance, read(data, ApiModels.CreateQso.class)));
    }

    private static LinkedHashMap<String, Object> payload(String activity, String call, String date, String time) {
        var values = new LinkedHashMap<String, Object>();
        values.put("requestId", key());
        values.put("activityId", activity);
        values.put("qsoDate", date);
        values.put("timeOn", time);
        values.put("stationCallsign", "M301/P");
        values.put("call", call);
        values.put("mode", "SSB");
        values.put("band", "20m");
        values.put("freq", "14.074");
        values.put("myCity", "北京");
        values.put("myGridsquare", "OM89");
        values.put("qth", "上海");
        values.put("address", "原始中文邮寄地址");
        values.put("gridsquare", "PM01");
        return values;
    }

    private static LinkedHashMap<String, Object> edit(Map<String, Object> original, long version) {
        var values = new LinkedHashMap<>(original);
        values.remove("requestId");
        values.remove("activityId");
        values.put("version", version);
        return values;
    }

    private static LinkedHashMap<String, Object> details() {
        var values = new LinkedHashMap<String, Object>();
        String[][] entries = {
            {"operator", "BG1OP"}, {"ownerCallsign", "BG1OWNER"}, {"qsoDateOff", "2026-10-23"},
            {"timeOff", "00:01"}, {"submode", "USB"}, {"freqRx", "14.123456789123456789"}, {"bandRx", "20m"},
            {"rstSent", "59"}, {"rstRcvd", "57"}, {"name", "原始中文姓名"}, {"age", "30.5"},
            {"comment", "中文通联说明"}, {"notes", "独立我方笔记"}, {"qslmsg", "中文制卡附言"}, {"qslVia", "BG1VIA"},
            {"propMode", "SAT"}, {"satMode", "U/V"}, {"satName", "SO-50"}, {"contestId", "TEST-M301"},
            {"srx", "0"}, {"stx", "123456789012345678901234567890"}, {"arrlSect", "EMA"},
            {"cnty", "MA,Middlesex"}, {"cont", "AS"}, {"cqz", "24"}, {"dxcc", "318"}, {"iota", "AS-123"},
            {"ituz", "44"}, {"pfx", "BG"}, {"state", "BJ"}, {"tenTen", "12345"},
            {"qthIntl", "地点国际原文"}, {"addressIntl", "地址国际原文"}, {"myCityIntl", "我方地点国际原文"},
            {"myRigIntl", "我方设备国际原文"}, {"myAntennaIntl", "我方天线国际原文"}, {"rigIntl", "对方设备国际原文"},
            {"nameIntl", "姓名国际原文"}, {"commentIntl", "说明国际原文"}, {"notesIntl", "笔记国际原文"}, {"qslmsgIntl", "附言国际原文"},
            {"myAntennaLength", "10.000000000000001"}, {"myFeedlineLength", "20"},
            {"antennaLength", "2.5"}, {"feedlineLength", "15.25"}
        };
        for (var entry : entries) { values.put(entry[0], entry[1]); }
        return values;
    }

    private void check(List<Check> checks, String runId, Instant started, String label, Supplier<Map<String, Object>> action) {
        try { checks.add(new Check(label, true, action.get(), null)); }
        catch (RuntimeException error) {
            String failure = error instanceof AssertionFailure ? error.getMessage()
                : error instanceof ResponseStatusException status ? "HTTP_" + status.getStatusCode().value() + ": " + status.getReason()
                : error.getClass().getSimpleName();
            checks.add(new Check(label, false, Map.of(), failure));
            lastReport = new Report(runId, started, Instant.now(), JVM_START, false, List.copyOf(checks));
            throw new ProbeFailure(lastReport);
        }
    }

    private static void expectStatus(int status, Runnable action) {
        try { action.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == status, "应返回HTTP " + status + "，实际为" + error.getStatusCode().value());
            return;
        }
        throw new AssertionFailure("应拒绝并返回HTTP " + status);
    }

    private static void expectOptimisticLock(Runnable action) {
        try { action.run(); }
        catch (OptimisticLockingFailureException expected) { return; }
        throw new AssertionFailure("真实Halo Extension更新没有拒绝过期版本");
    }

    private static String parameter(ServerRequest request, String name) {
        return InputText.required(request.queryParam(name).orElse(null), name, 253);
    }

    private static <T> T read(Map<String, Object> value, Class<T> type) {
        return JSON.readValue(JSON.writeValueAsString(value), type);
    }

    private static String key() { return UUID.randomUUID().toString(); }
    private static <T> T await(Mono<T> value) { return value.block(WAIT); }
    private static void ensure(boolean value, String reason) { if (!value) { throw new AssertionFailure(reason); } }
    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }

    public record Check(String label, boolean passed, Map<String, Object> evidence, String failure) { }
    public record Report(String runId, Instant startedAt, Instant finishedAt, long jvmStart, boolean passed, List<Check> checks) { }
    private static final class AssertionFailure extends RuntimeException {
        private AssertionFailure(String reason) { super(reason); }
    }
    private static final class ProbeFailure extends RuntimeException {
        private final Report report;
        private ProbeFailure(Report value) { super("M3 QSO platform probe failed"); report = value; }
    }
}
