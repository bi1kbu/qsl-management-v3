package com.bi1kbu.qsl.eqsl.template;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.card.CardImage;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "EqslTemplate",
    plural = "eqsltemplates", singular = "eqsltemplate")
public class EqslTemplate extends AbstractExtension {
    private Spec spec;
    private CardImage image;
    private List<CardImage> retainedImages = new ArrayList<>();
    private String creationDigest;
    private String businessRevision;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public CardImage getImage() { return image; }
    public void setImage(CardImage value) { image = value; }
    public List<CardImage> getRetainedImages() { return retainedImages; }
    public void setRetainedImages(List<CardImage> value) {
        retainedImages = value == null ? new ArrayList<>() : new ArrayList<>(value);
    }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String value) { creationDigest = value; }
    public String getBusinessRevision() { return businessRevision; }
    public void setBusinessRevision(String value) { businessRevision = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }

    public void retainCurrentImage() {
        if (image != null && !retainedImages.contains(image)) { retainedImages.add(image); }
    }

    public List<CardImage> imagesForRetention() {
        var result = new ArrayList<CardImage>(retainedImages);
        if (image != null && !result.contains(image)) { result.add(image); }
        return List.copyOf(result);
    }

    public record Spec(String callsignId, String name, boolean enabled, EqslTemplateModels.Layout layout,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) { }

    @Schema(name = "EqslImageTemplateSnapshot")
    public record Snapshot(String templateId, String businessRevision, String name,
                           EqslTemplateModels.Layout layout, CardImage image) { }
}
