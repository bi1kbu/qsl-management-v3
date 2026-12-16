package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.papermail.PaperMailNotice;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class PaperMailBackupValidationTest {
    @Test
    void validatesTheSavedSwitchPoliciesAndTestNoticeWithoutInventingABusinessSource() {
        var validation = new PaperMailBackupValidation();
        PaperMailBackupFixtures.all("scope").forEach(validation::accept);
        validation.finish(Set.of("scope"));
    }

    @Test
    void rejectsCrossInstanceSettingsAndNotificationsBeforeRestore() {
        var validation = new PaperMailBackupValidation();
        PaperMailBackupFixtures.all("scope").forEach(validation::accept);
        assertThatThrownBy(() -> validation.finish(Set.of("other")))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("所属呼号实例");
    }

    @Test
    void normalNotificationRequiresItsBusinessSourceInTheSameBackup() {
        var notice = PaperMailBackupFixtures.notice("scope");
        var spec = notice.getSpec();
        notice.setSpec(new PaperMailNotice.Spec(spec.event(), spec.policy(), spec.subject(), spec.body(),
            spec.receiptUrl(), spec.createdBy(), spec.createdAt(), false));
        var validation = new PaperMailBackupValidation();
        validation.accept(notice);
        assertThatThrownBy(() -> validation.finish(Set.of("scope")))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("业务来源缺失");
    }

    @Test
    void normalNotificationAcceptsItsOwnSourceButRejectsAnotherInstance() {
        var notice = PaperMailBackupFixtures.notice("scope");
        var original = notice.getSpec();
        var event = new com.bi1kbu.qsl.papermail.PaperMailEvent("received", "scope",
            com.bi1kbu.qsl.papermail.PaperMailEvent.Scene.RECEIVED, "received", "BI1KBU", "BG1ABC",
            java.util.List.of(), "test@example.com", Instant.EPOCH, "2026-12-06", "R-000001", null, "source-session");
        notice.setSpec(new PaperMailNotice.Spec(event, original.policy(), original.subject(), original.body(),
            null, original.createdBy(), original.createdAt(), false));
        var source = new com.bi1kbu.qsl.received.ReceivedItem();
        source.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata("received"));
        source.setSpec(new com.bi1kbu.qsl.received.ReceivedItem.Spec("other", 1L, null,
            "actor", Instant.EPOCH, "actor", Instant.EPOCH));
        var validation = new PaperMailBackupValidation();
        validation.accept(source);
        validation.accept(notice);
        assertThatThrownBy(() -> validation.finish(Set.of("scope", "other")))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("所属实例不一致");

        source.setSpec(new com.bi1kbu.qsl.received.ReceivedItem.Spec("scope", 1L, null,
            "actor", Instant.EPOCH, "actor", Instant.EPOCH));
        var matching = new PaperMailBackupValidation();
        matching.accept(source);
        matching.accept(notice);
        matching.finish(Set.of("scope", "other"));
    }

    @Test
    void rejectsReceivedNoticeWhosePublicNumberDoesNotMatchItsSource() {
        var source = new com.bi1kbu.qsl.received.ReceivedItem();
        source.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata("received"));
        source.setSpec(new com.bi1kbu.qsl.received.ReceivedItem.Spec("scope", 7L, null,
            "actor", Instant.EPOCH, "actor", Instant.EPOCH));
        var validation = new PaperMailBackupValidation();
        validation.accept(source);
        validation.accept(PaperMailBackupFixtures.receivedNotice("scope", "R-000008"));
        assertThatThrownBy(() -> validation.finish(Set.of("scope")))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("收卡邮件编号与收到实物编号不一致");
    }

    @Test
    void rejectsUnmaterializedReceivedEventWithTheWrongPublicNumber() {
        var source = new com.bi1kbu.qsl.received.ReceivedItem();
        source.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata("received"));
        source.setSpec(new com.bi1kbu.qsl.received.ReceivedItem.Spec("scope", 7L, null,
            "actor", Instant.EPOCH, "actor", Instant.EPOCH));
        source.setPaperMailEvent(PaperMailBackupFixtures.receivedNotice("scope", "R-000008").getSpec().event());
        var validation = new PaperMailBackupValidation();
        assertThatThrownBy(() -> validation.accept(source))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("收卡邮件事件编号与收到实物编号不一致");
    }

    @Test
    void submittedMailCannotBeRestoredAsWaitingWithExistingSubmissionFacts() {
        var notice = PaperMailBackupFixtures.notice("scope");
        notice.setStartedAt(Instant.EPOCH);
        var validation = new PaperMailBackupValidation();
        assertThatThrownBy(() -> validation.accept(notice))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("待发送纸卡邮件包含发送结果");
    }
}
