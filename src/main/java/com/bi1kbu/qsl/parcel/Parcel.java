package com.bi1kbu.qsl.parcel;

import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "Parcel",
    plural = "parcels", singular = "parcel")
public class Parcel extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    private ReturnTask returnTask;

    public ReturnTask getReturnTask() { return returnTask; }
    public void setReturnTask(ReturnTask value) { returnTask = value; }
    public boolean returnPending() { return returnTask != null && !returnTask.completed(); }
    public Set<String> relatedCardIds() {
        var ids = new java.util.HashSet<>(spec.currentCardIds());
        if (returnPending()) { ids.add(returnTask.cardId()); }
        return Set.copyOf(ids);
    }
    public record ReturnTask(String requestId, String cardId, Long version, Long cardVersion,
                             String actor, Instant at, boolean completed,
                             com.bi1kbu.qsl.card.Card.Production previousProduction) {
        public ReturnTask finished() {
            return new ReturnTask(requestId, cardId, version, cardVersion, actor, at, true, previousProduction);
        }
    }

    public Spec getSpec() { return spec; }
    public void setSpec(Spec spec) { this.spec = spec; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent pendingAudit) { this.pendingAudit = pendingAudit; }

    public record Dispatch(String method, String trackingNumber, String actor, Instant at) { }
    public record Receipt(String method, Instant at) { }

    public record Contact(String recipient, String address, String postalCode, String country,
                          String phone, String email) { }

    public record ConfirmationGroup(String groupId, String callsignId, String senderCallsign,
                                    String recipientCallsign, List<String> cardIds, String token,
                                    Receipt receipt) {
        public ConfirmationGroup { cardIds = List.copyOf(cardIds); }

        public ConfirmationGroup receivedAt(Instant at) {
            return new ConfirmationGroup(groupId, callsignId, senderCallsign, recipientCallsign,
                cardIds, token, new Receipt("LINK", at));
        }
    }

    public record Spec(Contact contact, String creationDigest, List<ConfirmationGroup> groups,
                       Dispatch dispatch, String createdBy, Instant createdAt,
                       String updatedBy, Instant updatedAt) {
        public Spec { groups = List.copyOf(groups); }

        // This slice permits exactly one instance/group. Membership is the only current relation.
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
            return new Spec(contact, creationDigest, groups.stream().map(group ->
                group.groupId().equals(groupId) ? group.receivedAt(at) : group).toList(),
                dispatch, createdBy, createdAt, updatedBy, updatedAt);
        }
    }
}
