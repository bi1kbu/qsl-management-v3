package com.bi1kbu.qsl.card;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Combines independent shipment facts without treating a missing parcel as physical custody. */
public final class CardDelivery {
    private CardDelivery() { }

    public static CardQuery.Delivery current(Card card, CardQuery.Delivery parcelDelivery) {
        if (card.voided()) { return CardQuery.Delivery.VOIDED; }
        if (parcelDelivery != null && parcelDelivery != CardQuery.Delivery.WAITING_RESEND) { return parcelDelivery; }
        var delivery = card.getPostalDelivery();
        if (delivery != null && card.getPendingAudit() != null && switch (card.getPendingAudit().action()) {
            case "CONFIRM_POSTAL_RECEIPT", "RECALL_POSTAL_DELIVERY", "CANCEL_POSTAL_RECALL" -> true;
            default -> false;
        }) { return CardQuery.Delivery.OPERATION_PENDING; }
        if (!postalInHand(card)) {
            return delivery.receipt() == null ? CardQuery.Delivery.DISPATCHED : CardQuery.Delivery.RECEIVED;
        }
        if (card.handoverLocksContent()) {
            return handedOver(card) ? CardQuery.Delivery.HANDED_OVER : CardQuery.Delivery.OFFLINE_UNKNOWN;
        }
        if (parcelDelivery != null || delivery != null) { return CardQuery.Delivery.WAITING_RESEND; }
        return CardQuery.Delivery.UNPACKED;
    }

    public static boolean canPack(Card card) {
        var spec = card.getSpec();
        return spec.stage() == Card.Stage.MADE && card.getProduction() != null && !card.voided()
            && !spec.released() && !spec.deleted() && card.getPendingAudit() == null
            && !card.isPreissuedBlank() && !card.handoverLocksContent() && postalInHand(card);
    }

    public static boolean handedOver(Card card) {
        return card.getHandover() != null && card.getHandover().status() == Card.HandoverStatus.HANDED_OVER;
    }

    public static boolean postalInHand(Card card) {
        var delivery = card.getPostalDelivery();
        return delivery == null || delivery.activeRecall() != null;
    }

    public static void requireInHand(Card card) {
        if (card.handoverLocksContent()) {
            throw conflict("已面交或面交情况未知的卡片不能入包或释放");
        }
        requirePostalInHand(card);
    }

    public static void requirePostalInHand(Card card) {
        if (!postalInHand(card)) {
            throw conflict("此卡已有寄出事实；后续交付或释放前须登记实际取回");
        }
    }

    public static void requireVoidable(Card card) {
        var delivery = card.getPostalDelivery();
        if (delivery != null && delivery.activeRecall() == null && delivery.receipt() == null) {
            throw conflict("原次寄送尚未确认收到；须先登记实际取回后再作废");
        }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
