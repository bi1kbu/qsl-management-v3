package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.ContestPreset;
import com.bi1kbu.qsl.callsign.SharedContestPreset;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.eqsl.render.EqslFont;
import com.bi1kbu.qsl.eqsl.render.EqslFonts;
import com.bi1kbu.qsl.eqsl.render.EqslTestFonts;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.Alignment;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.BackgroundFit;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateModels;
import com.bi1kbu.qsl.importlog.ImportBatch;
import com.bi1kbu.qsl.printing.PrintConfiguration;
import com.bi1kbu.qsl.printing.PrintTemplateBinding;
import com.bi1kbu.qsl.printing.PrintConfigurationFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ReactiveExtensionClient;

class BackupInventoryTest {
    @TempDir Path stage;
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final BackupFiles files = mock(BackupFiles.class);
    private final BackupInventory inventory = new BackupInventory(client, files);

    @Test
    void validatesEveryBusinessKindAndRejectsAnUnlistedFile() throws Exception {
        var records = new ArrayList<BackupManifest.RecordFile>();
        var eqsl = new EqslBackupFixtures("sample", "sample");
        var profiles = new SelfProfileBackupFixtures();
        EqslTestFonts.stage(stage);
        for (var type : BackupCatalog.types()) {
            Extension object = eqsl.all().stream().filter(type::isInstance).findFirst().orElse(null);
            if (object == null) { object = profiles.all().stream().filter(type::isInstance).findFirst().orElse(null); }
            if (object == null) { object = PaperMailBackupFixtures.all("sample").stream().filter(type::isInstance).findFirst().orElse(null); }
            if (object == null) { object = TeamMailBackupFixtures.all().stream().filter(type::isInstance).findFirst().orElse(null); }
            if (object == null) { object = type.getDeclaredConstructor().newInstance(); }
            String kind = BackupCatalog.kind(type);
            String name = object instanceof com.bi1kbu.qsl.reference.SelfProfileSettings ? com.bi1kbu.qsl.reference.SelfProfileSettings.NAME : "sample";
            if (object instanceof com.bi1kbu.qsl.papermail.PaperMailSettings
                || object instanceof com.bi1kbu.qsl.papermail.PaperMailSiteSettings
                || object instanceof com.bi1kbu.qsl.teammail.TeamMailMessage) {
                name = object.getMetadata().getName();
            }
            if (object instanceof com.bi1kbu.qsl.telemetry.TelemetrySettings) {
                object = TelemetryBackupTest.settings();
                name = com.bi1kbu.qsl.telemetry.TelemetrySettings.NAME;
            }
            if (object instanceof com.bi1kbu.qsl.telemetry.TelemetryReportLog) {
                object = TelemetryBackupTest.log();
                name = object.getMetadata().getName();
            }
            if (object instanceof EqslFont) {
                object = EqslTestFonts.record();
                name = EqslTestFonts.ID;
            }
            object.setMetadata(RequestIdentity.metadata(name));
            if (object instanceof CallsignInstance instance) {
                instance.setSpec(instance("sample", "BI1KBU").getSpec());
            }
            if (object instanceof SharedContestPreset preset) {
                preset.setSpec(new SharedContestPreset.Spec("竞赛预设", new ContestPreset(1, List.of()), false,
                    "actor", Instant.EPOCH, "actor", Instant.EPOCH));
            }
            if (object instanceof CardBuildTask task) {
                task.setSpec(new CardBuildTask.Spec("instance", "design", CardBuildTask.Scope.SELECTED,
                    null, "digest", List.of(), null, "actor", Instant.EPOCH, Instant.EPOCH));
            }
            if (object instanceof ImportBatch batch) {
                batch.setSpec(new ImportBatch.Spec("instance", "missing-original", "digest", "log.adi",
                    "actor", Instant.EPOCH));
            }
            if (object instanceof CardDesign) { object = design("sample", name); }
            if (object instanceof PrintTemplateBinding) { object = binding("sample", name, name, name, false); }
            if (object instanceof PrintConfiguration) {
                object = printConfiguration("sample", name, PrintConfiguration.Kind.TEMPLATE, false);
            }
            if (object instanceof EqslTemplate template) {
                template.setSpec(template("sample").getSpec());
                template.setImage(new CardImage("missing-original", "/upload/original.png"));
            }
            String path = "data/" + kind + "/" + name + ".json";
            Path target = stage.resolve(path);
            Files.createDirectories(target.getParent());
            BackupJson.write(target, object);
            records.add(new BackupManifest.RecordFile(kind, name, path, Files.size(target),
                BackupArchive.sha256(target)));
        }
        var missing = new BackupManifest.AttachmentFile("missing-original", null, null, null, null, null,
            0, null, "原件缺失");
        var manifest = new BackupManifest(BackupManifest.FORMAT, Instant.EPOCH, "2.23.2", records, List.of(missing, missing("generated")), TelemetryBackupTest.credential(stage));
        BackupJson.write(stage.resolve("manifest.json"), manifest);

        assertThat(inventory.validate(stage).records()).hasSize(BackupCatalog.types().size());
        Files.writeString(stage.resolve("unlisted.txt"), "unexpected");
        assertThatThrownBy(() -> inventory.validate(stage)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("未列入清单");
    }

    @Test
    void rejectsOldTestGroupEvenWithAValidChecksumAndCurrentManifest() throws Exception {
        String path = "data/CallsignInstance/sample.json";
        Path target = stage.resolve(path);
        Files.createDirectories(target.getParent());
        com.fasterxml.jackson.databind.node.ObjectNode old =
            run.halo.app.infra.utils.JsonUtils.mapper().valueToTree(instance("sample", "BI1KBU"));
        old.put("apiVersion", "qsl.halo.run/v1alpha1");
        BackupJson.write(target, old);
        var record = new BackupManifest.RecordFile("CallsignInstance", "sample", path, Files.size(target),
            BackupArchive.sha256(target));
        BackupJson.write(stage.resolve("manifest.json"), new BackupManifest(BackupManifest.FORMAT,
            Instant.EPOCH, "2.23.2", List.of(record), List.of()));

        assertThatThrownBy(() -> inventory.validate(stage)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("备份记录的数据分组、版本或类型不匹配");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2})
    void rejectsPreviousInventoryAndPurposeFormatsBeforeReadingTheirRecords(int format) throws Exception {
        var previous = new BackupManifest(format, Instant.EPOCH, "2.23.2",
            List.of(new BackupManifest.RecordFile("CardBatch", "previous", "data/CardBatch/previous.json", 0, "unused")),
            List.of());
        BackupJson.write(stage.resolve("manifest.json"), previous);

        assertThatThrownBy(() -> inventory.validate(stage))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("备份格式版本或清单无效");
    }

    @Test
    void acceptsNewImportBatchWithoutAnAttachmentRecord() throws Exception {
        var batch = new ImportBatch();
        batch.setMetadata(RequestIdentity.metadata("new-import"));
        batch.setSpec(new ImportBatch.Spec("instance", null, "digest", "log.adi", "actor", Instant.EPOCH));
        batch.setState(ImportBatch.State.UPLOADING);
        String path = "data/ImportBatch/new-import.json";
        Path target = stage.resolve(path);
        Files.createDirectories(target.getParent());
        BackupJson.write(target, batch);
        var record = new BackupManifest.RecordFile("ImportBatch", "new-import", path,
            Files.size(target), BackupArchive.sha256(target));
        BackupJson.write(stage.resolve("manifest.json"), new BackupManifest(BackupManifest.FORMAT,
            Instant.EPOCH, "2.27.2", List.of(record), List.of()));

        var manifest = inventory.validate(stage);
        var restored = (ImportBatch) inventory.read(stage, manifest.records().getFirst());
        assertThat(restored.getSpec().attachmentName()).isNull();
        assertThat(restored.getState()).isEqualTo(ImportBatch.State.UPLOADING);
        assertThat(manifest.attachments()).isEmpty();
    }

    @Test
    void rejectsDuplicateMainCallsignsBeforeRestoringAnyBusiness() throws Exception {
        writeInstances(instance("first", "BI1KBU"), instance("second", " bi1kbu "));

        assertThatThrownBy(() -> inventory.validate(stage))
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode().value()).isEqualTo(409);
                assertThat(error.getReason()).contains("主呼号重复", "first", "second");
            });
    }

    @Test
    void acceptsDistinctMainCallsignsWithOriginalSpellingPreserved() throws Exception {
        writeInstances(instance("first", "BI1KBU"), instance("second", " bg4abc "));

        var manifest = inventory.validate(stage);

        assertThat(manifest.records()).hasSize(2);
        var restored = (CallsignInstance) inventory.read(stage, manifest.records().get(1));
        assertThat(restored.getSpec().callsign()).isEqualTo(" bg4abc ");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullAndEmptySource
    @org.junit.jupiter.params.provider.ValueSource(strings = {" ", "all", " ALL "})
    void refusesMissingOrReservedMainCallsignBeforeRestore(String callsign) throws Exception {
        writeInstances(instance("invalid", callsign));

        assertThatThrownBy(() -> inventory.validate(stage))
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode().value()).isEqualTo(409);
                assertThat(error.getReason()).contains("主呼号", "invalid");
            });
    }

    @Test
    void refusesMissingInstanceSpecBeforeRestore() throws Exception {
        var missing = instance("missing-spec", "BI1KBU");
        missing.setSpec(null);
        writeInstances(missing);

        assertThatThrownBy(() -> inventory.validate(stage))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("主呼号");
    }

    private void writeInstances(CallsignInstance... instances) throws Exception {
        var records = new ArrayList<BackupManifest.RecordFile>();
        for (var instance : instances) {
            String name = instance.getMetadata().getName();
            String path = "data/CallsignInstance/" + name + ".json";
            Path target = stage.resolve(path);
            Files.createDirectories(target.getParent());
            BackupJson.write(target, instance);
            records.add(new BackupManifest.RecordFile("CallsignInstance", name, path, Files.size(target),
                BackupArchive.sha256(target)));
        }
        BackupJson.write(stage.resolve("manifest.json"), new BackupManifest(BackupManifest.FORMAT,
            Instant.EPOCH, "2.23.2", records, List.of()));
    }

    private static CallsignInstance instance(String id, String callsign) {
        var value = new CallsignInstance();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new CallsignInstance.Spec(callsign, "owner", "default-" + id, true, false,
            "owner", Instant.EPOCH, "owner", Instant.EPOCH, Instant.EPOCH, 0));
        return value;
    }

    @Test
    void migrationOnlyIgnoresSharedTelemetryAndRestoreStillProtectsIt() {
        when(client.listAll(any(), any(), any())).thenReturn(Flux.empty());
        when(client.listAll(org.mockito.ArgumentMatchers.eq(com.bi1kbu.qsl.telemetry.TelemetryReportLog.class), any(), any()))
            .thenReturn(Flux.just(TelemetryBackupTest.log()));
        inventory.requireEmptyBusiness();
        assertThatThrownBy(inventory::requireEmpty).hasMessageContaining("TelemetryReportLog");
        when(client.listAll(org.mockito.ArgumentMatchers.eq(com.bi1kbu.qsl.telemetry.TelemetrySettings.class), any(), any()))
            .thenReturn(Flux.just(TelemetryBackupTest.settings()));
        inventory.requireEmptyBusiness();
        assertThatThrownBy(inventory::requireEmpty).hasMessageContaining("TelemetrySettings");
        when(client.listAll(org.mockito.ArgumentMatchers.eq(com.bi1kbu.qsl.audit.DailyAudit.class), any(), any()))
            .thenReturn(Flux.just(new com.bi1kbu.qsl.audit.DailyAudit()));
        assertThatThrownBy(inventory::requireEmptyBusiness).hasMessageContaining("DailyAudit");
    }

    @Test
    void everyAuditEntryMustBeACompleteSiteTelemetryDecisionToAllowMigration() {
        when(client.listAll(any(), any(), any())).thenReturn(Flux.empty());
        var changes = List.of(new AuditEvent.Change("enabled", "false", "true"),
            new AuditEvent.Change("included", "false", "true"),
            new AuditEvent.Change("siteUrl", null, "https://site.example"));
        var allowed = new AuditEvent("telemetry:" + java.util.UUID.randomUUID(), Instant.EPOCH, "admin", null,
            "TelemetrySettings", "telemetry", "UPDATE", changes, Instant.EPOCH);
        var versioned = new ArrayList<>(changes);
        versioned.add(new AuditEvent.Change("consentProtocolVersion", null, "2"));
        var newer = new AuditEvent("telemetry:" + java.util.UUID.randomUUID(), Instant.EPOCH, "admin", null,
            "TelemetrySettings", "telemetry", "UPDATE", versioned, Instant.EPOCH);
        var business = new AuditEvent("qso:one", Instant.EPOCH, "admin", "instance",
            "Qso", "one", "UPDATE", List.of(), Instant.EPOCH);
        var incomplete = new AuditEvent(allowed.id(), Instant.EPOCH, "admin", null,
            "TelemetrySettings", "telemetry", "UPDATE", List.of(), Instant.EPOCH);
        var day = new DailyAudit();
        var date = AuditWriter.dayOf(Instant.EPOCH);
        day.setMetadata(RequestIdentity.metadata(AuditWriter.dayName(date) + "-0000000001"));
        day.setSpec(new DailyAudit.Spec(date, List.of(allowed, newer)));
        when(client.listAll(org.mockito.ArgumentMatchers.eq(DailyAudit.class), any(), any())).thenReturn(Flux.just(day));
        inventory.requireEmptyBusiness();
        assertThat(day.getSpec().entries()).containsExactly(allowed, newer);
        assertThatThrownBy(inventory::requireEmpty).hasMessageContaining("DailyAudit");
        for (var entries : List.of(List.of(allowed, business), List.of(incomplete), List.of(business), List.<AuditEvent>of())) {
            day.setSpec(new DailyAudit.Spec(date, entries));
            assertThatThrownBy(inventory::requireEmptyBusiness).hasMessageContaining("DailyAudit");
        }
    }

    @Test
    void migrationIgnoresItsOwnControlRecordsButRestoreStillRequiresAnEmptyTarget() {
        when(client.listAll(any(), any(), any())).thenReturn(Flux.empty());
        when(client.listAll(org.mockito.ArgumentMatchers.eq(com.bi1kbu.qsl.migration.V2MigrationJob.class), any(), any()))
            .thenReturn(Flux.just(new com.bi1kbu.qsl.migration.V2MigrationJob()));
        inventory.requireEmptyBusiness();
        assertThatThrownBy(inventory::requireEmpty).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("目标已有QSL业务数据");
    }

    @Test
    void refusesRestoreWhenAnyBusinessObjectAlreadyExists() {
        when(client.listAll(any(), any(), any())).thenReturn(Flux.empty());
        when(client.listAll(org.mockito.ArgumentMatchers.eq(com.bi1kbu.qsl.qso.Qso.class), any(), any()))
            .thenReturn(Flux.just(new com.bi1kbu.qsl.qso.Qso()));
        assertThatThrownBy(inventory::requireEmpty).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("目标已有QSL业务数据");
    }

    @Test
    void printBackupAllowsSeparateInstancesAndDeletedCalibrationsWithoutExternalFiles() throws Exception {
        var first = printConfiguration("first", "label", PrintConfiguration.Kind.CALIBRATION, false);
        var second = printConfiguration("second", "other", PrintConfiguration.Kind.CALIBRATION, false);
        var deleted = printConfiguration("first", "old", PrintConfiguration.Kind.CALIBRATION, true);
        var template = printConfiguration("first", "template", PrintConfiguration.Kind.TEMPLATE, false);
        var exported = exportPrintConfigurations(first, second, deleted, template);

        var manifest = inventory.validate(exported);
        assertThat(manifest.attachments()).isEmpty();
        var configurations = new ArrayList<PrintConfiguration.Spec>();
        for (var record : manifest.records()) {
            if (inventory.read(exported, record) instanceof PrintConfiguration configuration) {
                configurations.add(configuration.getSpec());
            }
        }
        assertThat(configurations).containsExactlyInAnyOrder(first.getSpec(), second.getSpec(),
            deleted.getSpec(), template.getSpec());
    }

    @Test
    void rejectsDuplicateActivePrinterCalibrationBeforeRestoring() throws Exception {
        var exported = exportPrintConfigurations(
            printConfiguration("first", "label", PrintConfiguration.Kind.CALIBRATION, false),
            printConfiguration("first", "duplicate", PrintConfiguration.Kind.CALIBRATION, false));

        assertThatThrownBy(() -> inventory.validate(exported))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("打印机标定重复");
    }

    @Test
    void rejectsPrintConfigurationWithoutItsInstanceEvenWhenDeleted() throws Exception {
        var exported = exportPrintConfigurations(
            printConfiguration("absent", "orphan", PrintConfiguration.Kind.TEMPLATE, true));

        assertThatThrownBy(() -> inventory.validate(exported))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("打印配置所属呼号实例不在备份中");
    }

    @Test
    void rejectsInvalidPrintConfigurationWithValidFileChecksum() throws Exception {
        var template = printConfiguration("first", "invalid", PrintConfiguration.Kind.TEMPLATE, false);
        template.setCreationDigest(null);
        var exported = exportPrintConfigurations(template);

        assertThatThrownBy(() -> inventory.validate(exported))
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode().value()).isEqualTo(409);
                assertThat(error.getReason()).contains("打印配置无效", "invalid");
            });
    }

    private static CardDesign design(String scope, String id) {
        var design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata(id));
        design.setSpec(new CardDesign.Spec(scope, "合成卡款", new CardDesign.Usages(true, true, true),
            null, true, false, 1L, 10, "owner", Instant.EPOCH, "owner", Instant.EPOCH));
        return design;
    }

    private static PrintTemplateBinding binding(String scope, String id, String design, String template, boolean deleted) {
        var item = new PrintTemplateBinding();
        item.setMetadata(RequestIdentity.metadata(id));
        item.setSpec(new PrintTemplateBinding.Spec(scope, design, Card.Type.QSL, "dl1-" + "a".repeat(64),
            template, "tr1-" + "b".repeat(64), "owner", Instant.EPOCH, "owner", Instant.EPOCH, deleted));
        item.setCreationDigest(RequestIdentity.digest(id));
        return item;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "otherDesign", "otherTemplate", "missing", "calibration", "duplicate", "invalid", "deleted"
    })
    void restoresStaleAndDeletedBindingsButRejectsBrokenReferencesAndDuplicates(String scenario) throws Exception {
        var first = binding("first", "binding", "design", "target", false);
        var second = binding("first", "old", "design", "target", !"duplicate".equals(scenario));
        if ("invalid".equals(scenario)) { first.setCreationDigest(null); }
        var design = design("otherDesign".equals(scenario) ? "second" : "first", "design");
        var target = printConfiguration("otherTemplate".equals(scenario) ? "second" : "first",
            "missing".equals(scenario) ? "same-name" : "target", "calibration".equals(scenario)
                ? PrintConfiguration.Kind.CALIBRATION : PrintConfiguration.Kind.TEMPLATE, true);
        when(client.listAll(any(), any(), any())).thenReturn(Flux.empty());
        when(client.listAll(org.mockito.ArgumentMatchers.eq(CallsignInstance.class), any(), any()))
            .thenReturn(Flux.just(instance("first", "BI1ABC"), instance("second", "BG4DEF")));
        when(client.listAll(org.mockito.ArgumentMatchers.eq(PrintConfiguration.class), any(), any()))
            .thenReturn(Flux.just(target));
        when(client.listAll(org.mockito.ArgumentMatchers.eq(CardDesign.class), any(), any()))
            .thenReturn(Flux.just(design));
        when(client.listAll(org.mockito.ArgumentMatchers.eq(PrintTemplateBinding.class), any(), any()))
            .thenReturn(Flux.just(first, second));
        var exported = stage.resolve("bindings");
        inventory.export(exported, () -> { });
        if ("deleted".equals(scenario)) {
            assertThat(inventory.validate(exported).records()).hasSize(6);
        } else {
            assertThatThrownBy(() -> inventory.validate(exported))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("套打关联");
        }
    }

    private Path exportPrintConfigurations(PrintConfiguration... configurations) throws Exception {
        when(client.listAll(any(), any(), any())).thenReturn(Flux.empty());
        when(client.listAll(org.mockito.ArgumentMatchers.eq(CallsignInstance.class), any(), any()))
            .thenReturn(Flux.just(instance("first", "BI1ABC"), instance("second", "BG4DEF")));
        when(client.listAll(org.mockito.ArgumentMatchers.eq(PrintConfiguration.class), any(), any()))
            .thenReturn(Flux.fromArray(configurations));
        var exported = stage.resolve("print-backup");
        inventory.export(exported, () -> { });
        return exported;
    }

    static PrintConfiguration printConfiguration(String scope, String id, PrintConfiguration.Kind kind, boolean deleted) {
        var document = kind == PrintConfiguration.Kind.TEMPLATE
            ? PrintConfigurationFixtures.template() : PrintConfigurationFixtures.calibration();
        var configuration = new PrintConfiguration();
        configuration.setMetadata(RequestIdentity.metadata(id));
        configuration.setSpec(new PrintConfiguration.Spec(scope, kind, document, deleted,
            "creator", Instant.EPOCH, "editor", Instant.EPOCH.plusSeconds(1)));
        configuration.setCreationDigest(RequestIdentity.digest(document.json()));
        return configuration;
    }

    @Test
    void formatThreeExportsAndReadsTemplateLayoutScopeAndAllHistoricalBackgrounds() throws Exception {
        var template = template("station");
        when(client.listAll(any(), any(), any())).thenReturn(Flux.empty());
        when(client.listAll(org.mockito.ArgumentMatchers.eq(EqslTemplate.class), any(), any()))
            .thenReturn(Flux.just(template));
        when(client.listAll(org.mockito.ArgumentMatchers.eq(CallsignInstance.class), any(), any()))
            .thenReturn(Flux.just(instance("station", "BI1ABC")));
        for (String name : List.of("current", "history")) {
            when(files.exportAttachment(org.mockito.ArgumentMatchers.eq(name), any())).thenReturn(missing(name));
        }
        when(client.listAll(org.mockito.ArgumentMatchers.eq(EqslFont.class), any(), any()))
            .thenReturn(Flux.just(EqslTestFonts.record()));
        when(files.exportFont(any(), any())).thenAnswer(call -> {
            EqslTestFonts.stage(call.getArgument(1));
            return EqslTestFonts.BYTES.length;
        });
        Path exported = stage.resolve("exported");
        var manifest = inventory.export(exported, () -> { });

        assertThat(manifest.format()).isEqualTo(3);
        assertThat(manifest.attachments()).extracting(BackupManifest.AttachmentFile::name)
            .containsExactlyInAnyOrder("current", "history");
        assertThat(inventory.validate(exported)).isEqualTo(manifest);
        var record = manifest.records().stream().filter(value -> value.kind().equals("EqslTemplate")).findFirst().orElseThrow();
        var restored = (EqslTemplate) inventory.read(exported, record);
        assertThat(restored.getSpec()).isEqualTo(template.getSpec());
        assertThat(restored.getImage()).isEqualTo(template.getImage());
        assertThat(restored.getRetainedImages()).isEqualTo(template.getRetainedImages());
        assertThat(restored.getBusinessRevision()).isEqualTo("template-revision");
        assertThat(restored.getCreationDigest()).isEqualTo("original-command");
        assertThat(restored.getPendingAudit()).isEqualTo(template.getPendingAudit());
    }

    @Test
    void templateInstanceAssociationIsCheckedAfterAllRecordsRegardlessOfTheirOrder() throws Exception {
        var template = template("station");
        writeTemplateBackup(template, instance("station", "BI1ABC"), List.of(missing("current"), missing("history")));
        assertThat(inventory.validate(stage).records()).extracting(BackupManifest.RecordFile::kind)
            .containsExactly("EqslTemplate", "CallsignInstance", "EqslFont");
    }

    @Test
    void bundledFontReferencesNeedNoFileInTheBackup() throws Exception {
        var template = template("station", EqslFonts.DEFAULT_ID);
        writeTemplateBackup(template, instance("station", "BI1ABC"), List.of(missing("current"), missing("history")), false);
        assertThat(inventory.validate(stage).records()).extracting(BackupManifest.RecordFile::kind)
            .containsExactly("EqslTemplate", "CallsignInstance");
    }

    @Test
    void orphanTemplateIsRejectedBeforeRestore() throws Exception {
        writeTemplateBackup(template("absent"), instance("station", "BI1ABC"),
            List.of(missing("current"), missing("history")));
        assertThatThrownBy(() -> inventory.validate(stage)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("所属呼号实例不在备份中");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "missing-spec", "missing-scope", "missing-layout", "outside-layout", "unknown-font", "unknown-field",
        "missing-image", "invalid-image-path", "conflicting-image-path", "null-history"
    })
    void rejectsInvalidTemplateContractBeforeRestore(String problem) throws Exception {
        var template = template("station");
        var spec = template.getSpec();
        var element = spec.layout().elements().getFirst();
        switch (problem) {
            case "missing-spec" -> template.setSpec(null);
            case "missing-scope" -> template.setSpec(new EqslTemplate.Spec(null, spec.name(), false, spec.layout(),
                "actor", Instant.EPOCH, "actor", Instant.EPOCH));
            case "missing-layout" -> template.setSpec(new EqslTemplate.Spec("station", spec.name(), false, null,
                "actor", Instant.EPOCH, "actor", Instant.EPOCH));
            case "outside-layout", "unknown-font", "unknown-field" -> {
                var invalid = new EqslTemplateModels.Element(element.id(), problem.equals("unknown-field") ? "{{email}}" : element.content(),
                    problem.equals("outside-layout") ? 500L : 5L, 5L, 250L, 60L,
                    problem.equals("unknown-font") ? "system-font" : EqslTestFonts.ID, 20.0, "#123456", true, false, Alignment.LEFT, null);
                template.setSpec(new EqslTemplate.Spec("station", spec.name(), false,
                    new EqslTemplateModels.Layout(300L, 100L, BackgroundFit.COVER, List.of(invalid)),
                    "actor", Instant.EPOCH, "actor", Instant.EPOCH));
            }
            case "missing-image" -> template.setImage(null);
            case "invalid-image-path" -> template.setImage(new CardImage("current", "//remote.example/file.png"));
            case "conflicting-image-path" -> template.setRetainedImages(List.of(new CardImage("current", "/upload/other.png")));
            case "null-history" -> template.setRetainedImages(java.util.Arrays.asList((CardImage) null));
            default -> throw new AssertionError(problem);
        }
        writeTemplateBackup(template, instance("station", "BI1ABC"), List.of(missing("current"), missing("history")));
        assertThatThrownBy(() -> inventory.validate(stage)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("电子卡");
    }

    @Test
    void omittedHistoricalBackgroundCannotBeSilentlyDropped() throws Exception {
        writeTemplateBackup(template("station"), instance("station", "BI1ABC"), List.of(missing("current")));
        assertThatThrownBy(() -> inventory.validate(stage)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("附件清单未完整对应");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "width,fraction", "height,string", "x,fraction", "y,string", "box-width,fraction", "box-height,string"
    })
    void backupIntegerTokensAreNotSilentlyCoercedByJacksonTwo(String field, String representation) throws Exception {
        writeTemplateBackup(template("station"), instance("station", "BI1ABC"),
            List.of(missing("current"), missing("history")));
        Path file = stage.resolve("data/EqslTemplate/template.json");
        var original = BackupJson.read(file, com.fasterxml.jackson.databind.JsonNode.class);
        var layout = original.path("spec").path("layout");
        var target = (com.fasterxml.jackson.databind.node.ObjectNode) (field.equals("width") || field.equals("height")
            ? layout : layout.path("elements").get(0));
        String key = field.replace("box-", "");
        long value = target.path(key).longValue();
        if (representation.equals("fraction")) { target.put(key, value + 0.5); }
        else { target.put(key, Long.toString(value)); }
        Files.writeString(file, original.toString(), java.nio.charset.StandardCharsets.UTF_8);
        var manifest = BackupJson.read(stage.resolve("manifest.json"), BackupManifest.class);
        var records = new ArrayList<>(manifest.records());
        records.set(0, new BackupManifest.RecordFile("EqslTemplate", "template", "data/EqslTemplate/template.json",
            Files.size(file), BackupArchive.sha256(file)));
        var updated = new BackupManifest(3, Instant.EPOCH, "2.23.2", records, manifest.attachments());
        Files.writeString(stage.resolve("manifest.json"), run.halo.app.infra.utils.JsonUtils.mapper().writeValueAsString(updated),
            java.nio.charset.StandardCharsets.UTF_8);
        assertThatThrownBy(() -> inventory.validate(stage)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("必须使用 JSON 整数");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"/upload/current.png", "/upload/changed.png"})
    void templateBackgroundPathMustMatchSavedAttachmentMetadata(String permalink) throws Exception {
        var attachment = new run.halo.app.core.extension.attachment.Attachment();
        attachment.setMetadata(RequestIdentity.metadata("current"));
        var status = new run.halo.app.core.extension.attachment.Attachment.AttachmentStatus();
        status.setPermalink("https://old.example" + permalink);
        attachment.setStatus(status);
        Files.createDirectories(stage.resolve("attachments"));
        BackupJson.write(stage.resolve("attachments/current.json"), attachment);
        var presentMetadata = new BackupManifest.AttachmentFile("current", "attachments/current.json",
            BackupArchive.sha256(stage.resolve("attachments/current.json")), "owner", "upload/current.png", null,
            0, null, BackupFiles.FILE_MISSING);
        writeTemplateBackup(template("station"), instance("station", "BI1ABC"), List.of(presentMetadata, missing("history")));
        if (permalink.equals("/upload/current.png")) {
            assertThat(inventory.validate(stage).records()).hasSize(3);
        } else {
            assertThatThrownBy(() -> inventory.validate(stage)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("底图保存路径与附件不一致");
        }
    }

    @Test
    void aTemplateAloneMakesBothMigrationAndRestoreTargetsNonempty() {
        when(client.listAll(any(), any(), any())).thenReturn(Flux.empty());
        when(client.listAll(org.mockito.ArgumentMatchers.eq(EqslTemplate.class), any(), any()))
            .thenReturn(Flux.just(template("station")));
        assertThatThrownBy(inventory::requireEmptyBusiness).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("EqslTemplate");
        assertThatThrownBy(inventory::requireEmpty).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("EqslTemplate");
    }

    private void writeTemplateBackup(EqslTemplate template, CallsignInstance instance,
                                     List<BackupManifest.AttachmentFile> attachments) throws Exception {
        writeTemplateBackup(template, instance, attachments, true);
    }

    private void writeTemplateBackup(EqslTemplate template, CallsignInstance instance,
                                     List<BackupManifest.AttachmentFile> attachments, boolean uploadedFont) throws Exception {
        var records = new ArrayList<BackupManifest.RecordFile>();
        var values = new ArrayList<Extension>(List.of(template, instance));
        if (uploadedFont) {
            EqslTestFonts.stage(stage);
            values.add(EqslTestFonts.record());
        }
        for (Extension value : values) {
            String kind = BackupCatalog.kind(value.getClass().asSubclass(Extension.class));
            String name = value.getMetadata().getName();
            String path = "data/" + kind + "/" + name + ".json";
            Files.createDirectories(stage.resolve(path).getParent());
            BackupJson.write(stage.resolve(path), value);
            records.add(new BackupManifest.RecordFile(kind, name, path, Files.size(stage.resolve(path)),
                BackupArchive.sha256(stage.resolve(path))));
        }
        BackupJson.write(stage.resolve("manifest.json"), new BackupManifest(3, Instant.EPOCH, "2.23.2", records, attachments));
    }

    private static BackupManifest.AttachmentFile missing(String name) {
        return new BackupManifest.AttachmentFile(name, null, null, null, null, null, 0, null, BackupFiles.ATTACHMENT_MISSING);
    }

    static EqslTemplate template(String scope) {
        return template(scope, EqslTestFonts.ID);
    }

    private static EqslTemplate template(String scope, String fontId) {
        var value = new EqslTemplate();
        value.setMetadata(RequestIdentity.metadata("template"));
        var element = new EqslTemplateModels.Element("greeting", "致 {{call}}", 5L, 5L, 250L, 60L,
            fontId, 20.0, "#123456", true, false, Alignment.LEFT, null);
        value.setSpec(new EqslTemplate.Spec(scope, "原电子卡模板", false,
            new EqslTemplateModels.Layout(300L, 100L, BackgroundFit.COVER, List.of(element)),
            "creator", Instant.EPOCH, "editor", Instant.EPOCH.plusSeconds(10)));
        value.setImage(new CardImage("current", "/upload/current.png"));
        value.setRetainedImages(List.of(new CardImage("history", "/upload/history.png")));
        value.setBusinessRevision("template-revision");
        value.setCreationDigest("original-command");
        value.setPendingAudit(new com.bi1kbu.qsl.audit.AuditEvent("pending", Instant.EPOCH, "editor", scope,
            "EqslTemplate", "template", "UPDATE", List.of(new com.bi1kbu.qsl.audit.AuditEvent.Change("name", "old", "new"))));
        return value;
    }
}
