package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.callsign.CallsignGrant;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.printing.PrintConfiguration;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.importlog.ImportEntry;
import com.bi1kbu.qsl.importlog.ImportReviewModels;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class BackupRestorerTest {
    private static final Instant AT = Instant.parse("2026-01-01T00:00:00Z");
    @TempDir Path stage;
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final BackupFiles files = mock(BackupFiles.class);
    private final BackupInventory inventory = new BackupInventory(client, files);
    private final BackupRestorer restorer = new BackupRestorer(client, inventory, files);
    private final Map<String, Extension> stored = new HashMap<>();

    @BeforeEach
    void setup() {
        var policy = new Policy();
        var spec = new Policy.PolicySpec();
        spec.setTemplateName("local");
        policy.setSpec(spec);
        when(client.fetch(Policy.class, "policy")).thenReturn(Mono.just(policy));
        when(client.fetch(any(Class.class), any())).thenAnswer(call -> Mono.justOrEmpty(
            stored.get(((Class<?>) call.getArgument(0)).getSimpleName() + "/" + call.getArgument(1))));
        when(client.fetch(Policy.class, "policy")).thenReturn(Mono.just(policy));
        when(client.create(any(Extension.class))).thenAnswer(call -> {
            Extension input = call.getArgument(0);
            Extension saved = JsonUtils.mapper().convertValue(input, input.getClass());
            saved.getMetadata().setVersion(2L);
            stored.put(input.getClass().getSimpleName() + "/" + input.getMetadata().getName(), saved);
            return Mono.just(saved);
        });
    }

    @Test
    void teamMailRestoreRetainsPrivateIdentityAndFreezesInterruptedSubmissionWithoutResending() throws Exception {
        var message = TeamMailBackupFixtures.message();
        var originalSpec = message.getSpec();
        message.setState(com.bi1kbu.qsl.teammail.TeamMailMessage.State.STARTED);
        message.setFinishedAt(null);
        var template = TeamMailBackupFixtures.template();
        var manifest = manifest(message, template);
        var restoreJob = job("team-mail-restore", true);
        restorer.restore(restoreJob, manifest, stage, ignored -> { }, () -> { });
        restorer.restore(restoreJob, manifest, stage, ignored -> { }, () -> { });

        var restored = (com.bi1kbu.qsl.teammail.TeamMailMessage) stored.get("TeamMailMessage/" + message.getMetadata().getName());
        assertThat(restored.getState()).isEqualTo(com.bi1kbu.qsl.teammail.TeamMailMessage.State.UNKNOWN);
        assertThat(restored.getSpec()).isEqualTo(originalSpec);
        assertThat(restored.getStartedAt()).isEqualTo(message.getStartedAt());
        assertThat(restored.getFinishedAt()).isNull();
        var restoredTemplate = (com.bi1kbu.qsl.teammail.TeamMailTemplate) stored.get("TeamMailTemplate/" + template.getMetadata().getName());
        assertThat(restoredTemplate.getBusinessRevision()).isEqualTo(template.getBusinessRevision());
        assertThat(restoredTemplate.getSpec()).isEqualTo(template.getSpec());
    }

    @Test
    void paperMailRestoreKeepsPoliciesAndDoesNotMakeStartedSubmissionsSendable() throws Exception {
        var notice = PaperMailBackupFixtures.notice("instance");
        notice.setState(com.bi1kbu.qsl.papermail.PaperMailNotice.State.STARTED);
        notice.setStartedAt(AT);
        notice.setOriginSession("previous-session");
        var manifest = manifest(notice, PaperMailBackupFixtures.settings("instance"), PaperMailBackupFixtures.site());
        var job = job("paper-mail-restore", false);
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        var restored = (com.bi1kbu.qsl.papermail.PaperMailNotice) stored.get("PaperMailNotice/sample");
        assertThat(restored.getState()).isEqualTo(com.bi1kbu.qsl.papermail.PaperMailNotice.State.UNKNOWN);
        assertThat(restored.getStartedAt()).isEqualTo(AT);
        assertThat(restored.getFinishedAt()).isNull();
        var site = (com.bi1kbu.qsl.papermail.PaperMailSiteSettings) stored.get("PaperMailSiteSettings/paper-mail-site-settings");
        assertThat(site.getSpec().autoEnabled()).isTrue();
        var settings = (com.bi1kbu.qsl.papermail.PaperMailSettings) stored.get("PaperMailSettings/"
            + com.bi1kbu.qsl.papermail.PaperMailSettings.idFor("instance"));
        assertThat(settings.getSpec().dispatched()).isEqualTo(com.bi1kbu.qsl.papermail.PaperMailSettings.Policy.AUTO_SEND);
    }

    @Test
    void sameJvmRestoreMarksAllSourceEventsAsHistoricalAndKeepsNoticeSnapshotsEqual() throws Exception {
        var notice = PaperMailBackupFixtures.notice("instance");
        var event = notice.getSpec().event();
        var current = new com.bi1kbu.qsl.papermail.PaperMailEvent(event.eventId(), event.callsignId(),
            event.scene(), event.sourceId(), event.senderCallsign(), event.recipientCallsign(), event.cardIds(),
            event.email(), event.occurredAt(), event.receivedDate(), event.receivedNumber(), event.receiptPath(),
            com.bi1kbu.qsl.papermail.PaperMailEvent.currentSession());
        var spec = notice.getSpec();
        notice.setSpec(new com.bi1kbu.qsl.papermail.PaperMailNotice.Spec(current, spec.policy(), spec.subject(),
            spec.body(), spec.receiptUrl(), spec.createdBy(), spec.createdAt(), false));
        var card = new com.bi1kbu.qsl.card.Card();
        card.setMetadata(RequestIdentity.metadata("card"));
        card.setPaperMailEvent(current);
        var received = new com.bi1kbu.qsl.received.ReceivedItem();
        received.setMetadata(RequestIdentity.metadata("received"));
        received.setPaperMailEvent(current);
        var parcel = new com.bi1kbu.qsl.parcel.Parcel();
        parcel.setMetadata(RequestIdentity.metadata("parcel"));
        parcel.setPaperMailEvents(List.of(current));
        var manifest = manifest(card, received, parcel, notice);
        var job = job("same-jvm", false);
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        var restored = ((com.bi1kbu.qsl.card.Card) stored.get("Card/card")).getPaperMailEvent();
        assertThat(restored.originSession()).isEqualTo("restored:same-jvm")
            .isNotEqualTo(com.bi1kbu.qsl.papermail.PaperMailEvent.currentSession());
        assertThat(restored.eventId()).isEqualTo(current.eventId());
        assertThat(restored.email()).isEqualTo(current.email());
        assertThat(restored.cardIds()).isEqualTo(current.cardIds());
        assertThat(((com.bi1kbu.qsl.received.ReceivedItem) stored.get("ReceivedItem/received")).getPaperMailEvent()).isEqualTo(restored);
        assertThat(((com.bi1kbu.qsl.parcel.Parcel) stored.get("Parcel/parcel")).getPaperMailEvents()).containsExactly(restored);
        var restoredNotice = (com.bi1kbu.qsl.papermail.PaperMailNotice) stored.get("PaperMailNotice/sample");
        assertThat(restoredNotice.getSpec().event()).isEqualTo(restored);
        assertThat(restoredNotice.getState()).isEqualTo(com.bi1kbu.qsl.papermail.PaperMailNotice.State.WAITING);
    }

    @Test
    void restoredReceivedNoticeKeepsItsPublicNumberSeparateFromTheInternalSourceId() throws Exception {
        var notice = PaperMailBackupFixtures.receivedNotice("instance", "R-000007");
        var source = new com.bi1kbu.qsl.received.ReceivedItem();
        source.setMetadata(RequestIdentity.metadata("received"));
        source.setPaperMailEvent(notice.getSpec().event());
        var manifest = manifest(source, notice);
        restorer.restore(job("received-number", false), manifest, stage, ignored -> { }, () -> { });
        var restored = (com.bi1kbu.qsl.papermail.PaperMailNotice) stored.get("PaperMailNotice/sample");
        var event = restored.getSpec().event();
        assertThat(event.receivedNumber()).isEqualTo("R-000007");
        assertThat(event.cardIds()).isEmpty();
        assertThat(event.sourceId()).isEqualTo("received");
        assertThat(event).isEqualTo(((com.bi1kbu.qsl.received.ReceivedItem) stored.get("ReceivedItem/received")).getPaperMailEvent());
    }

    @Test
    void paperMailRestorePreservesSmtpAcceptanceWithoutMakingItSendableAgain() throws Exception {
        var notice = PaperMailBackupFixtures.notice("instance");
        notice.setState(com.bi1kbu.qsl.papermail.PaperMailNotice.State.SUBMITTED_TO_SMTP);
        notice.setStartedAt(AT);
        notice.setFinishedAt(AT.plusSeconds(1));
        var manifest = manifest(notice);
        restorer.restore(job("smtp-accepted", false), manifest, stage, ignored -> { }, () -> { });
        var restored = (com.bi1kbu.qsl.papermail.PaperMailNotice) stored.get("PaperMailNotice/sample");
        assertThat(restored.getState()).isEqualTo(com.bi1kbu.qsl.papermail.PaperMailNotice.State.SUBMITTED_TO_SMTP);
        assertThat(restored.getStartedAt()).isEqualTo(AT);
        assertThat(restored.getFinishedAt()).isEqualTo(AT.plusSeconds(1));
    }

    @Test
    void oneRecreatedAccountDetachesWholePackageButHistoricalActorsAreNotBindings() throws Exception {
        var owner = instance();
        var grant = grant();
        var manifest = manifest(owner, grant);
        when(client.fetch(User.class, "owner")).thenReturn(Mono.just(user("owner", AT)));
        when(client.fetch(User.class, "operator")).thenReturn(Mono.just(user("operator", AT.plusSeconds(1))));

        var preview = restorer.preview(manifest, stage);
        assertThat(preview.detachAccounts()).isTrue();
        assertThat(preview.accounts()).extracting(BackupRestorer.AccountCheck::username)
            .containsExactly("owner", "operator");
        assertThat(preview.accounts()).extracting(BackupRestorer.AccountCheck::matches)
            .containsExactly(true, false);
        verify(client, never()).fetch(User.class, "historical-actor");

        var job = job("restore-one", true);
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        var restoredOwner = (CallsignInstance) stored.get("CallsignInstance/instance");
        var restoredGrant = (CallsignGrant) stored.get("CallsignGrant/grant");
        assertThat(restoredOwner.getSpec().ownerAccountCreatedAt()).isNull();
        assertThat(restoredOwner.getSpec().grantGeneration()).isEqualTo(4);
        assertThat(restoredGrant.getSpec().active()).isFalse();
        assertThat(restoredGrant.getSpec().roleRevision()).isEqualTo("original-role-revision");
        assertThat(restoredOwner.getSpec().createdBy()).isEqualTo("historical-actor");
    }

    @Test
    void matchingAccountsRemainBoundWithOriginalRoleRevision() throws Exception {
        var manifest = manifest(instance(), grant());
        when(client.fetch(User.class, "owner")).thenReturn(Mono.just(user("owner", AT)));
        when(client.fetch(User.class, "operator")).thenReturn(Mono.just(user("operator", AT)));
        assertThat(restorer.preview(manifest, stage).detachAccounts()).isFalse();
        restorer.restore(job("restore-one", false), manifest, stage, ignored -> { }, () -> { });
        var restored = (CallsignGrant) stored.get("CallsignGrant/grant");
        assertThat(restored.getSpec().active()).isTrue();
        assertThat(restored.getSpec().roleRevision()).isEqualTo("original-role-revision");
        assertThat(restored.getSpec().accountCreatedAt()).isEqualTo(AT);
    }

    @Test
    void tighteningAfterCompletedRestoreDoesNotReplayOtherRecordsAndIsIdempotent() throws Exception {
        var manifest = manifest(instance(), grant(), design());
        var job = job("first", false);
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        var changedBusiness = (CardDesign) stored.get("CardDesign/design");
        changedBusiness.setSpec(new CardDesign.Spec("instance", "changed", new CardDesign.Usages(true, false, false), null, true, false, 1L, 100L, "creator", AT, "editor", AT));
        when(client.update(any(Extension.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        job.setDetachAccounts(true);
        restorer.detachRestoredAccounts(job, manifest, stage, () -> { });
        restorer.detachRestoredAccounts(job, manifest, stage, () -> { });
        var owner = (CallsignInstance) stored.get("CallsignInstance/instance");
        var grant = (CallsignGrant) stored.get("CallsignGrant/grant");
        assertThat(owner.getSpec().ownerAccountCreatedAt()).isNull();
        assertThat(owner.getSpec().grantGeneration()).isEqualTo(4);
        assertThat(grant.getSpec().active()).isFalse();
        assertThat(changedBusiness.getSpec().name()).isEqualTo("changed");
        verify(client, org.mockito.Mockito.times(2)).update(any(Extension.class));
        owner.getMetadata().getAnnotations().put(BackupRestorer.RESTORE_JOB, "different-job");
        assertThatThrownBy(() -> restorer.detachRestoredAccounts(job, manifest, stage, () -> { }))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("不属于本恢复任务");
    }

    @Test
    void resumeAcceptsOnlySameJobAndOriginalContent() throws Exception {
        var design = design();
        var manifest = manifest(design);
        var first = job("first", false);
        restorer.restore(first, manifest, stage, ignored -> { }, () -> { });
        restorer.restore(first, manifest, stage, ignored -> { }, () -> { });
        verify(client).create(any(CardDesign.class));
        assertThatThrownBy(() -> restorer.restore(job("second", false), manifest, stage, ignored -> { }, () -> { }))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("不属于本任务");
        var existing = (CardDesign) stored.get("CardDesign/design");
        existing.setSpec(new CardDesign.Spec("instance", "changed", new CardDesign.Usages(true, false, false), null, true, false, 1L, 100L, "creator", AT, "editor", AT));
        assertThatThrownBy(() -> restorer.restore(first, manifest, stage, ignored -> { }, () -> { }))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("内容已变化");
    }

    @Test
    void restoredTaskAndQsoKeepIndependentRevisionsDespiteNewHaloVersions() throws Exception {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("qso"));
        qso.getMetadata().setVersion(7L);
        qso.setBusinessRevision("qso-revision");
        qso.setActivityName("活动原貌");
        var task = new CardBuildTask();
        task.setMetadata(RequestIdentity.metadata("task"));
        task.getMetadata().setVersion(9L);
        var hint = new CardBuildTask.QsoHint("qso", "qso-revision", "BI1ABC", "JA1XYZ", "2026-01-01",
            "00:00:00", "CW", "20m", "14.050");
        task.setSpec(new CardBuildTask.Spec("instance", "design", CardBuildTask.Scope.SELECTED,
            null, "digest", List.of(new CardBuildTask.PlanCard(1, List.of(hint), null)), null,
            "historical-actor", AT, AT));
        task.setState(CardBuildTask.State.PAUSED);
        // Restore the reference first: it must not depend on recreation order or returned Halo versions.
        var manifest = manifest(task, qso);
        restorer.restore(job("first", false), manifest, stage, ignored -> { }, () -> { });
        var savedQso = (Qso) stored.get("Qso/qso");
        var savedTask = (CardBuildTask) stored.get("CardBuildTask/task");
        assertThat(savedQso.getActivityName()).isEqualTo("活动原貌");
        var savedHint = savedTask.getSpec().plan().getFirst().qsos().getFirst();
        assertThat(savedHint.businessRevision()).isEqualTo("qso-revision");
        assertThat(savedQso.getBusinessRevision()).isEqualTo(savedHint.businessRevision());
        assertThat(savedQso.getMetadata().getVersion()).isEqualTo(2L);
        assertThat(savedHint.call()).isEqualTo("JA1XYZ");
        assertThat(savedTask.getSpec().createdBy()).isEqualTo("historical-actor");
    }

    @Test
    void restoreKeepsUncommittedStaleDecisionForOrdinaryRevisionValidation() throws Exception {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("qso"));
        qso.getMetadata().setVersion(2L);
        qso.setBusinessRevision("later-edit");
        var entry = new ImportEntry();
        entry.setMetadata(RequestIdentity.metadata("entry"));
        entry.getMetadata().setVersion(4L);
        var decision = new ImportReviewModels.Decision("merge-command", ImportReviewModels.Action.MERGE,
            "qso", "original-edit", Map.of(), Map.of(), false, "actor", AT, AT, ImportEntry.State.MERGED);
        entry.setDecision(decision);
        entry.setState(ImportEntry.State.REVIEW);
        restorer.restore(job("first", false), manifest(entry, qso), stage, ignored -> { }, () -> { });

        var savedEntry = (ImportEntry) stored.get("ImportEntry/entry");
        var savedQso = (Qso) stored.get("Qso/qso");
        assertThat(savedEntry.getDecision()).isEqualTo(decision);
        assertThat(savedQso.getBusinessRevision()).isEqualTo("later-edit");
        assertThat(savedQso.getMetadata().getVersion()).isEqualTo(2L);
        assertThat(savedEntry.getPendingAudit()).isNull();
    }

    @Test
    void restoresPreviousAndCurrentPrintDocumentsWithoutRewritingTheirContents() throws Exception {
        var legacy = PrintBackupFixtures.template();
        legacy.withObject("/fields/0").remove(List.of("systemKey", "qthPriority"));
        legacy.withObject("/fields/1").remove("systemKey");
        var oldTemplate = PrintBackupFixtures.record("old-template", legacy);
        var oldProfile = PrintBackupFixtures.record("old-profile", PrintBackupFixtures.calibration(1, 2));
        var template = PrintBackupFixtures.record("current-template", PrintBackupFixtures.template());
        var profile = PrintBackupFixtures.record("current-profile", PrintBackupFixtures.calibration(2, 3));
        BackupJson.write(stage.resolve("manifest.json"), manifest(oldTemplate, oldProfile, template, profile, instance()));

        var checked = inventory.validate(stage);
        restorer.restore(job("print-documents", true), checked, stage, ignored -> { }, () -> { });

        for (var original : List.of(oldTemplate, oldProfile, template, profile)) {
            var key = "PrintConfiguration/" + original.getMetadata().getName();
            var restored = (PrintConfiguration) stored.get(key);
            assertThat(restored.getSpec()).as(key).isEqualTo(original.getSpec());
            assertThat(restored.getCreationDigest()).as(key).isEqualTo(original.getCreationDigest());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"embedded", "local-reference", "unknown-key",
        "missing-priority", "duplicate-priority", "duplicate-order", "rotation", "numeric-media",
        "invalid-driver-source", "numeric-driver-type", "unmeasured", "no-timezone", "derived-v3",
        "zero-scale", "eleven-pages", "excessive-spread"})
    void refusesInvalidPrintDocumentsEvenWithMatchingArchiveAndCreationDigests(String problem) throws Exception {
        var template = PrintBackupFixtures.template();
        var calibration = PrintBackupFixtures.calibration(2, 3);
        switch (problem) {
            case "embedded" -> template.putObject("printerProfile").set("embedded", calibration);
            case "local-reference" -> template.putObject("printerProfile")
                .put("id", "local").put("file", "local.printer.json");
            case "unknown-key" -> template.withObject("/fields/1").put("systemKey", "recipient.unknown");
            case "missing-priority" -> template.withObject("/fields/0").remove("qthPriority");
            case "duplicate-priority" -> template.withArray("/fields/0/qthPriority").add("myCity");
            case "duplicate-order" -> template.putArray("elementOrder").add("a").add("a");
            case "rotation" -> template.withObject("/page").put("printRotation", 180);
            case "numeric-media" -> calibration.withObject("/media").put("paperSource", "256");
            case "invalid-driver-source" -> calibration.withObject("/driverSnapshot").put("effectivePaperSource", "065535");
            case "numeric-driver-type" -> calibration.withObject("/driverSnapshot").put("effectivePaperSource", 256);
            case "unmeasured" -> calibration.withObject("/calibration").putNull("measuredPaperRectMm");
            case "no-timezone" -> calibration.withObject("/calibration").put("validatedAt", "2026-12-23T01:15:00");
            case "derived-v3" -> calibration.put("version", 3).withObject("/calibration").put("model", "derived");
            case "zero-scale" -> calibration.withObject("/calibration").put("scaleY", 0);
            case "eleven-pages" -> calibration = PrintBackupFixtures.calibration(2, 11);
            case "excessive-spread" -> {
                // Each page is within 0.5 mm of the target and first page, but the full range is 0.8 mm.
                var second = calibration.withObject("/calibration/verification/sheets/1/0");
                var third = calibration.withObject("/calibration/verification/sheets/2/0");
                second.putArray("actualMm").add(9.6).add(10);
                second.putArray("residualMm").add(-0.4).add(0);
                third.putArray("actualMm").add(10.4).add(10);
                third.putArray("residualMm").add(0.4).add(0);
            }
            default -> throw new AssertionError(problem);
        }
        BackupJson.write(stage.resolve("manifest.json"), manifest(instance(),
            PrintBackupFixtures.record("template", template), PrintBackupFixtures.record("profile", calibration)));

        assertThatThrownBy(() -> inventory.validate(stage))
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode().value()).isEqualTo(409);
                assertThat(error.getReason()).contains("打印配置无效");
            });
    }

    @Test
    void resumedRestoreKeepsPrintDocumentAndPendingAuditWhenAccountsAreDetached() throws Exception {
        var original = BackupInventoryTest.printConfiguration("instance", "label", PrintConfiguration.Kind.TEMPLATE, false);
        original.setPendingAudit(new AuditEvent("pending", AT, "editor", "instance", "PrintConfiguration",
            "label", "UPDATE", List.of(new AuditEvent.Change("name", "old", original.getSpec().document().name()))));
        BackupJson.write(stage.resolve("manifest.json"), manifest(original, instance()));
        var manifest = inventory.validate(stage);
        var job = job("restore-print", true);

        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });

        var restored = (PrintConfiguration) stored.get("PrintConfiguration/label");
        assertThat(restored.getSpec()).isEqualTo(original.getSpec());
        assertThat(restored.getCreationDigest()).isEqualTo(original.getCreationDigest());
        assertThat(restored.getPendingAudit()).isEqualTo(original.getPendingAudit());
        verify(client).create(any(PrintConfiguration.class));
    }

    @Test
    void templateRestoreKeepsLayoutHistoryRevisionAndPendingAuditDespiteAccountDetachment() throws Exception {
        var template = BackupInventoryTest.template("instance");
        template.getMetadata().setVersion(19L);
        var manifest = manifest(instance(), template);
        var job = job("template-restore", true);
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        var restored = (EqslTemplate) stored.get("EqslTemplate/template");
        assertThat(restored.getSpec()).isEqualTo(template.getSpec());
        assertThat(restored.getImage()).isEqualTo(template.getImage());
        assertThat(restored.getRetainedImages()).isEqualTo(template.getRetainedImages());
        assertThat(restored.getBusinessRevision()).isEqualTo(template.getBusinessRevision());
        assertThat(restored.getCreationDigest()).isEqualTo(template.getCreationDigest());
        assertThat(restored.getPendingAudit()).isEqualTo(template.getPendingAudit());
        assertThat(restored.getMetadata().getVersion()).isEqualTo(2L);
        verify(client).create(any(EqslTemplate.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(com.bi1kbu.qsl.eqsl.send.EqslSendTask.State.class)
    void restoresSendHistoryWithoutRunningDeliveryAndAlwaysDisconnectsQrzSecrets(
        com.bi1kbu.qsl.eqsl.send.EqslSendTask.State state) throws Exception {
        var fixture = new EqslBackupFixtures("instance", "history");
        fixture.task.setState(state);
        fixture.task.setSession("old-process-session");
        fixture.qrz.setRetiredCredentialRefs(List.of("old-cleanup-secret"));
        var snapshot = fixture.attempt.getSpec();
        var plan = fixture.task.getSpec();
        var manifest = manifest(fixture.task, fixture.attempt, fixture.qrz);
        var job = job("eqsl-restore", false);
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        var task = (com.bi1kbu.qsl.eqsl.send.EqslSendTask) stored.get("EqslSendTask/history");
        assertThat(task.getState()).isEqualTo(state == com.bi1kbu.qsl.eqsl.send.EqslSendTask.State.RUNNING
            ? com.bi1kbu.qsl.eqsl.send.EqslSendTask.State.PAUSED : state);
        assertThat(task.getSession()).isNull();
        assertThat(task.getSpec()).isEqualTo(plan);
        var attempt = (com.bi1kbu.qsl.eqsl.send.EqslSendAttempt) stored.get("EqslSendAttempt/history");
        assertThat(attempt.getState()).isEqualTo(com.bi1kbu.qsl.eqsl.send.EqslSendAttempt.State.SENDING);
        assertThat(attempt.getSpec()).isEqualTo(snapshot);
        var qrz = (com.bi1kbu.qsl.eqsl.qrz.QrzSettings) stored.get("QrzSettings/history");
        assertThat(qrz.getSpec().method()).isEqualTo(fixture.qrz.getSpec().method());
        assertThat(qrz.getSpec().xmlCredentialRef()).isNull();
        assertThat(qrz.getSpec().webCredentialRef()).isNull();
        assertThat(qrz.getRetiredCredentialRefs()).isEmpty();
        org.mockito.Mockito.verify(client, org.mockito.Mockito.never()).fetch(org.mockito.ArgumentMatchers.eq(run.halo.app.extension.Secret.class), anyString());
    }

    @Test
    void claimIdentityMismatchReleasesOnlyThatClaimAndCannotReviveOnResume() throws Exception {
        var fixture = new SelfProfileBackupFixtures();
        var manifest = manifest(instance(), fixture.profile, fixture.claim, fixture.settings, fixture.invitation, fixture.registration);
        when(client.fetch(User.class, "owner")).thenReturn(Mono.just(user("owner", AT)));
        var preview = restorer.preview(manifest, stage);
        assertThat(preview.detachAccounts()).isFalse(); // existing instance owner still matches
        assertThat(preview.profileClaims()).singleElement().satisfies(check -> {
            assertThat(check.subject()).isEqualTo("BI1KBU"); assertThat(check.account().matches()).isFalse();
        });
        var job = job("claims", false);
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        var claim = (com.bi1kbu.qsl.reference.ProfileClaim) stored.get("ProfileClaim/sample");
        assertThat(claim.getState()).isEqualTo(com.bi1kbu.qsl.reference.ProfileClaim.State.REVOKED);
        assertThat(claim.getSpec()).isEqualTo(fixture.claim.getSpec());
        assertThat(claim.getProfileId()).isEqualTo("sample"); assertThat(claim.getReviewReason()).contains("重新申请");
        assertThat(((CallsignInstance) stored.get("CallsignInstance/instance")).getSpec().ownerAccountCreatedAt()).isEqualTo(AT);
        var invite = (com.bi1kbu.qsl.invitation.RegistrationInvitation) stored.get("RegistrationInvitation/sample");
        assertThat(invite.getRevokedAt()).isEqualTo(job.getSpec().createdAt()); assertThat(invite.getRegistrationId()).isEqualTo("sample");
        assertThat(((com.bi1kbu.qsl.invitation.InvitationRegistration) stored.get("InvitationRegistration/sample")).getState())
            .isEqualTo(com.bi1kbu.qsl.invitation.InvitationRegistration.State.UNKNOWN);
        // Reintroducing the original identity later does not undo this restore's earlier release.
        when(client.fetch(User.class, "owner")).thenReturn(Mono.just(user("owner", SelfProfileBackupFixtures.AT)));
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        assertThat(((com.bi1kbu.qsl.reference.ProfileClaim) stored.get("ProfileClaim/sample")).getState()).isEqualTo(claim.getState());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"missing", "recreated", "deleted"})
    void restoredMatchingClaimIsRecheckedBeforeCompletionAndOnlyTightened(String later) throws Exception {
        var fixture = new SelfProfileBackupFixtures(); fixture.completed(true);
        var manifest = manifest(fixture.profile, fixture.claim, fixture.invitation, fixture.registration);
        when(client.fetch(User.class, "owner")).thenReturn(Mono.just(user("owner", SelfProfileBackupFixtures.AT)));
        var job = job("recheck", false); restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        assertThat(((com.bi1kbu.qsl.reference.ProfileClaim) stored.get("ProfileClaim/sample")).getState())
            .isEqualTo(com.bi1kbu.qsl.reference.ProfileClaim.State.APPROVED);
        when(client.update(any(Extension.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        var changed = user("owner", later.equals("recreated") ? SelfProfileBackupFixtures.AT.plusSeconds(1) : SelfProfileBackupFixtures.AT);
        if (later.equals("deleted")) { changed.getMetadata().setDeletionTimestamp(AT); }
        when(client.fetch(User.class, "owner")).thenReturn(later.equals("missing") ? Mono.empty() : Mono.just(changed));
        restorer.recheckRestoredProfileClaims(job, manifest, stage, () -> { });
        restorer.recheckRestoredProfileClaims(job, manifest, stage, () -> { });
        assertThat(((com.bi1kbu.qsl.reference.ProfileClaim) stored.get("ProfileClaim/sample")).getState())
            .isEqualTo(com.bi1kbu.qsl.reference.ProfileClaim.State.REVOKED);
        var invite = (com.bi1kbu.qsl.invitation.RegistrationInvitation) stored.get("RegistrationInvitation/sample");
        assertThat(invite.getUsedBy()).isEqualTo(fixture.invitation.getUsedBy()); assertThat(invite.getRevokedAt()).isNull();
        assertThat(((com.bi1kbu.qsl.invitation.InvitationRegistration) stored.get("InvitationRegistration/sample")).getUserCreatedAt())
            .isEqualTo(fixture.registration.getUserCreatedAt());
    }

    @Test
    void matchingDisabledClaimKeepsBindingButDoesNotRestoreInvitationBearerUsability() throws Exception {
        var fixture = new SelfProfileBackupFixtures();
        var same = user("owner", SelfProfileBackupFixtures.AT); same.setSpec(new User.UserSpec()); same.getSpec().setDisabled(true);
        when(client.fetch(User.class, "owner")).thenReturn(Mono.just(same));
        var manifest = manifest(fixture.claim, fixture.profile, fixture.invitation, fixture.registration);
        restorer.restore(job("disabled", false), manifest, stage, ignored -> { }, () -> { });
        var claim = (com.bi1kbu.qsl.reference.ProfileClaim) stored.get("ProfileClaim/sample");
        assertThat(claim.getState()).isEqualTo(fixture.claim.getState()); assertThat(claim.getBusinessRevision()).isEqualTo(fixture.claim.getBusinessRevision());
        assertThat(((com.bi1kbu.qsl.invitation.RegistrationInvitation) stored.get("RegistrationInvitation/sample")).getRevokedAt()).isNotNull();
    }

    private BackupManifest manifest(Extension... values) throws Exception {
        var records = new ArrayList<BackupManifest.RecordFile>();
        for (var value : values) {
            String kind = BackupCatalog.kind(value.getClass().asSubclass(Extension.class));
            String name = value.getMetadata().getName();
            String path = "data/" + kind + "/" + name + ".json";
            Path target = stage.resolve(path);
            Files.createDirectories(target.getParent());
            BackupJson.write(target, value);
            records.add(new BackupManifest.RecordFile(kind, name, path, Files.size(target), BackupArchive.sha256(target)));
        }
        return new BackupManifest(BackupManifest.FORMAT, AT, "2.23.2", records, List.of());
    }

    private static CallsignInstance instance() {
        var value = new CallsignInstance();
        value.setMetadata(RequestIdentity.metadata("instance"));
        value.setSpec(new CallsignInstance.Spec("BI1ABC", "owner", "activity", true, false,
            "historical-actor", AT, "historical-actor", AT, AT, 3));
        return value;
    }

    private static CallsignGrant grant() {
        var value = new CallsignGrant();
        value.setMetadata(RequestIdentity.metadata("grant"));
        value.setSpec(new CallsignGrant.Spec("instance", "operator", AT, "original-role-revision", true,
            CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE, CallsignGrant.Level.READ,
            "historical-actor", AT, "historical-actor", AT, 3));
        return value;
    }

    private static CardDesign design() {
        var value = new CardDesign();
        value.setMetadata(RequestIdentity.metadata("design"));
        value.getMetadata().setVersion(7L);
        value.setSpec(new CardDesign.Spec("instance", "原设计", new CardDesign.Usages(true, false, false), null, true, false, 1L, 100L, "creator", AT, "editor", AT));
        return value;
    }

    private static User user(String name, Instant created) {
        var user = new User();
        user.setMetadata(RequestIdentity.metadata(name));
        user.getMetadata().setCreationTimestamp(created);
        return user;
    }

    private static BackupJob job(String id, boolean detach) {
        var job = new BackupJob();
        job.setMetadata(RequestIdentity.metadata(id));
        job.setSpec(new BackupJob.Spec(BackupJob.Kind.RESTORE, "admin", AT, AT));
        job.setPolicyName("policy");
        job.setDetachAccounts(detach);
        return job;
    }
}
