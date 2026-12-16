package com.bi1kbu.qsl.cardbuild;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.StockModels;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "CardBuildTask",
    plural = "cardbuildtasks", singular = "cardbuildtask")
public class CardBuildTask extends AbstractExtension {
    public enum State { DRAFT, RUNNING, PAUSED, COMPLETED }
    public enum Scope { SELECTED, FILTERED }
    public record Filters(String from, String to, String activityId, String band, String mode,
                          String call, String keyword, @JsonInclude(JsonInclude.Include.NON_NULL) String tag) {
        public Filters(String from, String to, String activityId, String band, String mode,
                       String call, String keyword) {
            this(from, to, activityId, band, mode, call, keyword, null);
        }

        String requestIdentity() {
            String base = requestIdentityWithoutTag();
            return tag == null || tag.isBlank() ? base : RequestIdentity.digest(base, tag.strip());
        }

        private String requestIdentityWithoutTag() {
            // Stored task digests use the original six-field record format for requests without a keyword.
            if (keyword == null || keyword.isBlank()) {
                return "Filters[from=" + from + ", to=" + to + ", activityId=" + activityId
                    + ", band=" + band + ", mode=" + mode + ", call=" + call + "]";
            }
            return RequestIdentity.digest(from, to, activityId, band, mode, call, keyword);
        }
    }
    public record QsoHint(String qsoId, String businessRevision, String stationCallsign, String call,
                          String qsoDate, String timeOn, String mode, String band, String freq) { }
    public record PlanCard(int number, List<QsoHint> qsos, String exclusionReason) {
        public PlanCard { qsos = List.copyOf(qsos); }
    }
    public record DesignSnapshot(String cardDesignId, String businessRevision, String name,
                                 CardDesign.Usages usages, long qsoCapacity, CardImage image) { }
    public record StockSnapshot(DesignSnapshot design, StockModels.DesignInventory inventory) { }
    public record Spec(String callsignId, String cardDesignId, Scope scope, Filters filters,
                       String requestDigest, List<PlanCard> plan,
                       StockSnapshot stock,
                       String createdBy, Instant createdAt, Instant createdIdentity) {
        public Spec { plan = List.copyOf(plan); }
    }

    private Spec spec;
    private State state = State.DRAFT;
    private String runner;
    private Instant runnerIdentity;
    private Instant confirmedAt;
    private String session;
    private String reason;
    private StockSnapshot adoptedStock;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public String getRunner() { return runner; }
    public void setRunner(String value) { runner = value; }
    public Instant getRunnerIdentity() { return runnerIdentity; }
    public void setRunnerIdentity(Instant value) { runnerIdentity = value; }
    public Instant getConfirmedAt() { return confirmedAt; }
    public void setConfirmedAt(Instant value) { confirmedAt = value; }
    public String getSession() { return session; }
    public void setSession(String value) { session = value; }
    public String getReason() { return reason; }
    public void setReason(String value) { reason = value; }
    public StockSnapshot getAdoptedStock() { return adoptedStock; }
    public void setAdoptedStock(StockSnapshot value) { adoptedStock = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
}
