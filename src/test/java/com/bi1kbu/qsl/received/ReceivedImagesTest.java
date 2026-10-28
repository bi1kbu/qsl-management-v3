package com.bi1kbu.qsl.received;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

class ReceivedImagesTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ReceivedImages images = new ReceivedImages(client, new CardImageService(client));
    private final Actor alice = new Actor("alice", false, true, true);

    @Test
    void normalizesOptionalListAndPurposeAndRejectsDuplicatesMissingSidesAndInvalidLengths() {
        assertThat(ReceivedImages.normalize(null)).isEmpty();
        assertThat(ReceivedImages.normalize(List.of(new ReceivedModels.ImageInput(" image-a ", ReceivedImage.Side.FRONT, " 用途 "))))
            .containsExactly(new ReceivedModels.ImageInput("image-a", ReceivedImage.Side.FRONT, "用途"));
        for (List<ReceivedModels.ImageInput> input : List.of(
            Arrays.asList((ReceivedModels.ImageInput) null),
            List.of(new ReceivedModels.ImageInput("image-a", null, null)),
            List.of(new ReceivedModels.ImageInput(" ", ReceivedImage.Side.FRONT, null)),
            List.of(new ReceivedModels.ImageInput("a".repeat(254), ReceivedImage.Side.FRONT, null)),
            List.of(new ReceivedModels.ImageInput("image-a", ReceivedImage.Side.OTHER, "注".repeat(501))),
            List.of(new ReceivedModels.ImageInput("image-a", ReceivedImage.Side.FRONT, null),
                new ReceivedModels.ImageInput(" image-a ", ReceivedImage.Side.BACK, null)))) {
            invalid(() -> ReceivedImages.normalize(input));
        }
        assertThat(ReceivedImages.normalize(List.of(new ReceivedModels.ImageInput("a".repeat(253),
            ReceivedImage.Side.OTHER, "注".repeat(500))))).singleElement().satisfies(value -> {
                assertThat(value.attachmentName()).hasSize(253);
                assertThat(value.purpose()).hasSize(500);
            });
    }

    @Test
    void collaboratorRetainsOriginalReferenceWithoutReselectingFileAndArchivesChangedPurpose() {
        var current = new ReceivedImage("image-a", "/upload/original.jpg", "保存时文件名.jpg", ReceivedImage.Side.FRONT, null);
        var collaborator = new Actor("bob", false, true, true);
        var selected = images.select(collaborator,
            List.of(new ReceivedModels.ImageInput("image-a", ReceivedImage.Side.OTHER, "细节照片")), List.of(current)).block();
        assertThat(selected).containsExactly(new ReceivedImage("image-a", current.path(), current.fileName(),
            ReceivedImage.Side.OTHER, "细节照片"));
        verify(client, never()).fetch(eq(Attachment.class), anyString());
        var history = ReceivedImages.history(List.of(current), List.of(), selected);
        assertThat(history).containsExactly(current);
        assertThat(ReceivedImages.history(List.of(current), history, selected)).containsExactly(current);
        assertThat(ReceivedImages.history(selected, history, List.of())).containsExactly(current, selected.getFirst());
    }

    @Test
    void selectionSnapshotsCurrentHaloDisplayNameAndRetainedImageDoesNotChangeAfterRename() {
        var attachment = attachment("alice", "image/jpeg", "https://old.example/upload/original.jpg", "上传时已改名.jpg");
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.just(attachment));
        var input = List.of(new ReceivedModels.ImageInput("image-a", ReceivedImage.Side.FRONT, null));
        var selected = images.select(alice, input, List.of()).block();
        assertThat(selected).containsExactly(new ReceivedImage("image-a", "/upload/original.jpg", "上传时已改名.jpg",
            ReceivedImage.Side.FRONT, null));
        attachment.getSpec().setDisplayName("后来重命名.jpg");
        attachment.getStatus().setPermalink("https://new.example/upload/original.jpg");
        var retained = images.select(alice, input, selected).block();
        assertThat(retained).isEqualTo(selected);
        assertThat(images.view(selected).block()).singleElement().satisfies(value -> {
            assertThat(value.reference().fileName()).isEqualTo("上传时已改名.jpg");
            assertThat(value.url()).isEqualTo("https://new.example/upload/original.jpg");
        });
    }

    @Test
    void missingChangedAndDeletedSourcesKeepSavedReferenceAndNeverSubstituteAnotherImage() {
        var saved = new ReceivedImage("image-a", "/upload/original.jpg", "原图.jpg", ReceivedImage.Side.FRONT, null);
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.empty());
        assertUnavailable(saved);
        when(client.fetch(Attachment.class, "image-a"))
            .thenReturn(Mono.just(attachment("alice", "image/jpeg", "/upload/replacement.jpg", "新图.jpg")));
        assertUnavailable(saved);
        var deleted = attachment("alice", "image/jpeg", saved.path(), "原图.jpg");
        deleted.getMetadata().setDeletionTimestamp(Instant.EPOCH);
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.just(deleted));
        assertUnavailable(saved);
        assertThat(images.view(List.of()).block()).isEmpty();
    }

    @Test
    void selectingNewImageRequiresPersonalValidPictureEvenForSuperuser() {
        var input = List.of(new ReceivedModels.ImageInput("image-a", ReceivedImage.Side.FRONT, null));
        when(client.fetch(Attachment.class, "image-a"))
            .thenReturn(Mono.just(attachment("bob", "image/jpeg", "/upload/original.jpg", "文件.jpg")));
        invalid(() -> images.select(alice, input, List.of()).block());
        invalid(() -> images.select(new Actor("admin", true, false, true), input, List.of()).block());
        when(client.fetch(Attachment.class, "image-a"))
            .thenReturn(Mono.just(attachment("alice", "text/plain", "/upload/text.txt", "文本.txt")));
        invalid(() -> images.select(alice, input, List.of()).block());
        when(client.fetch(Attachment.class, "image-a"))
            .thenReturn(Mono.just(attachment("alice", "image/jpeg", "/upload/original.jpg", " ")));
        invalid(() -> images.select(alice, input, List.of()).block());
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.empty());
        invalid(() -> images.select(alice, input, List.of()).block());
    }

    @Test
    void queryFailureIsNotConvertedToMissingAndFailureDuringSnapshotDoesNotReturnPartialSelection() {
        var failure = new IllegalStateException("database offline");
        var input = List.of(new ReceivedModels.ImageInput("image-a", ReceivedImage.Side.FRONT, null));
        var reference = new ReceivedImage("image-a", "/upload/original.jpg", "原图.jpg", ReceivedImage.Side.FRONT, null);
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> images.select(alice, input, List.of()).block()).isSameAs(failure);
        assertThatThrownBy(() -> images.view(List.of(reference)).block()).isSameAs(failure);
        when(client.fetch(Attachment.class, "image-a"))
            .thenReturn(Mono.just(attachment("alice", "image/jpeg", reference.path(), "原图.jpg")), Mono.error(failure));
        assertThatThrownBy(() -> images.select(alice, input, List.of()).block()).isSameAs(failure);
    }

    private void assertUnavailable(ReceivedImage reference) {
        assertThat(images.view(List.of(reference)).block()).singleElement().satisfies(value -> {
            assertThat(value.reference()).isEqualTo(reference);
            assertThat(value.url()).isNull();
            assertThat(value.unavailableReason()).isNotBlank();
        });
    }

    private static Attachment attachment(String owner, String mediaType, String url, String displayName) {
        var attachment = new Attachment();
        attachment.setMetadata(RequestIdentity.metadata("image-a"));
        var spec = new Attachment.AttachmentSpec();
        spec.setOwnerName(owner);
        spec.setMediaType(mediaType);
        spec.setDisplayName(displayName);
        attachment.setSpec(spec);
        var status = new Attachment.AttachmentStatus();
        status.setPermalink(url);
        attachment.setStatus(status);
        return attachment;
    }

    private static void invalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }
}
