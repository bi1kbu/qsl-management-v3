package com.bi1kbu.qsl.received;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import tools.jackson.databind.annotation.JsonDeserialize;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "ReceivedItem",
    plural = "receiveditems", singular = "receiveditem")
public class ReceivedItem extends AbstractExtension {
    private Spec spec;
    private com.bi1kbu.qsl.papermail.PaperMailEvent paperMailEvent;
    public com.bi1kbu.qsl.papermail.PaperMailEvent getPaperMailEvent() { return paperMailEvent; }
    public void setPaperMailEvent(com.bi1kbu.qsl.papermail.PaperMailEvent value) { paperMailEvent = value; }
    private boolean softDeleted;
    private String creationDigest;
    private AuditEvent pendingAudit;
    private List<ReceivedImage> images = List.of();
    private List<ReceivedImage> imageHistory = List.of();
    private boolean matchPending;
    private List<ReceivedCardMove> cardMoves = List.of();

    @JsonDeserialize(using = ReceivedKindInput.class)
    public enum Kind { QSL, EYEBALL, OTHER }

    public Spec getSpec() { return spec; }
    public void setSpec(Spec spec) { this.spec = spec; }
    public boolean isSoftDeleted() { return softDeleted; }
    public void setSoftDeleted(boolean softDeleted) { this.softDeleted = softDeleted; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String creationDigest) { this.creationDigest = creationDigest; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent pendingAudit) { this.pendingAudit = pendingAudit; }
    public List<ReceivedImage> getImages() { return images; }
    public void setImages(List<ReceivedImage> images) { this.images = images; }
    public List<ReceivedImage> getImageHistory() { return imageHistory; }
    public void setImageHistory(List<ReceivedImage> imageHistory) { this.imageHistory = imageHistory; }
    public boolean isMatchPending() { return matchPending; }
    public void setMatchPending(boolean matchPending) { this.matchPending = matchPending; }
    public List<ReceivedCardMove> getCardMoves() { return cardMoves; }
    public void setCardMoves(List<ReceivedCardMove> cardMoves) { this.cardMoves = List.copyOf(cardMoves); }

    public String callSubject() { return spec.fields().callSubject(); }

    public ReceivedCardMove pendingMove() {
        return cardMoves.stream().filter(ReceivedCardMove::pending).findFirst().orElse(null);
    }

    public Set<String> pendingMoveCards() {
        var move = pendingMove();
        return move == null ? Set.of() : Set.of(move.sourceCardId(), move.targetCardId());
    }

    public static String number(long sequence) {
        if (sequence < 1) { throw new IllegalArgumentException("Received sequence must be positive"); }
        return String.format(Locale.ROOT, "R-%06d", sequence);
    }

    public record Spec(String callsignId, Long sequence, ReceivedFields fields,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) { }
}
