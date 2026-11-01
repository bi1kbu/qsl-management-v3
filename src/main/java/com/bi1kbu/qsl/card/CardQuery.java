package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import run.halo.app.extension.ListOptions;

/** Exact card filters applied by Halo before pagination. */
public record CardQuery(String cardDesignId, String batchId, Card.Stage stage,
                        Boolean released, Delivery delivery, int page, int size,
                        Card.Type type, String exchangeId) {
    public enum Delivery { UNPACKED, AWAITING_DISPATCH, DISPATCHED, RECEIVED, OPERATION_PENDING, WAITING_RESEND, VOIDED,
        OFFLINE_PENDING, OFFLINE_UNKNOWN, HANDED_OVER }

    public CardQuery {
        if (page < 1 || size < 1 || size > 100) {
            throw InputText.invalid("页码须大于 0，每页条数须为 1–100");
        }
        exchangeId = InputText.optional(exchangeId, "交换登记编号", 128);
        cardDesignId = InputText.optional(cardDesignId, "卡款编号", 128);
        batchId = InputText.optional(batchId, "批次编号", 128);
    }

    public static CardQuery of(String cardDesignId, String batchId, String stage,
                               String released, int page, int size) {
        return of(cardDesignId, batchId, stage, released, null, page, size);
    }

    public static CardQuery of(String cardDesignId, String batchId, String stage,
                               String released, String delivery, int page, int size) {
        return new CardQuery(cardDesignId, batchId, stage(stage), released(released),
            delivery(delivery), page, size, null, null);
    }

    public static CardQuery page(int page, int size) {
        return new CardQuery(null, null, null, null, null, page, size, null, null);
    }

    public static CardQuery of(String cardDesignId, String batchId, String stage,
                               String released, String delivery, int page, int size,
                               String type, String exchangeId) {
        return new CardQuery(cardDesignId, batchId, stage(stage), released(released),
            delivery(delivery), page, size, type(type), exchangeId);
    }

    public static Card.Type type(String value) {
        if (value == null) { return null; }
        try { return Card.Type.valueOf(value); }
        catch (IllegalArgumentException error) {
            throw InputText.invalid("卡片类型须为 QSL、EYEBALL_ONLINE 或 EYEBALL_OFFLINE");
        }
    }

    ListOptions options(String callsignId, Boolean deleted, boolean pendingOnly) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId));
        if (type != null) { options.andQuery(equal("type", type.name())); }
        if (exchangeId != null) { options.andQuery(equal("exchangeId", exchangeId)); }
        if (deleted != null) { options.andQuery(equal("spec.deleted", deleted.toString())); }
        if (pendingOnly) { options.andQuery(equal("auditPending", "true")); }
        if (cardDesignId != null) { options.andQuery(equal("spec.cardDesignId", cardDesignId)); }
        if (batchId != null) { options.andQuery(equal("spec.batchId", batchId)); }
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
