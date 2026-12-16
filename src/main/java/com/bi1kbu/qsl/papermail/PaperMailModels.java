package com.bi1kbu.qsl.papermail;

import java.time.Instant;
import java.util.List;
import com.bi1kbu.qsl.api.IntegerInput;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class PaperMailModels {
    private PaperMailModels() { }
    public record SettingsInput(@JsonDeserialize(using = IntegerInput.class) Long version, PaperMailSettings.Policy produced,
                                PaperMailSettings.Policy dispatched, PaperMailSettings.Policy received) { }
    public record SettingsView(Long version, PaperMailSettings.Policy produced,
                               PaperMailSettings.Policy dispatched, PaperMailSettings.Policy received, boolean auditPending) { }
    public record SiteInput(@JsonDeserialize(using = IntegerInput.class) Long version, Boolean autoEnabled) { }
    public record SiteView(Long version, boolean autoEnabled, boolean auditPending) { }
    public record Change(@JsonDeserialize(using = IntegerInput.class) Long version) { }
    public record BatchInput(List<String> ids) { }
    public record BatchItem(String id, PaperMailNotice.State state, String error) { }
    public record BatchResult(List<BatchItem> items, int total, long submitted, long skipped, long failed) { }
    public record TestInput(String requestId, PaperMailEvent.Scene scene, String email) { }
    public record RecoverInput(String sourceId) { }
    public record Page(List<View> items, int page, int size, long total) { }
    public record View(String id, Long version, String callsignId, PaperMailEvent.Scene scene, String sourceId,
                       String senderCallsign, String recipientCallsign, List<String> cardIds, String email,
                       Instant occurredAt, String receivedDate, String receiptUrl, String subject, String body,
                       PaperMailSettings.Policy policy, PaperMailNotice.State state, String failure,
                       Instant startedAt, Instant finishedAt, String createdBy, boolean test,
                       boolean auditPending, boolean canSend, boolean canSkip) { }
}
