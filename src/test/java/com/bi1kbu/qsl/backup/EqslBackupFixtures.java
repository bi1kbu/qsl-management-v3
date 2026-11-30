package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplate;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplateText;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettings;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettingsModels;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.bi1kbu.qsl.eqsl.send.EqslSendItem;
import com.bi1kbu.qsl.eqsl.send.EqslSendTask;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import run.halo.app.extension.Extension;

final class EqslBackupFixtures {
    static final String HASH = "a".repeat(64);
    final Qso qso = new Qso();
    final EqslTemplate image;
    final EqslMailTemplate mail = new EqslMailTemplate();
    final QrzSettings qrz = new QrzSettings();
    final EqslCard card = new EqslCard();
    final EqslSendTask task = new EqslSendTask();
    final EqslSendItem item = new EqslSendItem();
    final EqslSendAttempt attempt = new EqslSendAttempt();

    EqslBackupFixtures(String scope, String id) {
        image = BackupInventoryTest.template(scope);
        for (Extension value : all()) { value.setMetadata(RequestIdentity.metadata(id)); value.getMetadata().setVersion(1L); }
        qso.setSpec(new Qso.Spec(scope, "activity", new QsoFields(LocalDate.of(2026, 1, 1), "120000", "AA1AA", "BB2BB",
            "SSB", "20m", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null),
            "actor", Instant.EPOCH, "actor", Instant.EPOCH));
        qso.setBusinessRevision("qso-revision");
        image.setImage(new CardImage("missing-original", "/upload/original.png"));
        image.setRetainedImages(List.of()); image.setPendingAudit(null);
        var imageSnapshot = new EqslTemplate.Snapshot(id, image.getBusinessRevision(), image.getSpec().name(), image.getSpec().layout(), image.getImage());
        mail.setSpec(new EqslMailTemplate.Spec(scope, "邮件", true, "QSL {{call}}", "UTC {{qsoDate}}", "actor", Instant.EPOCH, "actor", Instant.EPOCH));
        mail.setBusinessRevision("mail-revision");
        var mailSnapshot = new EqslMailTemplate.Snapshot(id, mail.getBusinessRevision(), "邮件", mail.getSpec().subject(), mail.getSpec().body());
        qrz.setSpec(new QrzSettings.Spec(scope, QrzSettingsModels.Method.WEB, "xml-secret-reference", "web-secret-reference", "actor", Instant.EPOCH, null));
        qrz.setBusinessRevision("settings-revision");
        var qsoSnapshot = new EqslCard.QsoSnapshot(id, qso.getBusinessRevision(), ApiModels.QsoView.from(qso));
        var png = new EqslCard.Png(new CardImage("generated", "/upload/generated.png"), HASH, 100);
        var snapshot = new EqslCard.Snapshot("snapshot-1", "snapshot-digest", qsoSnapshot, imageSnapshot, png, "actor", Instant.EPOCH);
        card.setSpec(new EqslCard.Spec(scope, id, "actor", Instant.EPOCH)); card.setBusinessRevision("card-revision"); card.setCurrentSnapshot(snapshot);
        var rendered = EqslMailTemplateText.render(mailSnapshot.subject(), mailSnapshot.body(), qsoSnapshot.data());
        var plan = new EqslSendTask.Plan(1, qsoSnapshot, imageSnapshot, mailSnapshot, "radio@example.test", rendered.subject(),
            rendered.body(), rendered.missingFields(), null, null, false);
        task.setSpec(new EqslSendTask.Spec(scope, "task-digest", List.of(plan), "actor", Instant.EPOCH)); task.setBusinessRevision("task-revision");
        item.setSpec(new EqslSendItem.Spec(scope, id, 1)); item.setState(EqslSendItem.State.GENERATED); item.setCardId(id);
        attempt.setSpec(new EqslSendAttempt.Spec(scope, id, id, 1, snapshot, mailSnapshot, plan.recipientAddress(),
            plan.subject(), plan.body(), "sender@example.test", "Station", "actor", Instant.EPOCH));
    }
    List<Extension> all() { return List.of(qso, image, mail, qrz, card, task, item, attempt); }
}
