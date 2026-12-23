package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "CardDesign",
    plural = "carddesigns", singular = "carddesign")
public class CardDesign extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    // 既有 image 一直保存正面，显示和打印各自按选择读取，空面不借用另一面。
    private CardImage image;
    private CardImage backImage;
    private Side displaySide;
    private Side printSide;
    private List<CardImage> retainedImages = new ArrayList<>();
    private String creationDigest;
    private String businessRevision;

    public String getBusinessRevision() { return businessRevision; }
    public void setBusinessRevision(String businessRevision) { this.businessRevision = businessRevision; }

    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String creationDigest) { this.creationDigest = creationDigest; }
    public List<CardImage> getRetainedImages() { return retainedImages; }
    public void setRetainedImages(List<CardImage> retainedImages) {
        this.retainedImages = retainedImages == null ? new ArrayList<>() : new ArrayList<>(retainedImages);
    }
    public List<CardImage> imagesForRetention() {
        var result = new ArrayList<CardImage>();
        if (image != null) { result.add(image); }
        if (backImage != null && !backImage.equals(image)) { result.add(backImage); }
        if (retainedImages != null) {
            for (var retained : retainedImages) {
                if (retained != null && !result.contains(retained)) { result.add(retained); }
            }
        }
        return List.copyOf(result);
    }
    public void retainCurrentImage() {
        retain(image);
        retain(backImage);
    }

    private void retain(CardImage previous) {
        if (previous != null && !retainedImages.contains(previous)) { retainedImages.add(previous); }
    }

    public enum Side { FRONT, BACK }

    public CardImage getBackImage() { return backImage; }
    public void setBackImage(CardImage value) { backImage = value; }
    public Side getDisplaySide() { return displaySide == null ? Side.FRONT : displaySide; }
    public void setDisplaySide(Side value) { displaySide = value; }
    public Side getPrintSide() { return printSide == null ? Side.BACK : printSide; }
    public void setPrintSide(Side value) { printSide = value; }

    public CardImage displayImage() { return getDisplaySide() == Side.FRONT ? image : backImage; }
    public CardImage printImage() { return getPrintSide() == Side.FRONT ? image : backImage; }

    public String designLayoutKey() {
        CardImage selected = printImage();
        return "dl1-" + RequestIdentity.digest("dl1", getMetadata().getName(), spec.designVersion(),
            Long.toString(spec.effectiveQsoCapacity()), getPrintSide().name(),
            selected == null ? null : selected.attachmentName(), selected == null ? null : selected.path());
    }

    public CardImage getImage() {
        return image;
    }

    public void setImage(CardImage image) {
        this.image = image;
    }

    public AuditEvent getPendingAudit() {
        return pendingAudit;
    }

    public void setPendingAudit(AuditEvent pendingAudit) {
        this.pendingAudit = pendingAudit;
    }

    public Spec getSpec() {
        return spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    /** Independent eligibility for new physical cards; existing cards keep their own type. */
    public record Usages(boolean qsl, boolean eyeballOnline, boolean eyeballOffline) {
        public boolean allows(Card.Type type) {
            return switch (type) {
                case QSL -> qsl;
                case EYEBALL_ONLINE -> eyeballOnline;
                case EYEBALL_OFFLINE -> eyeballOffline;
            };
        }

        public boolean any() { return qsl || eyeballOnline || eyeballOffline; }

        public java.util.Set<String> types() {
            return java.util.Arrays.stream(Card.Type.values()).filter(this::allows)
                .map(Enum::name).collect(java.util.stream.Collectors.toSet());
        }
    }

    public record Spec(String callsignId, String name, Usages usages, String designVersion,
                       Boolean enabled, Boolean deleted, Long qsoCapacity, long totalQuantity,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
        public long effectiveQsoCapacity() { return qsoCapacity == null ? 1 : qsoCapacity; }
        public boolean isEnabled() { return enabled == null || enabled; }
        public boolean isDeleted() { return Boolean.TRUE.equals(deleted); }
    }
}
