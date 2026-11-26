package com.bi1kbu.qsl.callsign;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class GridMapSettingsServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final AccessControl access = mock(AccessControl.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final CallsignOperations operations = new CallsignOperations(maintenance);
    private final CallsignService callsigns = new CallsignService(client, audit, operations, access);
    private final GridMapSettingsService service = new GridMapSettingsService(client, callsigns, operations);
    private final Actor owner = new Actor("owner", false, true, true);
    private final Actor stranger = new Actor("stranger", false, true, true);
    private final JsonMapper json = JsonMapper.builder().build();
    private CallsignInstance stored;
    private int writes;

    @BeforeEach
    void storage() {
        operations.indexesReady();
        stored = new CallsignInstance();
        stored.setMetadata(RequestIdentity.metadata("instance"));
        stored.getMetadata().setVersion(7L);
        stored.setSpec(new CallsignInstance.Spec("BI1KBU", "owner", "activity", true, false,
            "owner", Instant.EPOCH, "owner", Instant.EPOCH, Instant.EPOCH, 0));
        stored.setReceivedSequenceFloor(282L);
        when(access.actorFor(anyString())).thenAnswer(call -> Mono.just(call.getArgument(0).equals("owner") ? owner : stranger));
        when(client.fetch(eq(CallsignInstance.class), eq("instance")))
            .thenAnswer(call -> Mono.fromSupplier(() -> copy(stored)));
        when(client.fetch(eq(User.class), anyString())).thenAnswer(call -> {
            var user = new User();
            user.setMetadata(RequestIdentity.metadata(call.getArgument(1)));
            user.getMetadata().setCreationTimestamp(Instant.EPOCH);
            user.setSpec(new User.UserSpec());
            return Mono.just(user);
        });
        when(client.fetch(eq(CallsignGrant.class), anyString())).thenReturn(Mono.empty());
        when(client.update(any(CallsignInstance.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            var value = copy(call.getArgument(0));
            value.getMetadata().setVersion(stored.getMetadata().getVersion() + 1);
            stored = copy(value); writes++;
            return value;
        }));
        when(audit.append(any())).thenReturn(Mono.empty());
    }

    @Test
    void nullDefaultsOpenAndReadingDoesNotWriteBusiness() {
        assertThat(service.get(owner, "instance").block()).isEqualTo(new GridMapSettingsService.View(7, true, true, false));
        assertThat(service.save(owner, "instance", new GridMapSettingsService.Edit(7L, true)).block().version()).isEqualTo(7);
        assertThat(writes).isZero();
        assertThat(stored.getGridMapEnabled()).isNull();
    }

    @Test
    void ownerCanCloseMapWithAuditAndWithoutChangingOtherInstanceFacts() {
        var result = service.save(owner, "instance", new GridMapSettingsService.Edit(7L, false)).block();
        assertThat(result.enabled()).isFalse();
        assertThat(result.version()).isEqualTo(9);
        assertThat(stored.getSpec().callsign()).isEqualTo("BI1KBU");
        assertThat(stored.getReceivedSequenceFloor()).isEqualTo(282);
        verify(audit).append(org.mockito.ArgumentMatchers.argThat(event -> event.callsignId().equals("instance")
            && event.actor().equals("owner") && event.changes().equals(java.util.List.of(
                new AuditEvent.Change("gridMapEnabled", "true", "false")))));
        status(409, () -> service.save(owner, "instance", new GridMapSettingsService.Edit(7L, true)).block());
    }

    @Test
    void persistedVersionsOutsideTheBoxedNumberCacheAreComparedByValue() {
        stored.getMetadata().setVersion(1000L);
        var result = service.save(owner, "instance", new GridMapSettingsService.Edit(1000L, false)).block();
        assertThat(result.enabled()).isFalse();
        assertThat(result.version()).isEqualTo(1002);
    }

    @Test
    void unauthorizedAccountCannotReadChangeOrRetryAnotherInstancesMap() {
        status(403, () -> service.get(stranger, "instance").block());
        status(403, () -> service.save(stranger, "instance", new GridMapSettingsService.Edit(7L, false)).block());
        status(403, () -> service.retryAudit(stranger, "instance").block());
        assertThat(writes).isZero();
    }

    @Test
    void auditFailureRetainsOriginalEventAndRejectsFurtherChangesUntilRecovery() {
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit failed")));
        status(503, () -> service.save(owner, "instance", new GridMapSettingsService.Edit(7L, false)).block());
        var original = stored.getPendingAudit();
        assertThat(service.get(owner, "instance").block().auditPending()).isTrue();
        status(409, () -> service.save(owner, "instance", new GridMapSettingsService.Edit(8L, true)).block());
        when(audit.append(any())).thenReturn(Mono.empty());
        assertThat(service.retryAudit(owner, "instance").block().auditPending()).isFalse();
        assertThat(stored.getGridMapEnabled()).isFalse();
        verify(audit, times(2)).append(original);
    }

    @Test
    void currentAccountRevocationAndMaintenanceRemainEffective() {
        when(access.actorFor("owner")).thenReturn(Mono.just(new Actor("owner", false, false, false)));
        status(403, () -> service.save(owner, "instance", new GridMapSettingsService.Edit(7L, false)).block());
        maintenance.begin("backup").block();
        status(503, () -> service.get(owner, "instance").block());
        assertThat(writes).isZero();
    }

    private CallsignInstance copy(CallsignInstance value) {
        return json.readValue(json.writeValueAsString(value), CallsignInstance.class);
    }

    private static void status(int code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(code));
    }
}
