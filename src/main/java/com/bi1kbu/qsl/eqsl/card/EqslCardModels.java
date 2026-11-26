package com.bi1kbu.qsl.eqsl.card;

import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.card.CardImageService.ImageView;
import com.bi1kbu.qsl.eqsl.send.EqslSendModels;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateModels;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class EqslCardModels {
    private EqslCardModels() { }
    public record Void(@JsonDeserialize(using = IntegerInput.class) Long version, String businessRevision, String reason) { }
    public record Rebuild(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                          String businessRevision, String imageTemplateId) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record SnapshotView(String snapshotId, String imageTemplateId, String imageTemplateName,
                                String imageTemplateRevision, EqslTemplateModels.Layout layout, ImageView image) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CardView(String cardId, String callsignId, Long version, String businessRevision, String deliveryForm,
                           EqslSendModels.QsoSummary qso, SnapshotView currentSnapshot, boolean voided, String voidReason,
                           String voidedBy, Instant voidedAt, String createdBy, Instant createdAt, boolean auditPending,
                           List<EqslSendModels.AttemptView> attempts, boolean canRebuild, boolean canSend, boolean canVoid,
                           String suggestedRecipientAddress) { }
}
