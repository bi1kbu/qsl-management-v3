package com.bi1kbu.qsl.papermail;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.received.ReceivedFields;
import com.bi1kbu.qsl.received.ReceivedItem;
import java.util.List;

/** Projects notification facts without modifying another module's business records. */
public final class PaperMailSourceEvents {
    private PaperMailSourceEvents() { }

    public static String productionEmail(Card card, String input) {
        String email = PaperMailEvent.normalizeEmail(input);
        if (email != null && card.type() == Card.Type.EYEBALL_OFFLINE) {
            throw InputText.invalid("线下眼球卡不提供制卡邮件通知");
        }
        return email;
    }

    public static String receivedEmail(ReceivedFields fields, String input) {
        String email = PaperMailEvent.normalizeEmail(input);
        boolean included = fields.kind() == ReceivedItem.Kind.QSL && !"OFFLINE_EYEBALL".equals(fields.source())
            || fields.kind() == ReceivedItem.Kind.EYEBALL && "ONLINE_EYEBALL".equals(fields.source());
        if (email != null && !included) {
            throw InputText.invalid("收卡邮件仅用于 QSL 和明确来源为线上眼球的卡片");
        }
        return email;
    }

    public static PaperMailEvent produced(Card card, String sender, String email) {
        if (email == null) { return null; }
        String recipient = card.getEyeball() != null ? card.getEyeball().fields().counterpartSubject()
            : CallsignSubject.recorded(card.getSpec().qsoSnapshots().getFirst().fields());
        // The stored counterpart is the factual fallback for historical snapshots lacking a subject.
        if (recipient == null) { recipient = card.getEyeball() != null ? card.getEyeball().fields().call()
            : card.getSpec().qsoSnapshots().getFirst().fields().call(); }
        String id = card.getMetadata().getName();
        return new PaperMailEvent("produced:" + id + ":" + card.getProduction().at(),
            card.getSpec().callsignId(), PaperMailEvent.Scene.PRODUCED, id, sender, recipient,
            List.of(id), email, card.getProduction().at(), null, null, null, PaperMailEvent.currentSession());
    }

    public static PaperMailEvent received(ReceivedItem item, String sender, String email) {
        if (email == null) { return null; }
        var spec = item.getSpec();
        String recipient = item.callSubject() == null ? spec.fields().call() : item.callSubject();
        String id = item.getMetadata().getName();
        return new PaperMailEvent("received:" + id, spec.callsignId(), PaperMailEvent.Scene.RECEIVED,
            id, sender, recipient, List.of(), email,
            spec.createdAt(), spec.fields().receivedDate(), ReceivedItem.number(spec.sequence()), null, PaperMailEvent.currentSession());
    }

    public static List<PaperMailEvent> dispatched(Parcel parcel) {
        String id = parcel.getMetadata().getName();
        return parcel.getSpec().groups().stream().filter(group -> !group.cardIds().isEmpty())
            .filter(group -> parcel.groupEmail(group.groupId()) != null)
            .map(group -> new PaperMailEvent("dispatched:" + id + ":" + group.groupId(), group.callsignId(),
                PaperMailEvent.Scene.DISPATCHED, id, group.senderCallsign(), group.recipientCallsign(),
                group.cardIds(), parcel.groupEmail(group.groupId()), parcel.getSpec().dispatch().at(), null, null,
                "/receipt#" + id + "/" + group.groupId() + "/" + group.token(), PaperMailEvent.currentSession()))
            .toList();
    }
}
