package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.papermail.PaperMailEvent;
import com.bi1kbu.qsl.papermail.PaperMailNotice;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.received.ReceivedItem;
import run.halo.app.extension.Extension;

/** Restored event snapshots must never be mistaken for new events in this JVM. */
final class PaperMailRestore {
    private PaperMailRestore() { }

    static void normalize(Extension value, BackupJob job) {
        String session = "restored:" + job.getMetadata().getName();
        if (value instanceof Card card && card.getPaperMailEvent() != null) {
            card.setPaperMailEvent(restored(card.getPaperMailEvent(), session));
        }
        if (value instanceof ReceivedItem item && item.getPaperMailEvent() != null) {
            item.setPaperMailEvent(restored(item.getPaperMailEvent(), session));
        }
        if (value instanceof Parcel parcel) {
            parcel.setPaperMailEvents(parcel.getPaperMailEvents().stream().map(event -> restored(event, session)).toList());
        }
        if (value instanceof PaperMailNotice notice) {
            var spec = notice.getSpec();
            notice.setSpec(new PaperMailNotice.Spec(restored(spec.event(), session), spec.policy(), spec.subject(),
                spec.body(), spec.receiptUrl(), spec.createdBy(), spec.createdAt(), spec.test()));
            // The previous SMTP acceptance cannot be inferred or safely repeated after restore.
            if (notice.getState() == PaperMailNotice.State.STARTED) { notice.setState(PaperMailNotice.State.UNKNOWN); }
        }
    }

    private static PaperMailEvent restored(PaperMailEvent event, String session) {
        return new PaperMailEvent(event.eventId(), event.callsignId(), event.scene(), event.sourceId(),
            event.senderCallsign(), event.recipientCallsign(), event.cardIds(), event.email(), event.occurredAt(),
            event.receivedDate(), event.receivedNumber(), event.receiptPath(), session);
    }
}
