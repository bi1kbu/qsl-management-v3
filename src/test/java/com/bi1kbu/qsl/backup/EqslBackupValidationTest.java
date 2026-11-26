package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.card.EqslImages;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettings;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.bi1kbu.qsl.eqsl.send.EqslSendItem;
import com.bi1kbu.qsl.eqsl.send.EqslSendTask;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ReactiveExtensionClient;

class EqslBackupValidationTest {
    @TempDir Path stage;

    @Test
    void draftAndPartiallyWrittenAttemptAreValidAndSnapshotsRemainIndependentOfCurrentQso() throws Exception {
        var values = new EqslBackupFixtures("station", "record");
        validate(List.of(values.qso, values.image, values.mail, values.card, values.task));
        values.attempt.setState(EqslSendAttempt.State.UNKNOWN);
        values.attempt.setCompletedAt(Instant.EPOCH.plusSeconds(1));
        values.qso.setBusinessRevision("source-was-edited");
        values.qso.setDeleted(true);
        validate(values.all());
        values.item.setState(EqslSendItem.State.SENDING);
        values.item.setAttemptId("record");
        values.attempt.setState(EqslSendAttempt.State.ACCEPTED);
        values.attempt.setAcceptedAt(Instant.EPOCH.plusSeconds(1));
        validate(values.all());
    }

    @Test
    void acceptedAttemptCanRetainEarlierCardSnapshotAfterLaterCardChanges() throws Exception {
        var values = new EqslBackupFixtures("station", "record");
        var old = values.card.getCurrentSnapshot();
        values.card.retainCurrentSnapshot();
        values.card.setCurrentSnapshot(new EqslCard.Snapshot("new-snapshot", "new-command", old.qso(), old.template(),
            new EqslCard.Png(new CardImage("new-image", "/upload/new.png"), "b".repeat(64), 200), "actor", Instant.EPOCH.plusSeconds(10)));
        validate(values.all());
        assertThat(BackupCatalog.collectAttachmentNames(values.card)).containsExactlyInAnyOrder("missing-original", "generated", "new-image");
    }

    @ParameterizedTest
    @ValueSource(strings = {"orphan-instance", "missing-qso", "wrong-card-qso", "cross-scope-item", "missing-task",
        "wrong-attempt-card", "missing-history", "changed-email", "changed-subject", "duplicate-item", "duplicate-active-card"})
    void rejectsBrokenBusinessLinksAndFrozenHistory(String kind) throws Exception {
        var values = new EqslBackupFixtures("station", "record");
        var records = new ArrayList<>(values.all());
        switch (kind) {
            case "orphan-instance" -> values.card.setSpec(new EqslCard.Spec("other", "record", "actor", Instant.EPOCH));
            case "missing-qso" -> records.remove(values.qso);
            case "wrong-card-qso" -> values.card.setSpec(new EqslCard.Spec("station", "other", "actor", Instant.EPOCH));
            case "cross-scope-item" -> values.item.setSpec(new EqslSendItem.Spec("other", "record", 1));
            case "missing-task" -> records.remove(values.task);
            case "wrong-attempt-card" -> { values.item.setAttemptId("record"); values.item.setCardId("missing"); }
            case "missing-history" -> {
                var old = values.card.getCurrentSnapshot();
                values.card.setCurrentSnapshot(new EqslCard.Snapshot("new", "new", old.qso(), old.template(), old.png(), old.createdBy(), old.createdAt()));
            }
            case "changed-email", "changed-subject" -> {
                var s = values.attempt.getSpec();
                values.attempt.setSpec(new EqslSendAttempt.Spec(s.callsignId(), s.cardId(), s.taskId(), s.itemNumber(), s.cardSnapshot(),
                    s.mailTemplate(), kind.equals("changed-email") ? "different@example.test" : s.recipientAddress(),
                    kind.equals("changed-subject") ? "changed" : s.subject(), s.body(), s.senderAddress(), s.senderDisplayName(), s.actor(), s.startedAt()));
            }
            case "duplicate-item" -> { var item = new EqslSendItem(); item.setMetadata(RequestIdentity.metadata("duplicate")); item.setSpec(values.item.getSpec()); records.add(item); }
            case "duplicate-active-card" -> {
                var card = new EqslCard(); card.setMetadata(RequestIdentity.metadata("duplicate")); card.setSpec(values.card.getSpec());
                card.setBusinessRevision("another"); card.setCurrentSnapshot(values.card.getCurrentSnapshot()); records.add(card);
            }
            default -> throw new AssertionError(kind);
        }
        assertThatThrownBy(() -> validate(records)).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void voidedCardDoesNotConflictWithReplacementActiveCard() throws Exception {
        var old = new EqslBackupFixtures("station", "record");
        old.card.setVoided(true); old.card.setVoidReason("replaced"); old.card.setVoidedBy("actor"); old.card.setVoidedAt(Instant.EPOCH);
        var replacement = new EqslCard(); replacement.setMetadata(RequestIdentity.metadata("replacement")); replacement.setSpec(old.card.getSpec());
        replacement.setBusinessRevision("replacement"); replacement.setCurrentSnapshot(old.card.getCurrentSnapshot());
        var records = new ArrayList<>(old.all()); records.add(replacement);
        validate(records);
    }

    @ParameterizedTest
    @ValueSource(strings = {"fractional-layout", "string-layout", "fractional-bytes", "string-number", "mail-header"})
    void rawArchiveCannotCoerceLayoutAndCountersOrInjectMailHeader(String kind) throws Exception {
        var values = new EqslBackupFixtures("station", "record");
        Extension target = kind.equals("string-number") ? values.item : values.card;
        Path file = stage.resolve("changed.json"); BackupJson.write(file, target);
        ObjectNode node = (ObjectNode) BackupJson.read(file, JsonNode.class);
        if (kind.equals("fractional-layout")) { ((ObjectNode) node.at("/currentSnapshot/template/layout")).put("width", 300.5); }
        if (kind.equals("string-layout")) { ((ObjectNode) node.at("/currentSnapshot/template/layout")).put("width", "300"); }
        if (kind.equals("fractional-bytes")) { ((ObjectNode) node.at("/currentSnapshot/png")).put("bytes", 100.5); }
        if (kind.equals("string-number")) { ((ObjectNode) node.path("spec")).put("number", "1"); }
        if (kind.equals("mail-header")) {
            var s = values.mail.getSpec();
            values.mail.setSpec(new com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplate.Spec(s.callsignId(), s.name(), true,
                "bad\r\nBcc: injected@example.test", s.body(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
            assertThatThrownBy(() -> archive(values.all())).isInstanceOf(ResponseStatusException.class).hasMessageContaining("邮件模板");
            return;
        }
        Files.delete(file); BackupJson.write(file, node);
        var check = new EqslBackupValidation(new HashMap<>());
        assertThatThrownBy(() -> check.accept(target, file)).isInstanceOf(ResponseStatusException.class).hasMessageContaining("整数");
    }

    @Test
    void generatedImageMetadataAndHistoryHashesMustAgree() throws Exception {
        var values = new EqslBackupFixtures("station", "record");
        var check = validate(values.all());
        var attachment = marked("generated", EqslBackupFixtures.HASH);
        var entry = new BackupManifest.AttachmentFile("generated", "attachments/generated.json", "meta", "owner", "upload/generated.png",
            "files/generated", 100, EqslBackupFixtures.HASH, null);
        assertThat(check.attachment(attachment, entry)).isTrue();
        attachment.getMetadata().getAnnotations().put(EqslImages.HASH_KEY, "b".repeat(64));
        assertThatThrownBy(() -> check.attachment(attachment, entry)).isInstanceOf(ResponseStatusException.class).hasMessageContaining("摘要");
    }

    @Test
    void orphanMarkedPngIsExportedAndValidatedWithoutCardReference() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var files = mock(BackupFiles.class);
        when(client.listAll(any(), any(), any())).thenReturn(Flux.empty());
        var orphan = marked("orphan", EqslBackupFixtures.HASH);
        when(client.listAll(org.mockito.ArgumentMatchers.eq(Attachment.class), any(), any())).thenReturn(Flux.just(orphan));
        when(files.exportAttachment(org.mockito.ArgumentMatchers.eq("orphan"), any())).thenAnswer(invocation -> {
            Path exported = invocation.getArgument(1); Path metadata = exported.resolve("attachments/orphan.json");
            BackupJson.write(metadata, orphan);
            return new BackupManifest.AttachmentFile("orphan", "attachments/orphan.json", BackupArchive.sha256(metadata), "owner",
                "upload/orphan.png", null, 0, null, BackupFiles.FILE_MISSING);
        });
        var inventory = new BackupInventory(client, files);
        Path exported = stage.resolve("export");
        var manifest = inventory.export(exported, () -> { });
        assertThat(manifest.attachments()).extracting(BackupManifest.AttachmentFile::name).containsExactly("orphan");
        assertThat(inventory.validate(exported)).isEqualTo(manifest);
    }

    @Test
    void qrzExportProjectionDropsAllReferencesWithoutMutatingSource() {
        var original = new EqslBackupFixtures("station", "record").qrz;
        original.setRetiredCredentialRefs(List.of("old-secret"));
        var exported = (QrzSettings) BackupCatalog.exportValue(original);
        assertThat(exported.getSpec().method()).isEqualTo(original.getSpec().method());
        assertThat(exported.getSpec().xmlCredentialRef()).isNull();
        assertThat(exported.getSpec().webCredentialRef()).isNull();
        assertThat(exported.getRetiredCredentialRefs()).isEmpty();
        assertThat(original.getSpec().xmlCredentialRef()).isEqualTo("xml-secret-reference");
        assertThat(original.getRetiredCredentialRefs()).containsExactly("old-secret");
    }

    private EqslBackupValidation validate(List<? extends Extension> values) throws Exception {
        var check = new EqslBackupValidation(new HashMap<>());
        int count = 0;
        for (var value : values) {
            Path path = stage.resolve("object-" + System.nanoTime() + "-" + count++ + ".json");
            BackupJson.write(path, value); check.accept(value, path);
        }
        check.finish(Set.of("station")); return check;
    }

    private void archive(List<Extension> values) throws Exception {
        var records = new ArrayList<BackupManifest.RecordFile>();
        for (var value : values) {
            String path = "data/" + value.getKind() + "/" + value.getMetadata().getName() + ".json";
            Files.createDirectories(stage.resolve(path).getParent()); BackupJson.write(stage.resolve(path), value);
            records.add(new BackupManifest.RecordFile(value.getKind(), value.getMetadata().getName(), path,
                Files.size(stage.resolve(path)), BackupArchive.sha256(stage.resolve(path))));
        }
        BackupJson.write(stage.resolve("manifest.json"), new BackupManifest(3, Instant.EPOCH, "2.23.2", records, List.of()));
        new BackupInventory(mock(ReactiveExtensionClient.class), mock(BackupFiles.class)).validate(stage);
    }

    private static Attachment marked(String name, String hash) {
        var value = new Attachment(); value.setMetadata(RequestIdentity.metadata(name));
        value.getMetadata().setAnnotations(new HashMap<>(Map.of(EqslImages.MARKER_KEY, EqslImages.MARKER, EqslImages.HASH_KEY, hash)));
        var spec = new Attachment.AttachmentSpec(); spec.setMediaType("image/png"); value.setSpec(spec);
        return value;
    }
}
