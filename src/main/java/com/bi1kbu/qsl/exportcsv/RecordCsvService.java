package com.bi1kbu.qsl.exportcsv;

import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballModels;
import com.bi1kbu.qsl.eyeball.EyeballService;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.qso.QsoSelection;
import com.bi1kbu.qsl.received.ReceivedModels;
import com.bi1kbu.qsl.received.ReceivedQuery;
import com.bi1kbu.qsl.received.ReceivedService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.Arrays;
import java.util.List;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
public class RecordCsvService {
    private static final List<String> RECEIVED_HEADERS = List.of("记录编号", "呼号实例编号", "实物编号", "实物类型",
        "对方完整呼号", "收到日期（UTC）", "纪念物名称", "来源", "图片数量", "已删除", "审计待完成", "自动匹配待完成",
        "创建人", "创建时间（UTC）", "修改人", "修改时间（UTC）");
    private static final List<String> EYEBALL_HEADERS = List.of("登记编号", "呼号实例编号", "登记类型", "来源",
        "活动编号", "活动名称", "我方完整呼号", "对方完整呼号", "对方呼号主体", "交换日期（UTC）", "交换时间（UTC）",
        "交换地点", "留言", "我方QTH", "我方QTH国际文本", "场合", "我方给卡状态", "对方给卡状态", "登记备注",
        "审计待完成", "创建人", "创建时间（UTC）", "修改人", "修改时间（UTC）");
    private final QsoSelection qsos;
    private final ReceivedService received;
    private final EyeballService eyeballs;
    private final CsvExports exports;

    public RecordCsvService(QsoSelection qsos, ReceivedService received, EyeballService eyeballs, CsvExports exports) {
        this.qsos = qsos;
        this.received = received;
        this.eyeballs = eyeballs;
        this.exports = exports;
    }

    public Mono<CsvExports.File> qsos(Actor actor, String scope, QsoQuery query, boolean deleted) {
        return qsos.select(actor, scope, null, query, deleted).flatMap(records -> {
            var rows = records.stream().map(QsoCsvRows::row).toList();
            var ids = records.stream().map(value -> value.getMetadata().getName()).toList();
            return qsos.requireExportRead(actor, scope, deleted).then(Mono.defer(() -> exports.create(actor, scope,
                "qsos", query + ", deleted=" + deleted, ids, QsoCsvRows.HEADERS, rows)));
        });
    }

    public Mono<CsvExports.File> receivedItems(Actor actor, String scope, ReceivedQuery query,
                                               boolean deleted, String sortBy, String direction) {
        return received.selectForExport(actor, scope, query, deleted, sortBy, direction).flatMap(records -> {
            var rows = records.stream().map(RecordCsvService::receivedRow).toList();
            var ids = records.stream().map(ReceivedModels.Summary::id).toList();
            return received.requireExportRead(actor, scope, deleted).then(Mono.defer(() -> exports.create(actor, scope,
                "received-items", query + ", deleted=" + deleted + ", sortBy=" + sortBy + ", order=" + direction,
                ids, RECEIVED_HEADERS, rows)));
        });
    }

    public Mono<CsvExports.File> eyeballExchanges(Actor actor, String scope, EyeballExchange.Kind kind, String idOrder) {
        return eyeballs.selectForExport(actor, scope, kind, idOrder).flatMap(records -> {
            var rows = records.stream().map(RecordCsvService::eyeballRow).toList();
            var ids = records.stream().map(EyeballModels.View::id).toList();
            return eyeballs.requireExportRead(actor, scope).then(Mono.defer(() -> exports.create(actor, scope,
                "eyeball-exchanges", "kind=" + kind + ", idOrder=" + idOrder, ids, EYEBALL_HEADERS, rows)));
        });
    }

    private static List<?> receivedRow(ReceivedModels.Summary value) {
        return Arrays.asList(value.id(), value.callsignId(), value.number(), value.kind(), value.call(),
            value.receivedDate(), value.name(), value.source(), value.imageCount(), value.softDeleted(), value.auditPending(),
            value.matchPending(), value.createdBy(), value.createdAt(), value.updatedBy(), value.updatedAt());
    }

    private static List<?> eyeballRow(EyeballModels.View value) {
        var f = value.fields();
        var offline = value.offline();
        var activity = value.activity();
        return Arrays.asList(value.id(), value.callsignId(), value.kind(), value.source(),
            activity == null ? null : activity.id(), activity == null ? null : activity.name(), f.stationCallsign(), f.call(),
            f.counterpartSubject(), f.exchangeDate(), f.exchangeTime(), f.location(), f.message(), f.myCity(), f.myCityIntl(),
            offline == null ? null : offline.occasion(), offline == null ? null : offline.ownGiving(),
            offline == null ? null : offline.partnerGiving(), offline == null ? null : offline.note(), value.auditPending(),
            value.createdBy(), value.createdAt(), value.updatedBy(), value.updatedAt());
    }
}
