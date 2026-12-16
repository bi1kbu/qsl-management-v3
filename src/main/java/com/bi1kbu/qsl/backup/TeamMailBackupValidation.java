package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.teammail.TeamMailMessage;
import com.bi1kbu.qsl.teammail.TeamMailTemplate;
import com.bi1kbu.qsl.teammail.TeamMailText;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.extension.Extension;

/** Validates retained mail identities and submission facts before any restore writes. */
final class TeamMailBackupValidation {
    private TeamMailBackupValidation() { }

    static void validate(Extension value) {
        if (value instanceof TeamMailTemplate template) {
            var spec = template.getSpec();
            require(spec != null && text(spec.name()) && spec.name().length() <= 100
                && spec.name().codePoints().noneMatch(Character::isISOControl)
                && text(spec.createdBy()) && spec.createdAt() != null && text(spec.updatedBy())
                && spec.updatedAt() != null && !spec.updatedAt().isBefore(spec.createdAt())
                && digest(template.getCreationDigest()) && uuid(template.getBusinessRevision()),
                "团队邮件模板缺少名称、修订或维护身份");
            try { TeamMailText.variables(spec.subject(), spec.body()); }
            catch (ResponseStatusException error) { throw invalid("团队邮件模板内容无效"); }
        }
        if (value instanceof TeamMailMessage message) {
            var spec = message.getSpec();
            require(spec != null && spec.creator() != null && text(spec.creator().username())
                && spec.creator().createdAt() != null && spec.createdAt() != null
                && message.getState() != null
                && (message.getStartedAt() == null || !message.getStartedAt().isBefore(spec.createdAt())),
                "团队邮件缺少发送人身份、状态或提交时间");
            try {
                TeamMailText.validateContent(spec.subject(), spec.body());
                TeamMailText.senderName(spec.senderName());
                require(TeamMailText.mailbox(spec.recipient()).equals(spec.recipient())
                    && TeamMailText.mailbox(spec.senderAddress()).equals(spec.senderAddress()), "团队邮件地址无效");
                require(TeamMailText.messageId(spec.creator(), spec.requestId()).equals(value.getMetadata().getName())
                    && TeamMailText.requestDigest(spec).equals(spec.requestDigest()), "团队邮件请求身份与内容不一致");
            } catch (ResponseStatusException error) { throw invalid("团队邮件内容或请求身份无效"); }
            require(message.getFinishedAt() == null || !message.getFinishedAt().isBefore(spec.createdAt())
                && (message.getStartedAt() == null || !message.getFinishedAt().isBefore(message.getStartedAt())),
                "团队邮件结束时间早于开始时间");
            switch (message.getState()) {
                case STARTED -> require(message.getStartedAt() != null && message.getFinishedAt() == null && message.getFailure() == null,
                    "提交中的团队邮件包含终态结果");
                case SUBMITTED_TO_SMTP -> require(message.getStartedAt() != null && message.getFinishedAt() != null && message.getFailure() == null,
                    "团队邮件接受结果缺少时间或包含失败事实");
                case FAILED -> require(message.getFinishedAt() != null && text(message.getFailure()),
                    "团队邮件失败结果缺少时间或原因");
                case UNKNOWN -> require(message.getStartedAt() != null, "结果未知的团队邮件缺少提交开始时间");
            }
        }
    }

    private static boolean text(String value) { return value != null && !value.isBlank(); }
    private static boolean digest(String value) { return value != null && value.matches("[0-9a-f]{64}"); }
    private static boolean uuid(String value) {
        if (value == null) { return false; }
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException error) { return false; }
    }
    private static void require(boolean valid, String message) { if (!valid) { throw invalid(message); } }
    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
