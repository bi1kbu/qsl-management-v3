package com.bi1kbu.qsl.eqsl.qrz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import run.halo.app.infra.utils.JsonUtils;

class QrzSettingsServiceTest {
    private static final Actor ACTOR = new Actor("alice", false, true, true);
    private static final String SCOPE = "instance-a";
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final QrzXmlClient xml = mock(QrzXmlClient.class);
    private final QrzWebClient web = mock(QrzWebClient.class);
    private final Map<String, QrzSettings> settings = new HashMap<>();
    private final Map<String, Secret> secrets = new HashMap<>();
    private final Map<String, AuditEvent> events = new HashMap<>();
    private QrzSettingsService service;
    private EqslOperations operations;

    @BeforeEach
    void prepare() {
        operations = new EqslOperations(new QslMaintenance());
        operations.indexesReady();
        service = new QrzSettingsService(client, callsigns, operations, audit, new QrzCredentials(client), xml, web);
        when(callsigns.requireOperation(ACTOR, SCOPE, PermissionNode.P03)).thenReturn(Mono.just(new CallsignInstance()));
        when(callsigns.requireManagement(ACTOR, SCOPE, PermissionNode.P03)).thenReturn(Mono.just(new CallsignInstance()));
        when(client.fetch(eq(QrzSettings.class), anyString())).thenAnswer(invocation ->
            Mono.justOrEmpty(copy(settings.get(invocation.getArgument(1)), QrzSettings.class)));
        when(client.create(any(QrzSettings.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            QrzSettings value = copy(invocation.getArgument(0), QrzSettings.class);
            value.getMetadata().setVersion(1L);
            settings.put(value.getMetadata().getName(), value);
            return copy(value, QrzSettings.class);
        }));
        when(client.update(any(QrzSettings.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            QrzSettings value = copy(invocation.getArgument(0), QrzSettings.class);
            value.getMetadata().setVersion(value.getMetadata().getVersion() + 1);
            settings.put(value.getMetadata().getName(), value);
            return copy(value, QrzSettings.class);
        }));
        when(client.fetch(eq(Secret.class), anyString())).thenAnswer(invocation ->
            Mono.justOrEmpty(copy(secrets.get(invocation.getArgument(1)), Secret.class)));
        when(client.create(any(Secret.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            Secret value = copy(invocation.getArgument(0), Secret.class);
            value.getMetadata().setVersion(1L);
            secrets.put(value.getMetadata().getName(), value);
            return copy(value, Secret.class);
        }));
        when(client.delete(any(Secret.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            Secret value = invocation.getArgument(0);
            secrets.remove(value.getMetadata().getName());
            return value;
        }));
        successfulAudit();
    }

    @Test
    void missingConfigurationIsReadOnlyAndBothCredentialsCanBeReusedAcrossMethodSwitches() {
        var empty = service.get(ACTOR, SCOPE).block();
        assertThat(empty.version()).isNull();
        assertThat(settings).isEmpty();
        var created = saveBoth(empty);
        var first = stored();
        assertThat(created.xmlConfigured()).isTrue();
        assertThat(created.webConfigured()).isTrue();
        assertThat(created.xmlUsername()).isEqualTo("AA1AA");
        assertThat(secrets).hasSize(2);
        var selected = service.update(ACTOR, SCOPE, command(created, QrzSettingsModels.Method.WEB, keepXml(), keepWeb())).block();
        assertThat(selected.method()).isEqualTo(QrzSettingsModels.Method.WEB);
        assertThat(stored().getSpec().xmlCredentialRef()).isEqualTo(first.getSpec().xmlCredentialRef());
        assertThat(stored().getSpec().webCredentialRef()).isEqualTo(first.getSpec().webCredentialRef());
        assertThat(secrets).hasSize(2);
        assertThat(JsonUtils.objectToJson(selected)).doesNotContain("never-expose-password", "secret-cookie", "CredentialRef");
        assertThat(JsonUtils.objectToJson(events)).doesNotContain("never-expose-password", "secret-cookie", "qsl-eqsl-qrz-");
    }

    @Test
    void replacingOneCredentialCreatesNewSnapshotAndClearingOtherDeletesOnlyItsSecret() {
        var created = saveBoth(service.get(ACTOR, SCOPE).block());
        String oldXml = stored().getSpec().xmlCredentialRef();
        var updated = service.update(ACTOR, SCOPE, command(created, QrzSettingsModels.Method.XML,
            new QrzSettingsModels.XmlChange(QrzSettingsModels.Action.REPLACE, "BB2BB", " new password "),
            new QrzSettingsModels.WebChange(QrzSettingsModels.Action.CLEAR, null))).block();
        assertThat(updated.xmlUsername()).isEqualTo("BB2BB");
        assertThat(updated.webConfigured()).isFalse();
        assertThat(secrets).hasSize(1).doesNotContainKey(oldXml);
        assertThat(secrets.values().iterator().next().getStringData()).containsEntry("value", " new password ");
        assertThat(stored().getRetiredCredentialRefs()).isEmpty();
    }

    @Test
    void secretFailureNeverActivatesNewMethodOrUsernameAndUnknownConfigWriteIsFenced() {
        var created = saveBoth(service.get(ACTOR, SCOPE).block());
        var original = stored().getSpec();
        when(client.create(any(Secret.class))).thenReturn(Mono.error(new IllegalStateException("secret-cookie")));
        fails(503, () -> service.update(ACTOR, SCOPE, command(created, QrzSettingsModels.Method.WEB,
            new QrzSettingsModels.XmlChange(QrzSettingsModels.Action.REPLACE, "BB2BB", "password"), keepWeb())).block());
        assertThat(stored().getSpec()).isEqualTo(original);
        when(client.update(any(QrzSettings.class))).thenReturn(Mono.error(new IllegalStateException("secret-cookie")));
        fails(503, () -> service.update(ACTOR, SCOPE, command(created, QrzSettingsModels.Method.WEB, keepXml(), keepWeb())).block());
        fails(503, () -> service.get(ACTOR, SCOPE).block());
    }

    @Test
    void invalidCommandsAndStaleRevisionCreateNoSecret() {
        var empty = service.get(ACTOR, SCOPE).block();
        fails(400, () -> service.update(ACTOR, SCOPE, command(empty, QrzSettingsModels.Method.XML,
            new QrzSettingsModels.XmlChange(QrzSettingsModels.Action.KEEP, "AA1AA", "password"), keepWeb())).block());
        fails(400, () -> service.update(ACTOR, SCOPE, command(empty, QrzSettingsModels.Method.XML, keepXml(),
            new QrzSettingsModels.WebChange(QrzSettingsModels.Action.REPLACE, "session=x\r\nHost: evil.invalid"))).block());
        fails(409, () -> service.update(ACTOR, SCOPE, new QrzSettingsModels.Update(1L, "stale",
            QrzSettingsModels.Method.XML, keepXml(), keepWeb())).block());
        assertThat(secrets).isEmpty();
        assertThat(settings).isEmpty();
    }

    @Test
    void auditFailureCanBeCompletedWithoutRepeatingSecretReplacement() {
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit failed")));
        fails(503, () -> saveBoth(service.get(ACTOR, SCOPE).block()));
        assertThat(secrets).hasSize(2);
        var pending = service.get(ACTOR, SCOPE).block();
        assertThat(pending.auditPending()).isTrue();
        fails(409, () -> service.update(ACTOR, SCOPE, command(pending, QrzSettingsModels.Method.WEB, keepXml(), keepWeb())).block());
        fails(409, () -> service.lookup(ACTOR, SCOPE, new QrzSettingsModels.Query("AA1AA")).block());
        String event = stored().getPendingAudit().id();
        successfulAudit();
        assertThat(service.retryAudit(ACTOR, SCOPE).block().auditPending()).isFalse();
        assertThat(secrets).hasSize(2);
        assertThat(events).containsOnlyKeys(event);
    }

    @Test
    void failedSecretCleanupRemainsRetryableAndDoesNotReactivateClearedReference() {
        var created = saveBoth(service.get(ACTOR, SCOPE).block());
        when(client.delete(any(Secret.class))).thenReturn(Mono.error(new IllegalStateException("delete unavailable")));
        fails(503, () -> service.update(ACTOR, SCOPE, command(created, QrzSettingsModels.Method.XML, keepXml(),
            new QrzSettingsModels.WebChange(QrzSettingsModels.Action.CLEAR, null))).block());
        var pending = service.get(ACTOR, SCOPE).block();
        assertThat(pending.webConfigured()).isFalse();
        assertThat(pending.auditPending()).isTrue();
        assertThat(stored().getRetiredCredentialRefs()).hasSize(1);
    }

    @Test
    void backupProjectionCannotReconnectResidualSecretsAndPreservesOrdinarySelection() {
        var created = saveBoth(service.get(ACTOR, SCOPE).block());
        service.update(ACTOR, SCOPE, command(created, QrzSettingsModels.Method.WEB, keepXml(), keepWeb())).block();
        var restored = stored();
        restored.clearCredentialReferences();
        settings.put(restored.getMetadata().getName(), restored);
        var view = service.get(ACTOR, SCOPE).block();
        assertThat(view.method()).isEqualTo(QrzSettingsModels.Method.WEB);
        assertThat(view.xmlConfigured()).isFalse();
        assertThat(view.webConfigured()).isFalse();
        assertThat(secrets).hasSize(2);
        when(web.lookup(eq("AA1AA"), any())).thenAnswer(invocation -> {
            QrzCredentials.Credential credential = invocation.getArgument(1);
            assertThat(credential.reference).isNull();
            assertThat(credential.value).isNull();
            return Mono.just(candidates());
        });
        assertThat(service.lookup(ACTOR, SCOPE, new QrzSettingsModels.Query("AA1AA")).block().method())
            .isEqualTo(QrzSettingsModels.Method.WEB);
    }

    @Test
    void onlySelectedMethodIsCalledAndFailureNeverFallsBack() {
        var created = saveBoth(service.get(ACTOR, SCOPE).block());
        when(xml.lookup(eq("AA1AA"), any())).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "refused")));
        fails(502, () -> service.lookup(ACTOR, SCOPE, new QrzSettingsModels.Query("aa1aa")).block());
        verify(web, never()).lookup(anyString(), any());
        service.update(ACTOR, SCOPE, command(created, QrzSettingsModels.Method.WEB, keepXml(), keepWeb())).block();
        when(web.lookup(eq("AA1AA"), any())).thenReturn(Mono.just(candidates()));
        var result = service.lookup(ACTOR, SCOPE, new QrzSettingsModels.Query("AA1AA")).block();
        assertThat(result.method()).isEqualTo(QrzSettingsModels.Method.WEB);
        assertThat(result.candidates().candidates()).isEmpty();
    }

    @Test
    void permissionAndRevisionAreRecheckedAfterNetworkCompletion() {
        var created = saveBoth(service.get(ACTOR, SCOPE).block());
        var remote = Sinks.<QrzEmailCandidates>one();
        when(xml.lookup(eq("AA1AA"), any())).thenReturn(remote.asMono());
        var result = service.lookup(ACTOR, SCOPE, new QrzSettingsModels.Query("AA1AA")).toFuture();
        service.update(ACTOR, SCOPE, command(created, QrzSettingsModels.Method.WEB, keepXml(), keepWeb())).block();
        remote.tryEmitValue(candidates());
        assertThatThrownBy(result::join).hasCauseInstanceOf(ResponseStatusException.class).hasMessageContaining("配置已改变");
        when(web.lookup(eq("AA1AA"), any())).thenAnswer(invocation -> {
            when(callsigns.requireOperation(ACTOR, SCOPE, PermissionNode.P03))
                .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "revoked")));
            return Mono.just(candidates());
        });
        fails(403, () -> service.lookup(ACTOR, SCOPE, new QrzSettingsModels.Query("AA1AA")).block());
    }

    @Test
    void serviceRejectsOtherScopesBeforeReadingSecrets() {
        when(callsigns.requireOperation(ACTOR, "instance-b", PermissionNode.P03))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "different scope")));
        fails(403, () -> service.get(ACTOR, "instance-b").block());
        assertThat(secrets).isEmpty();
    }

    @Test
    void missingStoredWebSecretNeverFallsBackToAnonymousAndXmlRequiresCredentials() {
        fails(409, () -> service.lookup(ACTOR, SCOPE, new QrzSettingsModels.Query("AA1AA")).block());
        var created = saveBoth(service.get(ACTOR, SCOPE).block());
        service.update(ACTOR, SCOPE, command(created, QrzSettingsModels.Method.WEB, keepXml(), keepWeb())).block();
        secrets.remove(stored().getSpec().webCredentialRef());
        fails(409, () -> service.lookup(ACTOR, SCOPE, new QrzSettingsModels.Query("AA1AA")).block());
        verify(web, never()).lookup(anyString(), any());
    }

    private QrzSettingsModels.View saveBoth(QrzSettingsModels.View view) {
        return service.update(ACTOR, SCOPE, command(view, QrzSettingsModels.Method.XML,
            new QrzSettingsModels.XmlChange(QrzSettingsModels.Action.REPLACE, "AA1AA", "never-expose-password"),
            new QrzSettingsModels.WebChange(QrzSettingsModels.Action.REPLACE, "session=secret-cookie"))).block();
    }
    private static QrzSettingsModels.Update command(QrzSettingsModels.View view, QrzSettingsModels.Method method,
                                                     QrzSettingsModels.XmlChange xml, QrzSettingsModels.WebChange web) {
        return new QrzSettingsModels.Update(view.version(), view.businessRevision(), method, xml, web);
    }
    private static QrzSettingsModels.XmlChange keepXml() { return new QrzSettingsModels.XmlChange(QrzSettingsModels.Action.KEEP, null, null); }
    private static QrzSettingsModels.WebChange keepWeb() { return new QrzSettingsModels.WebChange(QrzSettingsModels.Action.KEEP, null); }
    private QrzSettings stored() { return copy(settings.get(QrzSettingsService.name(SCOPE)), QrzSettings.class); }
    private static QrzEmailCandidates candidates() { return new QrzEmailCandidates(QrzEmailCandidates.Source.PROVIDED_HTML, List.of(), List.of()); }
    private void successfulAudit() {
        when(audit.append(any())).thenAnswer(invocation -> Mono.fromRunnable(() -> {
            AuditEvent event = invocation.getArgument(0);
            events.put(event.id(), event);
        }));
    }
    private static <T> T copy(T value, Class<T> type) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), type);
    }
    private static void fails(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode().value()).isEqualTo(status);
            assertThat(error.getMessage()).doesNotContain("never-expose-password", "secret-cookie");
        });
    }
}
