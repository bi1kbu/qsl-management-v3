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
import com.bi1kbu.qsl.eqsl.render.EqslTestFonts;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.Alignment;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.VerticalAlignment;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.bi1kbu.qsl.eqsl.send.EqslSendItem;
import com.bi1kbu.qsl.eqsl.send.EqslSendTask;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateLayout;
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
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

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
    void cancelledBuildPreservesTheConfirmedSelectionInBackup() throws Exception {
        var values = new EqslBackupFixtures("station", "record");
        var spec = values.task.getSpec();
        var original = spec.plan().getFirst();
        var plan = new EqslSendTask.Plan(1, original.qso(), original.imageTemplate(), null,
            null, null, null, List.of(), null, null, false);
        values.task.setSpec(new EqslSendTask.Spec(spec.callsignId(), spec.requestDigest(), List.of(plan),
            spec.createdBy(), spec.createdAt()));
        values.task.setTaskType(EqslSendTask.Kind.BUILD);
        values.task.setState(EqslSendTask.State.CANCELLED);
        values.task.setSelectedItemNumbers(List.of(1));
        var records = List.of(values.qso, values.image, values.card, values.task);
        validate(records);

        Path file = stage.resolve("task-selection.json");
        BackupJson.write(file, values.task);
        var raw = (ObjectNode) BackupJson.read(file, JsonNode.class);
        raw.putArray("selectedItemNumbers").add("1");
        Files.delete(file);
        BackupJson.write(file, raw);
        assertThatThrownBy(() -> new EqslBackupValidation(new HashMap<>()).accept(values.task, file))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("整数序号");

        values.task.setSelectedItemNumbers(List.of(2));
        assertThatThrownBy(() -> validate(records)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("项目序号无效");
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

    @ParameterizedTest
    @MethodSource("textAlignments")
    @SuppressWarnings({"removal", "deprecation"})
    void backupRoundTripPreservesAlignmentInTemplatesAndFrozenHistory(Alignment horizontal, VerticalAlignment vertical) throws Exception {
        var values = new EqslBackupFixtures("station", "record");
        var restored = new ArrayList<Extension>();
        int layouts = 0;
        for (var value : values.all()) {
            JsonNode stored = JsonUtils.mapper().valueToTree(value);
            for (var element : stored.findParents("alignment")) {
                ((ObjectNode) element).put("alignment", horizontal.name());
                if (vertical == null) { ((ObjectNode) element).remove("verticalAlignment"); }
                else { ((ObjectNode) element).put("verticalAlignment", vertical.name()); }
                layouts++;
            }
            Path original = stage.resolve(value.getKind() + "-original.json");
            Path exported = stage.resolve(value.getKind() + "-exported.json");
            BackupJson.write(original, stored);
            var decoded = BackupJson.read(original, value.getClass());
            BackupJson.write(exported, decoded);
            assertThat(BackupJson.read(exported, JsonNode.class)).as(value.getKind() + " frozen layout survives backup restore/export")
                .isEqualTo(BackupJson.read(original, JsonNode.class));
            restored.add(decoded);
        }
        assertThat(layouts).isEqualTo(4); // Mutable template, card snapshot, send plan and delivery history.
        validate(restored);
        var template = restored.stream().filter(EqslTemplate.class::isInstance).map(EqslTemplate.class::cast).findFirst().orElseThrow();
        var layoutService = new EqslTemplateLayout();
        var layout = layoutService.validate(template.getSpec().layout());
        assertThat(layout.elements().getFirst().verticalAlignment()).isEqualTo(vertical);
        var box = layoutService.resolve(layout, Map.of("call", "BG1TEST"), EqslTestFonts.RENDER_FONTS).getFirst();
        assertThat(box.alignment()).isEqualTo(horizontal);
        assertThat(box.verticalAlignment()).isEqualTo(vertical == null ? VerticalAlignment.TOP : vertical);
    }

    @ParameterizedTest
    @MethodSource("invalidBackupAlignments")
    @SuppressWarnings({"removal", "deprecation"})
    void backupRejectsInvalidVerticalAlignmentInsteadOfCoercingItOrTreatingItAsLegacyTop(String kind, String token) throws Exception {
        var value = new EqslBackupFixtures("station", "record").all().stream()
            .filter(candidate -> kind.equals(candidate.getKind())).findFirst().orElseThrow();
        JsonNode stored = JsonUtils.mapper().valueToTree(value);
        var elements = stored.findParents("alignment");
        assertThat(elements).hasSize(1);
        ((ObjectNode) elements.getFirst()).set("verticalAlignment", JsonUtils.mapper().readTree(token));
        String relative = "data/" + kind + "/record.json";
        Path file = stage.resolve(relative);
        Files.createDirectories(file.getParent());
        BackupJson.write(file, stored);
        var record = new BackupManifest.RecordFile(kind, "record", relative, Files.size(file), BackupArchive.sha256(file));
        BackupJson.write(stage.resolve("manifest.json"), new BackupManifest(3, Instant.EPOCH, "2.23.2", List.of(record), List.of()));
        var inventory = new BackupInventory(mock(ReactiveExtensionClient.class), mock(BackupFiles.class));
        assertThatThrownBy(() -> inventory.validate(stage)).satisfies(error -> {
            if (error instanceof ResponseStatusException) { assertThat(error).hasMessageContaining("垂直对齐"); }
            else { assertThat(error).isInstanceOf(java.io.IOException.class).hasMessageContaining("VerticalAlignment"); }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"EqslTemplate", "EqslCard", "EqslSendTask", "EqslSendAttempt"})
    @SuppressWarnings({"removal", "deprecation"})
    void explicitNullVerticalAlignmentRetainsLegacyTopBehaviorAfterBackupRead(String kind) throws Exception {
        var value = new EqslBackupFixtures("station", "record").all().stream()
            .filter(candidate -> kind.equals(candidate.getKind())).findFirst().orElseThrow();
        JsonNode stored = JsonUtils.mapper().valueToTree(value);
        var elements = stored.findParents("alignment");
        assertThat(elements).hasSize(1);
        ((ObjectNode) elements.getFirst()).putNull("verticalAlignment");
        Path file = stage.resolve(kind + "-null.json");
        BackupJson.write(file, stored);
        var restored = BackupJson.read(file, value.getClass());
        new EqslBackupValidation(new HashMap<>()).accept(restored, file);
        JsonNode restoredJson = JsonUtils.mapper().valueToTree(restored);
        assertThat(restoredJson.findParents("alignment").getFirst().has("verticalAlignment")).isFalse();
        var layout = JsonUtils.jsonToObject(restoredJson.findParents("elements").getFirst().toString(),
            com.bi1kbu.qsl.eqsl.template.EqslTemplateModels.Layout.class);
        var layouts = new EqslTemplateLayout();
        assertThat(layouts.resolve(layouts.validate(layout), Map.of("call", "BG1TEST"), EqslTestFonts.RENDER_FONTS).getFirst().verticalAlignment())
            .isEqualTo(VerticalAlignment.TOP);
    }

    private static Stream<Arguments> textAlignments() {
        return java.util.Arrays.stream(Alignment.values()).flatMap(horizontal ->
            Stream.concat(Stream.<VerticalAlignment>of((VerticalAlignment) null), java.util.Arrays.stream(VerticalAlignment.values()))
                .map(vertical -> Arguments.of(horizontal, vertical)));
    }

    private static Stream<Arguments> invalidBackupAlignments() {
        return Stream.of("EqslTemplate", "EqslCard", "EqslSendTask", "EqslSendAttempt").flatMap(kind ->
            Stream.of("0", "1", "2", "\"1\"", "\"\"", "true", "{}", "\"BASELINE\"")
                .map(token -> Arguments.of(kind, token)));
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
        var withFont = new ArrayList<>(values);
        withFont.add(EqslTestFonts.record());
        EqslTestFonts.stage(stage);
        for (var value : withFont) {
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
