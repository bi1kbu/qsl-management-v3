package com.bi1kbu.qsl.eqsl.qrz;

import static com.bi1kbu.qsl.eqsl.qrz.QrzSettingsModels.Method.WEB;
import static com.bi1kbu.qsl.eqsl.qrz.QrzSettingsModels.Method.XML;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import run.halo.app.infra.utils.JsonUtils;

class QrzSettingsServiceTest {
    private static final Actor ADMIN = new Actor("root", true, true, true);
    private static final Actor ALICE = new Actor("alice", false, false, true);
    private static final Actor BOB = new Actor("bob", false, false, true);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AccessControl access = mock(AccessControl.class);
    private final QrzWebLogin login = mock(QrzWebLogin.class);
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
        service = new QrzSettingsService(client, access, operations, audit, new QrzCredentials(client), xml, web, login);
        for (var actor : List.of(ADMIN, ALICE, BOB)) {
            when(access.actorFor(actor.username())).thenReturn(Mono.just(actor));
            when(client.fetch(User.class, actor.username())).thenReturn(Mono.just(user(actor, Instant.EPOCH)));
        }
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
    void aSiteWithNoSavedChoiceUsesPersonalWebSessionsByDefault() {
        var first = service.get(ADMIN).block();
        assertThat(first.version()).isNull();
        assertThat(first.method()).isEqualTo(WEB);
        var session = service.webSession(ALICE).block();
        assertThat(session.method()).isEqualTo(WEB);
        assertThat(session.webConfigured()).isFalse();
        assertThat(session.batchIntervalSeconds()).isEqualTo(5);
        assertThatThrownBy(() -> service.lookup(ALICE, new QrzSettingsModels.Query("AA1AA")).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("配置自己的 QRZ 网页会话");
        verify(xml, never()).lookup(anyString(), any());
        verify(web, never()).lookup(anyString(), any());
        assertThat(settings).isEmpty();
    }

    @Test
    void onlySuperuserCanConfigureSiteXmlAndOperatorsUseIt() {
        var empty = service.get(ADMIN).block();
        assertThat(empty.version()).isNull();
        fails(403, () -> service.get(ALICE).block());
        var saved = saveXml(empty);
        assertThat(service.get(ADMIN).block().method()).isEqualTo(XML);
        assertThat(service.webSession(ALICE).block().method()).isEqualTo(XML);
        assertThat(saved.xmlConfigured()).isTrue();
        assertThat(saved.xmlUsername()).isEqualTo("AA1AA");
        when(xml.lookup(eq("AA1AA"), any())).thenAnswer(invocation -> {
            QrzCredentials.Credential value = invocation.getArgument(1);
            assertThat(value.value).isEqualTo("never-expose-password");
            return Mono.just(new QrzLookup(candidates(), xmlProfile()));
        });
        var result = service.lookup(ALICE, new QrzSettingsModels.Query(" aa1aa/p ")).block();
        assertThat(result.method()).isEqualTo(XML);
        assertThat(result.profile()).isEqualTo(xmlProfile());
        assertThat(JsonUtils.objectToJson(result)).contains("\"profile\"").doesNotContain("webProfile");
        assertThat(events.values()).anyMatch(event -> event.action().equals("LOOKUP_PROFILE"));
        verify(web, never()).lookup(anyString(), any());
        assertThat(JsonUtils.objectToJson(saved)).doesNotContain("never-expose-password", "CredentialRef");
        assertThat(JsonUtils.objectToJson(events)).doesNotContain("never-expose-password", "qsl-eqsl-qrz-");
    }

    @Test
    void personalWebCookiesAreSeparatedAndAnAccountRecreationCannotInheritOne() {
        saveCookie(ALICE, "session=alice-cookie");
        saveCookie(BOB, "session=bob-cookie");
        when(web.lookup(eq("AA1AA"), any())).thenAnswer(invocation -> {
            QrzCredentials.Credential value = invocation.getArgument(1);
            return Mono.just(new QrzLookup(
                new QrzEmailCandidates(QrzEmailCandidates.Source.PROVIDED_HTML, List.of(), List.of(value.value)), null));
        });
        var query = new QrzSettingsModels.Query("AA1AA");
        assertThat(service.lookup(ALICE, query).block().candidates().notices()).containsExactly("session=alice-cookie");
        assertThat(service.lookup(BOB, query).block().candidates().notices()).containsExactly("session=bob-cookie");
        assertThat(JsonUtils.objectToJson(service.webSession(ALICE).block())).doesNotContain("alice-cookie", "bob-cookie");
        when(client.fetch(User.class, ALICE.username())).thenReturn(Mono.just(user(ALICE, Instant.EPOCH.plusSeconds(10))));
        assertThat(service.webSession(ALICE).block().webConfigured()).isFalse();
        fails(409, () -> service.lookup(ALICE, query).block());
        assertThat(service.webSession(BOB).block().webConfigured()).isTrue();
    }

    @Test
    void webBatchIntervalIsPersonalAndDoesNotReplaceTheSession() {
        var session = saveCookie(ALICE, "session=alice-cookie");
        var changed = service.updateWebSession(ALICE, new QrzSettingsModels.WebUpdate(session.version(),
            session.businessRevision(), QrzSettingsModels.WebAction.BATCH_INTERVAL, null, null, null, 12L)).block();
        assertThat(changed.version()).isGreaterThan(session.version());
        assertThat(changed.businessRevision()).isEqualTo(session.businessRevision());
        assertThat(changed.webConfigured()).isTrue();
        assertThat(changed.batchIntervalSeconds()).isEqualTo(12);
        assertThat(secrets).hasSize(1);
        assertThat(service.webSession(BOB).block().batchIntervalSeconds()).isEqualTo(5);
        assertThat(service.webSession(ALICE).block()).isEqualTo(changed);
        fails(409, () -> service.updateWebSession(ALICE, new QrzSettingsModels.WebUpdate(session.version(),
            session.businessRevision(), QrzSettingsModels.WebAction.BATCH_INTERVAL, null, null, null, 1L)).block());
        fails(400, () -> service.updateWebSession(ALICE, new QrzSettingsModels.WebUpdate(changed.version(),
            changed.businessRevision(), QrzSettingsModels.WebAction.BATCH_INTERVAL, null, null, null, -1L)).block());
        var noDelay = service.updateWebSession(ALICE, new QrzSettingsModels.WebUpdate(changed.version(),
            changed.businessRevision(), QrzSettingsModels.WebAction.BATCH_INTERVAL, null, null, null, 0L)).block();
        var cleared = service.updateWebSession(ALICE, new QrzSettingsModels.WebUpdate(noDelay.version(),
            noDelay.businessRevision(), QrzSettingsModels.WebAction.CLEAR, null, null, null, null)).block();
        assertThat(cleared.webConfigured()).isFalse();
        assertThat(cleared.batchIntervalSeconds()).isZero();
    }

    @Test
    void passwordLoginStoresOnlyTheReturnedCookieAndFailedLoginKeepsTheExistingSession() {
        var first = service.webSession(ALICE).block();
        when(login.cookie("AA1AA", "one-use-password")).thenReturn(Mono.just("session=issued"));
        var saved = service.updateWebSession(ALICE, new QrzSettingsModels.WebUpdate(first.version(),
            first.businessRevision(), QrzSettingsModels.WebAction.LOGIN, "AA1AA", "one-use-password", null, null)).block();
        assertThat(saved.webConfigured()).isTrue();
        assertThat(secrets.values()).singleElement().satisfies(secret ->
            assertThat(secret.getStringData()).containsEntry("value", "session=issued")
                .doesNotContainValue("one-use-password").doesNotContainValue("AA1AA"));
        when(login.cookie("AA1AA", "wrong-password")).thenReturn(Mono.error(QrzHttp.failure(HttpStatus.CONFLICT, "需要二次验证")));
        fails(409, () -> service.updateWebSession(ALICE, new QrzSettingsModels.WebUpdate(saved.version(),
            saved.businessRevision(), QrzSettingsModels.WebAction.LOGIN, "AA1AA", "wrong-password", null, null)).block());
        assertThat(service.webSession(ALICE).block()).isEqualTo(saved);
    }

    @Test
    void malformedOrStaleUpdatesCannotCreateAnySecret() {
        var first = service.webSession(ALICE).block();
        fails(400, () -> service.updateWebSession(ALICE, new QrzSettingsModels.WebUpdate(first.version(),
            first.businessRevision(), QrzSettingsModels.WebAction.LOGIN, "AA1AA", "password", "session=x", null)).block());
        fails(400, () -> saveCookie(ALICE, "session=x\r\nHost: other.invalid"));
        fails(409, () -> service.update(ADMIN, new QrzSettingsModels.Update(1L, "stale", XML, keepXml())).block());
        assertThat(secrets).isEmpty();
        assertThat(settings).isEmpty();
    }

    @Test
    void replacingOrClearingOneScopeKeepsOtherSecretsAndAuditIsRetryable() {
        saveXml(service.get(ADMIN).block());
        var first = saveCookie(ALICE, "session=first");
        var other = saveCookie(BOB, "session=second");
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit failed")));
        fails(503, () -> service.updateWebSession(ALICE, new QrzSettingsModels.WebUpdate(first.version(),
            first.businessRevision(), QrzSettingsModels.WebAction.CLEAR, null, null, null, null)).block());
        assertThat(service.webSession(ALICE).block().auditPending()).isTrue();
        assertThat(secrets).hasSize(3);
        successfulAudit();
        var recovered = service.retryWebAudit(ALICE).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.webConfigured()).isFalse();
        assertThat(service.webSession(BOB).block()).isEqualTo(other);
        assertThat(service.get(ADMIN).block().xmlConfigured()).isTrue();
        assertThat(secrets).hasSize(2);
    }

    @Test
    void modeChangesOrAccessRevocationDuringLookupDiscardTheRemoteResult() {
        var saved = saveXml(service.get(ADMIN).block());
        saveCookie(ALICE, "session=own");
        var remote = Sinks.<QrzLookup>one();
        when(xml.lookup(eq("AA1AA"), any())).thenReturn(remote.asMono());
        var query = new QrzSettingsModels.Query("AA1AA");
        var inFlight = service.lookup(ALICE, query).toFuture();
        service.update(ADMIN, new QrzSettingsModels.Update(saved.version(), saved.businessRevision(), WEB, keepXml())).block();
        remote.tryEmitValue(new QrzLookup(candidates(), xmlProfile()));
        assertThatThrownBy(inFlight::join).hasCauseInstanceOf(ResponseStatusException.class).hasMessageContaining("QRZ 设置已变化");
        when(web.lookup(eq("AA1AA"), any())).thenAnswer(invocation -> {
            when(access.actorFor(ALICE.username())).thenReturn(Mono.just(new Actor(ALICE.username(), false, false, false)));
            return Mono.just(new QrzLookup(candidates(), null));
        });
        fails(403, () -> service.lookup(ALICE, query).block());
    }

    @Test
    void missingWebSessionNeverUsesXmlOrAnonymousWeb() {
        saveXml(service.get(ADMIN).block());
        switchToWeb();
        fails(409, () -> service.lookup(ALICE, new QrzSettingsModels.Query("AA1AA")).block());
        verify(xml, never()).lookup(anyString(), any());
        verify(web, never()).lookup(anyString(), any());
    }

    private void switchToWeb() {
        var current = service.get(ADMIN).block();
        service.update(ADMIN, new QrzSettingsModels.Update(current.version(), current.businessRevision(), WEB, keepXml())).block();
    }

    private QrzSettingsModels.View saveXml(QrzSettingsModels.View view) {
        return service.update(ADMIN, new QrzSettingsModels.Update(view.version(), view.businessRevision(), XML,
            new QrzSettingsModels.XmlChange(QrzSettingsModels.Action.REPLACE, "AA1AA", "never-expose-password"))).block();
    }

    private QrzSettingsModels.WebView saveCookie(Actor actor, String cookie) {
        var current = service.webSession(actor).block();
        return service.updateWebSession(actor, new QrzSettingsModels.WebUpdate(current.version(),
            current.businessRevision(), QrzSettingsModels.WebAction.COOKIE, null, null, cookie, null)).block();
    }

    private static User user(Actor actor, Instant createdAt) {
        var user = new User();
        user.setMetadata(RequestIdentity.metadata(actor.username()));
        user.getMetadata().setCreationTimestamp(createdAt);
        user.setSpec(new User.UserSpec());
        return user;
    }

    private static QrzSettingsModels.XmlChange keepXml() {
        return new QrzSettingsModels.XmlChange(QrzSettingsModels.Action.KEEP, null, null);
    }

    private static QrzProfileDetails xmlProfile() {
        return new QrzProfileDetails("Test Operator", "China", "123 Test Road", "100000", null,
            null, "QRZ.COM XML: https://www.qrz.com/db/AA1AA", "name_fmt: Test Operator\naddr1: 123 Test Road", List.of());
    }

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
