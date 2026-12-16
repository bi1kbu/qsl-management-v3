package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.papermail.PaperMailEvent;
import com.bi1kbu.qsl.papermail.PaperMailNotice;
import com.bi1kbu.qsl.papermail.PaperMailSettings;
import com.bi1kbu.qsl.papermail.PaperMailSiteSettings;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.Extension;

final class PaperMailBackupFixtures {
    static PaperMailNotice notice(String scope) {
        var value = new PaperMailNotice();
        value.setMetadata(RequestIdentity.metadata("sample"));
        value.setSpec(new PaperMailNotice.Spec(new PaperMailEvent("event", scope,
            PaperMailEvent.Scene.PRODUCED, "card", "BI1KBU", "BG1ABC", List.of("card"),
            "test@example.com", Instant.EPOCH, null, null, null, "source-session"),
            PaperMailSettings.Policy.MANUAL, "测试标题", "测试正文", null, "actor", Instant.EPOCH, true));
        value.setState(PaperMailNotice.State.WAITING);
        return value;
    }
    static PaperMailNotice receivedNotice(String scope, String number) {
        var value = notice(scope);
        var original = value.getSpec();
        var event = new PaperMailEvent("received-event", scope, PaperMailEvent.Scene.RECEIVED,
            "received", "BI1KBU", "BG1ABC", List.of(), "test@example.com", Instant.EPOCH,
            "2026-12-06", number, null, PaperMailEvent.currentSession());
        value.setSpec(new PaperMailNotice.Spec(event, original.policy(), original.subject(), original.body(),
            null, original.createdBy(), original.createdAt(), false));
        return value;
    }
    static PaperMailSettings settings(String scope) {
        var value = new PaperMailSettings();
        value.setMetadata(RequestIdentity.metadata(PaperMailSettings.idFor(scope)));
        value.setSpec(new PaperMailSettings.Spec(scope, PaperMailSettings.Policy.MANUAL,
            PaperMailSettings.Policy.AUTO_SEND, PaperMailSettings.Policy.AUTO_SKIP, "actor", Instant.EPOCH));
        return value;
    }
    static PaperMailSiteSettings site() {
        var value = new PaperMailSiteSettings();
        value.setMetadata(RequestIdentity.metadata(PaperMailSiteSettings.ID));
        value.setSpec(new PaperMailSiteSettings.Spec(true, "actor", Instant.EPOCH));
        return value;
    }
    static List<Extension> all(String scope) { return List.of(notice(scope), settings(scope), site()); }
}
