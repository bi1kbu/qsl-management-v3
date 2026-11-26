package com.bi1kbu.qsl.invitation;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import run.halo.app.core.extension.User;
import run.halo.app.core.user.service.UserPreCreatingHandler;

/** Only the server-owned invocation context can add a registration provenance marker. */
@Component
public class InvitationUserCreatingHandler implements UserPreCreatingHandler {
    static final String COMMAND = "qsl.halo.run/invitation-registration";
    static final String INVITATION = "qsl.halo.run/registration-invitation";
    private static final Object CONTEXT_KEY = new Object();
    record Marker(String registrationId, String invitationId, String username, AtomicBoolean entered) {
        Marker(String registrationId, String invitationId, String username) {
            this(registrationId, invitationId, username, new AtomicBoolean());
        }
    }

    static Context context(Context context, String registrationId, String invitationId, String username) {
        return context.put(CONTEXT_KEY, new Marker(registrationId, invitationId, username));
    }
    static Context context(Context context, Marker marker) { return context.put(CONTEXT_KEY, marker); }

    @Override
    public Mono<Void> preCreating(User user) {
        return Mono.deferContextual(context -> {
            Marker marker = context.getOrDefault(CONTEXT_KEY, null);
            if (marker == null) { return Mono.empty(); }
            marker.entered().set(true);
            if (user.getMetadata() == null || !marker.username().equals(user.getMetadata().getName())) {
                return Mono.error(new IllegalStateException("Invitation registration user identity differs"));
            }
            Map<String, String> annotations = new HashMap<>();
            if (user.getMetadata().getAnnotations() != null) { annotations.putAll(user.getMetadata().getAnnotations()); }
            if (annotations.containsKey(COMMAND) || annotations.containsKey(INVITATION)) {
                return Mono.error(new IllegalStateException("Invitation registration marker already exists"));
            }
            annotations.put(COMMAND, marker.registrationId());
            annotations.put(INVITATION, marker.invitationId());
            user.getMetadata().setAnnotations(annotations);
            return Mono.empty();
        });
    }

    static boolean matches(User user, InvitationRegistration registration) {
        if (user.getMetadata() == null || user.getMetadata().getDeletionTimestamp() != null
            || user.getMetadata().getCreationTimestamp() == null
            || registration.getUserCreatedAt() != null
                && !Objects.equals(user.getMetadata().getCreationTimestamp(), registration.getUserCreatedAt())
            || !Objects.equals(user.getMetadata().getName(), registration.getSpec().username())) { return false; }
        var annotations = user.getMetadata().getAnnotations();
        return annotations != null && Objects.equals(annotations.get(COMMAND), registration.getMetadata().getName())
            && Objects.equals(annotations.get(INVITATION), registration.getSpec().invitationId());
    }
}
