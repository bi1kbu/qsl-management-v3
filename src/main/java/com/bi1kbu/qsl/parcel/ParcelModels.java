package com.bi1kbu.qsl.parcel;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class ParcelModels {
    private ParcelModels() { }

    public record CreateParcel(String requestId, String cardId,
                               @JsonDeserialize(using = IntegerInput.class) Long cardVersion,
                               String recipientCallsign, String recipient, String address,
                               String postalCode, String country, String phone, String email) { }
    public record EditParcel(@JsonDeserialize(using = IntegerInput.class) Long version,
                             String recipient, String address, String postalCode, String country,
                             String phone, String email) { }
    public record DispatchParcel(@JsonDeserialize(using = IntegerInput.class) Long version,
                                 String method, String trackingNumber) { }
    public record PublicAccess(String parcelId, String groupId, String token,
                               String acknowledgement) { }
    public record ReturnCard(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                             String cardId, @JsonDeserialize(using = IntegerInput.class) Long cardVersion) { }
    public record ReturnTaskView(String requestId, String cardId, String actor, Instant at, boolean completed) {
        static ReturnTaskView from(Parcel.ReturnTask task) {
            return task == null ? null : new ReturnTaskView(task.requestId(), task.cardId(),
                task.actor(), task.at(), task.completed());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record GroupView(String groupId, String callsignId, String senderCallsign,
                            String recipientCallsign, List<String> cardIds, Parcel.Receipt receipt) {
        static GroupView from(Parcel.ConfirmationGroup group) {
            return new GroupView(group.groupId(), group.callsignId(), group.senderCallsign(),
                group.recipientCallsign(), group.cardIds(), group.receipt());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ParcelView(String parcelId, Long version, List<GroupView> groups, String route,
                             String recipient, String address, String postalCode, String country,
                             String phone, String email, Parcel.Dispatch dispatch,
                             String createdBy, Instant createdAt, String updatedBy,
                             Instant updatedAt, boolean auditPending, boolean terminated,
                             ReturnTaskView returnTask) {
        static ParcelView from(Parcel parcel) {
            var spec = parcel.getSpec();
            var contact = spec.contact();
            return new ParcelView(parcel.getMetadata().getName(), parcel.getMetadata().getVersion(),
                spec.groups().stream().map(GroupView::from).toList(), "DIRECT", contact.recipient(),
                contact.address(), contact.postalCode(), contact.country(), contact.phone(),
                contact.email(), spec.dispatch(), spec.createdBy(), spec.createdAt(),
                spec.updatedBy(), spec.updatedAt(), parcel.getPendingAudit() != null,
                spec.terminated(), ReturnTaskView.from(parcel.getReturnTask()));
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ParcelSummary(String parcelId, Long version, List<GroupView> groups, String route,
                                Parcel.Dispatch dispatch, String createdBy, Instant createdAt,
                                String updatedBy, Instant updatedAt, boolean auditPending,
                                boolean terminated, ReturnTaskView returnTask) {
        static ParcelSummary from(Parcel parcel) {
            var spec = parcel.getSpec();
            return new ParcelSummary(parcel.getMetadata().getName(), parcel.getMetadata().getVersion(),
                spec.groups().stream().map(GroupView::from).toList(), "DIRECT", spec.dispatch(),
                spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(),
                parcel.getPendingAudit() != null, spec.terminated(), ReturnTaskView.from(parcel.getReturnTask()));
        }
    }
    public record Parcels(List<ParcelSummary> items, int page, int size, long total) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DeliveryView(ParcelSummary parcel) { }
    public record ReceiptLink(String path) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PublicQso(String qsoDate, String mode, String band) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PublicCard(String cardId, List<PublicQso> qsos,
                             com.bi1kbu.qsl.card.Card.Type type,
                             String exchangeDate, String exchangeTime) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PublicReceipt(String senderCallsign, String recipientCallsign,
                                List<PublicCard> cards, Instant confirmedAt) { }
}
