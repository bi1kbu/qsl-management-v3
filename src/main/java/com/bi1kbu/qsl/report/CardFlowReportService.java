package com.bi1kbu.qsl.report;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.parcel.ParcelCardRelations;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Monthly physical delivery counts, derived from retained business facts rather than current card status. */
@Component
public class CardFlowReportService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardOperations cards;
    private final ReceivedOperations received;
    private final ParcelCardRelations parcels;

    public CardFlowReportService(ReactiveExtensionClient client, CallsignService callsigns,
                                 CardOperations cards, ReceivedOperations received) {
        this.client = client;
        this.callsigns = callsigns;
        this.cards = cards;
        this.received = received;
        this.parcels = new ParcelCardRelations(client);
    }

    public record Month(String month, long sent, long received) { }
    public record Report(String from, String to, List<Month> months,
                         long unknownSentDate, long unknownReceivedDate) { }

    public Mono<Report> get(Actor actor, String callsignId, String from, String to) {
        return Mono.defer(() -> {
            String scope = InputText.required(callsignId, "呼号实例编号", 128);
            var period = Period.parse(from, to, YearMonth.now(ZoneOffset.UTC));
            return cards.run(() -> received.run(() -> callsigns.requireCardManagement(actor, scope)
                .then(Mono.defer(() -> {
                    var options = ListOptions.builder().andQuery(equal("spec.callsignId", scope)).build();
                    return Mono.zip(client.listAll(Card.class, options, Sort.unsorted()).collectList(),
                        client.listAll(ReceivedItem.class, options, Sort.unsorted()).collectList(),
                        parcels.dispatches(scope))
                        .map(values -> calculate(scope, period, values.getT1(), values.getT2(), values.getT3()));
                }))));
        }).onErrorMap(error -> error instanceof ResponseStatusException ? error
            : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "收发趋势暂不可用，请稍后重试", error));
    }

    static Report calculate(String scope, Period period, List<Card> cards, List<ReceivedItem> received,
                            List<ParcelCardRelations.DispatchFact> dispatches) {
        var counts = new Counts(period);
        var byId = new HashMap<String, Card>();
        for (var card : cards) {
            String id = card.getMetadata().getName();
            if (!scope.equals(card.getSpec().callsignId()) || byId.putIfAbsent(id, card) != null
                || card.getMetadata().getDeletionTimestamp() != null) {
                throw unavailable("卡片统计归属或记录异常，请人工核对");
            }
            var postal = card.getPostalDelivery();
            var handover = card.getHandover();
            boolean handedOver = handover != null && handover.status() == Card.HandoverStatus.HANDED_OVER;
            if ((postal != null || handedOver) && card.getPendingAudit() != null) {
                throw unavailable("卡片尚有审计待完成，补记后再读取收发趋势");
            }
            // A migrated shipment without a Parcel is one retained delivery, even after recall and resend.
            if (postal != null) { counts.sent(month(postal.dispatchedAt())); }
            if (handedOver) { counts.sent(month(handover.date())); }
        }
        var dispatchKeys = new HashSet<String>();
        for (var dispatch : dispatches) {
            var card = byId.get(dispatch.cardId());
            if (card == null || !dispatchKeys.add(dispatch.parcelId() + "\0" + dispatch.cardId())) {
                throw unavailable("包裹投递与卡片记录不一致，请人工核对");
            }
            if (card.getPendingAudit() != null) {
                throw unavailable("卡片尚有审计待完成，补记后再读取收发趋势");
            }
            counts.sent(month(dispatch.at()));
        }
        var receivedIds = new HashSet<String>();
        for (var item : received) {
            if (!scope.equals(item.getSpec().callsignId()) || !receivedIds.add(item.getMetadata().getName())
                || item.getMetadata().getDeletionTimestamp() != null) {
                throw unavailable("收卡统计归属或记录异常，请人工核对");
            }
            var fields = item.getSpec().fields();
            if (fields.kind() == ReceivedItem.Kind.OTHER) { continue; }
            if (fields.kind() == null) { throw unavailable("收到实物类型缺失，请人工核对"); }
            if (item.getPendingAudit() != null) {
                throw unavailable("收卡记录尚有审计待完成，补记后再读取收发趋势");
            }
            counts.received(month(fields.receivedDate()));
        }
        return counts.report();
    }

    private static YearMonth month(Instant value) {
        return value == null ? null : YearMonth.from(value.atOffset(ZoneOffset.UTC));
    }

    private static YearMonth month(String value) {
        if (value == null) { return null; }
        try {
            var date = LocalDate.parse(value);
            if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || date.getYear() < 1) {
                throw unavailable("收发记录日期无效，请人工核对");
            }
            return YearMonth.from(date);
        } catch (DateTimeParseException error) {
            throw unavailable("收发记录日期无效，请人工核对");
        }
    }

    record Period(YearMonth from, YearMonth to) {
        static Period parse(String from, String to, YearMonth now) {
            var end = to == null ? now : parseMonth(to);
            var start = from == null ? end.minusMonths(11) : parseMonth(from);
            long months = ChronoUnit.MONTHS.between(start, end) + 1;
            if (start.getYear() < 1 || months < 1 || months > 120) {
                throw InputText.invalid("起止月份须按先后顺序选择，且最多包含 120 个月");
            }
            return new Period(start, end);
        }

        private static YearMonth parseMonth(String value) {
            try {
                var month = YearMonth.parse(value);
                if (!value.matches("[0-9]{4}-[0-9]{2}") || month.getYear() < 1) {
                    throw InputText.invalid("月份须为 YYYY-MM，例如 2026-12");
                }
                return month;
            } catch (DateTimeParseException error) {
                throw InputText.invalid("月份须为 YYYY-MM，例如 2026-12");
            }
        }
    }

    private static final class Counts {
        private final Period period;
        private final Map<YearMonth, long[]> months = new LinkedHashMap<>();
        private long unknownSent;
        private long unknownReceived;

        private Counts(Period period) {
            this.period = period;
            for (var cursor = period.from(); !cursor.isAfter(period.to()); cursor = cursor.plusMonths(1)) {
                months.put(cursor, new long[2]);
            }
        }

        private void sent(YearMonth month) {
            if (month == null) { unknownSent++; }
            else if (months.containsKey(month)) { months.get(month)[0]++; }
        }

        private void received(YearMonth month) {
            if (month == null) { unknownReceived++; }
            else if (months.containsKey(month)) { months.get(month)[1]++; }
        }

        private Report report() {
            return new Report(period.from().toString(), period.to().toString(), months.entrySet().stream()
                .map(entry -> new Month(entry.getKey().toString(), entry.getValue()[0], entry.getValue()[1])).toList(),
                unknownSent, unknownReceived);
        }
    }

    private static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }
}
