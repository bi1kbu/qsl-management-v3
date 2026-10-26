package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import run.halo.app.extension.ListOptions;

/** Exact card filters applied by Halo before pagination. */
public record CardQuery(String cardDesignId, String batchId, Card.Stage stage,
                        Boolean released, Delivery delivery, int page, int size) {
    public enum Delivery { UNPACKED, AWAITING_DISPATCH, DISPATCHED, RECEIVED, RETURN_PENDING }

    public CardQuery {
        if (page < 1 || size < 1 || size > 100) {
            throw InputText.invalid("页码须大于 0，每页条数须为 1–100");
        }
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
            delivery(delivery), page, size);
    }

    public static CardQuery page(int page, int size) {
        return new CardQuery(null, null, null, null, null, page, size);
    }

    ListOptions options(String callsignId, Boolean deleted, boolean pendingOnly) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId));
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
            throw InputText.invalid("stage 须为 CREATION、REWORK 或 MADE");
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
            throw InputText.invalid("delivery 须为 UNPACKED、AWAITING_DISPATCH、DISPATCHED、RECEIVED 或 RETURN_PENDING");
        }
    }
}
