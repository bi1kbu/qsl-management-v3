package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.PostalAddress;
import com.bi1kbu.qsl.reference.ReferenceText;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class BureauProposalModels {
    private BureauProposalModels() { }

    /** Public bureau contact facts, never the applicant's private contact information. */
    public record Details(String name, String country, String recipient, String addressLine1, String addressLine2,
                          String postalCode, String phone, String email, String instructions) {
        static Details validate(Details input) {
            if (input == null) { throw InputText.invalid("须提供新卡片局资料"); }
            var address = PostalAddress.required(input.addressLine1(), input.addressLine2());
            return new Details(InputText.required(input.name(), "卡片局名称", 200),
                PostalAddress.requiredCountry(input.country()),
                InputText.required(input.recipient(), "收件名称", 200),
                address.addressLine1(), address.addressLine2(),
                InputText.optional(input.postalCode(), "邮政编码", 40),
                InputText.optional(input.phone(), "电话", 100), ReferenceText.email(input.email()),
                InputText.optional(input.instructions(), "接收说明", 2000));
        }
    }

    public record ApproveNew(@JsonDeserialize(using = IntegerInput.class) Long version, Details details) { }
    public record ApproveExisting(@JsonDeserialize(using = IntegerInput.class) Long version, String bureauId) { }
    public record Reject(@JsonDeserialize(using = IntegerInput.class) Long version, String reason) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Status(String id, String callsignId, String applicationId, BureauProposal.State state,
                         String bureauId, boolean auditPending) {
        static Status from(BureauProposal value) {
            return new Status(value.getMetadata().getName(), value.getSpec().callsignId(),
                value.getSpec().applicationId(), value.getState(), value.getBureauId(), value.getPendingAudit() != null);
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(Status status, long version, Details details, Instant submittedAt,
                       Details approvedDetails, BureauProposal.Decision decision) {
        static View from(BureauProposal value) {
            return new View(Status.from(value), value.getMetadata().getVersion(), value.getSpec().details(),
                value.getSpec().submittedAt(), value.getCreation() == null ? null : value.getCreation().details(),
                value.getDecision());
        }
    }

    public record Page(List<View> items, int page, int size, long total) { }
}
