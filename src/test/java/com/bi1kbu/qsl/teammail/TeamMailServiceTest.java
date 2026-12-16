package com.bi1kbu.qsl.teammail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import com.bi1kbu.qsl.reference.SharedProfileService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class TeamMailServiceTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final SelfProfileAccounts accounts = mock(SelfProfileAccounts.class);
    private final AccessControl access = mock(AccessControl.class);
    private final SharedProfileService profiles = mock(SharedProfileService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final TeamMailGateway gateway = mock(TeamMailGateway.class);
    private final TeamMailGateway.Prepared prepared = mock(TeamMailGateway.Prepared.class);
    private final Account alice = new Account("alice", NOW);
    private final Account bob = new Account("bob", NOW);
    private final Account admin = new Account("admin", NOW);
    private final Map<String, Account> identities = new HashMap<>();
    private final Map<String, Actor> roles = new HashMap<>();
    private final Map<String, TeamMailMessage> messages = new LinkedHashMap<>();
    private final Map<String, TeamMailTemplate> templates = new LinkedHashMap<>();
    private Predicate<TeamMailMessage> failWrite = message -> false;
    private TeamMailService service;

    @BeforeEach void setup() {
        for (Account account : List.of(alice, bob, admin)) {
            identities.put(account.username(), account);
            roles.put(account.username(), new Actor(account.username(), account == admin, true, true));
        }
        when(accounts.require(any())).thenAnswer(call -> {
            Account expected = call.getArgument(0);
            return expected.equals(identities.get(expected.username())) ? Mono.just(expected) : denied();
        });
        when(access.actorFor(anyString())).thenAnswer(call -> Mono.just(roles.get(call.getArgument(0))));
        when(audit.append(any())).thenReturn(Mono.empty());
        when(gateway.prepare()).thenReturn(Mono.just(prepared));
        when(prepared.senderAddress()).thenReturn("station@example.test");
        when(prepared.senderName()).thenReturn("Radio station");
        when(prepared.send(any())).thenAnswer(call -> {
            TeamMailMessage.Spec snapshot = call.getArgument(0);
            var stored = messages.get(TeamMailText.messageId(snapshot.creator(), snapshot.requestId()));
            assertThat(stored.getState()).isEqualTo(TeamMailMessage.State.STARTED);
            assertThat(stored.getPendingAudit()).isNull();
            return Mono.just(outcome(EqslSmtpSender.Outcome.ACCEPTED));
        });
        storage(TeamMailTemplate.class, templates);
        storage(TeamMailMessage.class, messages);
        service = service();
    }

    @Test void sharedTemplatesCanBeMaintainedByBothAdministratorsWithoutAnInstance() {
        var created = service.createTemplate(alice, templateInput("询址模板", true)).block(TIMEOUT);
        var read = service.template(bob, created.id()).block(TIMEOUT);
        assertThat(read.variables()).containsExactly("呼号", "name");
        var updated = service.updateTemplate(bob, created.id(), new TeamMailModels.TemplateInput(null, read.version(), read.businessRevision(),
            "停用的询址模板", read.subject(), read.body(), false)).block(TIMEOUT);
        assertThat(updated.enabled()).isFalse();
        assertThat(updated.createdBy()).isEqualTo("alice");
        assertThat(updated.updatedBy()).isEqualTo("bob");
        fails(409, () -> service.updateTemplate(alice, created.id(), new TeamMailModels.TemplateInput(null, updated.version(), read.businessRevision(),
            "stale", read.subject(), read.body(), true)).block(TIMEOUT));
        verify(prepared, never()).send(any());
    }

    @Test void templateCreationIsIdempotentAndReuseForDifferentContentIsRejected() {
        var input = templateInput("询址模板", true);
        var first = service.createTemplate(alice, input).block(TIMEOUT);
        assertThat(service.createTemplate(alice, input).block(TIMEOUT).id()).isEqualTo(first.id());
        assertThat(templates).hasSize(1);
        fails(409, () -> service.createTemplate(alice, new TeamMailModels.TemplateInput(input.requestId(), null, null,
            "changed", input.subject(), input.body(), true)).block(TIMEOUT));
    }

    @Test void previewUsesFinalTextAndSameSenderSnapshotWithoutSendingOrCreatingRecords() {
        var preview = service.preview(alice, new TeamMailModels.PreviewInput("alice@example.test", "问候 {{呼号}}", "Hello {{name}}",
            Map.of("呼号", "BI1KBU", "name", "{{呼号}}"))).block(TIMEOUT);
        assertThat(preview.subject()).isEqualTo("问候 BI1KBU");
        assertThat(preview.body()).isEqualTo("Hello {{呼号}}");
        assertThat(preview.senderAddress()).isEqualTo("station@example.test");
        assertThat(messages).isEmpty(); verify(prepared, never()).send(any());
        var sent = service.send(alice, input(preview, UUID.randomUUID().toString())).block(TIMEOUT);
        assertThat(sent.body()).isEqualTo("Hello {{呼号}}");
    }

    @ParameterizedTest
    @EnumSource(EqslSmtpSender.Outcome.class)
    void everyAttemptHasOneImmutableResultAndRequestReplayNeverSendsAgain(EqslSmtpSender.Outcome outcome) {
        var input = input(preview(alice), UUID.randomUUID().toString());
        doReturn(Mono.just(outcome(outcome))).when(prepared).send(any());
        var result = service.send(alice, input).block(TIMEOUT);
        assertThat(result.state().name()).isEqualTo(outcome == EqslSmtpSender.Outcome.ACCEPTED ? "SUBMITTED_TO_SMTP" : outcome.name());
        assertThat(service.send(alice, input).block(TIMEOUT)).isEqualTo(result);
        assertThat(service.request(alice, input.requestId()).block(TIMEOUT).id()).isEqualTo(result.id());
        assertThat(messages).hasSize(1);
        verify(prepared, times(1)).send(any());
    }

    @Test void changedPayloadOrPreviewedSenderCannotBeSubmitted() {
        var original = input(preview(alice), UUID.randomUUID().toString());
        fails(409, () -> service.send(alice, new TeamMailModels.SendInput(original.requestId(), original.recipient(), "changed", original.body(),
            original.senderAddress(), original.senderName(), original.previewDigest())).block(TIMEOUT));
        fails(409, () -> service.send(alice, new TeamMailModels.SendInput(original.requestId(), original.recipient(), original.subject(), original.body(),
            "other@example.test", original.senderName(), original.previewDigest())).block(TIMEOUT));
        when(prepared.senderName()).thenReturn("Renamed sender");
        fails(409, () -> service.send(alice, original).block(TIMEOUT));
        assertThat(messages).isEmpty(); verify(prepared, never()).send(any());
    }

    @Test void requestIdCannotBeReusedAfterRepreviewingDifferentContent() {
        String request = UUID.randomUUID().toString();
        service.send(alice, input(preview(alice), request)).block(TIMEOUT);
        var changed = service.preview(alice, new TeamMailModels.PreviewInput("alice@example.test", "new subject", "new body", Map.of())).block(TIMEOUT);
        fails(409, () -> service.send(alice, input(changed, request)).block(TIMEOUT));
        verify(prepared, times(1)).send(any());
    }

    @Test void missingMailConfigurationCreatesAFailedFinalRecordWithoutInventingSmtpStart() {
        var input = input(preview(alice), UUID.randomUUID().toString());
        when(gateway.prepare()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "configuration unavailable")));
        var failed = service.send(alice, input).block(TIMEOUT);
        assertThat(failed.state()).isEqualTo(TeamMailMessage.State.FAILED);
        assertThat(failed.startedAt()).isNull(); assertThat(failed.finishedAt()).isNotNull();
        when(gateway.prepare()).thenReturn(Mono.just(prepared));
        assertThat(service.send(alice, input).block(TIMEOUT)).isEqualTo(failed);
        verify(prepared, never()).send(any());
    }

    @Test void privateContentIsReadableOnlyByOriginalAccountIdentityOrSuperuser() {
        var input = input(preview(alice), UUID.randomUUID().toString());
        var sent = service.send(alice, input).block(TIMEOUT);
        fails(404, () -> service.message(bob, sent.id()).block(TIMEOUT));
        assertThat(service.message(admin, sent.id()).block(TIMEOUT).body()).isEqualTo(input.body());
        var replacement = new Account("alice", NOW.plusSeconds(100)); identities.put("alice", replacement);
        fails(403, () -> service.message(alice, sent.id()).block(TIMEOUT));
        fails(404, () -> service.message(replacement, sent.id()).block(TIMEOUT));
        fails(404, () -> service.request(replacement, input.requestId()).block(TIMEOUT));
        assertThat(service.capabilities(replacement).block(TIMEOUT).actorKey()).isNotEqualTo(TeamMailText.actorKey(alice));
    }

    @Test void removingRoleBlocksTemplatesPreviewAndRecordedMailEvenAfterThePageLoaded() {
        var sent = service.send(alice, input(preview(alice), UUID.randomUUID().toString())).block(TIMEOUT);
        roles.put("alice", new Actor("alice", false, false, true));
        fails(403, () -> service.message(alice, sent.id()).block(TIMEOUT));
        fails(403, () -> service.createTemplate(alice, templateInput("no", true)).block(TIMEOUT));
        fails(403, () -> preview(alice));
    }

    @Test void revokedPermissionAfterStartIsExposedAndNeverConvertedIntoSuccessfulSubmission() {
        var input = input(preview(alice), UUID.randomUUID().toString());
        when(audit.append(any())).thenAnswer(call -> {
            AuditEvent event = call.getArgument(0);
            if (event.action().equals("START_SEND")) { roles.put("alice", new Actor("alice", false, false, true)); }
            return Mono.empty();
        });
        fails(403, () -> service.send(alice, input).block(TIMEOUT));
        roles.put("alice", new Actor("alice", false, true, true));
        assertThat(service.request(alice, input.requestId()).block(TIMEOUT).state()).isEqualTo(TeamMailMessage.State.UNKNOWN);
        assertThat(service.send(alice, input).block(TIMEOUT).state()).isEqualTo(TeamMailMessage.State.UNKNOWN);
        verify(prepared, never()).send(any());
    }

    @Test void uncertainResultWriteLeavesAnUnknownRecordThatSurvivesServiceRestartWithoutResending() {
        var input = input(preview(alice), UUID.randomUUID().toString());
        failWrite = value -> value.getState() == TeamMailMessage.State.SUBMITTED_TO_SMTP;
        fails(503, () -> service.send(alice, input).block(TIMEOUT));
        failWrite = value -> false;
        service = service();
        assertThat(service.request(alice, input.requestId()).block(TIMEOUT).state()).isEqualTo(TeamMailMessage.State.UNKNOWN);
        assertThat(service.send(alice, input).block(TIMEOUT).state()).isEqualTo(TeamMailMessage.State.UNKNOWN);
        verify(prepared, times(1)).send(any());
    }

    @Test void auditRecoveryCompletesOnlyAuditAndDoesNotResumeAnInterruptedSubmission() {
        var input = input(preview(alice), UUID.randomUUID().toString());
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertThatThrownBy(() -> service.send(alice, input).block(TIMEOUT)).isInstanceOf(IllegalStateException.class);
        when(audit.append(any())).thenReturn(Mono.empty());
        String id = TeamMailText.messageId(alice, input.requestId());
        var read = service.retryMessageAudit(alice, id).block(TIMEOUT);
        assertThat(read.auditPending()).isFalse(); assertThat(read.state()).isEqualTo(TeamMailMessage.State.UNKNOWN);
        assertThat(service.send(alice, input).block(TIMEOUT).state()).isEqualTo(TeamMailMessage.State.UNKNOWN);
        verify(prepared, never()).send(any());
    }

    @Test void callsignRecipientSearchUsesSubjectsAndNeverReadsPrivateQsoData() {
        when(profiles.subjectSuggestions("BI1KBU", 20)).thenReturn(Mono.just(List.of("BI1KBU", "BI1KBU2")));
        when(profiles.contact(any(), eq("BI1KBU"))).thenReturn(Mono.just(new SharedProfileService.Contact("profile", "contact@example.test")));
        when(profiles.contact(any(), eq("BI1KBU2"))).thenReturn(Mono.just(new SharedProfileService.Contact("empty", null)));
        assertThat(service.recipients(alice, "bi1kbu/P").block(TIMEOUT))
            .containsExactly(new TeamMailModels.Recipient("profile", "BI1KBU", "contact@example.test"));
    }

    private TeamMailService service() {
        var operations = new TeamMailOperations(new QslMaintenance()); operations.indexesReady();
        return new TeamMailService(client, accounts, access, profiles, operations, audit, gateway);
    }
    private TeamMailModels.Preview preview(Account account) {
        return service.preview(account, new TeamMailModels.PreviewInput("alice@example.test", "Private subject", "Private body", Map.of())).block(TIMEOUT);
    }
    private static TeamMailModels.SendInput input(TeamMailModels.Preview preview, String request) {
        return new TeamMailModels.SendInput(request, preview.recipient(), preview.subject(), preview.body(),
            preview.senderAddress(), preview.senderName(), preview.previewDigest());
    }
    private static TeamMailModels.TemplateInput templateInput(String name, boolean enabled) {
        return new TeamMailModels.TemplateInput(UUID.randomUUID().toString(), null, null, name, "询址 {{呼号}}", "Hello {{name}}", enabled);
    }
    private static EqslSmtpSender.Result outcome(EqslSmtpSender.Outcome outcome) {
        return new EqslSmtpSender.Result(outcome, switch (outcome) {
            case ACCEPTED -> EqslSmtpSender.Reason.SERVER_ACCEPTED;
            case FAILED -> EqslSmtpSender.Reason.SMTP_REJECTED;
            case UNKNOWN -> EqslSmtpSender.Reason.SEND_OUTCOME_UNKNOWN;
        }, outcome == EqslSmtpSender.Outcome.FAILED ? 550 : null, outcome == EqslSmtpSender.Outcome.ACCEPTED ? NOW : null, false);
    }
    private <T extends AbstractExtension> void storage(Class<T> type, Map<String, T> store) {
        when(client.fetch(eq(type), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> copy(store.get(call.getArgument(1)), type)));
        when(client.create(any(type))).thenAnswer(call -> Mono.fromSupplier(() -> {
            T candidate = call.getArgument(0);
            if (candidate instanceof TeamMailMessage value && failWrite.test(value)) { throw new IllegalStateException("unconfirmed write"); }
            candidate.getMetadata().setVersion(1L); store.put(candidate.getMetadata().getName(), copy(candidate, type)); return candidate;
        }));
        when(client.update(any(type))).thenAnswer(call -> Mono.fromSupplier(() -> {
            T candidate = call.getArgument(0); T existing = store.get(candidate.getMetadata().getName());
            if (candidate instanceof TeamMailMessage value && failWrite.test(value)) { throw new IllegalStateException("unconfirmed write"); }
            if (!candidate.getMetadata().getVersion().equals(existing.getMetadata().getVersion())) { throw new OptimisticLockingFailureException("stale"); }
            candidate.getMetadata().setVersion(candidate.getMetadata().getVersion() + 1);
            store.put(candidate.getMetadata().getName(), copy(candidate, type)); return candidate;
        }));
    }
    private static <T> T copy(T value, Class<T> type) { return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), type); }
    private static <T> Mono<T> denied() { return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "denied")); }
    private static void fails(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
