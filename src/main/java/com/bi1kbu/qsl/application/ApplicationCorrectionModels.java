package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.api.InputText;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class ApplicationCorrectionModels {
    private ApplicationCorrectionModels() { }

    public record Request(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                          String instructions, Instant deadline) { }
    public record Content(String requestId, CardApplication.Delivery delivery, String explanation) {
        @JsonAnySetter
        public void rejectExtraField(String field, Object value) {
            throw InputText.invalid("补正只允许收件资料、寄送方式和补充说明；通知邮箱固定，不能修改");
        }
    }
    public record Access(String applicationId, String correctionId, String token) { }
    public record PublicSubmit(Access access, Content content) { }
    public record StaffSubmit(String correctionId, @JsonDeserialize(using = IntegerInput.class) Long version,
                              Content content) { }
    public record Reject(@JsonDeserialize(using = IntegerInput.class) Long version, String reason) { }
    /** A request receipt has no token when correction is handled only by staff. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Link(String applicationId, String correctionId, @Schema(nullable = true) String token,
                       Instant deadline) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(String stationCallsign, String call, CardApplication.Kind kind,
                       Instant deadline, String instructions, CardApplication.Delivery delivery, String email) { }

    /** Staff history excludes both credentials and retry digests. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record History(String id, String requestedBy, Instant requestedAt, Instant deadline, String instructions,
                          String submittedBy, Instant submittedAt, CardApplication.Delivery delivery,
                          String explanation) {
        static History from(ApplicationCorrection value) {
            var s = value.submission();
            return new History(value.id(), value.requestedBy(), value.requestedAt(), value.deadline(), value.instructions(),
                s == null ? null : s.actor(), s == null ? null : s.submittedAt(), s == null ? null : s.delivery(),
                s == null ? null : s.explanation());
        }
    }
}
