package com.bi1kbu.qsl.received;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class ReceivedModels {
    private ReceivedModels() { }

    public record ImageInput(String attachmentName, ReceivedImage.Side side, String purpose) { }
    public record Create(String requestId, ReceivedFields fields, List<ImageInput> images, String notificationEmail) {
        public Create(String requestId, ReceivedFields fields, List<ImageInput> images) { this(requestId, fields, images, null); }
    }
    public record Edit(@JsonDeserialize(using = IntegerInput.class) Long version,
                       ReceivedFields fields, List<ImageInput> images) { }
    public record ChangeDate(@JsonDeserialize(using = IntegerInput.class) Long version, String receivedDate) { }
    public record Delete(@JsonDeserialize(using = IntegerInput.class) Long version) { }
    public record Page(List<Summary> items, int page, int size, long total) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(String id, String callsignId, Long version, Long sequence, String number,
                       ReceivedFields fields, String createdBy, Instant createdAt,
                       String updatedBy, Instant updatedAt, boolean softDeleted, boolean auditPending,
                       List<ReceivedImages.ImageView> images, List<ReceivedImages.ImageView> imageHistory,
                       boolean matchPending, String matchFailure) {
        static View from(ReceivedItem value, List<ReceivedImages.ImageView> images,
                         List<ReceivedImages.ImageView> history) {
            var s = value.getSpec();
            return new View(value.getMetadata().getName(), s.callsignId(), value.getMetadata().getVersion(),
                s.sequence(), ReceivedItem.number(s.sequence()), s.fields(), s.createdBy(), s.createdAt(),
                s.updatedBy(), s.updatedAt(), value.isSoftDeleted(), value.getPendingAudit() != null, images, history,
                value.isMatchPending(), null);
        }
        View withMatchFailure(String message) {
            return new View(id, callsignId, version, sequence, number, fields, createdBy, createdAt, updatedBy,
                updatedAt, softDeleted, auditPending, images, imageHistory, true, message);
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Summary(String id, String callsignId, Long version, Long sequence, String number,
                          ReceivedItem.Kind kind, String call, String receivedDate, String name,
                          String createdBy, Instant createdAt, String updatedBy, Instant updatedAt,
                          boolean softDeleted, boolean auditPending, int imageCount, String source, boolean matchPending) {
        static Summary from(ReceivedItem value) {
            var s = value.getSpec();
            var f = s.fields();
            return new Summary(value.getMetadata().getName(), s.callsignId(), value.getMetadata().getVersion(),
                s.sequence(), ReceivedItem.number(s.sequence()), f.kind(), f.call(), f.receivedDate(), f.name(),
                s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(), value.isSoftDeleted(),
                value.getPendingAudit() != null, value.getImages().size(), f.source(), value.isMatchPending());
        }
    }
}
