package com.bi1kbu.qsl.callsign;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

class CallsignServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService service = new CallsignService(client);
    private final Map<String, CallsignInstance> instances = new HashMap<>();
    private final Map<String, Activity> activities = new HashMap<>();
    private final Actor alice = new Actor("alice", false, true);

    @BeforeEach
    void storage() {
        when(client.fetch(eq(CallsignInstance.class), anyString())).thenAnswer(invocation ->
            Mono.defer(() -> Mono.justOrEmpty(instances.get(invocation.getArgument(1)))));
        when(client.fetch(eq(Activity.class), anyString())).thenAnswer(invocation ->
            Mono.defer(() -> Mono.justOrEmpty(activities.get(invocation.getArgument(1)))));
        when(client.create(any(CallsignInstance.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            CallsignInstance instance = invocation.getArgument(0);
            instances.put(instance.getMetadata().getName(), instance);
            return instance;
        }));
        when(client.create(any(Activity.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            Activity activity = invocation.getArgument(0);
            activities.put(activity.getMetadata().getName(), activity);
            return activity;
        }));
        when(client.update(any(CallsignInstance.class))).thenAnswer(invocation ->
            Mono.just(invocation.getArgument(0)));
    }

    @Test
    void sameTextCreatesIsolatedInstancesAndDefaultActivities() {
        var one = service.create(alice, request("BI1KBU")).block();
        var two = service.create(alice, request("BI1KBU")).block();
        assertThat(one.callsignId()).isNotEqualTo(two.callsignId());
        assertThat(one.defaultActivity().activityId()).isNotEqualTo(two.defaultActivity().activityId());
        assertThat(activities).hasSize(2);
    }

    @Test
    void repeatRequestReturnsOriginalInstanceAndRejectsChangedContent() {
        var request = request("BI1KBU");
        var original = service.create(alice, request).block();
        assertThat(service.create(alice, request).block()).isEqualTo(original);
        assertThat(activities).hasSize(1);
        assertThatThrownBy(() -> service.create(alice,
            new ApiModels.CreateInstance(request.requestId(), "BG4ABC")).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
    }

    @Test
    void failedDefaultCreationIsNotUsableAndSameRequestResumesIt() {
        var failOnce = new AtomicBoolean(true);
        when(client.create(any(Activity.class))).thenAnswer(invocation -> Mono.defer(() -> {
            if (failOnce.getAndSet(false)) {
                return Mono.error(new IllegalStateException("storage unavailable"));
            }
            Activity activity = invocation.getArgument(0);
            activities.put(activity.getMetadata().getName(), activity);
            return Mono.just(activity);
        }));
        var request = request("BI1KBU");
        assertThatThrownBy(() -> service.create(alice, request).block())
            .hasMessageContaining("storage unavailable");
        var partial = instances.values().iterator().next();
        assertThat(partial.getSpec().ready()).isFalse();
        assertThatThrownBy(() -> service.requireAccessible(alice, partial.getMetadata().getName()).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        var result = service.create(alice, request).block();
        assertThat(result.callsignId()).isEqualTo(partial.getMetadata().getName());
        assertThat(instances).hasSize(1);
        assertThat(activities).hasSize(1);
        assertThat(partial.getSpec().ready()).isTrue();
    }

    @Test
    void deniedOtherOwnerAndBlockedOwnerButSuperuserCanInspect() {
        var result = service.create(alice, request("BI1KBU")).block();
        assertThatThrownBy(() -> service.requireAccessible(new Actor("bob", false, true),
            result.callsignId()).block()).hasMessageContaining("403");
        var instance = instances.get(result.callsignId());
        var spec = instance.getSpec();
        instance.setSpec(new CallsignInstance.Spec(spec.callsign(), spec.ownerUsername(),
            spec.defaultActivityId(), true, true, spec.createdBy(), spec.createdAt(),
            "administrator", Instant.now()));
        assertThatThrownBy(() -> service.requireAccessible(alice, result.callsignId()).block())
            .hasMessageContaining("403");
        assertThat(service.requireAccessible(new Actor("administrator", true, false),
            result.callsignId()).block()).isSameAs(instance);
    }

    private static ApiModels.CreateInstance request(String callsign) {
        return new ApiModels.CreateInstance(UUID.randomUUID().toString(), callsign);
    }
}
