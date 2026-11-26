package com.bi1kbu.qsl.eqsl.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ReactiveExtensionClient;

class EqslBackgroundsTest {
    @TempDir Path directory;
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final Actor alice = new Actor("alice", false, true, true);
    private final CardImage image = new CardImage("image-a", "/upload/card.png");
    private Attachment attachment;
    private Policy policy;
    private EqslBackgrounds backgrounds;

    @BeforeEach
    void setUp() throws Exception {
        backgrounds = new EqslBackgrounds(client, new CardImageService(client),
            new MockEnvironment().withProperty("halo.work-dir", directory.toString()));
        attachment = new Attachment();
        attachment.setMetadata(RequestIdentity.metadata("image-a"));
        attachment.getMetadata().setAnnotations(Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY, "upload/card.png"));
        var spec = new Attachment.AttachmentSpec();
        spec.setOwnerName("alice"); spec.setMediaType("image/png"); spec.setPolicyName("policy-a");
        attachment.setSpec(spec);
        var status = new Attachment.AttachmentStatus();
        // Deliberately unreachable URL: reads must use the verified local file, never HTTP.
        status.setPermalink("http://127.0.0.1:1/upload/card.png");
        attachment.setStatus(status);
        policy = new Policy();
        policy.setMetadata(RequestIdentity.metadata("policy-a"));
        var policySpec = new Policy.PolicySpec(); policySpec.setTemplateName("local"); policy.setSpec(policySpec);
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.just(attachment));
        when(client.fetch(Policy.class, "policy-a")).thenReturn(Mono.just(policy));
        Files.createDirectories(directory.resolve("attachments/upload"));
        Files.write(directory.resolve("attachments/upload/card.png"), picture("png"));
    }

    @Test
    void usesLocalPngAndJpegFilesAndAllowsExistingSharedImageWithoutOwnershipTransfer() throws Exception {
        assertThat(backgrounds.select(alice, "image-a").block()).isEqualTo(image);
        assertThat(backgrounds.loadSelected(alice, "image-a").block().getWidth()).isEqualTo(8);
        attachment.getSpec().setOwnerName("bob");
        fails(400, () -> backgrounds.select(alice, "image-a").block());
        assertThat(backgrounds.load(image).block().getHeight()).isEqualTo(6);
        Files.write(directory.resolve("attachments/upload/card.png"), picture("jpeg"));
        attachment.getSpec().setMediaType("image/jpeg");
        assertThat(backgrounds.load(image).block().getHeight()).isEqualTo(6);
    }

    @Test
    void rejectsRemotePoliciesChangedPathsMissingFilesAndUnsupportedMedia() throws Exception {
        policy.getSpec().setTemplateName("s3");
        fails(400, () -> backgrounds.load(image).block());
        policy.getSpec().setTemplateName("local");
        attachment.getStatus().setPermalink("/upload/replaced.png");
        fails(409, () -> backgrounds.load(image).block());
        attachment.getStatus().setPermalink(image.path());
        attachment.getSpec().setMediaType("image/svg+xml");
        fails(400, () -> backgrounds.load(image).block());
        attachment.getSpec().setMediaType("image/png");
        Files.delete(directory.resolve("attachments/upload/card.png"));
        fails(409, () -> backgrounds.load(image).block());
    }

    @ParameterizedTest
    @ValueSource(strings = {"upload/../secret.png", "../upload/card.png", "upload//card.png", "upload/./card.png", "upload\\card.png", "upload/C:secret.png", "/upload/card.png"})
    void rejectsUnsafeLocalReferences(String path) {
        attachment.getMetadata().setAnnotations(Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY, path));
        fails(409, () -> backgrounds.load(image).block());
    }

    @Test
    void checksDimensionsBeforeDecodingPixelsAndRejectsTruncatedContent() throws Exception {
        byte[] png = picture("png");
        ByteBuffer.wrap(png, 16, 4).putInt(4097);
        var crc = new CRC32(); crc.update(png, 12, 17); ByteBuffer.wrap(png, 29, 4).putInt((int) crc.getValue());
        fails(400, () -> EqslBackgrounds.decode(png));
        assertThatThrownBy(() -> EqslBackgrounds.decode(png)).hasMessageContaining("4096");
        fails(400, () -> EqslBackgrounds.decode(Arrays.copyOf(picture("png"), 40)));
        fails(400, () -> EqslBackgrounds.decode(picture("gif")));
    }

    @Test
    void internalCompressedByteLimitIsEnforcedBeforeDecode() throws Exception {
        var file = directory.resolve("attachments/upload/card.png");
        try (var out = Files.newOutputStream(file)) {
            byte[] block = new byte[1024 * 1024];
            for (int i = 0; i < 20; i++) { out.write(block); }
            out.write(0);
        }
        assertThatThrownBy(() -> backgrounds.load(image).block()).hasMessageContaining("20 MiB");
    }

    @Test
    void attachmentQueryFailureIsNotReportedAsMissingImage() {
        var failure = new IllegalStateException("storage unavailable");
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> backgrounds.load(image).block()).isSameAs(failure);
    }

    private static byte[] picture(String format) throws Exception {
        var output = new ByteArrayOutputStream();
        assertThat(ImageIO.write(new BufferedImage(8, 6, BufferedImage.TYPE_INT_RGB), format, output)).isTrue();
        return output.toByteArray();
    }

    private static void fails(int status, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
