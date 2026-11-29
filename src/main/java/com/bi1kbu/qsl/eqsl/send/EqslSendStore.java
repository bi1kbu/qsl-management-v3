package com.bi1kbu.qsl.eqsl.send;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Task receipts are durable before side effects; terminal attempt content is never rewritten. Caller holds EqslOperations. */
@Component
public class EqslSendStore {
    private final ReactiveExtensionClient client;
    private final EqslOperations operations;
    private final AuditWriter audit;
    public EqslSendStore(ReactiveExtensionClient client, EqslOperations operations, AuditWriter audit) {
        this.client = client; this.operations = operations; this.audit = audit;
    }
    public Mono<EqslSendItem> item(String taskId, int number) { return client.fetch(EqslSendItem.class, itemId(taskId, number)); }
    public Mono<EqslSendAttempt> attempt(String taskId, int number) { return client.fetch(EqslSendAttempt.class, attemptId(taskId, number)); }

    public Mono<EqslSendItem> saveItem(EqslSendTask task, int number, EqslSendItem.State state, String cardId, String attemptId, String reason) {
        return item(task.getMetadata().getName(), number).flatMap(existing -> {
            if (existing.terminal()) { return flush(existing); }
            return flush(existing).flatMap(value -> {
                if (value.getState() == state && Objects.equals(value.getCardId(), cardId)
                    && Objects.equals(value.getAttemptId(), attemptId) && Objects.equals(value.getReason(), reason)) {
                    return Mono.just(value);
                }
                String before = value.getState().name();
                value.setState(state); value.setCardId(cardId); value.setAttemptId(attemptId); value.setReason(reason);
                value.setPendingAudit(itemEvent(task, value, before));
                return operations.write(client.update(value)).flatMap(this::flush);
            });
        }).switchIfEmpty(Mono.defer(() -> {
            var value = new EqslSendItem(); value.setMetadata(RequestIdentity.metadata(itemId(task.getMetadata().getName(), number)));
            value.setSpec(new EqslSendItem.Spec(task.getSpec().callsignId(), task.getMetadata().getName(), number));
            value.setState(state); value.setCardId(cardId); value.setAttemptId(attemptId); value.setReason(reason);
            value.setPendingAudit(itemEvent(task, value, null));
            return operations.write(client.create(value)).flatMap(this::flush);
        }));
    }

    public Mono<EqslSendAttempt> createAttempt(EqslSendAttempt attempt) {
        return operations.write(client.create(attempt)).flatMap(this::flush);
    }
    public Mono<EqslSendAttempt> finish(EqslSendAttempt attempt, EqslSmtpSender.Result result) {
        if (attempt.getState() != EqslSendAttempt.State.SENDING) { return flush(attempt); }
        attempt.setState(EqslSendAttempt.State.valueOf(result.outcome().name()));
        attempt.setCompletedAt(Instant.now()); attempt.setAcceptedAt(result.acceptedAt());
        attempt.setSmtpCode(result.smtpCode()); attempt.setCloseFailed(result.closeFailed());
        attempt.setReason(switch (result.reason()) {
            case SERVER_ACCEPTED -> "SMTP 服务器已明确接受；不表示收件人已收到";
            case PREPARATION_FAILED -> "邮件准备失败，尚未发送";
            case CONNECTION_FAILED -> "SMTP 连接或认证失败，尚未提交邮件";
            case SMTP_REJECTED -> "SMTP 服务器明确拒绝本封邮件";
            case SEND_OUTCOME_UNKNOWN -> "发送期间未取得明确结果；重发前须确认可能重复的风险";
        });
        attempt.setPendingAudit(attemptEvent(attempt, "SEND_RESULT", "result", "SENDING", attempt.getState().name()));
        return operations.write(client.update(attempt)).flatMap(this::flush);
    }
    public Mono<EqslSendAttempt> interrupted(EqslSendAttempt attempt) {
        if (attempt.getState() != EqslSendAttempt.State.SENDING) { return flush(attempt); }
        return flush(attempt).flatMap(value -> {
            value.setState(EqslSendAttempt.State.UNKNOWN); value.setCompletedAt(Instant.now());
            value.setReason("进程或恢复中断，无法确认 SMTP 接受结果；未自动重发");
            value.setPendingAudit(attemptEvent(value, "SEND_INTERRUPTED", "interrupted", "SENDING", "UNKNOWN"));
            return operations.write(client.update(value)).flatMap(this::flush);
        });
    }
    public Mono<EqslSendItem> reconcile(EqslSendTask task, EqslSendAttempt attempt) {
        return flush(attempt).flatMap(value -> saveItem(task, value.getSpec().itemNumber(),
            EqslSendItem.State.valueOf(value.getState().name()), value.getSpec().cardId(), value.getMetadata().getName(), value.getReason()));
    }

    public Mono<EqslSendTask> createTask(EqslSendTask task) { return operations.write(client.create(task)).flatMap(this::flush); }
    public Mono<EqslSendTask> updateTask(EqslSendTask task) { return operations.write(client.update(task)).flatMap(this::flush); }

    public Mono<EqslSendTask> flush(EqslSendTask value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null); return operations.write(client.update(value));
        })).onErrorMap(error -> auditFailure());
    }
    public Mono<EqslSendItem> flush(EqslSendItem value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null); return operations.write(client.update(value));
        })).onErrorMap(error -> auditFailure());
    }
    public Mono<EqslSendAttempt> flush(EqslSendAttempt value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null); return operations.write(client.update(value));
        })).onErrorMap(error -> auditFailure());
    }

    public static String itemId(String taskId, int number) { return "eqsl-item-" + stable(taskId + ":" + number); }
    public static String attemptId(String taskId, int number) { return "eqsl-attempt-" + stable(taskId + ":" + number); }
    public static String cardId(String taskId, int number) { return "eqsl-card-" + stable(taskId + ":" + number); }
    public static String snapshotId(String taskId, int number) { return "eqsl-snapshot-" + stable(taskId + ":" + number); }
    private static UUID stable(String text) { return UUID.nameUUIDFromBytes(text.getBytes(StandardCharsets.UTF_8)); }
    public static AuditEvent taskEvent(EqslSendTask task, String actor, String action, String suffix, String before) {
        var changes = new ArrayList<AuditEvent.Change>();
        changes.add(new AuditEvent.Change("state", before, task.getState().name()));
        if ("CONFIRM".equals(action) && task.getSelectedItemNumbers() != null) {
            changes.add(new AuditEvent.Change("selectedItemNumbers", null, task.getSelectedItemNumbers().toString()));
        }
        return new AuditEvent(task.getMetadata().getName() + ":" + suffix, Instant.now(), actor, task.getSpec().callsignId(),
            "EqslSendTask", task.getMetadata().getName(), action, changes);
    }
    public static AuditEvent attemptEvent(EqslSendAttempt attempt, String action, String suffix, String before, String after) {
        return new AuditEvent(attempt.getMetadata().getName() + ":" + suffix, Instant.now(), attempt.getSpec().actor(), attempt.getSpec().callsignId(),
            "EqslSendAttempt", attempt.getMetadata().getName(), action, List.of(new AuditEvent.Change("state", before, after)));
    }
    private static AuditEvent itemEvent(EqslSendTask task, EqslSendItem item, String before) {
        return new AuditEvent(item.getMetadata().getName() + ":" + item.getState(), Instant.now(),
            task.getRunner() == null ? task.getSpec().createdBy() : task.getRunner(), task.getSpec().callsignId(), "EqslSendItem",
            item.getMetadata().getName(), "ITEM_RESULT", List.of(new AuditEvent.Change("state", before, item.getState().name())));
    }
    private static ResponseStatusException auditFailure() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "电子卡任务或发送结果已保存，审计待补；请补记原任务，不要重复发信");
    }
}
