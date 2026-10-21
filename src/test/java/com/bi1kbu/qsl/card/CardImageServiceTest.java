package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

class CardImageServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CardImageService images = new CardImageService(client);
    private final Actor alice = new Actor("alice", false, true, true);

    @Test
    void selectionKeepsEncodedPathWithoutDomainAndResolvesCurrentDomain() {
        var attachment = attachment("alice", "image/png", "https://old.example/upload/%E5%8D%A1.png");
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.just(attachment));
        var selected = images.select(alice, "image-a").block();
        assertThat(selected).isEqualTo(new CardImage("image-a", "/upload/%E5%8D%A1.png"));
        attachment.getStatus().setPermalink("https://new.example/upload/%E5%8D%A1.png");
        assertThat(images.view(selected).block().url()).isEqualTo(attachment.getStatus().getPermalink());
    }

    @Test
    void localPathAndSvgImageAreValid() {
        when(client.fetch(Attachment.class, "image-a"))
            .thenReturn(Mono.just(attachment("alice", "image/svg+xml", "/upload/card.svg")));
        assertThat(images.select(alice, "image-a").block().path()).isEqualTo("/upload/card.svg");
    }

    @Test
    void personalSelectionRejectsForeignOwnerEvenForSuperuser() {
        when(client.fetch(Attachment.class, "image-a"))
            .thenReturn(Mono.just(attachment("bob", "image/png", "/upload/card.png")));
        for (Actor actor : List.of(alice, new Actor("admin", true, false, true))) {
            invalid(() -> images.select(actor, "image-a").block());
        }
    }

    @Test
    void absentDeletedAndNonImageAttachmentsCannotBeSelected() {
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.empty());
        invalid(() -> images.select(alice, "image-a").block());
        var deleted = attachment("alice", "image/png", "/upload/card.png");
        deleted.getMetadata().setDeletionTimestamp(Instant.now());
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.just(deleted));
        invalid(() -> images.select(alice, "image-a").block());
        when(client.fetch(Attachment.class, "image-a"))
            .thenReturn(Mono.just(attachment("alice", "text/plain", "/upload/card.txt")));
        invalid(() -> images.select(alice, "image-a").block());
    }

    @Test
    void unsafeOrIncompleteAttachmentMetadataCannotBecomeAnImageUrl() {
        for (String url : List.of("javascript:alert(1)", "data:image/png,abc", "//remote.example/a.png",
            "https://remote.example", "https://user:secret@remote.example/a.png", "bad path", "upload/a.png")) {
            when(client.fetch(Attachment.class, "image-a"))
                .thenReturn(Mono.just(attachment("alice", "image/png", url)));
            invalid(() -> images.select(alice, "image-a").block());
        }
        var noStatus = attachment("alice", "image/png", "/upload/card.png");
        noStatus.setStatus(null);
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.just(noStatus));
        invalid(() -> images.select(alice, "image-a").block());
    }

    @Test
    void missingOrChangedSourceKeepsReferenceAndReportsUnavailable() {
        var saved = new CardImage("image-a", "/upload/original.png");
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.empty());
        assertUnavailable(saved);
        when(client.fetch(Attachment.class, "image-a"))
            .thenReturn(Mono.just(attachment("alice", "image/png", "/upload/replaced.png")));
        assertUnavailable(saved);
        var deleted = attachment("alice", "image/png", saved.path());
        deleted.getMetadata().setDeletionTimestamp(Instant.now());
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.just(deleted));
        assertUnavailable(saved);
        assertThat(images.view(null).block()).isNull();
    }

    @Test
    void databaseFailureIsNotReportedAsMissingImage() {
        var failure = new IllegalStateException("database unavailable");
        when(client.fetch(Attachment.class, "image-a")).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> images.select(alice, "image-a").block()).isSameAs(failure);
        assertThatThrownBy(() -> images.view(new CardImage("image-a", "/upload/a.png")).block())
            .isSameAs(failure);
    }

    private void assertUnavailable(CardImage saved) {
        var view = images.view(saved).block();
        assertThat(view.attachmentName()).isEqualTo(saved.attachmentName());
        assertThat(view.path()).isEqualTo(saved.path());
        assertThat(view.url()).isNull();
        assertThat(view.unavailableReason()).isNotBlank();
    }

    private static void invalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }

    static Attachment attachment(String owner, String mediaType, String url) {
        var attachment = new Attachment();
        attachment.setMetadata(RequestIdentity.metadata("image-a"));
        var spec = new Attachment.AttachmentSpec();
        spec.setOwnerName(owner);
        spec.setMediaType(mediaType);
        attachment.setSpec(spec);
        var status = new Attachment.AttachmentStatus();
        status.setPermalink(url);
        attachment.setStatus(status);
        return attachment;
    }
}
