package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.or;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.TableOrder;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.data.domain.Sort;
import run.halo.app.extension.ListOptions;

/** Card keyword and exact filters applied by Halo before pagination. */
public record CardQuery(String cardDesignId, Card.Stage stage,
                        Boolean released, Delivery delivery, int page, int size,
                        Card.Type type, String exchangeId, String keyword, Sort.Direction idOrder) {
    public enum Delivery { UNPACKED, AWAITING_DISPATCH, DISPATCHED, RECEIVED, OPERATION_PENDING, WAITING_RESEND, VOIDED,
        OFFLINE_PENDING, OFFLINE_UNKNOWN, HANDED_OVER }

    public CardQuery {
        if (page < 1 || size < 1 || size > 100) {
            throw InputText.invalid("页码须大于 0，每页条数须为 1–100");
        }
        keyword = searchKeyword(keyword);
        exchangeId = InputText.optional(exchangeId, "交换登记编号", 128);
        cardDesignId = InputText.optional(cardDesignId, "卡款编号", 128);
    }

    public static CardQuery of(String cardDesignId, String stage,
                               String released, int page, int size) {
        return of(cardDesignId, stage, released, null, page, size);
    }

    public static CardQuery of(String cardDesignId, String stage,
                               String released, String delivery, int page, int size) {
        return new CardQuery(cardDesignId, stage(stage), released(released),
            delivery(delivery), page, size, null, null, null, null);
    }

    public static CardQuery page(int page, int size) {
        return new CardQuery(null, null, null, null, page, size, null, null, null, null);
    }

    public static CardQuery of(String cardDesignId, String stage,
                               String released, String delivery, int page, int size,
                               String type, String exchangeId) {
        return of(cardDesignId, stage, released, delivery, page, size, type, exchangeId, null);
    }

    public static CardQuery of(String cardDesignId, String stage,
                               String released, String delivery, int page, int size,
                               String type, String exchangeId, String keyword) {
        return new CardQuery(cardDesignId, stage(stage), released(released),
            delivery(delivery), page, size, type(type), exchangeId, keyword, null);
    }

    public CardQuery orderedById(String direction) {
        if (direction == null) { return this; }
        return new CardQuery(cardDesignId, stage, released, delivery, page, size, type, exchangeId, keyword,
            TableOrder.direction(direction));
    }

    Sort sort(Sort fallback) {
        return idOrder == null ? fallback : TableOrder.by("metadata.name", idOrder);
    }

    public static Card.Type type(String value) {
        if (value == null) { return null; }
        try { return Card.Type.valueOf(value); }
        catch (IllegalArgumentException error) {
            throw InputText.invalid("卡片类型须为 QSL、EYEBALL_ONLINE 或 EYEBALL_OFFLINE");
        }
    }

    public static String snapshotCallsigns(Card card) {
        // Halo supports contains on single-value indexes. NUL separates individual calls and is rejected in keywords.
        var eye = card.getEyeball();
        var calls = eye == null ? card.getSpec().qsoSnapshots().stream()
            .flatMap(snapshot -> Stream.of(snapshot.fields().stationCallsign(), snapshot.fields().call()))
            : Stream.of(eye.fields().stationCallsign(), eye.fields().call());
        return calls.filter(Objects::nonNull).distinct().collect(Collectors.joining("\0"));
    }

    static String searchKeyword(String raw) {
        String keyword = InputText.optional(raw, "搜索关键词", 253);
        if (keyword != null && keyword.indexOf('\0') >= 0) {
            throw InputText.invalid("搜索关键词不能包含空字符");
        }
        return keyword;
    }

    ListOptions options(String callsignId, Boolean deleted, boolean pendingOnly) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId));
        if (keyword != null) {
            options.andQuery(or(contains("metadata.name", keyword), contains("spec.cardDesignId", keyword),
                contains("exchangeId", keyword),
                contains("snapshotCallsigns", keyword)));
        }
        if (type != null) { options.andQuery(equal("type", type.name())); }
        if (exchangeId != null) { options.andQuery(equal("exchangeId", exchangeId)); }
        if (deleted != null) { options.andQuery(equal("spec.deleted", deleted.toString())); }
        if (pendingOnly) { options.andQuery(equal("auditPending", "true")); }
        if (cardDesignId != null) { options.andQuery(equal("spec.cardDesignId", cardDesignId)); }
        if (stage != null) { options.andQuery(equal("spec.stage", stage.name())); }
        if (released != null) { options.andQuery(equal("spec.released", released.toString())); }
        return options.build();
    }

    private static Card.Stage stage(String value) {
        if (value == null) { return null; }
        try {
            return Card.Stage.valueOf(value);
        } catch (IllegalArgumentException error) {
            throw InputText.invalid("stage 须为 CREATION 或 MADE");
        }
    }

    private static Boolean released(String value) {
        if (value == null) { return null; }
        if (value.equals("true")) { return true; }
        if (value.equals("false")) { return false; }
        throw InputText.invalid("released 必须是 true 或 false");
    }

    private static Delivery delivery(String value) {
        if (value == null) { return null; }
        try {
            return Delivery.valueOf(value);
        } catch (IllegalArgumentException error) {
            throw InputText.invalid("寄送/面交筛选值无效");
        }
    }
}
