package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import io.swagger.v3.oas.annotations.media.Schema;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "ApplicationSettings",
    plural = "applicationsettings", singular = "applicationsetting")
public class ApplicationSettings extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    private Boolean publicQueryEnabled;
    public enum ReviewMode { MANUAL, AUTO_APPROVE }
    @Schema(nullable = true)
    private ReviewMode eyeballReviewMode;
    @Schema(nullable = true)
    private ReviewMode qslReviewMode;
    @Schema(nullable = true, minimum = "0", maximum = "1440")
    private Integer cooldownMinutes;
    @Schema(nullable = true)
    private Boolean notifyStationOnAutoApproval;

    public ReviewMode getEyeballReviewMode() { return eyeballReviewMode; }
    public void setEyeballReviewMode(ReviewMode value) { eyeballReviewMode = value; }
    public ReviewMode getQslReviewMode() { return qslReviewMode; }
    public void setQslReviewMode(ReviewMode value) { qslReviewMode = value; }
    public Integer getCooldownMinutes() { return cooldownMinutes; }
    public void setCooldownMinutes(Integer value) { cooldownMinutes = value; }
    public Boolean getNotifyStationOnAutoApproval() { return notifyStationOnAutoApproval; }
    public void setNotifyStationOnAutoApproval(Boolean value) { notifyStationOnAutoApproval = value; }
    public ReviewMode reviewMode(CardApplication.Kind kind) {
        ReviewMode mode = kind == CardApplication.Kind.EYEBALL ? eyeballReviewMode : qslReviewMode;
        return mode == null ? ReviewMode.MANUAL : mode;
    }
    public int cooldownMinutes() { return cooldownMinutes == null ? 5 : cooldownMinutes; }
    public boolean notifyStationOnAutoApproval() { return Boolean.TRUE.equals(notifyStationOnAutoApproval); }

    public Boolean getPublicQueryEnabled() { return publicQueryEnabled; }
    public void setPublicQueryEnabled(Boolean value) { publicQueryEnabled = value; }

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }

    public record Spec(String callsignId, boolean eyeballEnabled, boolean qslEnabled,
                       int maxEyeballDesigns, String updatedBy, Instant updatedAt, boolean verifyEmailEnabled) { }

    public static String idFor(String callsignId) {
        return "application-settings-" + RequestIdentity.digest(callsignId);
    }
}
