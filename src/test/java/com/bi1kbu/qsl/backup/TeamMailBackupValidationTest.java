package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.teammail.TeamMailMessage;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class TeamMailBackupValidationTest {
    @Test
    void acceptsSharedTemplateAndFixedMailSnapshotWithoutRequiringAnInstance() {
        assertThatCode(() -> TeamMailBackupFixtures.all().forEach(TeamMailBackupValidation::validate))
            .doesNotThrowAnyException();
    }

    @Test
    void rejectsMailContentChangedAfterItsRequestWasFixed() {
        var message = TeamMailBackupFixtures.message();
        var spec = message.getSpec();
        message.setSpec(new TeamMailMessage.Spec(spec.creator(), spec.requestId(), spec.requestDigest(),
            "different@example.test", spec.subject(), spec.body(), spec.senderAddress(), spec.senderName(), spec.createdAt()));
        assertThatThrownBy(() -> TeamMailBackupValidation.validate(message))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("请求身份");
    }

    @Test
    void rejectsMailMissingTheAccountIdentityNeededForPrivateHistory() {
        var message = TeamMailBackupFixtures.message();
        var spec = message.getSpec();
        message.setSpec(new TeamMailMessage.Spec(new com.bi1kbu.qsl.security.SelfProfileAccounts.Account("sender", null),
            spec.requestId(), spec.requestDigest(), spec.recipient(), spec.subject(), spec.body(),
            spec.senderAddress(), spec.senderName(), spec.createdAt()));
        assertThatThrownBy(() -> TeamMailBackupValidation.validate(message))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("发送人身份");
    }

    @Test
    void interruptedAttemptMustNotCarryAnAcceptedTimestamp() {
        var message = TeamMailBackupFixtures.message();
        message.setState(TeamMailMessage.State.STARTED);
        assertThatThrownBy(() -> TeamMailBackupValidation.validate(message))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("终态结果");
        message.setFinishedAt(null);
        assertThatCode(() -> TeamMailBackupValidation.validate(message)).doesNotThrowAnyException();
    }

    @Test
    void configurationFailureCanBeRetainedWithoutInventingAnSmtpStart() {
        var message = TeamMailBackupFixtures.message();
        message.setState(TeamMailMessage.State.FAILED);
        message.setStartedAt(null);
        message.setFailure("MAIL_CONFIGURATION_UNAVAILABLE");
        assertThatCode(() -> TeamMailBackupValidation.validate(message)).doesNotThrowAnyException();
        message.setState(TeamMailMessage.State.UNKNOWN);
        assertThatThrownBy(() -> TeamMailBackupValidation.validate(message))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("开始时间");
    }

    @Test
    void rejectsMalformedTemplateAndMissingRevisionBeforeRestore() {
        var template = TeamMailBackupFixtures.template();
        var spec = template.getSpec();
        template.setSpec(new com.bi1kbu.qsl.teammail.TeamMailTemplate.Spec(spec.name(), "{{未闭合", spec.body(),
            spec.enabled(), spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        assertThatThrownBy(() -> TeamMailBackupValidation.validate(template))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("模板内容");
        template.setSpec(spec);
        template.setBusinessRevision(null);
        assertThatThrownBy(() -> TeamMailBackupValidation.validate(template))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("修订");
    }
}
