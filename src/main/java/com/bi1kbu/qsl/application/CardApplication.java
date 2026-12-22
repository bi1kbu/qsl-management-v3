package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.qso.CallsignSubject;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/** A visitor's request. Approval and request reservations never consume physical stock. */
@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "CardApplication",
    plural = "cardapplications", singular = "cardapplication")
public class CardApplication extends AbstractExtension {
    private List<ApplicationNotification> notifications = List.of();
    @io.swagger.v3.oas.annotations.media.Schema(nullable = true)
    private ApplicationNotification.Subscription notificationSubscription;
    @Schema(nullable = true)
    private ApplicationStationNotification stationNotification;

    public List<ApplicationNotification> getNotifications() { return notifications; }
    public void setNotifications(List<ApplicationNotification> value) { notifications = List.copyOf(value); }
    public ApplicationNotification.Subscription getNotificationSubscription() { return notificationSubscription; }
    public void setNotificationSubscription(ApplicationNotification.Subscription value) { notificationSubscription = value; }
    public ApplicationStationNotification getStationNotification() { return stationNotification; }
    public void setStationNotification(ApplicationStationNotification value) { stationNotification = value; }
    public enum Kind { EYEBALL, QSL }
    public enum State { PENDING, WAITING_CORRECTION, APPROVED, REJECTED, COMPLETED }
    public enum Route { DIRECT, BUREAU, PROPOSED_BUREAU }

    public record Contact(@Schema(nullable = true) String recipient,
                          @Schema(nullable = true) String addressLine1, @Schema(nullable = true) String addressLine2,
                          @Schema(nullable = true) String country, @Schema(nullable = true) String postalCode,
                          @Schema(nullable = true) String phone) { }
    public record Delivery(Route route, Contact contact, String bureauId,
                           BureauProposalModels.Details proposedBureau) { }
    public record Selection(String qsoId, String qsoRevision, PublicQsoFields qso,
                            String designId, String designName, String designVersion) { }
    public record Spec(String callsignId, Kind kind, String stationCallsign, String call,
                       @Schema(nullable = true) Instant submittedAt, List<Selection> selections, Delivery delivery,
                       String email, String message, String submissionDigest) {
        public Spec { selections = List.copyOf(selections); }
    }
    public record Decision(State result, @Schema(nullable = true) String actor,
                            @Schema(nullable = true) Instant at, String reason) { }

    private ApplicationFulfilment.Run fulfilment;
    private List<ApplicationFulfilment.Result> itemResults = List.of();
    private ApplicationFulfilment.PendingEnd pendingEnd;

    public ApplicationFulfilment.Run getFulfilment() { return fulfilment; }
    public void setFulfilment(ApplicationFulfilment.Run value) { fulfilment = value; }
    public List<ApplicationFulfilment.Result> getItemResults() { return itemResults; }
    public void setItemResults(List<ApplicationFulfilment.Result> value) { itemResults = List.copyOf(value); }
    public ApplicationFulfilment.PendingEnd getPendingEnd() { return pendingEnd; }
    public void setPendingEnd(ApplicationFulfilment.PendingEnd value) { pendingEnd = value; }

    private List<ApplicationAllocation> allocations = List.of();

    public List<ApplicationAllocation> getAllocations() { return allocations; }
    public void setAllocations(List<ApplicationAllocation> value) { allocations = List.copyOf(value); }

    public Set<String> reservedDesignIds() {
        if ((state == State.REJECTED || state == State.COMPLETED) && pendingAudit == null) { return Set.of(); }
        return allocations.stream().map(ApplicationAllocation::cardDesignId).collect(Collectors.toUnmodifiableSet());
    }

    private Spec spec;
    @Schema(nullable = true)
    private String confirmedCallSubject;
    private State state = State.PENDING;
    private List<Decision> decisions = List.of();
    @Schema(nullable = true)
    private String progressToken;
    private boolean preparationPending;
    private AuditEvent pendingAudit;
    private List<ApplicationCorrection> corrections = List.of();

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public String getConfirmedCallSubject() { return confirmedCallSubject; }
    public void setConfirmedCallSubject(String value) { confirmedCallSubject = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public List<Decision> getDecisions() { return decisions; }
    public void setDecisions(List<Decision> value) { decisions = List.copyOf(value); }

    public void decide(Decision value) {
        if (value.result() != State.APPROVED && value.result() != State.REJECTED) {
            throw new IllegalArgumentException("A review decision must approve or reject the application");
        }
        var history = new ArrayList<>(decisions);
        history.add(value);
        setDecisions(history);
        state = value.result();
    }

    public Decision currentDecision() {
        return state == State.PENDING || state == State.WAITING_CORRECTION || decisions.isEmpty()
            ? null : decisions.getLast();
    }
    public String getProgressToken() { return progressToken; }
    public void setProgressToken(String value) { progressToken = value; }
    public boolean publicAccessAvailable() { return progressToken != null; }
    public boolean getPreparationPending() { return preparationPending; }
    public void setPreparationPending(boolean value) { preparationPending = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
    public List<ApplicationCorrection> getCorrections() { return corrections; }
    public void setCorrections(List<ApplicationCorrection> value) { corrections = List.copyOf(value); }

    public ApplicationCorrection lastCorrection() {
        return corrections.isEmpty() ? null : corrections.getLast();
    }

    public ApplicationCorrection.Submission latestCorrectionSubmission() {
        for (int i = corrections.size() - 1; i >= 0; i--) {
            if (corrections.get(i).submission() != null) { return corrections.get(i).submission(); }
        }
        return null;
    }

    public Delivery currentDelivery() {
        var submitted = latestCorrectionSubmission();
        return submitted == null ? spec.delivery() : submitted.delivery();
    }

    public String currentBureauProposalId() {
        if (currentDelivery().route() != Route.PROPOSED_BUREAU) { return null; }
        for (int i = corrections.size() - 1; i >= 0; i--) {
            var correction = corrections.get(i);
            if (correction.submission() != null) {
                return BureauProposal.idFor(getMetadata().getName(), correction.id());
            }
        }
        return BureauProposal.idFor(getMetadata().getName());
    }

    /** Keep the reservation until the decision's durable audit has completed. */
    public Set<String> currentRequestKeys() {
        if (!retainsRequestKey()) { return Set.of(); }
        return spec.kind() == Kind.EYEBALL
            ? Set.of(eyeballKey(spec.callsignId(), spec.call()))
            : spec.selections().stream().map(selection -> qsoKey(spec.callsignId(), selection.qsoId()))
                .collect(Collectors.toUnmodifiableSet());
    }

    boolean retainsRequestKey() {
        return (state != State.REJECTED && state != State.COMPLETED) || pendingAudit != null;
    }

    public static String eyeballKey(String callsignId, String call) {
        return RequestIdentity.digest("eyeball", callsignId, call);
    }

    public String callSubject() {
        if (confirmedCallSubject != null) {
            requireValidConfirmedCallSubject();
            return confirmedCallSubject;
        }
        String recorded = spec.call();
        // Historical imports can retain an unrecognized original. They need no subject to keep their own requests.
        return recorded == null || recorded.strip().length() > 64 ? null : CallsignSubject.suggestion(recorded);
    }

    public void requireValidConfirmedCallSubject() {
        if (confirmedCallSubject != null
            && !confirmedCallSubject.equals(normalizeConfirmedCallSubject(spec.kind(), spec.call(), confirmedCallSubject))) {
            throw InputText.invalid("已确认的呼号主体无效");
        }
    }

    static String normalizeConfirmedCallSubject(Kind kind, String call, String input) {
        String subject = InputText.optional(input, "呼号主体", 64);
        if (subject == null) { return null; }
        if (kind != Kind.EYEBALL || CallsignSubject.suggestion(call) != null) {
            throw InputText.invalid("仅在无法从线上眼球申请的完整呼号推导时填写呼号主体");
        }
        return CallsignSubject.resolve(call, subject);
    }

    public static String qsoKey(String callsignId, String qsoId) {
        return RequestIdentity.digest("qsl", callsignId, qsoId);
    }
}
