package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.eyeball.EyeballActivity;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import com.bi1kbu.qsl.qso.QsoFields;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "Card",
    plural = "cards", singular = "card")
public class Card extends AbstractExtension {
    private Spec spec;
    private com.bi1kbu.qsl.papermail.PaperMailEvent paperMailEvent;
    public com.bi1kbu.qsl.papermail.PaperMailEvent getPaperMailEvent() { return paperMailEvent; }
    public void setPaperMailEvent(com.bi1kbu.qsl.papermail.PaperMailEvent value) { paperMailEvent = value; }
    private EyeballSnapshot eyeball;
    private ApplicationSource applicationSource;
    private Preissue preissue;

    /** Only this explicit provenance permits first recipient binding; migrated missing facts do not. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Preissue(String requestId, String digest, int quantity, int index,
                            @Schema(nullable = true) PreissueIssuance issue) { }
    public record PreissueIssuance(String requestId, String digest, String actor, Instant at) { }
    public Preissue getPreissue() { return preissue; }
    public void setPreissue(Preissue value) { preissue = value; }
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isPreissuedBlank() { return preissue != null && preissue.issue() == null; }

    /** Fixed source relation, retained after soft deletion, release or voiding. */
    public record ApplicationSource(String applicationId, String commandId, int item) { }
    public ApplicationSource getApplicationSource() { return applicationSource; }
    public void setApplicationSource(ApplicationSource value) { applicationSource = value; }
    private Voiding voiding;

    public record Voiding(Long version, String reason, String actor, Instant at) { }
    public Voiding getVoiding() { return voiding; }
    public void setVoiding(Voiding value) { voiding = value; }

    public boolean voided() { return voiding != null; }

    // Keep uniqueness reserved until the void's durable audit has been acknowledged.
    public boolean ownsCurrentRelations() {
        return !spec.released() && (!voided()
            || pendingAudit != null && pendingAudit.action().equals("VOID"));
    }

    public Set<String> currentQsoIds() {
        return ownsCurrentRelations() ? spec.qsoSnapshots().stream().map(QsoSnapshot::qsoId)
            .collect(Collectors.toUnmodifiableSet()) : Set.of();
    }

    public enum Type { QSL, EYEBALL_ONLINE, EYEBALL_OFFLINE }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record EyeballSnapshot(@Schema(nullable = true) String exchangeId, EyeballFields fields,
                                  EyeballExchange.Kind kind, @Schema(nullable = true) String occasion,
                                  @Schema(nullable = true) EyeballActivity.Snapshot activity) {
        public EyeballSnapshot {
            // Published M5-01 snapshots predate the kind field and are all online exchanges.
            kind = kind == null ? EyeballExchange.Kind.ONLINE : kind;
        }
        public EyeballSnapshot(String exchangeId, EyeballFields fields, EyeballExchange.Kind kind, String occasion) {
            this(exchangeId, fields, kind, occasion, null);
        }
        public EyeballSnapshot(String exchangeId, EyeballFields fields) {
            this(exchangeId, fields, EyeballExchange.Kind.ONLINE, null);
        }
    }

    public enum HandoverStatus { NOT_HANDED_OVER, HANDED_OVER, UNKNOWN }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Handover(HandoverStatus status, @Schema(nullable = true) String date,
                           @Schema(nullable = true) String time, @Schema(nullable = true) String actor,
                           @Schema(nullable = true) Instant at) { }

    private Handover handover;
    public Handover getHandover() { return handover; }
    public void setHandover(Handover value) { handover = value; }

    public boolean handoverLocksContent() {
        return eyeball != null && (handover == null ? type() == Type.EYEBALL_OFFLINE
            : handover.status() != HandoverStatus.NOT_HANDED_OVER);
    }

    public EyeballSnapshot getEyeball() { return eyeball; }
    public void setEyeball(EyeballSnapshot value) { eyeball = value; }

    // All published cards before M5 contain QSO snapshots and have no eyeball content.
    public Type type() {
        return eyeball == null ? Type.QSL : eyeball.kind() == EyeballExchange.Kind.OFFLINE
            ? Type.EYEBALL_OFFLINE : Type.EYEBALL_ONLINE;
    }

    /** Subject search uses the card's own snapshot, which may differ from today's QSO. */
    public Set<String> counterpartSubjects() {
        return counterparts().stream().map(Counterpart::subject).filter(Objects::nonNull)
            .collect(Collectors.toUnmodifiableSet());
    }

    List<Counterpart> counterparts() {
        if (eyeball != null) {
            var fields = eyeball.fields();
            return List.of(fields == null ? new Counterpart(null, null)
                : new Counterpart(fields.call(), fields.counterpartSubject()));
        }
        return spec.qsoSnapshots().stream().map(QsoSnapshot::fields).map(fields -> fields == null
            ? new Counterpart(null, null) : new Counterpart(fields.call(), CallsignSubject.recorded(fields))).toList();
    }

    record Counterpart(String call, String subject) { }

    public String currentExchangeId() {
        return eyeball == null || !ownsCurrentRelations() ? null : eyeball.exchangeId();
    }

    private List<ReceivedLink> receivedLinks;
    private ReceivedReply receivedReply;
    // Durable work marker for normal creation; historic cards are never silently rematched.
    private boolean receivedMatchPending;

    public boolean isReceivedMatchPending() { return receivedMatchPending; }
    public void setReceivedMatchPending(boolean value) { receivedMatchPending = value; }

    public List<ReceivedLink> getReceivedLinks() { return receivedLinks == null ? List.of() : receivedLinks; }
    public void setReceivedLinks(List<ReceivedLink> value) { receivedLinks = List.copyOf(value); }
    public ReceivedReply getReceivedReply() { return receivedReply; }
    public void setReceivedReply(ReceivedReply value) { receivedReply = value; }

    public Set<String> currentReceivedIds() {
        return !ownsCurrentRelations() ? Set.of() : getReceivedLinks().stream().filter(link -> link.unlink() == null)
            .map(ReceivedLink::receivedItemId).collect(Collectors.toSet());
    }

    public Set<String> allReceivedIds() {
        return getReceivedLinks().stream().map(ReceivedLink::receivedItemId).collect(Collectors.toSet());
    }

    public record ReceivedLink(String requestId, String receivedItemId, String receivedNumber,
                               @Schema(nullable = true) Long cardVersion, @Schema(nullable = true) Long receivedVersion,
                               @Schema(nullable = true) String reason, String actor, Instant at,
                               @Schema(nullable = true) ReceivedUnlink unlink) {
        public ReceivedLink unlinked(ReceivedUnlink value) {
            return new ReceivedLink(requestId, receivedItemId, receivedNumber, cardVersion,
                receivedVersion, reason, actor, at, value);
        }
    }

    public record ReceivedUnlink(String requestId, Long cardVersion, String reason, String actor, Instant at) { }
    public record ReceivedReply(String receivedItemId, String receivedNumber, String digest) { }

    private AuditEvent pendingAudit;
    private CardImage image;
    private CardImage printImage;
    private CardDesign.Side printSide;
    private String designLayoutKey;
    private Production production;
    private Note note;
    private PostalDelivery postalDelivery;

    public PostalDelivery getPostalDelivery() { return postalDelivery; }
    public void setPostalDelivery(PostalDelivery value) { postalDelivery = value; }

    /** A known shipment whose physical parcel information is unavailable. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PostalDelivery(@Schema(nullable = true) Instant dispatchedAt,
                                 @Schema(nullable = true) PostalReceipt receipt,
                                 List<PostalRecall> recalls) {
        public PostalDelivery { recalls = List.copyOf(recalls); }
        public PostalRecall activeRecall() {
            return recalls.stream().filter(value -> value.cancellation() == null).findFirst().orElse(null);
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PostalReceipt(@Schema(nullable = true) String requestId,
                                @Schema(nullable = true) Long version,
                                @Schema(nullable = true) String actor,
                                @Schema(nullable = true) Instant at) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PostalRecall(String requestId, Long version, String actor, Instant at,
                               @Schema(nullable = true) String note,
                               @Schema(nullable = true) PostalRecallCancellation cancellation) {
        public PostalRecall cancelled(PostalRecallCancellation value) {
            return new PostalRecall(requestId, version, actor, at, note, value);
        }
    }

    public record PostalRecallCancellation(String requestId, Long version, String reason,
                                           String actor, Instant at) { }

    public Note getNote() { return note; }
    public void setNote(Note value) { note = value; }

    public record Note(String text, String actor, Instant at) { }

    public Production getProduction() {
        return production;
    }

    public void setProduction(Production production) {
        this.production = production;
    }

    // 仅新建时冻结卡面。旧卡缺失的打印图和版式标识不能从当前卡款推断。
    void captureDesign(CardDesign design, List<AuditEvent.Change> changes) {
        image = design.displayImage();
        printImage = design.printImage();
        printSide = design.getPrintSide();
        designLayoutKey = design.designLayoutKey();
        changes.add(new AuditEvent.Change("designLayoutKey", null, designLayoutKey));
        changes.add(new AuditEvent.Change("printSide", null, printSide.name()));
        if (image != null) {
            changes.add(new AuditEvent.Change("imageAttachmentName", null, image.attachmentName()));
            changes.add(new AuditEvent.Change("imagePath", null, image.path()));
        }
        if (printImage != null) {
            changes.add(new AuditEvent.Change("printImageAttachmentName", null, printImage.attachmentName()));
            changes.add(new AuditEvent.Change("printImagePath", null, printImage.path()));
        }
    }

    public CardImage getPrintImage() { return printImage; }
    public void setPrintImage(CardImage value) { printImage = value; }
    public CardDesign.Side getPrintSide() { return printSide; }
    public void setPrintSide(CardDesign.Side value) { printSide = value; }
    public String getDesignLayoutKey() { return designLayoutKey; }
    public void setDesignLayoutKey(String value) { designLayoutKey = value; }

    public List<CardImage> imagesForRetention() {
        return java.util.stream.Stream.of(image, printImage).filter(Objects::nonNull).distinct().toList();
    }

    public CardImage getImage() {
        return image;
    }

    public void setImage(CardImage image) {
        this.image = image;
    }

    public Spec getSpec() {
        return spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    public AuditEvent getPendingAudit() {
        return pendingAudit;
    }

    public void setPendingAudit(AuditEvent pendingAudit) {
        this.pendingAudit = pendingAudit;
    }

    public enum Stage {
        CREATION, MADE
    }

    public enum ProductionMethod {
        HANDWRITTEN, EXTERNAL_PRINT
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    // Halo's OpenAPI4j enum validator rejects null even when nullable; Java still validates known enum values.
    public record Production(@Schema(nullable = true, implementation = String.class) ProductionMethod method,
                             @Schema(nullable = true) String actor,
                             @Schema(nullable = true) Instant at) {
    }

    public record QsoSnapshot(String qsoId, String activityId, QsoFields fields, String activityName) {
    }

    public record Action(String actor, Instant at) {
    }

    public record Spec(String callsignId, String cardDesignId, String designName,
                       List<QsoSnapshot> qsoSnapshots, Stage stage, boolean released,
                       boolean deleted, Action release, Action deletion,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
        public Spec {
            qsoSnapshots = List.copyOf(qsoSnapshots);
        }

        public Spec editedContentBy(String qsoId, QsoFields fields, String actor, Instant at) {
            var snapshots = qsoSnapshots.stream().map(previous -> previous.qsoId().equals(qsoId)
                ? new QsoSnapshot(previous.qsoId(), previous.activityId(), fields, previous.activityName())
                : previous).toList();
            return new Spec(callsignId, cardDesignId, designName, snapshots, stage,
                released, deleted, release, deletion, createdBy, createdAt, actor, at);
        }

        public Spec editedBy(String actor, Instant at) {
            return new Spec(callsignId, cardDesignId, designName, qsoSnapshots, stage,
                released, deleted, release, deletion, createdBy, createdAt, actor, at);
        }

        public Spec completedBy(String actor, Instant at) {
            return new Spec(callsignId, cardDesignId, designName, qsoSnapshots, Stage.MADE,
                released, deleted, release, deletion, createdBy, createdAt, actor, at);
        }

        public Spec releasedBy(String actor, Instant at) {
            return new Spec(callsignId, cardDesignId, designName, qsoSnapshots, stage,
                true, deleted, new Action(actor, at), deletion, createdBy, createdAt, actor, at);
        }

        public Spec deletedBy(String actor, Instant at) {
            return new Spec(callsignId, cardDesignId, designName, qsoSnapshots, stage,
                released, true, release, new Action(actor, at), createdBy, createdAt, actor, at);
        }
    }
}
