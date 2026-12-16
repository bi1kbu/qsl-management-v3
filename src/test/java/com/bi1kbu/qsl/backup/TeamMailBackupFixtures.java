package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import com.bi1kbu.qsl.teammail.TeamMailMessage;
import com.bi1kbu.qsl.teammail.TeamMailTemplate;
import com.bi1kbu.qsl.teammail.TeamMailText;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.Extension;

final class TeamMailBackupFixtures {
    static final Instant AT = Instant.parse("2026-12-07T01:00:00Z");
    private static final String REQUEST = "af4c0812-912a-4e32-a19f-1845540bb95c";
    private TeamMailBackupFixtures() { }
    static List<Extension> all() { return List.of(template(), message()); }
    static TeamMailTemplate template() {
        var value = new TeamMailTemplate();
        value.setMetadata(RequestIdentity.metadata("sample-team-template"));
        value.setSpec(new TeamMailTemplate.Spec("询址", "致 {{呼号}}", "请提供通信地址。", true,
            "sender", AT, "sender", AT));
        value.setCreationDigest(RequestIdentity.digest("original-template"));
        value.setBusinessRevision(REQUEST);
        return value;
    }
    static TeamMailMessage message() {
        var creator = new Account("sender", AT.minusSeconds(100));
        var value = new TeamMailMessage();
        value.setMetadata(RequestIdentity.metadata(TeamMailText.messageId(creator, REQUEST)));
        var spec = new TeamMailMessage.Spec(creator, REQUEST, null, "recipient@example.test",
            "询问通信地址", "请提供通信地址，谢谢。", "station@example.test", "测试站", AT);
        value.setSpec(new TeamMailMessage.Spec(spec.creator(), spec.requestId(), TeamMailText.requestDigest(spec),
            spec.recipient(), spec.subject(), spec.body(), spec.senderAddress(), spec.senderName(), spec.createdAt()));
        value.setState(TeamMailMessage.State.SUBMITTED_TO_SMTP);
        value.setStartedAt(AT);
        value.setFinishedAt(AT.plusSeconds(1));
        return value;
    }
}
