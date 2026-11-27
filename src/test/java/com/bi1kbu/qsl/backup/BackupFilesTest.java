package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.eqsl.render.EqslFontFiles;
import com.bi1kbu.qsl.eqsl.render.EqslTestFonts;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class BackupFilesTest {
    @TempDir Path temp;
    private ReactiveExtensionClient client;
    private Path source;
    private Path target;
    private Path stage;
    private BackupFiles exporter;
    private BackupFiles importer;
    private AttachmentService attachmentService;

    @BeforeEach
    void setup() throws IOException {
        client = mock(ReactiveExtensionClient.class);
        source = Files.createDirectory(temp.resolve("source"));
        target = Files.createDirectory(temp.resolve("target"));
        stage = Files.createDirectory(temp.resolve("stage"));
        Files.createDirectory(stage.resolve("attachments"));
        Files.createDirectory(stage.resolve("files"));
        attachmentService = mock(AttachmentService.class);
        exporter = new BackupFiles(client, new MockEnvironment().withProperty("halo.work-dir", source.toString()), attachmentService);
        importer = new BackupFiles(client, new MockEnvironment().withProperty("halo.work-dir", target.toString()), attachmentService);
        var policy = new Policy();
        var spec = new Policy.PolicySpec();
        spec.setTemplateName("local");
        policy.setSpec(spec);
        when(client.fetch(Policy.class, "policy")).thenReturn(Mono.just(policy));
        when(client.fetch(org.mockito.ArgumentMatchers.eq(Attachment.class), anyString())).thenReturn(Mono.empty());
    }

    @Test
    void restoresPrivateFontBytesAndRejectsTampering() throws Exception {
        var font = EqslTestFonts.record();
        var original = new EqslFontFiles(new MockEnvironment().withProperty("halo.work-dir", source.toString()));
        var restored = new EqslFontFiles(new MockEnvironment().withProperty("halo.work-dir", target.toString()));
        original.save(font, EqslTestFonts.BYTES);
        assertThat(exporter.exportFont(font, stage)).isEqualTo(EqslTestFonts.BYTES.length);
        importer.restoreFont(font, stage);
        importer.restoreFont(font, stage);
        assertThat(restored.read(font)).isEqualTo(EqslTestFonts.BYTES);
        byte[] changed = EqslTestFonts.BYTES.clone();
        changed[changed.length - 1] ^= 1;
        Files.write(BackupFiles.fontArchivePath(stage, font), changed);
        assertThatThrownBy(() -> importer.restoreFont(font, stage)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("字体文件内容与记录不一致");
    }

    @Test
    void exportsOriginalBytesAndChecksDestinationConflicts() throws Exception {
        var attachment = attachment("upload/sub/file.bin");
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.just(attachment));
        Path path = source.resolve("attachments/upload/sub/file.bin");
        Files.createDirectories(path.getParent());
        Files.write(path, new byte[] {0, -1, 3});
        var entry = exporter.exportAttachment("item", stage);
        assertThat(entry.missingReason()).isNull();
        assertThat(entry.originalOwner()).isEqualTo("owner");
        assertThat(Files.readAllBytes(stage.resolve(entry.filePath()))).containsExactly(0, -1, 3);
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.empty());
        importer.preflightAttachment(entry, stage);
        Path conflict = target.resolve("attachments/upload/sub/file.bin");
        Files.createDirectories(conflict.getParent());
        Files.write(conflict, new byte[] {1});
        assertThatThrownBy(() -> importer.preflightAttachment(entry, stage))
            .isInstanceOf(ResponseStatusException.class);
        Files.delete(conflict);
        Files.write(stage.resolve(entry.filePath()), new byte[] {7});
        assertThatThrownBy(() -> importer.preflightAttachment(entry, stage))
            .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void rejectsChangesToUnrelatedMetadataEvenWhenNameOwnerAndPathMatch() throws Exception {
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.just(attachment("upload/missing")));
        var entry = exporter.exportAttachment("item", stage);
        Path metadata = stage.resolve(entry.metadataPath());
        var changed = BackupJson.read(metadata, Attachment.class);
        changed.getSpec().setMediaType("image/png");
        Files.delete(metadata);
        BackupJson.write(metadata, changed);
        assertThatThrownBy(() -> importer.validateArchiveAttachment(entry, stage))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("摘要");
    }

    @Test
    void distinguishesMissingAttachmentAndMissingFile() throws Exception {
        var missing = exporter.exportAttachment("missing", stage);
        assertThat(missing.missingReason()).isEqualTo(BackupFiles.ATTACHMENT_MISSING);
        importer.preflightAttachment(missing, stage);
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.just(attachment("upload/absent")));
        var absent = exporter.exportAttachment("item", stage);
        assertThat(absent.missingReason()).isEqualTo(BackupFiles.FILE_MISSING);
        assertThat(absent.relativePath()).isEqualTo("upload/absent");
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.empty());
        importer.preflightAttachment(absent, stage);
    }

    @Test
    void rejectsTraversalAndNonLocalPolicy() {
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.just(attachment("upload/../outside")));
        assertThatThrownBy(() -> exporter.exportAttachment("item", stage))
            .isInstanceOf(ResponseStatusException.class);
        var remote = new Policy();
        var spec = new Policy.PolicySpec();
        spec.setTemplateName("s3");
        remote.setSpec(spec);
        when(client.fetch(Policy.class, "policy")).thenReturn(Mono.just(remote));
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.just(attachment("upload/file")));
        assertThatThrownBy(() -> exporter.exportAttachment("item", stage))
            .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void refusesSymlinkEvenWhenItPointsInsideWorkDir() throws Exception {
        Path root = Files.createDirectories(source.resolve("attachments/upload"));
        Path real = Files.createDirectory(root.resolve("real"));
        try {
            Files.createSymbolicLink(root.resolve("link"), real);
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            assumeTrue(false, "Symbolic links unavailable: " + e);
        }
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.just(attachment("upload/link/file")));
        assertThatThrownBy(() -> exporter.exportAttachment("item", stage))
            .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void restoreClaimsFileAndResumesOnlyItsOwnAttachment() throws Exception {
        var sourceAttachment = attachment("upload/file.bin");
        var status = new Attachment.AttachmentStatus();
        status.setPermalink("https://old.example/upload/file.bin");
        sourceAttachment.setStatus(status);
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.just(sourceAttachment));
        Path original = source.resolve("attachments/upload/file.bin");
        Files.createDirectories(original.getParent());
        Files.write(original, new byte[] {1, 2, 3});
        var entry = exporter.exportAttachment("item", stage);
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.empty());
        when(attachmentService.getPermalink(org.mockito.ArgumentMatchers.any(Attachment.class)))
            .thenReturn(Mono.just(java.net.URI.create("https://new.example/upload/file.bin")));
        when(client.create(org.mockito.ArgumentMatchers.any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        importer.restoreAttachment(entry, stage, "job-1", "admin", "policy");
        Path restored = target.resolve("attachments/upload/file.bin");
        assertThat(Files.readAllBytes(restored)).containsExactly(1, 2, 3);
        assertThat(Files.isSameFile(restored, stage.resolveSibling("stage.claims").resolve("item.partial"))).isTrue();
        var captor = org.mockito.ArgumentCaptor.forClass(Attachment.class);
        org.mockito.Mockito.verify(client).create(captor.capture());
        var created = captor.getValue();
        assertThat(created.getSpec().getOwnerName()).isEqualTo("admin");
        assertThat(created.getSpec().getGroupName()).isNull();
        assertThat(created.getStatus().getPermalink()).isEqualTo("https://new.example/upload/file.bin");
        assertThat(created.getMetadata().getAnnotations()).containsEntry(BackupFiles.RESTORE_JOB_ANNOTATION, "job-1");
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.just(created));
        created.getStatus().setThumbnails(Map.of());
        importer.restoreAttachment(entry, stage, "job-1", "admin", "policy");
        created.getStatus().setThumbnails(Map.of("S", "/upload/file.bin?width=400", "XL", "/upload/file.bin?width=1600"));
        importer.restoreAttachment(entry, stage, "job-1", "admin", "policy");
        created.getStatus().setPermalink("https://new.example/upload/other.bin");
        assertThatThrownBy(() -> importer.restoreAttachment(entry, stage, "job-1", "admin", "policy"))
            .isInstanceOf(ResponseStatusException.class);
        created.getStatus().setPermalink("https://new.example/upload/file.bin");
        created.getSpec().setOwnerName("other");
        assertThatThrownBy(() -> importer.restoreAttachment(entry, stage, "job-1", "admin", "policy"))
            .isInstanceOf(ResponseStatusException.class);
        created.getSpec().setOwnerName("admin");
        assertThatThrownBy(() -> importer.restoreAttachment(entry, stage, "other-job", "admin", "policy"))
            .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void sameBytesWithoutClaimDoNotPermitTakingOverExistingFile() throws Exception {
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.just(attachment("upload/file")));
        Path original = source.resolve("attachments/upload/file");
        Files.createDirectories(original.getParent());
        Files.write(original, new byte[] {1});
        var entry = exporter.exportAttachment("item", stage);
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.empty());
        when(attachmentService.getPermalink(org.mockito.ArgumentMatchers.any(Attachment.class)))
            .thenReturn(Mono.just(java.net.URI.create("https://new.example/upload/file")));
        Path conflict = target.resolve("attachments/upload/file");
        Files.createDirectories(conflict.getParent());
        Files.write(conflict, new byte[] {1});
        assertThatThrownBy(() -> importer.restoreAttachment(entry, stage, "job-1", "admin", "policy"))
            .isInstanceOf(ResponseStatusException.class);
        assertThat(Files.exists(stage.resolveSibling("stage.claims").resolve("item.json"))).isFalse();
    }

    @Test
    void restorationPreservesGeneratedPngMarkerAndDigestEvenWhenTheOriginalFileWasMissing() throws Exception {
        var marked = attachment("upload/generated.png");
        marked.getSpec().setMediaType("image/png");
        marked.getMetadata().setAnnotations(Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY, "upload/generated.png",
            com.bi1kbu.qsl.eqsl.card.EqslImages.MARKER_KEY, com.bi1kbu.qsl.eqsl.card.EqslImages.MARKER,
            com.bi1kbu.qsl.eqsl.card.EqslImages.HASH_KEY, "a".repeat(64)));
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.just(marked));
        var entry = exporter.exportAttachment("item", stage);
        when(client.fetch(Attachment.class, "item")).thenReturn(Mono.empty());
        when(attachmentService.getPermalink(org.mockito.ArgumentMatchers.any(Attachment.class)))
            .thenReturn(Mono.just(java.net.URI.create("https://new.example/upload/generated.png")));
        when(client.create(org.mockito.ArgumentMatchers.any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        importer.restoreAttachment(entry, stage, "job-1", "admin", "policy");
        var captured = org.mockito.ArgumentCaptor.forClass(Attachment.class);
        org.mockito.Mockito.verify(client).create(captured.capture());
        assertThat(captured.getValue().getMetadata().getAnnotations())
            .containsEntry(com.bi1kbu.qsl.eqsl.card.EqslImages.MARKER_KEY, com.bi1kbu.qsl.eqsl.card.EqslImages.MARKER)
            .containsEntry(com.bi1kbu.qsl.eqsl.card.EqslImages.HASH_KEY, "a".repeat(64));
    }

    private static Attachment attachment(String relative) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName("item");
        metadata.setAnnotations(Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY, relative));
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setOwnerName("owner");
        spec.setPolicyName("policy");
        attachment.setSpec(spec);
        return attachment;
    }
}
