package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.card.CardImage;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.Extension;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

class V2MigrationAttachmentsTest {
    @TempDir Path workDir;
    private ReactiveExtensionClient client;
    private V2MigrationAttachments attachments;
    private Attachment image;
    private Policy policy;
    private Path file;

    @BeforeEach
    void setup() throws IOException {
        client = mock(ReactiveExtensionClient.class);
        attachments = new V2MigrationAttachments(client,
            new MockEnvironment().withProperty("halo.work-dir", workDir.toString()));
        when(client.fetch(eq(Attachment.class), anyString())).thenReturn(Mono.empty());
        when(client.fetch(eq(Policy.class), anyString())).thenReturn(Mono.empty());
        policy = new Policy();
        policy.setMetadata(metadata("local-policy"));
        var policySpec = new Policy.PolicySpec();
        policySpec.setTemplateName("local");
        policy.setSpec(policySpec);
        when(client.fetch(Policy.class, "local-policy")).thenReturn(Mono.just(policy));
        image = image("image-a", "upload/中文 原图.png", "/upload/%E4%B8%AD%E6%96%87%20%E5%8E%9F%E5%9B%BE.png");
        file = workDir.resolve("attachments/upload/中文 原图.png");
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[] {0, 1, -1, 3});
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.just(image));
    }

    @Test
    void capturesOriginalNativeAttachmentAndFileWithoutCopyingOrChangingOwnership() throws Exception {
        var snapshot = attachments.capture(List.of(design("design-a", "image-a")));

        assertThat(snapshot.imagesByDesign()).containsExactly(Map.entry("design-a",
            new CardImage("image-a", imagePath())));
        var check = snapshot.files().getFirst();
        assertThat(check.attachmentName()).isEqualTo("image-a");
        assertThat(check.ownerName()).isEqualTo("original-owner");
        assertThat(check.policyName()).isEqualTo("local-policy");
        assertThat(check.mediaType()).isEqualTo("image/png");
        assertThat(check.relativePath()).isEqualTo("upload/中文 原图.png");
        assertThat(check.size()).isEqualTo(4);
        assertThat(check.sha256()).matches("[a-f0-9]{64}");
        assertThat(check.attachmentSha256()).matches("[a-f0-9]{64}");
        assertThat(check.policySha256()).matches("[a-f0-9]{64}");
        attachments.verify(snapshot);

        assertThat(Files.readAllBytes(file)).containsExactly(0, 1, -1, 3);
        assertThat(image.getSpec().getOwnerName()).isEqualTo("original-owner");
        try (var paths = Files.walk(workDir)) { assertThat(paths.filter(Files::isRegularFile)).containsExactly(file); }
        verify(client, never()).create(any(Extension.class));
        verify(client, never()).update(any(Extension.class));
        verify(client, never()).delete(any(Extension.class));
    }

    @Test
    void sharedOriginalImageIsCheckedOnceAndEveryDesignRetainsItsReference() {
        var snapshot = attachments.capture(List.of(design("design-a", "image-a"), design("design-b", "image-a")));
        assertThat(snapshot.imagesByDesign()).containsOnlyKeys("design-a", "design-b");
        assertThat(snapshot.files()).hasSize(1);
        verify(client).fetch(Attachment.class, "image-a");
        attachments.verify(snapshot);
    }

    @Test
    void checksEveryOriginalTargetImageAndNeverContinuesAfterOneMissingFile() {
        var second = image("image-b", "upload/missing.png", "/upload/missing.png");
        when(client.fetch(Attachment.class, "image-b")).thenReturn(Mono.just(second));
        assertThatThrownBy(() -> attachments.capture(List.of(design("design-a", "image-a"), design("design-b", "image-b"))))
            .isInstanceOfSatisfying(V2MigrationAttachments.InvalidAttachments.class, error -> {
                assertThat(error.code()).isEqualTo("FILE_MISSING");
                assertThat(error.sourceName()).isEqualTo("design-b");
                assertThat(error.attachmentName()).isEqualTo("image-b");
            });
    }

    @Test
    void anExplicitlyImageFreeDesignAndOldReceivedRecordNeedNoAttachmentIo() {
        var received = design("receipt", null);
        received.getData().put("kind", "ReceiveRecord");
        var result = attachments.capture(List.of(design("design-a", null), received));
        assertThat(result.imagesByDesign()).isEmpty();
        assertThat(result.files()).isEmpty();
        attachments.verify(result);
        verify(client, never()).fetch(eq(Attachment.class), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"imagePermalink", "imageThumbnailUrl"})
    void cachedUrlWithoutAttachmentIdentityIsAnUnresolvedImage(String field) {
        var source = design("design-a", null);
        spec(source).put(field, "https://synthetic-private.example/private.png");
        assertCode(() -> attachments.capture(List.of(source)), "IMAGE_REFERENCE_UNRESOLVED");
    }

    @Test
    void persistedSnapshotRoundTripsThroughBothProjectAndHaloMappersAndIsImmutable() throws Exception {
        var snapshot = attachments.capture(List.of(design("design-a", "image-a")));
        var mapper = new ObjectMapper();
        assertThat(mapper.readValue(mapper.writeValueAsString(snapshot), V2MigrationAttachments.Snapshot.class)).isEqualTo(snapshot);
        var restored = JsonUtils.mapper().readValue(JsonUtils.mapper().writeValueAsString(snapshot),
            V2MigrationAttachments.Snapshot.class);
        attachments.verify(restored);
        assertThat(restored).isEqualTo(snapshot);
        assertThatThrownBy(() -> restored.imagesByDesign().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> restored.files().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(restored.toString()).doesNotContain("image-a", "upload", "original-owner");
        assertThat(restored.files().getFirst().toString()).doesNotContain("image-a", "upload", "original-owner");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "deleted", "identity", "spec", "policy"})
    void missingOrInvalidNativeAttachmentNeverFallsBackToOldCachedUrls(String mutation) {
        switch (mutation) {
            case "missing" -> when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.empty());
            case "deleted" -> image.getMetadata().setDeletionTimestamp(Instant.now());
            case "identity" -> image.getMetadata().setName("other");
            case "spec" -> image.setSpec(null);
            case "policy" -> image.getSpec().setPolicyName(null);
            default -> throw new AssertionError(mutation);
        }
        assertCode(() -> attachments.capture(List.of(design("design-a", "image-a"))),
            mutation.equals("missing") ? "ATTACHMENT_MISSING" : mutation.equals("policy") ? "POLICY_NAME_INVALID" : "ATTACHMENT_INVALID");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "remote", "deleted", "identity", "spec"})
    void requiresTheExistingNativeLocalPolicy(String mutation) {
        switch (mutation) {
            case "missing" -> when(client.fetch(Policy.class, "local-policy")).thenReturn(Mono.empty());
            case "remote" -> policy.getSpec().setTemplateName("s3");
            case "deleted" -> policy.getMetadata().setDeletionTimestamp(Instant.now());
            case "identity" -> policy.getMetadata().setName("other");
            case "spec" -> policy.setSpec(null);
            default -> throw new AssertionError(mutation);
        }
        assertCode(() -> attachments.capture(List.of(design("design-a", "image-a"))), "LOCAL_POLICY_REQUIRED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain", "image/*", "not a type", "", "null"})
    void requiresAnExplicitValidImageMediaType(String type) {
        image.getSpec().setMediaType(type.equals("null") ? null : type);
        assertThatThrownBy(() -> attachments.capture(List.of(design("design-a", "image-a"))))
            .isInstanceOf(V2MigrationAttachments.InvalidAttachments.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"//private.example/upload/a.png", "https://user:secret@private.example/upload/a.png",
        "javascript:alert(1)", "https://private.example", "bad path", "upload/a.png", "/upload/another.png"})
    void rejectsUnsafeOrMismatchedPermalinksWithoutPrintingThem(String url) {
        image.getStatus().setPermalink(url);
        assertThatThrownBy(() -> attachments.capture(List.of(design("design-a", "image-a"))))
            .isInstanceOfSatisfying(V2MigrationAttachments.InvalidAttachments.class, error -> {
                assertThat(error.getMessage()).doesNotContain(url, "secret", "private.example");
                assertThat(error.getCause()).isNull();
            });
    }

    @Test
    void missingStatusAndUnknownFileSizeRemainExplicitFailures() {
        var status = image.getStatus();
        image.setStatus(null);
        assertCode(() -> attachments.capture(List.of(design("design-a", "image-a"))), "IMAGE_METADATA_INCOMPLETE");
        image.setStatus(status);
        image.getSpec().setSize(null);
        assertCode(() -> attachments.capture(List.of(design("design-a", "image-a"))), "FILE_SIZE_UNKNOWN");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/upload/a.png", "upload/../a.png", "upload/./a.png", "upload//a.png",
        "upload/a.png/", "upload/C:/a.png", "upload/a\\b.png", "upload/"})
    void refusesInvalidLocalPathsBeforeOpeningAnyFile(String relative) {
        image.getMetadata().setAnnotations(Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY, relative));
        assertCode(() -> attachments.capture(List.of(design("design-a", "image-a"))), "LOCAL_PATH_INVALID");
    }

    @Test
    void absentLocalAnnotationCannotBeReconstructedFromAnImageUrl() {
        image.getMetadata().setAnnotations(null);
        assertCode(() -> attachments.capture(List.of(design("design-a", "image-a"))), "LOCAL_PATH_INVALID");
    }

    @Test
    void missingNonFileAndWrongSizeAreDifferentBlockingProblems() throws Exception {
        Files.delete(file);
        assertCode(() -> attachments.capture(List.of(design("design-a", "image-a"))), "FILE_MISSING");
        Files.createDirectory(file);
        assertCode(() -> attachments.capture(List.of(design("design-a", "image-a"))), "FILE_NOT_REGULAR");
        Files.delete(file);
        Files.writeString(file, "different-size", StandardCharsets.UTF_8);
        assertCode(() -> attachments.capture(List.of(design("design-a", "image-a"))), "FILE_SIZE_MISMATCH");
    }

    @Test
    void continuationRejectsSameSizeContentReplacementAndFileDisappearance() throws Exception {
        var snapshot = attachments.capture(List.of(design("design-a", "image-a")));
        Files.write(file, new byte[] {0, 1, 2, 3});
        assertCode(() -> attachments.verify(snapshot), "ATTACHMENT_CHANGED");
        Files.delete(file);
        assertCode(() -> attachments.verify(snapshot), "FILE_MISSING");
    }

    @ParameterizedTest
    @ValueSource(strings = {"owner", "group", "displayName", "version", "annotation", "domain", "policyVersion", "policyAnnotation"})
    void continuationRejectsEveryNativeMetadataChangeEvenWhenThePathAndBytesAreTheSame(String mutation) {
        var snapshot = attachments.capture(List.of(design("design-a", "image-a")));
        switch (mutation) {
            case "owner" -> image.getSpec().setOwnerName("new-owner");
            case "group" -> image.getSpec().setGroupName("new-group");
            case "displayName" -> image.getSpec().setDisplayName("changed");
            case "version" -> image.getMetadata().setVersion(2L);
            case "annotation" -> image.getMetadata().getAnnotations().put("changed", "private");
            case "domain" -> image.getStatus().setPermalink("https://changed.example" + imagePath());
            case "policyVersion" -> policy.getMetadata().setVersion(2L);
            case "policyAnnotation" -> policy.getMetadata().setAnnotations(Map.of("changed", "private"));
            default -> throw new AssertionError(mutation);
        }
        assertCode(() -> attachments.verify(snapshot), "ATTACHMENT_CHANGED");
    }

    @Test
    void metadataMapOrderingDoesNotCountAsAChange() {
        image.getMetadata().getAnnotations().put("other", "original");
        var snapshot = attachments.capture(List.of(design("design-a", "image-a")));
        var entries = new ArrayList<>(image.getMetadata().getAnnotations().entrySet());
        java.util.Collections.reverse(entries);
        var reordered = new LinkedHashMap<String, String>();
        entries.forEach(entry -> reordered.put(entry.getKey(), entry.getValue()));
        image.getMetadata().setAnnotations(reordered);
        attachments.verify(snapshot);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "directory"})
    void refusesSymbolicLinksIncludingAncestorDirectoryEscapes(String target) throws Exception {
        Path outside = workDir.resolve("outside");
        Files.createDirectory(outside);
        Files.write(outside.resolve("card.png"), new byte[] {0, 1, -1, 3});
        Path link = workDir.resolve("attachments/upload/link");
        try {
            Files.createSymbolicLink(link, target.equals("file") ? outside.resolve("card.png") : outside);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            assumeTrue(false, "Symbolic links are not available to this test process");
        }
        String relative = target.equals("file") ? "upload/link" : "upload/link/card.png";
        image.getMetadata().setAnnotations(Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY, relative));
        image.getStatus().setPermalink("/" + relative);
        assertCode(() -> attachments.capture(List.of(design("design-a", "image-a"))), "LOCAL_PATH_SYMLINK");
    }

    @Test
    void storageErrorsNeverAppearAsMissingImagesOrExposePrivateUnderlyingMessages() {
        when(client.fetch(Attachment.class, "image-a"))
            .thenReturn(Mono.error(new IllegalStateException("https://private.example?secret=original-owner")));
        assertThatThrownBy(() -> attachments.capture(List.of(design("design-a", "image-a"))))
            .isInstanceOfSatisfying(V2MigrationAttachments.InvalidAttachments.class, error -> {
                assertThat(error.code()).isEqualTo("ATTACHMENT_READ_FAILED");
                assertThat(error.sourceName()).isEqualTo("design-a");
                assertThat(error.attachmentName()).isEqualTo("image-a");
                assertThat(error.getMessage()).doesNotContain("private.example", "secret", "original-owner");
                assertThat(error.getCause()).isNull();
            });
    }

    @Test
    void policyReadFailureIsDifferentFromAnUnsupportedPolicy() {
        when(client.fetch(Policy.class, "local-policy"))
            .thenReturn(Mono.error(new IllegalStateException("synthetic-private-policy-setting")));
        assertThatThrownBy(() -> attachments.capture(List.of(design("design-a", "image-a"))))
            .isInstanceOfSatisfying(V2MigrationAttachments.InvalidAttachments.class, error -> {
                assertThat(error.code()).isEqualTo("POLICY_READ_FAILED");
                assertThat(error.getMessage()).doesNotContain("synthetic-private-policy-setting");
                assertThat(error.getCause()).isNull();
            });
    }

    @Test
    void aMissingWorkDirectoryCannotFallBackToTheProcessDirectory() {
        attachments = new V2MigrationAttachments(client, new MockEnvironment());
        assertCode(() -> attachments.capture(List.of(design("design-a", "image-a"))), "WORK_DIR_REQUIRED");
    }

    @Test
    void damagedSnapshotsCannotSilentlySkipAnImageOrAddUnreferencedFiles() {
        var snapshot = attachments.capture(List.of(design("design-a", "image-a")));
        assertCode(() -> new V2MigrationAttachments.Snapshot(snapshot.imagesByDesign(), List.of()), "IMAGE_FILE_CHECK_MISMATCH");
        assertCode(() -> new V2MigrationAttachments.Snapshot(Map.of(), snapshot.files()), "FILE_CHECK_UNREFERENCED");
        assertCode(() -> new V2MigrationAttachments.Snapshot(Map.of("design-a", new CardImage("image-a", "/different")),
            snapshot.files()), "IMAGE_FILE_CHECK_MISMATCH");
        assertCode(() -> new V2MigrationAttachments.Snapshot(snapshot.imagesByDesign(),
            List.of(snapshot.files().getFirst(), snapshot.files().getFirst())), "FILE_CHECK_DUPLICATE_OR_MISSING");
        assertCode(() -> attachments.verify(null), "SNAPSHOT_REQUIRED");
    }

    @Test
    void malformedAndRepeatedSourceIdentitiesNeverOverwriteAReviewedDesign() {
        var source = design("design-a", "image-a");
        assertCode(() -> attachments.capture(List.of(source, source)), "SOURCE_IDENTITY_INVALID");
        source.getData().put("apiVersion", "other/v1alpha1");
        assertCode(() -> attachments.capture(List.of(source)), "SOURCE_IDENTITY_INVALID");
        var invalidSource = design("design-a", "image-a");
        spec(invalidSource).put("imageAttachmentName", List.of("image-a"));
        assertCode(() -> attachments.capture(List.of(invalidSource)), "IMAGE_REFERENCE_INVALID");
    }

    private static Attachment image(String name, String relative, String path) {
        var attachment = new Attachment();
        attachment.setMetadata(metadata(name));
        attachment.getMetadata().setAnnotations(new LinkedHashMap<>(Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY, relative,
            Constant.URI_ANNO_KEY, path)));
        var spec = new Attachment.AttachmentSpec();
        spec.setOwnerName("original-owner");
        spec.setPolicyName("local-policy");
        spec.setMediaType("image/png");
        spec.setDisplayName("原图.png");
        spec.setSize(4L);
        attachment.setSpec(spec);
        var status = new Attachment.AttachmentStatus();
        status.setPermalink("https://current.example" + path);
        attachment.setStatus(status);
        return attachment;
    }

    private static Metadata metadata(String name) {
        var metadata = new Metadata();
        metadata.setName(name);
        metadata.setVersion(1L);
        return metadata;
    }

    private static Unstructured design(String name, String image) {
        var spec = new LinkedHashMap<String, Object>();
        spec.put("cardVersion", "202601");
        spec.put("imageAttachmentName", image);
        if (image != null) { spec.put("imagePermalink", "https://old.example/old-cached-path.png"); }
        var raw = new LinkedHashMap<String, Object>();
        raw.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        raw.put("kind", "StationCard");
        raw.put("metadata", Map.of("name", name));
        raw.put("spec", spec);
        return new Unstructured(raw);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec(Unstructured source) {
        return (Map<String, Object>) source.getData().get("spec");
    }

    private static String imagePath() { return "/upload/%E4%B8%AD%E6%96%87%20%E5%8E%9F%E5%9B%BE.png"; }

    private static void assertCode(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(V2MigrationAttachments.InvalidAttachments.class,
            error -> assertThat(error.code()).isEqualTo(code));
    }
}
