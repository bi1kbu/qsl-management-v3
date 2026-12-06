package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.api.InputText;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** Public selections use opaque references; persisted extension identifiers stay inside the service. */
public final class PublicModels {
    private PublicModels() { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Qso(String ref, PublicQsoFields fields, boolean canApply, String reason) { }
    public record Qsos(String call, List<Qso> items, int page, int size, long total) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Image(String url, String unavailableReason) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Design(String ref, String name, String version, long capacity, Image image, long available) { }
    public record Designs(List<Design> items) { }
    public record Selection(String qsoRef, String designRef) { }
    public record Submission(String requestId, String progressToken, CardApplication.Kind kind, String call,
                             List<Selection> selections, CardApplication.Delivery delivery, String email,
                             String message, String callSubject) {
        public Submission(String requestId, String progressToken, CardApplication.Kind kind, String call,
                          List<Selection> selections, CardApplication.Delivery delivery, String email, String message) {
            this(requestId, progressToken, kind, call, selections, delivery, email, message, null);
        }

        Submission normalized(int maxEyeballDesigns) {
            // Reuse the pure request rules before resolving references; this temporary command is never stored.
            var values = selections == null ? null : selections.stream().map(value -> value == null ? null
                : new ApplicationSubmission.Selection(value.qsoRef(), value.designRef())).toList();
            var valid = ApplicationSubmission.validate(command(values), maxEyeballDesigns);
            var choices = valid.selections().stream().map(value -> {
                if (!PublicReferences.valid(value.designId())
                    || kind == CardApplication.Kind.QSL && !PublicReferences.valid(value.qsoId())) {
                    throw InputText.invalid("申请选择引用无效，请刷新后重新选择");
                }
                return new Selection(value.qsoId(), value.designId());
            }).toList();
            return new Submission(valid.requestId(), valid.progressToken(), valid.kind(), valid.call(), choices,
                valid.delivery(), valid.email(), valid.message(), valid.callSubject());
        }

        ApplicationSubmission command(List<ApplicationSubmission.Selection> resolved) {
            return new ApplicationSubmission(requestId, progressToken, kind, call, resolved, delivery, email, message,
                callSubject);
        }
    }
}
