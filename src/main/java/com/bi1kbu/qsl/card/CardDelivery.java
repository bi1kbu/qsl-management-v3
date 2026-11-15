package com.bi1kbu.qsl.card;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Combines independent shipment facts without treating a missing parcel as physical custody. */
public final class CardDelivery {
    private CardDelivery() { }

    public static CardQuery.Delivery current(Card card, CardQuery.Delivery parcelDelivery) {
        if (card.voided()) { return CardQuery.Delivery.VOIDED; }
        if (card.type() == Card.Type.EYEBALL_OFFLINE) {
            return switch (card.getHandover().status()) {
                case NOT_HANDED_OVER -> CardQuery.Delivery.OFFLINE_PENDING;
                case HANDED_OVER -> CardQuery.Delivery.HANDED_OVER;
                case UNKNOWN -> CardQuery.Delivery.OFFLINE_UNKNOWN;
            };
        }
        if (parcelDelivery != null) { return parcelDelivery; }
        var delivery = card.getPostalDelivery();
        if (delivery == null) { return CardQuery.Delivery.UNPACKED; }
        if (card.getPendingAudit() != null && switch (card.getPendingAudit().action()) {
            case "CONFIRM_POSTAL_RECEIPT", "RECALL_POSTAL_DELIVERY", "CANCEL_POSTAL_RECALL" -> true;
            default -> false;
        }) { return CardQuery.Delivery.OPERATION_PENDING; }
        if (delivery.activeRecall() != null) { return CardQuery.Delivery.WAITING_RESEND; }
        return delivery.receipt() == null ? CardQuery.Delivery.DISPATCHED : CardQuery.Delivery.RECEIVED;
    }

    public static void requireInHand(Card card) {
        var delivery = card.getPostalDelivery();
        if (delivery != null && delivery.activeRecall() == null) {
            throw conflict("此卡已有寄出事实；须先登记实际取回，才能再次入包或释放");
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
