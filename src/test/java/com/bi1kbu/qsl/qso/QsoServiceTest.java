package com.bi1kbu.qsl.qso;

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
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class QsoServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final QsoService service = new QsoService(client, callsigns);
    private final Actor alice = new Actor("alice", false, true);
    private final Map<String, Qso> records = new HashMap<>();

    @BeforeEach
    void storage() {
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(invocation ->
            Mono.defer(() -> Mono.justOrEmpty(records.get(invocation.getArgument(1)))));
        when(client.create(any(Qso.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            Qso qso = invocation.getArgument(0);
            records.put(qso.getMetadata().getName(), qso);
            return qso;
        }));
        for (String id : new String[] {"instance-a", "instance-b"}) {
            var instance = new CallsignInstance();
            instance.setMetadata(RequestIdentity.metadata(id));
            instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "default-" + id,
                true, false, "alice", Instant.now(), "alice", Instant.now()));
            when(callsigns.requireAccessible(alice, id)).thenReturn(Mono.just(instance));
        }
    }

    @Test
    void duplicateSubmissionReturnsSameRecordAndKeepsOriginalActorTimeAndExactFrequency() {
        var request = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", request).block();
        var retried = service.create(alice, "instance-a", request).block();
        assertThat(retried).isEqualTo(original);
        assertThat(records).hasSize(1);
        assertThat(original.createdBy()).isEqualTo("alice");
        assertThat(original.freq()).isEqualTo("14.074");
        assertThat(original.activityId()).isEqualTo("default-instance-a");
        assertThat(records.get(original.qsoId()).getSpec().fields().qsoDate())
            .isEqualTo(LocalDate.of(2026, 10, 17));
        assertThatThrownBy(() -> service.create(alice, "instance-a",
            request(request.requestId(), "BG5XYZ")).block()).hasMessageContaining("409");
    }

    @Test
    void sameTextAndRequestKeyCannotMergeDifferentInstanceBusiness() {
        var request = request(UUID.randomUUID().toString(), "BG4ABC");
        var one = service.create(alice, "instance-a", request).block();
        var two = service.create(alice, "instance-b", request).block();
        assertThat(one.qsoId()).isNotEqualTo(two.qsoId());
        assertThat(one.callsignId()).isEqualTo("instance-a");
        assertThat(two.callsignId()).isEqualTo("instance-b");
        assertThat(records).hasSize(2);
    }

    @Test
    void authorizationFailureCannotReadOrCreateQso() {
        when(callsigns.requireAccessible(alice, "private-instance")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问")));
        assertThatThrownBy(() -> service.create(alice, "private-instance",
            request(UUID.randomUUID().toString(), "BG4ABC")).block()).hasMessageContaining("403");
        verify(client, never()).fetch(eq(Qso.class), anyString());
        verify(client, never()).create(any(Qso.class));
    }

    @Test
    void failedWriteDoesNotReturnSuccess() {
        when(client.create(any(Qso.class))).thenReturn(Mono.error(
            new IllegalStateException("storage unavailable")));
        assertThatThrownBy(() -> service.create(alice, "instance-a",
            request(UUID.randomUUID().toString(), "BG4ABC")).block())
            .hasMessageContaining("storage unavailable");
        assertThat(records).isEmpty();
    }

    @Test
    void acknowledgedLostWriteCanBeRecoveredByMatchingPersistedRecord() {
        when(client.create(any(Qso.class))).thenAnswer(invocation -> Mono.defer(() -> {
            Qso qso = invocation.getArgument(0);
            records.put(qso.getMetadata().getName(), qso);
            return Mono.error(new IllegalStateException("acknowledgement lost"));
        }));
        var result = service.create(alice, "instance-a",
            request(UUID.randomUUID().toString(), "BG4ABC")).block();
        assertThat(records).containsKey(result.qsoId());
    }

    @Test
    void haloJsonTreeRoundTripKeepsEquivalentFrequencyRetriesIdempotent() {
        when(client.create(any(Qso.class))).thenAnswer(invocation -> Mono.fromCallable(() -> {
            Qso input = invocation.getArgument(0);
            var mapper = JsonUtils.mapper();
            Qso persisted = mapper.treeToValue(mapper.valueToTree(input), Qso.class);
            records.put(persisted.getMetadata().getName(), persisted);
            return persisted;
        }));
        String requestId = UUID.randomUUID().toString();

        var first = service.create(alice, "instance-a", request(requestId, "BG4ABC", "14.074000")).block();
        var retry = service.create(alice, "instance-a", request(requestId, "BG4ABC", "14.074")).block();
        var anotherScale = service.create(alice, "instance-a", request(requestId, "BG4ABC", "14.0740")).block();

        assertThat(first.freq()).isEqualTo("14.074");
        assertThat(first.timeOn()).isEqualTo("12:34");
        assertThat(retry).isEqualTo(first);
        assertThat(anotherScale).isEqualTo(first);
        assertThat(records).hasSize(1);
        assertThatThrownBy(() -> service.create(alice, "instance-a",
            request(requestId, "BG4ABC", "14.075")).block()).hasMessageContaining("409");
    }

    private static ApiModels.CreateQso request(String requestId, String call) {
        return request(requestId, call, "14.074000");
    }

    private static ApiModels.CreateQso request(String requestId, String call, String frequency) {
        return new ApiModels.CreateQso(requestId, "2026-10-17", "12:34", "BI1KBU/P", call,
            "FT8", "20m", frequency, "北京", "OM89", "上海", null, "PM01");
    }
}
