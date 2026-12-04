package com.bi1kbu.qsl.eqsl.send;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.infra.utils.JsonUtils;

class EqslSendStoreTest extends EqslSendFixture {
    @Test void acceptedResultSurvivesAuditFailureAndRetryCannotReplaceItWithFailure() {
        var task = task("result-audit", 1, true); var sending = attempt(task, 1, EqslSendAttempt.State.SENDING);
        auditFails = true;
        assertThatThrownBy(() -> store.finish(sending, new EqslSmtpSender.Result(EqslSmtpSender.Outcome.ACCEPTED,
            EqslSmtpSender.Reason.SERVER_ACCEPTED, null, NOW, true)).block()).isInstanceOf(ResponseStatusException.class);
        var persisted = store.attempt("result-audit", 1).block();
        assertThat(persisted.getState()).isEqualTo(EqslSendAttempt.State.ACCEPTED);
        assertThat(persisted.getPendingAudit()).isNotNull(); assertThat(persisted.getCloseFailed()).isTrue();
        auditFails = false;
        var recovered = store.finish(persisted, new EqslSmtpSender.Result(EqslSmtpSender.Outcome.FAILED,
            EqslSmtpSender.Reason.CONNECTION_FAILED, null, null, false)).block();
        assertThat(recovered.getState()).isEqualTo(EqslSendAttempt.State.ACCEPTED);
        assertThat(recovered.getReason()).isEqualTo("已成功提交到SMTP邮件服务器");
        assertThat(recovered.getAcceptedAt()).isEqualTo(NOW); assertThat(recovered.getCloseFailed()).isTrue();
        assertThat(recovered.getPendingAudit()).isNull();
        assertThat(recovered.getSpec()).isEqualTo(sending.getSpec()); assertThat(events).hasSize(1);
    }

    @Test void staleSendingIntentRecoveryPreservesOriginalSnapshotAndDoesNotClaimFailure() {
        var task = task("old-intent", 1, true); var sending = attempt(task, 1, EqslSendAttempt.State.SENDING);
        sending.setPendingAudit(EqslSendStore.attemptEvent(sending, "SEND_BEGIN", "begin", null, "SENDING"));
        objects.put(sending.getMetadata().getName(), copy(sending));
        var recovered = store.interrupted(sending).block();
        assertThat(recovered.getState()).isEqualTo(EqslSendAttempt.State.UNKNOWN);
        assertThat(recovered.getSpec()).isEqualTo(sending.getSpec()); assertThat(recovered.getAcceptedAt()).isNull();
        String once = JsonUtils.objectToJson(recovered);
        assertThat(JsonUtils.objectToJson(store.interrupted(recovered).block())).isEqualTo(once); assertThat(events).hasSize(2);
    }

    @Test void repeatedNonterminalReceiptDoesNotWriteOrGenerateDifferentAuditWithSameId() {
        var task = task("repeat", 1, true);
        var first = store.saveItem(task, 1, EqslSendItem.State.GENERATED, "card-1", null, null).block();
        var same = store.saveItem(task, 1, EqslSendItem.State.GENERATED, "card-1", null, null).block();
        assertThat(same.getMetadata().getVersion()).isEqualTo(first.getMetadata().getVersion());
        assertThat(events).hasSize(1);
        var accepted = store.saveItem(task, 1, EqslSendItem.State.ACCEPTED, "card-1", "attempt", "accepted").block();
        var replay = store.saveItem(task, 1, EqslSendItem.State.GENERATED, "different", null, null).block();
        assertThat(JsonUtils.objectToJson(replay)).isEqualTo(JsonUtils.objectToJson(accepted));
    }
}
