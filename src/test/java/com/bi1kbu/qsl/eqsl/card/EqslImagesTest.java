package com.bi1kbu.qsl.eqsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.mail.EqslMimeComposer;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.SystemSetting;
import run.halo.app.infra.utils.JsonUtils;

class EqslImagesTest {
    private static final String NAME = "eqsl-png-00000000-0000-0000-0000-000000000001";
    private final EqslCard.QsoSnapshot qso = new EqslCard.QsoSnapshot("qso-id", "revision",
        JsonUtils.jsonToObject("""
            {"stationCallsign":"bi1kbu/P","call":"EA8/BG1TEST/M","callSubject":"BG1TEST"}
            """, ApiModels.QsoView.class));
    private final Actor alice = new Actor("alice", false, false, true);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AttachmentService attachments = mock(AttachmentService.class);
    private final EqslOperations operations = new EqslOperations(new QslMaintenance());
    @TempDir Path directory;
    private EqslImages images;
    private Attachment attachment;
    private Policy policy;
    private byte[] bytes;
    private EqslCard.Png png;

    @BeforeEach
    void setUp() throws Exception {
        operations.indexesReady();
        images = new EqslImages(attachments, client,
            new MockEnvironment().withProperty("halo.work-dir", directory.toString()), operations);
        var output = new ByteArrayOutputStream();
        assertThat(ImageIO.write(new BufferedImage(8, 6, BufferedImage.TYPE_INT_RGB), "png", output)).isTrue();
        bytes = output.toByteArray();
        png = new EqslCard.Png(new CardImage(NAME, "/upload/card.png"), EqslImages.sha256(bytes), bytes.length);
        attachment = new Attachment(); attachment.setMetadata(RequestIdentity.metadata(NAME));
        attachment.getMetadata().setAnnotations(new HashMap<>(Map.of(
            EqslImages.MARKER_KEY, EqslImages.MARKER, EqslImages.HASH_KEY, png.sha256(),
            Constant.LOCAL_REL_PATH_ANNO_KEY, "upload/card.png")));
        var spec = new Attachment.AttachmentSpec();
        spec.setOwnerName("alice"); spec.setMediaType("image/png"); spec.setPolicyName("local-policy");
        attachment.setSpec(spec);
        policy = new Policy(); policy.setMetadata(RequestIdentity.metadata("local-policy"));
        var policySpec = new Policy.PolicySpec(); policySpec.setTemplateName("local"); policy.setSpec(policySpec);
        when(client.fetch(Attachment.class, NAME)).thenReturn(Mono.just(attachment));
        when(client.fetch(Policy.class, "local-policy")).thenReturn(Mono.just(policy));
        // A deliberately unreachable URL proves that the send path uses the local file, not HTTP.
        when(attachments.getPermalink(any(Attachment.class))).thenReturn(Mono.just(URI.create("https://127.0.0.1:1/upload/card.png")));
        Files.createDirectories(directory.resolve("attachments/upload"));
        Files.write(file(), bytes);
    }

    @Test
    void attachmentNamesUseConfirmedSubjectsOrRetainEveryUnresolvedCallSegment() {
        var data = mock(ApiModels.QsoView.class);
        when(data.stationCallsign()).thenReturn("EA/BI1KBU/2");
        when(data.call()).thenReturn("F/BG1TEST/P");
        var complex = new EqslCard.QsoSnapshot("qso-id", "revision", data);

        assertThat(EqslImages.fileName(complex)).isEqualTo("F_BG1TEST_P-EA_BI1KBU_2-eQSL.png");
        when(data.callSubject()).thenReturn("BG1TEST");
        assertThat(EqslImages.fileName(complex)).isEqualTo("BG1TEST-EA_BI1KBU_2-eQSL.png");
        when(data.stationCallsign()).thenReturn("BI1KBU/MM");
        assertThat(EqslImages.fileName(complex)).isEqualTo("BG1TEST-BI1KBU-eQSL.png");
    }

    @Test
    void readsExactLocalBytesAndReplaysRestoredAttachmentOwnedByAdministrator() {
        attachment.getSpec().setOwnerName("restoring-admin");
        assertThat(images.read(png).block()).isEqualTo(bytes);
        assertThat(images.save(alice, NAME, qso, bytes).block()).isEqualTo(png);
        verify(attachments, never()).upload(anyString(), anyString(), any(), any(FilePart.class), any());
    }

    @Test
    void uploadPreservesExactPngAndAddsReplayIdentityUsingMergedHaloSettings() {
        configureUpload();
        var uploads = new AtomicInteger();
        byte[] original = bytes.clone();
        when(attachments.upload(eq("alice"), eq("local-policy"), eq("overridden-group"), any(FilePart.class), any()))
            .thenAnswer(call -> Mono.defer(() -> {
                uploads.incrementAndGet();
                FilePart part = call.getArgument(3);
                Consumer<Attachment> decorate = call.getArgument(4);
                assertThat(part.filename()).isEqualTo("BG1TEST-BI1KBU-eQSL.png");
                assertThat(part.headers().getContentType()).isEqualTo(MediaType.IMAGE_PNG);
                assertThat(part.headers().getContentLength()).isEqualTo(original.length);
                return DataBufferUtils.join(part.content()).map(buffer -> {
                    byte[] uploaded = new byte[buffer.readableByteCount()];
                    buffer.read(uploaded); DataBufferUtils.release(buffer);
                    assertThat(uploaded).isEqualTo(original);
                    attachment.setMetadata(RequestIdentity.metadata("temporary-upload-name"));
                    attachment.getMetadata().setAnnotations(Map.of("halo-existing", "retained"));
                    decorate.accept(attachment);
                    return attachment;
                });
            }));
        var saved = images.save(alice, NAME, qso, bytes);
        bytes[bytes.length - 1] ^= 1;
        assertThat(saved.block()).isEqualTo(png);
        assertThat(uploads).hasValue(1);
        assertThat(attachment.getMetadata().getName()).isEqualTo(NAME);
        assertThat(attachment.getSpec().getDisplayName()).isEqualTo("BG1TEST-BI1KBU-eQSL.png");
        assertThat(attachment.getMetadata().getAnnotations()).containsEntry("halo-existing", "retained")
            .containsEntry(EqslImages.MARKER_KEY, EqslImages.MARKER).containsEntry(EqslImages.HASH_KEY, png.sha256());
    }

    @Test
    void remotePolicyCannotSubscribeUploadAndUnknownUploadFailureFencesLaterOperations() {
        configureUpload();
        var uploads = new AtomicInteger();
        when(attachments.upload(anyString(), anyString(), any(), any(FilePart.class), any()))
            .thenReturn(Mono.defer(() -> { uploads.incrementAndGet(); return Mono.error(new IllegalStateException("upload interrupted")); }));
        policy.getSpec().setTemplateName("s3");
        fails(409, () -> images.save(alice, NAME, qso, bytes).block());
        assertThat(uploads).hasValue(0);
        policy.getSpec().setTemplateName("local");
        fails(503, () -> operations.run(() -> images.save(alice, NAME, qso, bytes)).block());
        assertThat(uploads).hasValue(1);
        fails(503, () -> operations.run(() -> Mono.just("must not continue")).block());
    }

    @Test
    void conflictingMarkerDigestDeletionOrContentCannotBeReused() throws Exception {
        attachment.getMetadata().getAnnotations().put(EqslImages.MARKER_KEY, "foreign");
        fails(409, () -> images.save(alice, NAME, qso, bytes).block());
        attachment.getMetadata().getAnnotations().put(EqslImages.MARKER_KEY, EqslImages.MARKER);
        attachment.getMetadata().getAnnotations().put(EqslImages.HASH_KEY, "0".repeat(64));
        fails(409, () -> images.save(alice, NAME, qso, bytes).block());
        fails(409, () -> images.read(png).block());
        attachment.getMetadata().getAnnotations().put(EqslImages.HASH_KEY, png.sha256());
        attachment.getMetadata().setDeletionTimestamp(Instant.EPOCH);
        fails(409, () -> images.read(png).block());
        attachment.getMetadata().setDeletionTimestamp(null);
        byte[] changed = bytes.clone(); changed[changed.length - 1] ^= 1; Files.write(file(), changed);
        fails(409, () -> images.save(alice, NAME, qso, bytes).block());
        Files.delete(file());
        fails(409, () -> images.read(png).block());
        verify(attachments, never()).upload(anyString(), anyString(), any(), any(FilePart.class), any());
    }

    @Test
    void changedPublicPathRemotePolicyAndIncorrectSizeCannotBeSent() {
        when(attachments.getPermalink(attachment)).thenReturn(Mono.just(URI.create("/upload/other.png")));
        fails(409, () -> images.read(png).block());
        when(attachments.getPermalink(attachment)).thenReturn(Mono.just(URI.create(png.image().path())));
        policy.getSpec().setTemplateName("s3");
        fails(409, () -> images.read(png).block());
        policy.getSpec().setTemplateName("local");
        fails(409, () -> images.read(new EqslCard.Png(png.image(), png.sha256(), bytes.length + 1)).block());
    }

    @ParameterizedTest
    @ValueSource(strings = {"upload/../secret.png", "../upload/card.png", "upload//card.png", "upload/./card.png", "upload\\card.png", "upload/C:secret.png", "/upload/card.png"})
    void rejectsUnsafeLocalPaths(String path) {
        attachment.getMetadata().getAnnotations().put(Constant.LOCAL_REL_PATH_ANNO_KEY, path);
        fails(409, () -> images.read(png).block());
    }

    @Test
    void invalidPngInputsAreRejectedBeforeStorageAndReadErrorsRemainVisible() {
        assertThatThrownBy(() -> images.save(alice, "arbitrary", qso, bytes).block()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> images.save(alice, NAME, qso, new byte[32]).block()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> images.save(alice, NAME, qso, new byte[EqslMimeComposer.MAX_PNG_BYTES + 1]).block()).isInstanceOf(IllegalArgumentException.class);
        byte[] invalid = bytes.clone(); invalid[0] = 0;
        assertThatThrownBy(() -> images.save(alice, NAME, qso, invalid).block()).isInstanceOf(IllegalArgumentException.class);
        var failure = new IllegalStateException("attachment storage unavailable");
        when(client.fetch(Attachment.class, NAME)).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> images.read(png).block()).isSameAs(failure);
    }

    private void configureUpload() {
        when(client.fetch(Attachment.class, NAME)).thenReturn(Mono.empty());
        var defaults = new ConfigMap(); defaults.setData(Map.of("attachment", "{\"uc\":{\"policyName\":\"local-policy\",\"groupName\":\"default-group\"}}"));
        var overrides = new ConfigMap(); overrides.setData(Map.of("attachment", "{\"uc\":{\"groupName\":\"overridden-group\"}}"));
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG_DEFAULT)).thenReturn(Mono.just(defaults));
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG)).thenReturn(Mono.just(overrides));
    }
    private Path file() { return directory.resolve("attachments/upload/card.png"); }
    private static void fails(int status, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
