package com.bi1kbu.qsl.eqsl.mailtemplate;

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
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.qso.QsoReferences;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class EqslMailTemplateServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final EqslOperations operations = new EqslOperations(maintenance);
    private final QsoService qsos = new QsoService(client, callsigns, audit, new QsoOperations(maintenance),
        mock(QsoReferences.class), mock(ActivityService.class));
    private final EqslMailTemplateService service = new EqslMailTemplateService(client, callsigns, operations, audit, qsos);
    private final Actor manager = new Actor("alice", false, true, true);
    private final Actor operator = new Actor("bob", false, false, true);
    private final Map<String, EqslMailTemplate> stored = new LinkedHashMap<>();
    private final Map<String, Qso> logs = new HashMap<>();
    private final Map<String, AuditEvent> events = new HashMap<>();
    private boolean revoked;

    @BeforeEach void setup() {
        operations.indexesReady();
        when(callsigns.requireAccessible(any(Actor.class), anyString())).thenAnswer(call -> revoked ? denied() : Mono.just(instance(call.getArgument(1))));
        when(callsigns.requireOperation(any(Actor.class), anyString(), any(PermissionNode.class))).thenAnswer(call ->
            call.getArgument(2) == PermissionNode.P03 ? callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)) : denied());
        when(callsigns.requireManagement(any(Actor.class), anyString(), any(PermissionNode.class))).thenAnswer(call ->
            manager.equals(call.getArgument(0)) ? callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)) : denied());
        when(callsigns.requireCardContinuation(any(Actor.class), anyString())).thenAnswer(call ->
            callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        var permissions = mock(ApiModels.InstancePermissions.class);
        when(permissions.p02Manage()).thenReturn(true);
        when(callsigns.permissions(eq(manager), any(CallsignInstance.class))).thenReturn(Mono.just(permissions));
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> logs.get(call.getArgument(1))));
        when(client.fetch(eq(EqslMailTemplate.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> copy(stored.get(call.getArgument(1)))));
        when(client.listAll(eq(EqslMailTemplate.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> Flux.fromIterable(stored.values())));
        when(client.create(any(EqslMailTemplate.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            EqslMailTemplate value = call.getArgument(0); value.getMetadata().setVersion(1L);
            stored.put(value.getMetadata().getName(), copy(value)); return value;
        }));
        when(client.update(any(EqslMailTemplate.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            EqslMailTemplate value = call.getArgument(0); value.getMetadata().setVersion(value.getMetadata().getVersion() + 1);
            stored.put(value.getMetadata().getName(), copy(value)); return value;
        }));
        successfulAudit();
        logs.put("qso-a", qso("qso-a", "scope-a"));
    }

    @Test void jsonDraftPreservesPlainTextAndAppliesTheSamePlaceholderRulesWithoutSaving() {
        String draft = "{\"name\":\"  邮件模板 \",\"enabled\":false,\"subject\":\"\",\"body\":\"首行\\n{{call}}\\n\"}";
        var validated = service.validateJson(manager, "scope-a", draft).block();
        assertThat(validated.name()).isEqualTo("邮件模板");
        assertThat(validated.subject()).isEmpty();
        assertThat(validated.body()).isEqualTo("首行\n{{call}}\n");
        fails(400, () -> service.validateJson(manager, "scope-a", draft.replace("{{call}}", "{{unknown}}")).block());
        fails(403, () -> service.validateJson(operator, "scope-a", draft).block());
        assertThat(stored).isEmpty();
        assertThat(events).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings = {
        "{",
        "[]",
        "{\"name\":1,\"enabled\":false,\"subject\":\"Title\",\"body\":\"\"}",
        "{\"name\":\"mail\",\"enabled\":\"false\",\"subject\":\"Title\",\"body\":\"\"}",
        "{\"name\":\"mail\",\"enabled\":false,\"enabled\":true,\"subject\":\"Title\",\"body\":\"\"}",
        "{\"name\":\"mail\",\"enabled\":false,\"subject\":\"Title\",\"body\":\"\",\"id\":\"unknown\"}",
        "{\"name\":\"mail\",\"enabled\":false,\"subject\":\"Title\",\"body\":\"\"} {}"
    })
    void jsonDraftRejectsMalformedUnrecognizedAndCoercedFields(String draft) {
        fails(400, () -> service.validateJson(manager, "scope-a", draft).block());
        assertThat(stored).isEmpty();
    }

    @Test void createRetryDoesNotDuplicateOrOverwriteLaterEdit() {
        var command = create("中文通知");
        var first = service.create(manager, "scope-a", command).block();
        assertThat(first.auditPending()).isFalse();
        assertThat(service.create(manager, "scope-a", command).block()).isEqualTo(first);
        var changed = service.update(manager, "scope-a", first.id(), update(first, false, "English")).block();
        assertThat(service.create(manager, "scope-a", command).block()).isEqualTo(changed);
        fails(409, () -> service.create(manager, "scope-a", new EqslMailTemplateModels.Create(command.requestId(), "不同", true, "subject", "")).block());
        assertThat(stored).hasSize(1); assertThat(events).hasSize(2);
    }

    @Test void editRequiresRevisionAndVersionAndNoOpPreservesRevision() {
        var first = service.create(manager, "scope-a", create("邮件")).block();
        assertThat(service.update(manager, "scope-a", first.id(), update(first, true, first.name())).block()).isEqualTo(first);
        fails(409, () -> service.update(manager, "scope-a", first.id(), new EqslMailTemplateModels.Update(first.version(),
            "wrong", "邮件", true, "主题", "")).block());
        fails(409, () -> service.update(manager, "scope-a", first.id(), new EqslMailTemplateModels.Update(0L,
            first.businessRevision(), "邮件", true, "主题", "")).block());
        fails(400, () -> service.update(manager, "scope-a", first.id(), new EqslMailTemplateModels.Update(null,
            first.businessRevision(), "邮件", true, "主题", "")).block());
        assertThat(events).hasSize(1);
    }

    @Test void scopePermissionsAndQueryFailuresAreNotDisguised() {
        var own = service.create(manager, "scope-a", create("ABC")).block();
        service.create(manager, "scope-b", create("ABC Other")).block();
        assertThat(service.list(operator, "scope-a", 1, 1, "bc").block().total()).isEqualTo(1);
        fails(404, () -> service.get(operator, "scope-b", own.id()).block());
        fails(403, () -> service.create(operator, "scope-a", create("无权")).block());
        revoked = true;
        fails(403, () -> service.get(operator, "scope-a", own.id()).block());
        revoked = false;
        var failure = new IllegalStateException("db unavailable");
        when(client.listAll(eq(EqslMailTemplate.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.error(failure));
        assertThatThrownBy(() -> service.list(operator, "scope-a", 1, 20, null).block()).isSameAs(failure);
    }

    @Test void auditFailureRetainsTemplateAndReplayFinishesOriginalAudit() {
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        var command = create("通知");
        fails(503, () -> service.create(manager, "scope-a", command).block());
        assertThat(stored).hasSize(1);
        var saved = stored.values().iterator().next();
        assertThat(saved.getPendingAudit()).isNotNull();
        fails(409, () -> service.snapshot(operator, "scope-a", saved.getMetadata().getName()).block());
        successfulAudit();
        assertThat(service.create(manager, "scope-a", command).block().auditPending()).isFalse();
        assertThat(stored).hasSize(1); assertThat(events).hasSize(1);
    }

    @Test void frozenTemplateIsIndependentAndDisabledTemplateCannotBeUsed() {
        var first = service.create(manager, "scope-a", create("中文")).block();
        var snapshot = operations.run(() -> service.snapshot(operator, "scope-a", first.id())).block(java.time.Duration.ofSeconds(2));
        service.update(manager, "scope-a", first.id(), new EqslMailTemplateModels.Update(first.version(), first.businessRevision(),
            "停用", false, "新标题", "new body")).block();
        assertThat(service.render(snapshot, ApiModels.QsoView.from(logs.get("qso-a"))).subject()).isEqualTo("电子卡 BG1ABC");
        assertThat(snapshot.name()).isEqualTo("中文");
        fails(409, () -> service.snapshot(operator, "scope-a", first.id()).block());
    }

    @Test void previewUsesActualScopedQsoAndPreservesPlainTextAndEmptyFields() {
        logs.get("qso-a").setCardSuppressed(true);
        var rendered = service.preview(operator, "scope-a", new EqslMailTemplateModels.Preview("qso-a", "致 {{call}}",
            "  感谢通联\n<b>纯文字</b>\n{{rig}} / {{rig}}\n")).block();
        assertThat(rendered.subject()).isEqualTo("致 BG1ABC");
        assertThat(rendered.body()).isEqualTo("  感谢通联\n<b>纯文字</b>\n / \n");
        assertThat(rendered.missingFields()).containsExactly("rig");
        verify(client, never()).create(any(EqslMailTemplate.class));
        verify(callsigns, never()).requireOperation(operator, "scope-a", PermissionNode.P02);
        logs.put("foreign", qso("foreign", "scope-b"));
        fails(404, () -> service.preview(operator, "scope-a", new EqslMailTemplateModels.Preview("foreign", "Hi", "")).block());
        logs.get("qso-a").setDeleted(true);
        fails(409, () -> service.preview(manager, "scope-a", new EqslMailTemplateModels.Preview("qso-a", "Hi", "")).block());
    }

    @ParameterizedTest @ValueSource(strings = {"", " \t", "subject\r\nBcc: hidden@example.test", "{{privateNote}}", "{{ call }", "bad\u0000"})
    void rejectsInvalidSubjectsBeforePersistence(String subject) {
        fails(400, () -> service.create(manager, "scope-a", new EqslMailTemplateModels.Create(UUID.randomUUID().toString(), "模板", true, subject, "")).block());
        assertThat(stored).isEmpty();
    }

    @Test void boundsExpandedSubjectAndBodyAndRejectsInjectedQsoHeaders() {
        var qso = ApiModels.QsoView.from(logs.get("qso-a"));
        assertThat(EqslMailTemplateText.render("S".repeat(200), "", qso).body()).isEmpty();
        fails(400, () -> EqslMailTemplateText.render("S".repeat(198) + "{{call}}", "", qso));
        fails(400, () -> EqslMailTemplateText.validate("Subject", "x".repeat(4001)));
        fails(400, () -> EqslMailTemplateText.validate("Subject", "bad\u0000"));
        fails(400, () -> EqslMailTemplateText.validate("Subject", "\uD800"));
        var altered = JsonUtils.mapper().valueToTree(qso);
        ((com.fasterxml.jackson.databind.node.ObjectNode) altered).put("call", "BG1ABC\r\nBcc: x@example.test");
        var injected = JsonUtils.jsonToObject(altered.toString(), ApiModels.QsoView.class);
        fails(400, () -> EqslMailTemplateText.render("To {{call}}", "", injected));
    }

    private void successfulAudit() {
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0); events.putIfAbsent(event.id(), event);
        }));
    }
    private static EqslMailTemplateModels.Create create(String name) {
        return new EqslMailTemplateModels.Create(UUID.randomUUID().toString(), name, true, "电子卡 {{call}}", "感谢通联！\n{{stationCallsign}}");
    }
    private static EqslMailTemplateModels.Update update(EqslMailTemplateModels.View view, boolean enabled, String name) {
        return new EqslMailTemplateModels.Update(view.version(), view.businessRevision(), name, enabled, view.subject(), view.body());
    }
    private static EqslMailTemplate copy(EqslMailTemplate value) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), EqslMailTemplate.class);
    }
    private static CallsignInstance instance(String scope) {
        var value = new CallsignInstance(); value.setMetadata(RequestIdentity.metadata(scope));
        value.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "activity", true, false, "alice", Instant.EPOCH, "alice", Instant.EPOCH, null, 0));
        return value;
    }
    private static Qso qso(String id, String scope) {
        var qso = new Qso(); qso.setMetadata(RequestIdentity.metadata(id)); qso.getMetadata().setVersion(1L);
        var fields = new QsoFields(LocalDate.of(2026, 11, 24), "120000", "BI1KBU", "BG1ABC", "SSB", "20m",
            new BigDecimal("14.270"), "北京", "OM89", "上海", "private address", "PM01", null,
            "IC-7300", null, null, new BigDecimal("100"), null, null, null, null);
        qso.setSpec(new Qso.Spec(scope, "activity", fields, "alice", Instant.EPOCH, "alice", Instant.EPOCH)); return qso;
    }
    private static <T> Mono<T> denied() { return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "无权")); }
    private static void fails(int status, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
