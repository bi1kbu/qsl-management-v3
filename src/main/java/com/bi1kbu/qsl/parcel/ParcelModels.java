package com.bi1kbu.qsl.parcel;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class ParcelModels {
    private ParcelModels() { }

    public record CardReference(String cardId,
                                @JsonDeserialize(using = IntegerInput.class) Long cardVersion) { }
    public record GroupInput(String callsignId, String recipientCallsign, String email,
                             List<CardReference> cards) { }
    public record GroupEmail(String groupId, String email) { }
    public record CreateParcel(String requestId, Parcel.Route route, String bureauId,
                               @JsonDeserialize(using = IntegerInput.class) Long bureauVersion,
                               String recipient, String addressLine1, String addressLine2,
                               String postalCode, String country, String phone, List<GroupInput> groups) {
        // Real single-card Java callers (old integration probes) use the same business command.
        public CreateParcel(String requestId, String cardId, Long cardVersion, String recipientCallsign,
                            String recipient, String addressLine1, String addressLine2,
                            String postalCode, String country, String phone, String email) {
            this(requestId, Parcel.Route.DIRECT, null, null, recipient, addressLine1, addressLine2, postalCode, country,
                phone, List.of(new GroupInput(null, recipientCallsign, email,
                    List.of(new CardReference(cardId, cardVersion)))));
        }
        public String cardId() { return groups.getFirst().cards().getFirst().cardId(); }
        public Long cardVersion() { return groups.getFirst().cards().getFirst().cardVersion(); }
        public String recipientCallsign() { return groups.getFirst().recipientCallsign(); }
        public String email() { return groups.getFirst().email(); }
    }
    public record EditParcel(@JsonDeserialize(using = IntegerInput.class) Long version,
                             Parcel.Route route, String bureauId,
                             @JsonDeserialize(using = IntegerInput.class) Long bureauVersion,
                             String recipient, String addressLine1, String addressLine2,
                             String postalCode, String country, String phone, List<GroupEmail> groupEmails) {
        public EditParcel(Long version, String recipient, String addressLine1, String addressLine2, String postalCode,
                          String country, String phone, String email) {
            this(version, null, null, null, recipient, addressLine1, addressLine2, postalCode, country, phone,
                List.of(new GroupEmail(null, email)));
        }
    }
    public record AddCards(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                           List<GroupInput> groups) { }
    public record DispatchParcel(@JsonDeserialize(using = IntegerInput.class) Long version,
                                 String method, String trackingNumber) { }
    public record PublicAccess(String parcelId, String groupId, String token,
                               String acknowledgement) { }
    public record ReceiptEntryInput(String callsignId) { }
    public record PublicNumberAccess(String callsignId, String recipientCallsign, String groupId,
                                     String acknowledgement) { }
    public record MoveCard(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                           String cardId, @JsonDeserialize(using = IntegerInput.class) Long cardVersion) { }
    public record RecallCard(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                             String cardId, @JsonDeserialize(using = IntegerInput.class) Long cardVersion, String note) { }
    public record CancelRecall(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                               String recallId, String reason) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record GroupView(String groupId, String callsignId, String senderCallsign,
                            String recipientCallsign, List<String> cardIds, Parcel.Receipt receipt,
                            String email, boolean active) {
        static GroupView from(Parcel parcel, Parcel.ConfirmationGroup group, boolean contact) {
            return new GroupView(group.groupId(), group.callsignId(), group.senderCallsign(),
                group.recipientCallsign(), group.cardIds(), group.receipt(),
                contact ? parcel.groupEmail(group.groupId()) : null, !group.cardIds().isEmpty());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ParcelView(String parcelId, Long version, List<GroupView> groups, String route,
                             String recipient, String addressLine1, String addressLine2,
                             String postalCode, String country, String phone, String email, Parcel.Dispatch dispatch,
                             String createdBy, Instant createdAt, String updatedBy,
                             Instant updatedAt, boolean auditPending, boolean terminated,
                             String bureauId, String bureauName,
                             Long bureauVersion, boolean partial, boolean canManage,
                             boolean canRetryAudit, boolean canCancelRecall, List<Parcel.Recall> recalls, List<Parcel.Removal> removals, List<Parcel.ResendOrigin> resendOrigins) {
        static ParcelView from(Parcel parcel) { return from(parcel, null, true, true, true); }
        static ParcelView from(Parcel parcel, String scope, boolean manage, boolean retry, boolean cancel) {
            var spec = parcel.getSpec();
            var contact = spec.contact();
            return new ParcelView(parcel.getMetadata().getName(), parcel.getMetadata().getVersion(),
                spec.groups().stream().filter(group -> scope == null || scope.equals(group.callsignId()))
                    .map(group -> GroupView.from(parcel, group, true)).toList(), parcel.route().name(),
                contact.recipient(), contact.addressLine1(), contact.addressLine2(),
                contact.postalCode(), contact.country(), contact.phone(),
                parcel.getRoute() == null && spec.groups().size() == 1
                    ? parcel.groupEmail(spec.groups().getFirst().groupId()) : null,
                spec.dispatch(), spec.createdBy(), spec.createdAt(), spec.updatedBy(),
                spec.updatedAt(), parcel.auditPending(), spec.terminated(),
                parcel.getBureau() == null ? null : parcel.getBureau().id(),
                parcel.getBureau() == null ? null : parcel.getBureau().name(),
                parcel.getBureau() == null ? null : parcel.getBureau().version(),
                scope != null && parcel.callsignIds().size() > 1, manage, retry, cancel,
                parcel.getRecalls().stream().filter(item -> scope == null || scope.equals(parcel.cardScope(item.cardId()))).toList(),
                parcel.getRemovals().stream().filter(item -> scope == null || scope.equals(parcel.cardScope(item.cardId()))).toList(),
                parcel.getResendOrigins().stream().filter(item -> scope == null || scope.equals(parcel.cardScope(item.cardId()))).toList());
        }
    }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ParcelSummary(String parcelId, Long version, List<GroupView> groups, String route,
                                Parcel.Dispatch dispatch, String createdBy, Instant createdAt,
                                String updatedBy, Instant updatedAt, boolean auditPending,
                                boolean terminated, String bureauId,
                                String bureauName, Long bureauVersion, boolean partial,
                                boolean canManage, boolean canRetryAudit, boolean canCancelRecall, List<Parcel.Recall> recalls, List<Parcel.Removal> removals, List<Parcel.ResendOrigin> resendOrigins) {
        static ParcelSummary from(Parcel parcel) { return from(parcel, null, true, true, true); }
        static ParcelSummary from(Parcel parcel, String scope, boolean manage, boolean retry, boolean cancel) {
            var spec = parcel.getSpec();
            return new ParcelSummary(parcel.getMetadata().getName(), parcel.getMetadata().getVersion(),
                spec.groups().stream().filter(group -> scope == null || scope.equals(group.callsignId()))
                    .map(group -> GroupView.from(parcel, group, false)).toList(), parcel.route().name(),
                spec.dispatch(), spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(),
                parcel.auditPending(), spec.terminated(),
                parcel.getBureau() == null ? null : parcel.getBureau().id(),
                parcel.getBureau() == null ? null : parcel.getBureau().name(),
                parcel.getBureau() == null ? null : parcel.getBureau().version(),
                scope != null && parcel.callsignIds().size() > 1, manage, retry, cancel,
                parcel.getRecalls().stream().filter(item -> scope == null || scope.equals(parcel.cardScope(item.cardId()))).toList(),
                parcel.getRemovals().stream().filter(item -> scope == null || scope.equals(parcel.cardScope(item.cardId()))).toList(),
                parcel.getResendOrigins().stream().filter(item -> scope == null || scope.equals(parcel.cardScope(item.cardId()))).toList());
        }
    }
    public record Parcels(List<ParcelSummary> items, int page, int size, long total) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DeliveryView(ParcelSummary parcel, List<ParcelSummary> history, String recipientCallsign) { }
    public record ReceiptLink(String path) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PublicQso(String qsoDate, String mode, String band) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PublicCard(String cardId, List<PublicQso> qsos,
                             com.bi1kbu.qsl.card.Card.Type type,
                             String exchangeDate, String exchangeTime) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PublicReceipt(String senderCallsign, String recipientCallsign,
                                List<PublicCard> cards, Instant confirmedAt, boolean hasSubsequentShipment) { }
}
