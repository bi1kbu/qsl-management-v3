package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationSiteSettings;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.bulkfill.FillTask;
import com.bi1kbu.qsl.callsign.CallsignGrant;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.SharedContestPreset;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.importlog.ImportBatch;
import com.bi1kbu.qsl.printing.PrintConfiguration;
import com.bi1kbu.qsl.printing.PrintTemplateBinding;
import com.bi1kbu.qsl.received.ReceivedImage;
import com.bi1kbu.qsl.received.ReceivedItem;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import run.halo.app.extension.GVK;

class BackupCatalogTest {
    @TempDir java.nio.file.Path temp;

    @Test
    void kindsAreUniqueAndMatchHaloSchemes() {
        assertThat(BackupCatalog.types()).hasSize(53).doesNotHaveDuplicates();
        assertThat(BackupCatalog.businessTypes()).hasSize(50).contains(com.bi1kbu.qsl.papermail.PaperMailNotice.class,
            com.bi1kbu.qsl.teammail.TeamMailMessage.class, com.bi1kbu.qsl.teammail.TeamMailTemplate.class,
            com.bi1kbu.qsl.papermail.PaperMailSettings.class, com.bi1kbu.qsl.papermail.PaperMailSiteSettings.class,
            com.bi1kbu.qsl.eyeball.EyeballActivity.class, PrintConfiguration.class, PrintTemplateBinding.class, EqslTemplate.class,
            SharedContestPreset.class, com.bi1kbu.qsl.reference.EquipmentBrand.class).doesNotContain(
            com.bi1kbu.qsl.migration.V2MigrationJob.class, com.bi1kbu.qsl.migration.V2MigrationItem.class,
            com.bi1kbu.qsl.migration.V2MigrationSourceRecord.class);
        assertThat(BackupJob.class.getAnnotation(GVK.class).group()).isEqualTo("qsl-management-v3.bi1kbu.com");
        for (var type : BackupCatalog.types()) {
            assertThat(type.getAnnotation(GVK.class).group()).as(type.getSimpleName())
                .isEqualTo("qsl-management-v3.bi1kbu.com");
            String kind = BackupCatalog.kind(type);
            assertThat(type.getAnnotation(GVK.class).kind()).isEqualTo(kind);
            assertThat(BackupCatalog.byKind(kind)).isEqualTo(type);
        }
        assertThat(BackupCatalog.kind(FillTask.class)).isEqualTo("QsoFillTask");
        assertThat(BackupCatalog.byKind("QsoFillTask")).isEqualTo(FillTask.class);
        assertThatThrownBy(() -> BackupCatalog.byKind("FillTask")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCatalog.byKind("CardBatch")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCatalog.byKind("BackupJob"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void gathersCurrentAndHistoricalAttachmentReferences() {
        var design = new CardDesign();
        design.setImage(new CardImage("current", "/a"));
        design.setBackImage(new CardImage("reverse", "/c"));
        design.setRetainedImages(List.of(new CardImage("old", "/b"), new CardImage("current", "/a")));
        assertThat(BackupCatalog.collectAttachmentNames(design)).containsExactlyInAnyOrder("current", "old", "reverse");
        var snapshot = new com.bi1kbu.qsl.card.Card();
        snapshot.setImage(design.displayImage());
        snapshot.setPrintImage(design.printImage());
        assertThat(BackupCatalog.collectAttachmentNames(snapshot)).containsExactlyInAnyOrder("current", "reverse");
        var template = new EqslTemplate();
        template.setImage(new CardImage("current", "/a"));
        template.setRetainedImages(List.of(new CardImage("old", "/b"), new CardImage("current", "/a")));
        assertThat(BackupCatalog.collectAttachmentNames(template)).containsExactlyInAnyOrder("current", "old");
        var card = new Card();
        card.setImage(new CardImage("card", "/c"));
        assertThat(BackupCatalog.collectAttachmentNames(card)).containsExactly("card");
        var received = new ReceivedItem();
        received.setImages(List.of(new ReceivedImage("now", "/d", "d", ReceivedImage.Side.FRONT, null)));
        received.setImageHistory(List.of(new ReceivedImage("past", "/e", "e", ReceivedImage.Side.BACK, null)));
        assertThat(BackupCatalog.collectAttachmentNames(received)).containsExactlyInAnyOrder("now", "past");
        var task = new CardBuildTask();
        var original = new CardBuildTask.StockSnapshot(new CardBuildTask.DesignSnapshot(
            "design", "revision-1", "name", new CardDesign.Usages(true, false, false), 1, new CardImage("plan", "/p")), null);
        var adopted = new CardBuildTask.StockSnapshot(new CardBuildTask.DesignSnapshot(
            "design", "revision-2", "name", new CardDesign.Usages(true, false, false), 1, new CardImage("adopted", "/q")), null);
        task.setSpec(new CardBuildTask.Spec("id", "design", CardBuildTask.Scope.SELECTED, null,
            "digest", List.of(), original, "creator", Instant.EPOCH, Instant.EPOCH));
        task.setAdoptedStock(adopted);
        assertThat(BackupCatalog.collectAttachmentNames(task)).containsExactlyInAnyOrder("plan", "adopted");
        var batch = new ImportBatch();
        batch.setSpec(new ImportBatch.Spec("i", "source", "sha", "file", "actor", Instant.EPOCH));
        assertThat(BackupCatalog.collectAttachmentNames(batch)).containsExactly("source");
    }

    @Test
    void previewImagesRemainBackupDependenciesBeforeAnyCardHasBeenWritten() {
        var job = new com.bi1kbu.qsl.migration.V2MigrationJob();
        assertThat(BackupCatalog.collectAttachmentNames(job)).isEmpty();
        String hash = "a".repeat(64);
        job.setAttachments(new com.bi1kbu.qsl.migration.V2MigrationAttachments.Snapshot(
            java.util.Map.of("old-design", new CardImage("original", "/upload/original.png")),
            List.of(new com.bi1kbu.qsl.migration.V2MigrationAttachments.FileCheck("original", "owner",
                "local", "image/png", "/upload/original.png", "original.png", 1, hash, hash, hash))));
        assertThat(BackupCatalog.collectAttachmentNames(job)).containsExactly("original");
    }

    @Test
    void globalSelectionPendingAuditAndOriginalCreationFactSurviveBackupSerialization() throws Exception {
        var setting = new ApplicationSiteSettings();
        setting.setMetadata(RequestIdentity.metadata(ApplicationSiteSettings.NAME));
        setting.setSpec(new ApplicationSiteSettings.Spec("instance", "admin", Instant.EPOCH));
        setting.setPendingAudit(new AuditEvent("site-update", Instant.EPOCH, "admin", null,
            "ApplicationSiteSettings", ApplicationSiteSettings.NAME, "UPDATE", List.of(
                new AuditEvent.Change("defaultCallsignId", null, "instance"))));
        BackupJson.write(temp.resolve("site.json"), setting);
        var restored = BackupJson.read(temp.resolve("site.json"), ApplicationSiteSettings.class);
        assertThat(restored.getSpec()).isEqualTo(setting.getSpec());
        assertThat(restored.getPendingAudit()).isEqualTo(setting.getPendingAudit());
        assertThat(BackupCatalog.byKind("ApplicationSiteSettings")).isEqualTo(ApplicationSiteSettings.class);
        assertThat(BackupCatalog.currentAccountBindings(setting)).isEmpty();

        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata("instance"));
        instance.setCreatedBySuperuser(true);
        BackupJson.write(temp.resolve("instance.json"), instance);
        assertThat(BackupJson.read(temp.resolve("instance.json"), CallsignInstance.class).getCreatedBySuperuser()).isTrue();
        instance.setCreatedBySuperuser(null);
        BackupJson.write(temp.resolve("unknown.json"), instance);
        assertThat(BackupJson.read(temp.resolve("unknown.json"), CallsignInstance.class).getCreatedBySuperuser()).isNull();
    }

    @Test
    void accountReferencesAreLimitedToOwnerAndActiveGrantAndPreserveUnknownIdentity() {
        var instance = new CallsignInstance();
        instance.setSpec(new CallsignInstance.Spec("A", "owner", "activity", true, false,
            "creator", Instant.EPOCH, "editor", Instant.EPOCH, null, 0));
        assertThat(BackupCatalog.currentAccountBindings(instance))
            .containsExactly(new BackupCatalog.AccountBinding("owner", null));
        var grant = new CallsignGrant();
        grant.setSpec(grantSpec(true));
        assertThat(BackupCatalog.currentAccountBindings(grant))
            .containsExactly(new BackupCatalog.AccountBinding("user", Instant.EPOCH));
        grant.setSpec(grantSpec(false));
        assertThat(BackupCatalog.currentAccountBindings(grant)).isEmpty();
    }

    private static CallsignGrant.Spec grantSpec(boolean active) {
        return new CallsignGrant.Spec("id", "user", Instant.EPOCH, "role", active,
            CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.READ,
            "creator", Instant.EPOCH, "editor", Instant.EPOCH, 0);
    }
}
