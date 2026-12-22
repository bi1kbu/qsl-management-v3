package com.bi1kbu.qsl.parcel;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "Parcel",
    plural = "parcels", singular = "parcel")
public class Parcel extends AbstractExtension {
    private Spec spec;
    private List<com.bi1kbu.qsl.papermail.PaperMailEvent> paperMailEvents = List.of();
    public List<com.bi1kbu.qsl.papermail.PaperMailEvent> getPaperMailEvents() { return paperMailEvents; }
    public void setPaperMailEvents(List<com.bi1kbu.qsl.papermail.PaperMailEvent> value) { paperMailEvents = List.copyOf(value); }
    private AuditEvent pendingAudit;
    private Route route;
    private BureauSnapshot bureau;
    private List<GroupContact> groupContacts = List.of();
    private List<AuditEvent> pendingAudits = List.of();
    private List<Addition> additions = List.of();
    private List<Assignment> assignments = List.of();
    private List<Recall> recalls = List.of();
    private List<Removal> removals = List.of();
    private List<ResendOrigin> resendOrigins = List.of();
    private List<CardRecallOrigin> cardRecallOrigins = List.of();

    public record Recall(String requestId, String cardId, Long version, Long cardVersion,
                         String actor, Instant at, @io.swagger.v3.oas.annotations.media.Schema(nullable = true) String note,
                         @io.swagger.v3.oas.annotations.media.Schema(nullable = true) RecallCancellation cancellation) {
        public Recall cancelled(RecallCancellation value) {
            return new Recall(requestId, cardId, version, cardVersion, actor, at, note, value);
        }
    }
    public record RecallCancellation(String requestId, Long version, String reason, String actor, Instant at) { }
    public record Removal(String requestId, String cardId, Long version, Long cardVersion,
                          String actor, Instant at) { }
    public record ResendOrigin(String cardId, String parcelId, String recallId) { }
    public record CardRecallOrigin(String cardId, String recallId) { }
    public List<CardRecallOrigin> getCardRecallOrigins() { return cardRecallOrigins; }
    public void setCardRecallOrigins(List<CardRecallOrigin> value) { cardRecallOrigins = List.copyOf(value); }
    public List<Recall> getRecalls() { return recalls; }
    public void setRecalls(List<Recall> value) { recalls = List.copyOf(value); }
    public List<Removal> getRemovals() { return removals; }
    public void setRemovals(List<Removal> value) { removals = List.copyOf(value); }
    public List<ResendOrigin> getResendOrigins() { return resendOrigins; }
    public void setResendOrigins(List<ResendOrigin> value) { resendOrigins = List.copyOf(value); }

    public Recall activeRecall(String cardId) {
        return recalls.stream().filter(value -> value.cardId().equals(cardId)
            && value.cancellation() == null).findFirst().orElse(null);
    }

    private boolean movementPending(String action, String requestId) {
        return pendingEvents().stream().anyMatch(event -> event.action().equals(action)
            && event.changes().stream().anyMatch(change -> change.field().equals("movementRequestId")
                && requestId.equals(change.after())));
    }

    public record Assignment(String cardId, String groupId) { }
    public List<Assignment> getAssignments() { return assignments; }
    public void setAssignments(List<Assignment> value) { assignments = List.copyOf(value); }
    public Set<String> allCardIds() {
        var ids = new java.util.HashSet<>(spec.currentCardIds());
        assignments.forEach(value -> ids.add(value.cardId()));
        return Set.copyOf(ids);
    }
    public enum Route { DIRECT, BUREAU }
    public record BureauSnapshot(String id, Long version, String name) { }
    public record GroupContact(String groupId, String email) { }
    public record Addition(String requestId, String actor, String digest, Instant at) { }
    public Route getRoute() { return route; }
    public void setRoute(Route value) { route = value; }
    public Route route() { return route == null ? Route.DIRECT : route; }
    public BureauSnapshot getBureau() { return bureau; }
    public void setBureau(BureauSnapshot value) { bureau = value; }
    public List<GroupContact> getGroupContacts() { return groupContacts; }
    public void setGroupContacts(List<GroupContact> value) { groupContacts = List.copyOf(value); }
    public String groupEmail(String groupId) {
        return groupContacts.stream().filter(value -> value.groupId().equals(groupId))
            .map(value -> java.util.Optional.ofNullable(value.email())).findFirst()
            .orElseGet(() -> java.util.Optional.ofNullable(route == null && spec.groups().size() == 1 ? spec.contact().email() : null))
            .orElse(null);
    }
    public List<AuditEvent> getPendingAudits() { return pendingAudits; }
    public void setPendingAudits(List<AuditEvent> value) { pendingAudits = List.copyOf(value); }
    public boolean auditPending() { return pendingAudit != null || !pendingAudits.isEmpty(); }
    public List<AuditEvent> pendingEvents() {
        var values = new java.util.ArrayList<AuditEvent>(pendingAudits);
        if (pendingAudit != null) { values.addFirst(pendingAudit); }
        return List.copyOf(values);
    }
    public List<Addition> getAdditions() { return additions; }
    public void setAdditions(List<Addition> value) { additions = List.copyOf(value); }
    public Set<String> callsignIds() {
        return spec.groups().stream().map(ConfirmationGroup::callsignId).collect(Collectors.toUnmodifiableSet());
    }
    public String cardScope(String cardId) {
        return spec.groups().stream().filter(group -> group.cardIds().contains(cardId)
            || assignments.stream().anyMatch(value -> value.cardId().equals(cardId) && value.groupId().equals(group.groupId())))
            .map(ConfirmationGroup::callsignId).findFirst().orElse(null);
    }

    public Set<String> relatedCardIds() {
        var ids = new java.util.HashSet<>(spec.currentCardIds());
        for (var recall : recalls) {
            if (recall.cancellation() == null && !movementPending("RECALL_CARD", recall.requestId())) {
                ids.remove(recall.cardId());
            }
        }
        // A removal is one Parcel write; hold its card until all instance audits are complete.
        removals.stream().filter(value -> movementPending("REMOVE_CARD", value.requestId()))
            .forEach(value -> ids.add(value.cardId()));
        return Set.copyOf(ids);
    }
    public Spec getSpec() { return spec; }
    public void setSpec(Spec spec) { this.spec = spec; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent pendingAudit) { this.pendingAudit = pendingAudit; }

    public record Dispatch(String method, String trackingNumber, String actor, Instant at) { }
    public record Receipt(String method, Instant at) { }

    public record Contact(String recipient, String addressLine1, String addressLine2, String postalCode, String country,
                          String phone, String email) { }

    public record ConfirmationGroup(String groupId, String callsignId, String senderCallsign,
                                    String recipientCallsign, List<String> cardIds, String token,
                                    Receipt receipt) {
        public ConfirmationGroup { cardIds = List.copyOf(cardIds); }

        public ConfirmationGroup receivedAt(Instant at) {
            return receivedAt("LINK", at);
        }

        public ConfirmationGroup receivedAt(String method, Instant at) {
            return new ConfirmationGroup(groupId, callsignId, senderCallsign, recipientCallsign,
                cardIds, token, new Receipt(method, at));
        }
    }

    public record Spec(Contact contact, String creationDigest, List<ConfirmationGroup> groups,
                       Dispatch dispatch, String createdBy, Instant createdAt,
                       String updatedBy, Instant updatedAt) {
        public Spec { groups = List.copyOf(groups); }

        // Kept for published single-instance callers; multi-instance code uses Parcel.callsignIds().
        public String callsignId() { return groups.getFirst().callsignId(); }
        public Set<String> currentCardIds() {
            return groups.stream().flatMap(group -> group.cardIds().stream())
                .collect(Collectors.toUnmodifiableSet());
        }
        public boolean terminated() { return currentCardIds().isEmpty(); }
        public Spec returned(String cardId, String actor, Instant at) {
            return new Spec(contact, creationDigest, groups.stream().map(group ->
                new ConfirmationGroup(group.groupId(), group.callsignId(), group.senderCallsign(),
                    group.recipientCallsign(), group.cardIds().stream().filter(id -> !id.equals(cardId)).toList(),
                    group.token(), group.receipt())).toList(), dispatch,
                createdBy, createdAt, actor, at);
        }
        public Spec edited(Contact value, String actor, Instant at) {
            return new Spec(value, creationDigest, groups, dispatch, createdBy, createdAt, actor, at);
        }
        public Spec dispatched(Dispatch value) {
            return new Spec(contact, creationDigest, groups, value, createdBy, createdAt,
                value.actor(), value.at());
        }
        public Spec received(String groupId, Instant at) {
            return received(groupId, "LINK", at);
        }

        public Spec received(String groupId, String method, Instant at) {
            return new Spec(contact, creationDigest, groups.stream().map(group ->
                group.groupId().equals(groupId) ? group.receivedAt(method, at) : group).toList(),
                dispatch, createdBy, createdAt, updatedBy, updatedAt);
        }
    }
}
