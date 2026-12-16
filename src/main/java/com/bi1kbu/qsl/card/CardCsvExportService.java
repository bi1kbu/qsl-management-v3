package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.exportcsv.CsvExports;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** One row per card, using saved face identity and the existing delivery projection. */
@Component
public class CardCsvExportService {
    private static final List<String> HEADERS = List.of("卡号", "实例编号", "卡片形式", "卡片类型", "我方卡面呼号", "对方卡面呼号",
        "卡面日期起（UTC）", "卡面日期止（UTC）", "卡面时间（UTC）", "未记录日期的通联数", "卡款编号", "卡款或模板名称",
        "制卡阶段", "纸卡交付状态", "已释放", "已删除", "已作废", "审计待补记", "电子已发出", "电子最近发送结果",
        "电子接受时间（UTC）", "卡面快照通联编号", "当前关联通联编号", "卡面快照交换登记编号", "当前关联交换登记编号",
        "卡面活动编号", "卡面活动名称", "交换场合", "创建人", "创建时间（UTC）", "修改人", "修改时间（UTC）",
        "电子卡图片地址", "图片不可用原因");
    private final CardRecordsQuery records;
    private final PreissuedCardService preissued;
    private final CardImageService images;
    private final CallsignService callsigns;
    private final CsvExports exports;

    public CardCsvExportService(CardRecordsQuery records, PreissuedCardService preissued, CardImageService images,
                                CallsignService callsigns, CsvExports exports) {
        this.records = records; this.preissued = preissued; this.images = images;
        this.callsigns = callsigns; this.exports = exports;
    }

    public Mono<CsvExports.File> cards(Actor actor, String scope, CardQuery query, CardRecordsQuery.Form form,
                                       boolean deleted, boolean pending, boolean unsentOnly) {
        return records.exportRecords(actor, scope, query, form, deleted, pending, unsentOnly).flatMap(selected ->
            Flux.fromIterable(selected).concatMap(this::row).collectList().flatMap(rows ->
                records.requireExportRead(actor, scope, deleted, selected).then(Mono.defer(() ->
                    exports.create(actor, scope, "cards", query + "; form=" + form + "; deleted=" + deleted
                        + "; pending=" + pending + "; unsentOnly=" + unsentOnly,
                        selected.stream().map(CardCsvExportService::id).toList(), HEADERS, rows)))));
    }

    public Mono<CsvExports.File> preissued(Actor actor, String scope) {
        return preissued.exportPending(actor, scope).flatMap(selected -> {
            var headers = List.of("卡号", "实例编号", "卡片类型", "卡款编号", "卡款名称", "制卡阶段", "发放状态", "审计待补记",
                "创建人", "创建时间（UTC）", "修改人", "修改时间（UTC）");
            var rows = selected.stream().map(card -> (List<?>) Arrays.asList(card.cardId(), card.callsignId(), card.type(),
                card.cardDesignId(), card.designName(), card.stage(), "待发放", card.auditPending(), card.createdBy(), card.createdAt(),
                card.updatedBy(), card.updatedAt())).toList();
            return callsigns.requireCardContinuation(actor, scope).then(Mono.defer(() -> exports.create(actor, scope,
                "preissued-cards", "pending issuance", selected.stream().map(CardModels.CardView::cardId).toList(), headers, rows)));
        });
    }

    private Mono<List<?>> row(CardExportRecord record) {
        if (record instanceof CardExportRecord.Paper paper) { return Mono.just(paperRow(paper)); }
        var electronic = (CardExportRecord.Electronic) record;
        return images.view(electronic.image().image()).map(image -> electronicRow(electronic, image));
    }

    private static List<?> paperRow(CardExportRecord.Paper record) {
        var card = record.summary();
        var row = identity(card.cardId(), card.callsignId(), "PAPER", card.type().name(), card.identity(), card.qsoCount());
        row.addAll(Arrays.asList(card.cardDesignId(), card.designName(), card.stage(), card.delivery(), card.released(),
            card.deleted(), card.voiding() != null, card.auditPending(), null, null, null,
            join(record.snapshotQsoIds()), join(record.currentQsoIds()), record.snapshotExchangeId(), record.currentExchangeId(),
            activityIds(record.activities()), activityNames(record.activities()), card.identity().occasion(), card.createdBy(), card.createdAt(),
            card.updatedBy(), card.updatedAt(), null, null));
        return row;
    }

    private static List<?> electronicRow(CardExportRecord.Electronic record, CardImageService.ImageView image) {
        var card = record.summary();
        var state = card.electronic();
        var row = identity(card.cardId(), card.callsignId(), "ELECTRONIC", Card.Type.QSL.name(), card.identity(), 1);
        row.addAll(Arrays.asList(null, state.templateName(), Card.Stage.MADE, null, null, null, state.voided(), card.auditPending(),
            state.sent(), state.lastAttempt(), state.acceptedAt(), record.snapshotQsoId(), record.currentQsoId(), null, null,
            activityIds(card.identity().activities()), activityNames(card.identity().activities()), card.identity().occasion(), card.createdBy(), card.createdAt(),
            null, null, image.url(), image.unavailableReason()));
        return row;
    }

    private static ArrayList<Object> identity(String id, String scope, String form, String type, CardModels.CardIdentity identity, int count) {
        String start = null, end = null, time = null;
        Integer missing = null;
        if (identity.qso() != null) {
            start = identity.qso().qsoDate(); end = start; time = identity.qso().timeOn();
            missing = start == null ? 1 : 0;
        } else if (identity.qsoDateRange() != null) {
            start = identity.qsoDateRange().firstDate(); end = identity.qsoDateRange().lastDate();
            missing = count - identity.qsoDateRange().datedCount();
        } else if (identity.exchange() != null) {
            start = identity.exchange().exchangeDate(); end = start; time = identity.exchange().exchangeTime();
        }
        return new ArrayList<>(Arrays.asList(id, scope, form, type, join(identity.stationCallsigns()), join(identity.calls()),
            start, end, time, missing));
    }

    private static String activityIds(List<CardModels.CardActivity> activities) {
        return join(activities.stream().map(CardModels.CardActivity::activityId).toList());
    }

    private static String activityNames(List<CardModels.CardActivity> activities) {
        return activities.stream().map(CardModels.CardActivity::activityName)
            .map(value -> value == null ? "" : value).collect(java.util.stream.Collectors.joining("; "));
    }

    private static String join(List<String> values) { return String.join("; ", values); }

    private static String id(CardExportRecord record) {
        return record instanceof CardExportRecord.Paper paper ? paper.summary().cardId()
            : ((CardExportRecord.Electronic) record).summary().cardId();
    }
}
