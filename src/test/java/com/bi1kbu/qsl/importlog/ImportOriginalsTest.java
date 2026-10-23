package com.bi1kbu.qsl.importlog;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import com.bi1kbu.qsl.security.AccessControl;

class ImportOriginalsTest {
    private static final String ATTACHMENT_NAME = "source-batch-123";
    private static final String POLICY_NAME = "local-policy";

    @TempDir
    Path workDir;

    private AttachmentService attachmentService;
    private ReactiveExtensionClient client;
    private Environment environment;
    private ImportOriginals originals;

    @BeforeEach
    void setUp() {
        attachmentService = mock(AttachmentService.class);
        client = mock(ReactiveExtensionClient.class);
        environment = new MockEnvironment().withProperty("halo.work-dir", workDir.toString());
        originals = new ImportOriginals(attachmentService, client, environment);
    }

    @Test
    void uploadUsesCurrentUserCenterPolicyAndPreservesTheUploadedPart() {
        var filePart = mock(FilePart.class);
        when(filePart.filename()).thenReturn("source.adi");
        byte[] rawBytes = new byte[] {0, 10, (byte) 0x80, (byte) 0xff, 13};
        when(filePart.content()).thenReturn(Flux.just(
            new DefaultDataBufferFactory().wrap(rawBytes)));
        var attachment = attachment("local/original.adi");
        var policy = policy("local");
        when(client.fetch(ConfigMap.class, "system-default"))
            .thenReturn(Mono.just(configMap(Map.of("attachment",
                "{\"uc\":{\"policyName\":\"local-policy\",\"groupName\":\"default-group\"}}"))));
        when(client.fetch(ConfigMap.class, "system"))
            .thenReturn(Mono.just(configMap(Map.of("attachment",
                "{\"uc\":{\"groupName\":\"import-source\"}}"))));
        when(client.get(Policy.class, POLICY_NAME)).thenReturn(Mono.just(policy));
        when(attachmentService.upload(eq("operator"), eq(POLICY_NAME), eq("import-source"),
            same(filePart), any()))
            .thenAnswer(invocation -> {
                Consumer<Attachment> beforeCreating = invocation.getArgument(4);
                FilePart forwardedFile = invocation.getArgument(3);
                return DataBufferUtils.join(forwardedFile.content()).map(buffer -> {
                    byte[] actualBytes = new byte[buffer.readableByteCount()];
                    buffer.read(actualBytes);
                    DataBufferUtils.release(buffer);
                    assertArrayEquals(rawBytes, actualBytes);
                    beforeCreating.accept(attachment);
                    return attachment;
                });
            });

        var result = originals.upload(new AccessControl.Actor("operator", false, true, true),
            filePart, ATTACHMENT_NAME).block();

        assertEquals(ATTACHMENT_NAME, result.getMetadata().getName());
        assertEquals(ImportOriginals.SOURCE_ATTACHMENT_MARKER,
            result.getMetadata().getAnnotations().get(ImportOriginals.SOURCE_ATTACHMENT_ANNOTATION));
        verify(attachmentService).upload(eq("operator"), eq(POLICY_NAME), eq("import-source"),
            same(filePart), any());
    }

    @Test
    void readReturnsStoredBytesExactlyAndInfoReportsNativeLinkAndSize() throws Exception {
        byte[] originalBytes = new byte[] {0, 10, (byte) 0x80, (byte) 0xff, 13};
        Path file = workDir.resolve("attachments/upload/source.adi");
        Files.createDirectories(file.getParent());
        Files.write(file, originalBytes);
        var attachment = attachment("upload/source.adi");
        stubSource(attachment);
        when(attachmentService.getPermalink(attachment))
            .thenReturn(Mono.just(URI.create("/upload/source.adi")));

        assertArrayEquals(originalBytes, originals.read(ATTACHMENT_NAME).block());
        var info = originals.info(ATTACHMENT_NAME).block();

        assertNotNull(info);
        assertTrue(info.attachmentExists());
        assertTrue(info.fileExists());
        assertEquals((long) originalBytes.length, info.fileSize());
        assertEquals(URI.create("/upload/source.adi"), info.permalink());
    }

    @Test
    void oversizedLocalOriginalIsRejectedButStillReportedAsPresent() throws Exception {
        Path file = workDir.resolve("attachments/upload/oversized.adi");
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[16 * 1024 * 1024 + 1]);
        var source = attachment("upload/oversized.adi");
        stubSource(source);
        when(attachmentService.getPermalink(source)).thenReturn(Mono.just(URI.create("/upload/oversized.adi")));

        var error = assertThrows(ResponseStatusException.class, () -> originals.read(ATTACHMENT_NAME).block());
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, error.getStatusCode());
        assertTrue(error.getReason().contains("拆分"));
        var info = originals.info(ATTACHMENT_NAME).block();
        assertTrue(info.fileExists());
        assertEquals(16L * 1024 * 1024 + 1, info.fileSize());
    }

    @ParameterizedTest
    @ValueSource(ints = {16777215, 16777216})
    void boundedOriginalReadPreservesBytesAtAndBelowLimit(int size) throws Exception {
        byte[] bytes = new byte[size];
        bytes[0] = 65; bytes[size - 1] = 90;
        Path file = workDir.resolve("attachments/upload/boundary.adi");
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
        stubSource(attachment("upload/boundary.adi"));

        assertArrayEquals(bytes, originals.read(ATTACHMENT_NAME).block());
    }

    @Test
    void deletedAttachmentMetadataIsMissingEvenWhenItsLocalFileStillExists() throws Exception {
        Path file = workDir.resolve("attachments/upload/source.adi");
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[] {1, 2, 3});
        var deleted = attachment("upload/source.adi");
        var metadata = (Metadata) deleted.getMetadata();
        metadata.setDeletionTimestamp(Instant.now());
        stubSource(deleted);

        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
            () -> originals.read(ATTACHMENT_NAME).block()).getStatusCode());
        var info = originals.info(ATTACHMENT_NAME).block();
        assertFalse(info.attachmentExists());
        assertFalse(info.fileExists());
    }

    @Test
    void nativeFileDeletionIsVisibleWithoutReadingTheWholeFile() throws Exception {
        var attachment = attachment("upload/deleted.adi");
        stubSource(attachment);
        when(attachmentService.getPermalink(attachment))
            .thenReturn(Mono.just(URI.create("/upload/deleted.adi")));

        var info = originals.info(ATTACHMENT_NAME).block();

        assertTrue(info.attachmentExists());
        assertFalse(info.fileExists());
        assertEquals(URI.create("/upload/deleted.adi"), info.permalink());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
            () -> originals.read(ATTACHMENT_NAME).block()).getStatusCode());
    }

    @Test
    void localPathTraversalIsRejected() {
        var attachment = attachment("../outside.adi");
        stubSource(attachment);

        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
            () -> originals.read(ATTACHMENT_NAME).block()).getStatusCode());
    }

    private void stubSource(Attachment attachment) {
        when(client.fetch(Attachment.class, ATTACHMENT_NAME)).thenReturn(Mono.just(attachment));
        when(client.get(Policy.class, POLICY_NAME)).thenReturn(Mono.just(policy("local")));
    }

    private static Attachment attachment(String localRelativePath) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(ATTACHMENT_NAME);
        metadata.setAnnotations(Map.of(
            Constant.LOCAL_REL_PATH_ANNO_KEY, localRelativePath,
            ImportOriginals.SOURCE_ATTACHMENT_ANNOTATION,
            ImportOriginals.SOURCE_ATTACHMENT_MARKER));
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setPolicyName(POLICY_NAME);
        attachment.setSpec(spec);
        return attachment;
    }

    private static Policy policy(String templateName) {
        var policy = new Policy();
        var spec = new Policy.PolicySpec();
        spec.setTemplateName(templateName);
        policy.setSpec(spec);
        return policy;
    }

    private static ConfigMap configMap(Map<String, String> data) {
        var config = new ConfigMap();
        config.setData(data);
        return config;
    }
}
