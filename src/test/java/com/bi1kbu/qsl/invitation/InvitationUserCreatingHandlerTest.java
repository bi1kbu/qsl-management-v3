package com.bi1kbu.qsl.invitation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.util.Map;
import org.junit.jupiter.api.Test;
import run.halo.app.core.extension.User;

class InvitationUserCreatingHandlerTest {
    private final InvitationUserCreatingHandler handler = new InvitationUserCreatingHandler();

    @Test
    void ordinaryRegistrationIsUntouchedAndInvitationContextPreservesExistingAnnotations() {
        var ordinary = user("ordinary");
        handler.preCreating(ordinary).block();
        assertThat(ordinary.getMetadata().getAnnotations()).isNull();
        var invited = user("invited");
        invited.getMetadata().setAnnotations(Map.of("existing.example/value", "kept"));
        handler.preCreating(invited).contextWrite(context -> InvitationUserCreatingHandler.context(context,
            "command-1", "invitation-1", "invited")).block();
        assertThat(invited.getMetadata().getAnnotations()).containsEntry("existing.example/value", "kept")
            .containsEntry(InvitationUserCreatingHandler.COMMAND, "command-1")
            .containsEntry(InvitationUserCreatingHandler.INVITATION, "invitation-1");
    }

    @Test
    void mismatchedIdentityAndPreexistingMarkersAreRejected() {
        assertThatThrownBy(() -> handler.preCreating(user("other")).contextWrite(context ->
            InvitationUserCreatingHandler.context(context, "command-1", "invitation-1", "invited")).block())
            .isInstanceOf(IllegalStateException.class);
        var value = user("invited");
        value.getMetadata().setAnnotations(Map.of(InvitationUserCreatingHandler.COMMAND, "forged"));
        assertThatThrownBy(() -> handler.preCreating(value).contextWrite(context ->
            InvitationUserCreatingHandler.context(context, "command-1", "invitation-1", "invited")).block())
            .isInstanceOf(IllegalStateException.class);
    }

    private static User user(String username) {
        var user = new User(); user.setMetadata(RequestIdentity.metadata(username)); return user;
    }
}
