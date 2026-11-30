package com.bi1kbu.qsl.eqsl.send;

import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.card.CardImageService.ImageView;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class EqslSendModels {
    private EqslSendModels() { }
    public record Build(String requestId, String imageTemplateId, List<String> qsoIds) { }
    public record CardSelection(String cardId, @JsonDeserialize(using = IntegerInput.class) Long version, String businessRevision,
                                String recipientAddress, Boolean confirmDuplicateRisk) { }
    public record Send(String requestId, String mailTemplateId, List<CardSelection> items) { }
    public record Version(@JsonDeserialize(using = IntegerInput.class) Long version, String businessRevision) { }
    public record Confirm(@JsonDeserialize(using = IntegerInput.class) Long version, String businessRevision,
                          @JsonDeserialize(contentUsing = IntegerInput.class) List<Long> selectedItemNumbers) { }
    public record Resend(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version, String businessRevision,
                         String mailTemplateId, String recipientAddress, Boolean confirmDuplicateRisk) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record QsoSummary(String qsoId, String stationCallsign, String call, String qsoDate, String timeOn,
                             String band, String mode, String freq) {
        public static QsoSummary from(EqslCard.QsoSnapshot qso) {
            var data = qso.data();
            return new QsoSummary(qso.qsoId(), data.stationCallsign(), data.call(), data.qsoDate(), data.timeOn(), data.band(), data.mode(), data.freq());
        }
    }
    public record Counts(int total, int waiting, int generated, int sending, int accepted, int failed, int unknown, int skipped) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record TaskView(String taskId, String callsignId, Long version, String businessRevision, EqslSendTask.State state,
                           String reason, String createdBy, Instant createdAt, String runner, Instant confirmedAt, Counts counts,
                           boolean auditPending, boolean canConfirm, boolean canContinue, boolean canPause, boolean canCancel,
                           EqslSendTask.Kind kind) { }
    public record Tasks(List<TaskView> items, int page, int size, long total) { }
    public record PendingBuild(String taskId, EqslSendTask.State state) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ItemView(int number, QsoSummary qso, String recipientAddress, String subject, String body,
                           List<String> missingFields, String imageTemplateName, String mailTemplateName,
                           EqslSendItem.State state, String reason, String cardId, String attemptId, ImageView image) { }
    public record Items(List<ItemView> items, int page, int size, long total) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AttemptView(String attemptId, String taskId, int itemNumber, String cardSnapshotId, EqslSendAttempt.State state,
                              String recipientAddress, String subject, String body, String senderAddress, String senderDisplayName,
                              Instant startedAt, Instant completedAt, Instant acceptedAt, Integer smtpCode, String reason,
                              boolean closeFailed, ImageView image, String actor) { }
}
