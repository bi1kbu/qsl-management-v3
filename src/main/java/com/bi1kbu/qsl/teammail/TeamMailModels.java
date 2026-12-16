package com.bi1kbu.qsl.teammail;

import com.bi1kbu.qsl.api.IntegerInput;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class TeamMailModels {
    private TeamMailModels() { }
    public record Capabilities(boolean canManageTemplates, boolean canViewAllRecords, String actorKey) { }
    public record Page<T>(List<T> items, int page, int size, long total) { }
    public record TemplateInput(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                                String businessRevision, String name, String subject, String body, Boolean enabled) { }
    public record TemplateView(String id, Long version, String businessRevision, String name, String subject, String body,
                               boolean enabled, List<String> variables, String createdBy, Instant createdAt,
                               String updatedBy, Instant updatedAt, boolean auditPending) { }
    public record Recipient(String profileId, String callsign, String email) { }
    public record PreviewInput(String recipient, String subject, String body, Map<String, String> variables) { }
    public record Preview(String recipient, String subject, String body, String senderAddress,
                          String senderName, String previewDigest) { }
    /** Subject and body are the final previewed text, never reinterpreted as template syntax. */
    public record SendInput(String requestId, String recipient, String subject, String body,
                            String senderAddress, String senderName, String previewDigest) { }
    public record MessageSummary(String id, String requestId, String recipient, String subject,
                                 String senderAddress, String senderName, TeamMailMessage.State state,
                                 String failure, String createdBy, Instant createdAt, Instant startedAt,
                                 Instant finishedAt, boolean auditPending) { }
    public record MessageView(String id, String requestId, String recipient, String subject, String body,
                              String senderAddress, String senderName, TeamMailMessage.State state,
                              String failure, String createdBy, Instant createdAt, Instant startedAt,
                              Instant finishedAt, boolean auditPending) { }
}
