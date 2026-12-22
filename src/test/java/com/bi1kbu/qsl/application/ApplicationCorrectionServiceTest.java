package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationCorrectionModels.Access;
import com.bi1kbu.qsl.application.ApplicationCorrectionModels.Content;
import com.bi1kbu.qsl.application.ApplicationCorrectionModels.Link;
import com.bi1kbu.qsl.application.ApplicationCorrectionModels.PublicSubmit;
import com.bi1kbu.qsl.application.ApplicationCorrectionModels.Reject;
import com.bi1kbu.qsl.application.ApplicationCorrectionModels.Request;
import com.bi1kbu.qsl.application.ApplicationCorrectionModels.StaffSubmit;
import com.bi1kbu.qsl.application.CardApplication.Contact;
import com.bi1kbu.qsl.application.CardApplication.Delivery;
import com.bi1kbu.qsl.application.CardApplication.Kind;
import com.bi1kbu.qsl.application.CardApplication.Route;
import com.bi1kbu.qsl.application.CardApplication.State;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ApplicationCorrectionServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ID = "application-a";
    private static final String PROGRESS_TOKEN = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private static final Instant START = Instant.parse("2026-11-11T23:59:59Z");
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final BureauProposalService proposals = mock(BureauProposalService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, ApplicationTestSupport.cards(maintenance));
    private final ApplicationSubmissionService submissions = new ApplicationSubmissionService(client, operations,
        mock(ApplicationSettingsService.class), mock(ApplicationSelectionReader.class), proposals, audit, callsigns, mock(ApplicationReservations.class), mock(StockService.class), ApplicationNotificationTestSupport.notifications(), mock(ApplicationEmailVerification.class));
    private final MutableClock clock = new MutableClock(START);
    private final ApplicationCorrectionService service = new ApplicationCorrectionService(client, operations,
        callsigns, submissions, audit, new ApplicationProgressService(client, operations), ApplicationNotificationTestSupport.notifications(), clock);
    private final Actor operator = new Actor("operator", false, false, true);
    private final Actor manager = new Actor("manager", false, false, true);
    private final Actor viewer = new Actor("viewer", false, false, true);
    private final Map<String, CardApplication> records = new LinkedHashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private final Map<String, ProposalCall> preparedProposals = new LinkedHashMap<>();
    private List<Card> relatedCards = List.of();
    private RuntimeException cardQueryFailure;
    private boolean revoked;
    private boolean blocked;
    private boolean failProposal;
    private String failAuditAction;
    private int writes;
    private int auditAttempts;
    private int proposalAttempts;

    @BeforeEach
    void storage() {
        operations.indexesReady();
        records.put(ID, initial());
        when(client.fetch(eq(CardApplication.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(records.get(call.getArgument(1)))));
        when(client.fetch(eq(CallsignInstance.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> instance(call.getArgument(1), blocked)));
        when(client.fetch(eq(Bureau.class), anyString())).thenReturn(Mono.empty());
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> Flux.defer(() -> {
            var expected = ListOptions.builder().andQuery(equal("spec.callsignId", "a"))
                .andQuery(equal("applicationId", ID)).build();
            assertThat(call.<ListOptions>getArgument(1).getFieldSelector().query())
                .isEqualTo(expected.getFieldSelector().query());
            assertThat(call.<Sort>getArgument(2)).isEqualTo(Sort.unsorted());
            return cardQueryFailure == null ? Flux.fromIterable(relatedCards) : Flux.error(cardQueryFailure);
        }));
        when(client.update(any(CardApplication.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardApplication value = copy(call.getArgument(0));
            var previous = records.get(value.getMetadata().getName());
            if (previous == null || !previous.getMetadata().getVersion().equals(value.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale application");
            }
            value.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
            records.put(value.getMetadata().getName(), copy(value));
            writes++;
            return copy(value);
        }));
        when(callsigns.requireOperation(any(Actor.class), anyString(), eq(PermissionNode.P03)))
            .thenAnswer(call -> Mono.defer(() -> {
                Actor actor = call.getArgument(0);
                return !revoked && (operator.equals(actor) || manager.equals(actor))
                    ? Mono.just(instance(call.getArgument(1), false))
                    : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "P03 operation required"));
            }));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.defer(() -> {
            AuditEvent event = call.getArgument(0);
            auditAttempts++;
            if (event.action().equals(failAuditAction)) { return Mono.error(new IllegalStateException("audit unavailable")); }
            events.putIfAbsent(event.id(), event);
            return Mono.empty();
        }));
        when(proposals.submit(anyString(), anyString(), any(BureauProposalModels.Details.class), any(Instant.class)))
            .thenAnswer(call -> prepare(new ProposalCall(call.getArgument(0), call.getArgument(1), null,
                call.getArgument(2), call.getArgument(3))));
        when(proposals.submit(anyString(), anyString(), anyString(), any(BureauProposalModels.Details.class), any(Instant.class)))
            .thenAnswer(call -> prepare(new ProposalCall(call.getArgument(0), call.getArgument(1), call.getArgument(2),
                call.getArgument(3), call.getArgument(4))));
    }

    @Test
    void requestingCorrectionDefaultsToSevenUtcDaysAndKeepsTheReservation() {
        var original = saved();
        var link = request(null);

        assertThat(link.deadline()).isEqualTo(START.plus(Duration.ofDays(7)));
        assertThat(saved().getState()).isEqualTo(State.WAITING_CORRECTION);
        assertThat(saved().currentRequestKeys()).isEqualTo(original.currentRequestKeys());
        assertThat(saved().getSpec()).isEqualTo(original.getSpec());
        assertThat(saved().lastCorrection().requestedBy()).isEqualTo(operator.username());
        assertThat(saved().lastCorrection().requestedAt()).isEqualTo(START);
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.action()).isEqualTo("REQUEST_CORRECTION");
            assertThat(event.occurredAt()).isEqualTo(START);
        });
    }

    @Test
    void staffOnlyCorrectionKeepsItsDeadlineAndCanBeEnteredByStaffWithoutIssuingAnyPublicCredential() {
        records.get(ID).setProgressToken(null);
        var original = saved();

        var receipt = request(null);

        assertThat(receipt.token()).isNull();
        assertThat(receipt.deadline()).isEqualTo(START.plus(Duration.ofDays(7)));
        assertThat(saved().lastCorrection().token()).isNull();
        assertThat(saved().getState()).isEqualTo(State.WAITING_CORRECTION);
        assertThat(saved().currentRequestKeys()).isEqualTo(original.currentRequestKeys());
        assertStatus(404, () -> service.link(operator, "a", ID).block(TIMEOUT));
        var anonymous = new Access(ID, receipt.correctionId(), PROGRESS_TOKEN);
        assertStatus(404, () -> service.view(anonymous).block(TIMEOUT));
        var content = corrected(direct("后台核实收件人", "后台核实地址"));
        assertStatus(404, () -> service.submit(new PublicSubmit(anonymous, content)).block(TIMEOUT));
        assertStatus(403, () -> service.submit(viewer, "a", ID,
            new StaffSubmit(receipt.correctionId(), version(), content)).block(TIMEOUT));

        var input = new StaffSubmit(receipt.correctionId(), version(), content);
        var result = service.submit(manager, "a", ID, input).block(TIMEOUT);

        assertThat(result.state()).isEqualTo(State.PENDING);
        assertThat(saved().currentDelivery()).isEqualTo(content.delivery());
        assertThat(saved().lastCorrection().submission().actor()).isEqualTo(manager.username());
        assertThat(saved().getSpec()).isEqualTo(original.getSpec());
        assertThat(saved().getProgressToken()).isNull();
        assertThat(saved().lastCorrection().token()).isNull();
        assertThat(saved().getNotificationSubscription()).isNull();
        assertThat(saved().getNotifications()).isEmpty();
        assertThat(service.submit(manager, "a", ID, input).block(TIMEOUT)).isEqualTo(result);
        assertThat(events.values()).noneMatch(event -> event.action().equals("READ_CORRECTION_LINK"));
    }

    @Test
    void anExistingCorrectionCredentialDoesNotProvidePublicAccessToAStaffOnlyApplication() {
        var link = request(null);
        records.get(ID).setProgressToken(null);
        String before = JSON.writeValueAsString(saved());

        assertStatus(404, () -> service.link(operator, "a", ID).block(TIMEOUT));
        assertStatus(404, () -> service.view(access(link)).block(TIMEOUT));
        assertStatus(404, () -> service.submit(new PublicSubmit(access(link), corrected(direct("新姓名", "新地址"))))
            .block(TIMEOUT));

        assertThat(JSON.writeValueAsString(saved())).isEqualTo(before);
    }

    @Test
    void aCorrectionRoundWithoutItsOwnCredentialNeverBecomesAnAnonymousEntry() {
        records.get(ID).setProgressToken(null);
        var receipt = request(null);
        records.get(ID).setProgressToken(PROGRESS_TOKEN);

        assertStatus(404, () -> service.link(operator, "a", ID).block(TIMEOUT));
        assertStatus(404, () -> service.view(new Access(ID, receipt.correctionId(), PROGRESS_TOKEN)).block(TIMEOUT));
    }

    @Test
    void customDeadlineIsPreservedExactly() {
        Instant deadline = START.plusSeconds(1234).plusNanos(987654321);

        assertThat(request(deadline).deadline()).isEqualTo(deadline);
        assertThat(saved().lastCorrection().deadline()).isEqualTo(deadline);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void rejectsDeadlinesThatAreNotInTheFuture(long seconds) {
        assertStatus(400, () -> request(START.plusSeconds(seconds)));
        assertThat(saved().getState()).isEqualTo(State.PENDING);
        assertThat(saved().getCorrections()).isEmpty();
        assertThat(writes).isZero();
    }

    @Test
    void retryingTheSameRequestDoesNotStartAnotherRoundOrExtendItsDeadline() {
        var input = new Request(UUID.randomUUID().toString(), version(), "请核对收件地址", null);
        var link = service.request(operator, "a", ID, input).block(TIMEOUT);
        int savedWrites = writes;
        int attempts = auditAttempts;
        clock.set(START.plus(Duration.ofDays(1)));

        assertThat(service.request(operator, "a", ID, input).block(TIMEOUT)).isEqualTo(link);
        assertThat(saved().getCorrections()).hasSize(1);
        assertThat(writes).isEqualTo(savedWrites);
        assertThat(auditAttempts).isEqualTo(attempts);
        assertStatus(409, () -> service.request(operator, "a", ID,
            new Request(input.requestId(), version(), "改变原补正要求", null)).block(TIMEOUT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"request", "link", "submit", "reject"})
    void staffActionsRequireCurrentP03AccessAndTheSameInstance(String action) {
        var link = request(null);
        var content = corrected(direct("更正收件人", "更正地址"));
        String before = JSON.writeValueAsString(saved());
        int savedWrites = writes;
        int attempts = auditAttempts;

        assertStatus(403, () -> staffAction(action, viewer, "a", link, content).block(TIMEOUT));
        assertStatus(404, () -> staffAction(action, operator, "b", link, content).block(TIMEOUT));
        revoked = true;
        assertStatus(403, () -> staffAction(action, operator, "a", link, content).block(TIMEOUT));
        assertThat(JSON.writeValueAsString(saved())).isEqualTo(before);
        assertThat(writes).isEqualTo(savedWrites);
        assertThat(auditAttempts).isEqualTo(attempts);
    }

    @Test
    void correctionTokenIsIndependentFromTheReadOnlyProgressToken() {
        var link = request(null);
        var wrong = new Access(ID, link.correctionId(), PROGRESS_TOKEN);

        assertThat(link.token()).hasSize(43).matches("[A-Za-z0-9_-]{43}").isNotEqualTo(PROGRESS_TOKEN);
        assertThat(Base64.getUrlDecoder().decode(link.token())).hasSize(32);
        assertStatus(404, () -> service.view(wrong).block(TIMEOUT));
        assertStatus(404, () -> service.submit(new PublicSubmit(wrong, corrected(direct("新收件人", "新地址"))))
            .block(TIMEOUT));
        assertThat(service.view(access(link)).block(TIMEOUT).delivery()).isEqualTo(saved().getSpec().delivery());
        assertThat(saved().getState()).isEqualTo(State.WAITING_CORRECTION);
        assertThat(saved().lastCorrection().submission()).isNull();
    }

    @Test
    void acceptedCorrectionChangesCurrentContactWhileKeepingTheOriginalSpecAndIdentity() {
        var original = saved();
        var link = request(null);
        var content = new Content(UUID.randomUUID().toString(), direct(" 新收件人 ", " 新地址 "),
            " 已核对门牌 ");

        var progress = service.submit(new PublicSubmit(access(link), content)).block(TIMEOUT);

        assertThat(progress.state()).isEqualTo(State.PENDING);
        assertThat(saved().getSpec()).isEqualTo(original.getSpec());
        assertThat(saved().getProgressToken()).isEqualTo(PROGRESS_TOKEN);
        assertThat(saved().currentDelivery()).isEqualTo(direct("新收件人", "新地址"));
        assertThat(saved().getSpec().email()).isEqualTo("original@example.test");
        assertThat(saved().lastCorrection().submission().explanation()).isEqualTo("已核对门牌");
        assertThat(saved().currentRequestKeys()).isEqualTo(original.currentRequestKeys());
    }

    @Test
    void approvedApplicationCanWaitForCorrectionAndReturnToPendingWithoutLosingItsDecision() {
        var approval = approve();
        var original = saved();

        var link = request(null);

        assertThat(saved().getState()).isEqualTo(State.WAITING_CORRECTION);
        assertThat(saved().currentDecision()).isNull();
        assertThat(saved().getDecisions()).containsExactly(approval);
        assertThat(saved().currentRequestKeys()).isEqualTo(original.currentRequestKeys());
        service.submit(new PublicSubmit(access(link), corrected(direct("核实收件人", "核实地址")))).block(TIMEOUT);
        assertThat(saved().getState()).isEqualTo(State.PENDING);
        assertThat(saved().currentDecision()).isNull();
        assertThat(saved().getDecisions()).containsExactly(approval);
        assertThat(saved().getSpec()).isEqualTo(original.getSpec());
        assertThat(saved().currentRequestKeys()).isEqualTo(original.currentRequestKeys());
    }

    @Test
    void approvedApplicationCanBeRejectedWithoutOverwritingItsEarlierApproval() {
        var approval = approve();
        var original = saved();

        var result = service.reject(operator, "a", ID, new Reject(version(), "申请人说明无法提供有效地址"))
            .block(TIMEOUT);

        var rejection = new CardApplication.Decision(State.REJECTED, "operator", START, "申请人说明无法提供有效地址");
        assertThat(result.state()).isEqualTo(State.REJECTED);
        assertThat(saved().currentDecision()).isEqualTo(rejection);
        assertThat(saved().getDecisions()).containsExactly(approval, rejection);
        assertThat(saved().getSpec()).isEqualTo(original.getSpec());
        assertThat(saved().currentRequestKeys()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"request", "reject", "public-submit", "staff-submit"})
    void aCreatedCardPreventsFurtherCorrectionOrRejectionEvenAfterReleaseDeletionAndVoiding(String action) {
        approve();
        var link = action.endsWith("submit") ? request(null) : null;
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata("created-card"));
        card.setApplicationSource(new Card.ApplicationSource(ID, "build-command", 1));
        var priorAction = new Card.Action("operator", START.minusSeconds(1));
        card.setSpec(new Card.Spec("a", "design-a", "原卡款", List.of(), Card.Stage.MADE,
            true, true, priorAction, priorAction, "operator", START.minusSeconds(30), "operator", START.minusSeconds(1)));
        card.setVoiding(new Card.Voiding(1L, "已作废", "operator", START.minusSeconds(1)));
        relatedCards = List.of(card);
        String before = JSON.writeValueAsString(saved());
        int savedWrites = writes;
        int attempts = auditAttempts;

        assertStatus(409, () -> correctionAction(action, link).block(TIMEOUT));

        assertThat(JSON.writeValueAsString(saved())).isEqualTo(before);
        assertThat(writes).isEqualTo(savedWrites);
        assertThat(auditAttempts).isEqualTo(attempts);
        assertThat(proposalAttempts).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"request", "reject", "public-submit", "staff-submit"})
    void failedCardSourceQueryCannotBeTreatedAsPermissionToCorrectOrReject(String action) {
        approve();
        var link = action.endsWith("submit") ? request(null) : null;
        cardQueryFailure = new IllegalStateException("card source index unavailable");
        String before = JSON.writeValueAsString(saved());
        int savedWrites = writes;
        int attempts = auditAttempts;

        assertThatThrownBy(() -> correctionAction(action, link).block(TIMEOUT)).isSameAs(cardQueryFailure);

        assertThat(JSON.writeValueAsString(saved())).isEqualTo(before);
        assertThat(writes).isEqualTo(savedWrites);
        assertThat(auditAttempts).isEqualTo(attempts);
        assertThat(proposalAttempts).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"operator", "manager"})
    void staffCanRecordCorrectionUnderTheirOwnIdentity(String username) {
        var actor = username.equals("operator") ? operator : manager;
        var link = request(null);

        var result = service.submit(actor, "a", ID,
            new StaffSubmit(link.correctionId(), version(), corrected(direct("代录收件人", "代录地址")))).block(TIMEOUT);

        assertThat(result.state()).isEqualTo(State.PENDING);
        assertThat(saved().lastCorrection().submission().actor()).isEqualTo(username);
        assertThat(events.values()).filteredOn(event -> event.action().equals("SUBMIT_CORRECTION"))
            .singleElement().satisfies(event -> assertThat(event.actor()).isEqualTo(username));
    }

    @Test
    void oldRoundCredentialsCannotWriteANewRoundAndTheNewFormKeepsPreviousCorrections() {
        var first = request(null);
        var content = corrected(direct("第一次更正", "第一次地址"));
        service.submit(new PublicSubmit(access(first), content)).block(TIMEOUT);
        var second = request(null);
        String before = JSON.writeValueAsString(saved());

        assertThat(second.correctionId()).isNotEqualTo(first.correctionId());
        assertThat(second.token()).isNotEqualTo(first.token());
        assertStatus(404, () -> service.view(access(first)).block(TIMEOUT));
        assertStatus(404, () -> service.submit(new PublicSubmit(access(first), content)).block(TIMEOUT));
        assertStatus(409, () -> service.submit(operator, "a", ID,
            new StaffSubmit(first.correctionId(), version(), content)).block(TIMEOUT));
        assertThat(JSON.writeValueAsString(saved())).isEqualTo(before);
        assertThat(service.view(access(second)).block(TIMEOUT).delivery()).isEqualTo(content.delivery());
        assertThat(service.view(access(second)).block(TIMEOUT).email()).isEqualTo("original@example.test");
    }

    @Test
    void correctionReceivedBeforeDeadlineStillWinsWhenTheQueueRunsAfterDeadline() throws Exception {
        var link = request(START.plusSeconds(10));
        var release = Sinks.<Void>one();
        var blocker = operations.run(release::asMono).toFuture();
        clock.set(link.deadline().minusNanos(1));
        var acceptedAt = clock.instant();
        var submitted = service.submit(new PublicSubmit(access(link), corrected(direct("新收件人", "新地址"))))
            .toFuture();
        assertThat(submitted.isDone()).isFalse();
        clock.set(link.deadline().plusSeconds(5));
        var expiry = service.expire(ID).toFuture();

        try {
            release.tryEmitEmpty();
            blocker.get(2, TimeUnit.SECONDS);
            assertThat(submitted.get(2, TimeUnit.SECONDS).state()).isEqualTo(State.PENDING);
            assertThat(expiry.get(2, TimeUnit.SECONDS)).isFalse();
            assertThat(saved().lastCorrection().submission().submittedAt()).isEqualTo(acceptedAt);
            assertThat(saved().currentDecision()).isNull();
        } finally {
            release.tryEmitEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void submissionAtTheExactDeadlineIsTooLateForBothPublicAndStaff(boolean staff) {
        var link = request(START.plusSeconds(10));
        var content = corrected(direct("新收件人", "新地址"));
        clock.set(link.deadline());

        assertStatus(409, () -> {
            if (staff) {
                service.submit(operator, "a", ID, new StaffSubmit(link.correctionId(), version(), content)).block(TIMEOUT);
            } else {
                service.submit(new PublicSubmit(access(link), content)).block(TIMEOUT);
            }
        });
        assertThat(saved().getState()).isEqualTo(State.WAITING_CORRECTION);
        assertThat(saved().lastCorrection().submission()).isNull();
        assertThat(service.expire(ID).block(TIMEOUT)).isTrue();
    }

    @Test
    void invalidCorrectionDoesNotStopTheDeadlineOrReplaceTheExistingContact() {
        var original = saved();
        var link = request(null);
        assertStatus(400, () -> service.submit(new PublicSubmit(access(link), corrected(direct("收件人", " "))))
            .block(TIMEOUT));
        assertStatus(409, () -> service.submit(new PublicSubmit(access(link),
            corrected(new Delivery(Route.BUREAU, null, "missing-bureau", null)))).block(TIMEOUT));

        assertThat(saved().getState()).isEqualTo(State.WAITING_CORRECTION);
        assertThat(saved().currentDelivery()).isEqualTo(original.currentDelivery());
        assertThat(saved().lastCorrection().submission()).isNull();
        clock.set(link.deadline());
        assertThat(service.expire(ID).block(TIMEOUT)).isTrue();
    }

    @Test
    void blockedInstancePreventsNewPublicCorrectionsButKeepsReadOnlyReplayAvailable() {
        var link = request(null);
        var content = corrected(direct("新收件人", "新地址"));
        blocked = true;
        assertStatus(409, () -> service.submit(new PublicSubmit(access(link), content)).block(TIMEOUT));
        assertThat(saved().getState()).isEqualTo(State.WAITING_CORRECTION);
        blocked = false;
        service.submit(new PublicSubmit(access(link), content)).block(TIMEOUT);
        blocked = true;
        int savedWrites = writes;

        assertThat(service.submit(new PublicSubmit(access(link), content)).block(TIMEOUT).state()).isEqualTo(State.PENDING);
        assertThat(writes).isEqualTo(savedWrites);
    }

    @Test
    void acceptedCorrectionStopsItsTimerBeforeAuditCompletionAndReplayDoesNotRetrySideEffects() {
        var link = request(null);
        var content = corrected(direct("新收件人", "新地址"));
        failAuditAction = "SUBMIT_CORRECTION";
        assertStatus(503, () -> service.submit(new PublicSubmit(access(link), content)).block(TIMEOUT));
        var stored = saved();
        int savedWrites = writes;
        int attempts = auditAttempts;
        clock.set(link.deadline().plusSeconds(1));

        assertThat(stored.getState()).isEqualTo(State.PENDING);
        assertThat(stored.getPendingAudit().action()).isEqualTo("SUBMIT_CORRECTION");
        assertThat(stored.currentDelivery()).isEqualTo(content.delivery());
        assertThat(service.expire(ID).block(TIMEOUT)).isFalse();
        var replay = service.submit(new PublicSubmit(access(link), content)).block(TIMEOUT);
        assertThat(replay.state()).isEqualTo(State.PENDING);
        assertThat(replay.processing()).isTrue();
        assertThat(writes).isEqualTo(savedWrites);
        assertThat(auditAttempts).isEqualTo(attempts);
        assertThat(proposalAttempts).isZero();
        failAuditAction = null;
        submissions.resume(operator, "a", ID).block(TIMEOUT);
        assertThat(saved().getPendingAudit()).isNull();
        assertThat(saved().getState()).isEqualTo(State.PENDING);
    }

    @Test
    void savedCandidateCorrectionReplayDoesNotPrepareAgainOrOverwriteItsContent() {
        var link = request(null);
        var content = corrected(proposed("新候选局"));
        failProposal = true;
        assertStatus(503, () -> service.submit(new PublicSubmit(access(link), content)).block(TIMEOUT));
        String before = JSON.writeValueAsString(saved());
        int savedWrites = writes;
        int attempts = auditAttempts;
        failProposal = false;

        assertThat(service.submit(new PublicSubmit(access(link), content)).block(TIMEOUT).processing()).isTrue();
        assertStatus(409, () -> service.submit(new PublicSubmit(access(link),
            new Content(content.requestId(), direct("改写人", "改写地址"), content.explanation())))
            .block(TIMEOUT));
        assertThat(JSON.writeValueAsString(saved())).isEqualTo(before);
        assertThat(writes).isEqualTo(savedWrites);
        assertThat(auditAttempts).isEqualTo(attempts);
        assertThat(proposalAttempts).isEqualTo(1);
        submissions.resume(operator, "a", ID).block(TIMEOUT);
        assertThat(saved().getPreparationPending()).isFalse();
        assertThat(proposalAttempts).isEqualTo(2);
        assertThat(preparedProposals).hasSize(1);
    }

    @Test
    void eachCorrectedBureauProposalHasItsOwnIdentityAndPreservesTheOriginalCandidate() {
        var initial = saved();
        var s = initial.getSpec();
        var originalDelivery = proposed("原始候选局");
        initial.setSpec(new CardApplication.Spec(s.callsignId(), s.kind(), s.stationCallsign(), s.call(), s.submittedAt(),
            s.selections(), originalDelivery, s.email(), s.message(), s.submissionDigest()));
        records.put(ID, copy(initial));
        String originalId = BureauProposal.idFor(ID);
        var originalProposal = new ProposalCall("a", ID, null, originalDelivery.proposedBureau(), s.submittedAt());
        preparedProposals.put(originalId, originalProposal);
        var first = request(null);
        service.submit(new PublicSubmit(access(first), corrected(proposed("第一更正局")))).block(TIMEOUT);
        String firstId = saved().currentBureauProposalId();
        var second = request(null);
        service.submit(new PublicSubmit(access(second), corrected(proposed("第二更正局")))).block(TIMEOUT);
        String secondId = saved().currentBureauProposalId();

        assertThat(firstId).isEqualTo(BureauProposal.idFor(ID, first.correctionId())).isNotEqualTo(originalId);
        assertThat(secondId).isEqualTo(BureauProposal.idFor(ID, second.correctionId())).isNotEqualTo(firstId);
        assertThat(preparedProposals).hasSize(3).containsEntry(originalId, originalProposal);
        assertThat(preparedProposals.get(firstId).details().name()).isEqualTo("第一更正局");
        assertThat(preparedProposals.get(secondId).details().name()).isEqualTo("第二更正局");
        assertThat(preparedProposals.values()).allSatisfy(call -> {
            assertThat(call.applicationId()).isEqualTo(ID);
            assertThat(call.scope()).isEqualTo("a");
        });
        assertThat(saved().getSpec()).isEqualTo(initial.getSpec());
    }

    @Test
    void proposedBureauContactEmailCanBeSavedWhileTheApplicationNotificationEmailStaysFixed() {
        var original = saved().getSpec();
        var link = request(null);
        var content = JSON.readValue("""
            {"requestId":"00000000-0000-4000-8000-000000000001",
              "delivery":{"route":"PROPOSED_BUREAU","proposedBureau":{
                "name":"更正卡片局","country":"中国","recipient":"收件组",
                "addressLine1":"北京市海淀区","addressLine2":"中转路3号",
                "email":"bureau-contact@example.test"}},"explanation":"已向卡片局核实资料"}
            """, Content.class);

        service.submit(new PublicSubmit(access(link), content)).block(TIMEOUT);

        assertThat(saved().currentDelivery().proposedBureau().addressLine1()).isEqualTo("北京市海淀区");
        assertThat(saved().currentDelivery().proposedBureau().addressLine2()).isEqualTo("中转路3号");
        assertThat(saved().currentDelivery().proposedBureau().email()).isEqualTo("bureau-contact@example.test");
        assertThat(preparedProposals.get(saved().currentBureauProposalId()).details().email())
            .isEqualTo("bureau-contact@example.test");
        assertThat(saved().getSpec()).isEqualTo(original);
        assertThat(saved().getSpec().email()).isEqualTo("original@example.test");
        assertThat(saved().getPreparationPending()).isFalse();
    }

    @Test
    void expiryRejectsTheWaitingRoundOnceAndReleasesItsReservationAfterAudit() {
        var original = saved();
        var link = request(null);
        assertThat(service.expire(ID).block(TIMEOUT)).isFalse();
        clock.set(link.deadline());

        assertThat(service.expire(ID).block(TIMEOUT)).isTrue();
        var rejected = saved();
        assertThat(rejected.getState()).isEqualTo(State.REJECTED);
        assertThat(rejected.currentDecision().actor()).isEqualTo("system:qsl-applications");
        assertThat(rejected.currentDecision().at()).isEqualTo(link.deadline());
        assertThat(rejected.currentRequestKeys()).isEmpty();
        assertThat(rejected.getSpec()).isEqualTo(original.getSpec());
        int savedWrites = writes;
        assertThat(service.expire(ID).block(TIMEOUT)).isFalse();
        assertThat(writes).isEqualTo(savedWrites);
        assertThat(events.values()).filteredOn(event -> event.action().equals("CORRECTION_EXPIRED")).hasSize(1);
    }

    @Test
    void expiryAuditFailureKeepsTheReservationUntilStaffCompletesTheSameSavedEvent() {
        var link = request(null);
        var reserved = saved().currentRequestKeys();
        clock.set(link.deadline());
        failAuditAction = "CORRECTION_EXPIRED";
        assertStatus(503, () -> service.expire(ID).block(TIMEOUT));
        var pending = saved().getPendingAudit();

        assertThat(saved().getState()).isEqualTo(State.REJECTED);
        assertThat(saved().currentRequestKeys()).isEqualTo(reserved);
        int attempts = auditAttempts;
        assertThat(service.expire(ID).block(TIMEOUT)).isFalse();
        assertThat(auditAttempts).isEqualTo(attempts);
        failAuditAction = null;
        submissions.resume(operator, "a", ID).block(TIMEOUT);
        assertThat(saved().getPendingAudit()).isNull();
        assertThat(saved().currentRequestKeys()).isEmpty();
        assertThat(events.get(pending.id())).isEqualTo(pending);
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"PENDING", "APPROVED", "REJECTED", "COMPLETED"})
    void expiryNeverChangesAStateOtherThanWaitingCorrection(State state) {
        var link = request(null);
        var value = saved();
        value.setState(state);
        records.put(ID, copy(value));
        clock.set(link.deadline().plusSeconds(1));
        String before = JSON.writeValueAsString(saved());
        int savedWrites = writes;

        assertThat(service.expire(ID).block(TIMEOUT)).isFalse();
        assertThat(JSON.writeValueAsString(saved())).isEqualTo(before);
        assertThat(writes).isEqualTo(savedWrites);
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"PENDING", "WAITING_CORRECTION"})
    void staffCanRejectPendingOrWaitingApplicationsWithAReason(State state) {
        if (state == State.WAITING_CORRECTION) { request(null); }
        var original = saved();

        var result = service.reject(operator, "a", ID, new Reject(version(), " 资料无法核实 ")).block(TIMEOUT);

        assertThat(result.state()).isEqualTo(State.REJECTED);
        assertThat(saved().currentDecision()).isEqualTo(new CardApplication.Decision(State.REJECTED,
            "operator", START, "资料无法核实"));
        assertThat(saved().getSpec()).isEqualTo(original.getSpec());
        assertThat(saved().currentRequestKeys()).isEmpty();
        int savedWrites = writes;
        assertStatus(409, () -> service.reject(operator, "a", ID, new Reject(version(), "再次拒绝")).block(TIMEOUT));
        assertThat(service.expire(ID).block(TIMEOUT)).isFalse();
        assertThat(writes).isEqualTo(savedWrites);
    }

    @Test
    void staffSubmissionRequiresAnExplicitRoundIdWithoutWriting() {
        request(null);
        String before = JSON.writeValueAsString(saved());
        int savedWrites = writes;
        int attempts = auditAttempts;

        assertStatus(400, () -> service.submit(operator, "a", ID,
            new StaffSubmit(null, version(), corrected(direct("新收件人", "新地址")))).block(TIMEOUT));

        assertThat(JSON.writeValueAsString(saved())).isEqualTo(before);
        assertThat(writes).isEqualTo(savedWrites);
        assertThat(auditAttempts).isEqualTo(attempts);
    }

    @Test
    void staleVersionsCannotStartSubmitOrRejectAStaffCorrection() {
        assertStatus(409, () -> service.request(operator, "a", ID,
            new Request(UUID.randomUUID().toString(), version() + 1, "核对地址", null)).block(TIMEOUT));
        var link = request(null);
        String before = JSON.writeValueAsString(saved());

        assertStatus(409, () -> service.submit(operator, "a", ID,
            new StaffSubmit(link.correctionId(), version() + 1, corrected(direct("新收件人", "新地址")))).block(TIMEOUT));
        assertStatus(409, () -> service.reject(operator, "a", ID, new Reject(version() + 1, "资料不符")).block(TIMEOUT));
        assertThat(JSON.writeValueAsString(saved())).isEqualTo(before);
    }

    @Test
    void maintenanceBlocksCorrectionReadsAndWritesWithoutChangingSavedState() {
        var link = request(null);
        String before = JSON.writeValueAsString(saved());
        maintenance.begin("backup").block(TIMEOUT);
        try {
            assertStatus(503, () -> service.view(access(link)).block(TIMEOUT));
            assertStatus(503, () -> service.submit(new PublicSubmit(access(link), corrected(direct("新收件人", "新地址"))))
                .block(TIMEOUT));
            assertStatus(503, () -> service.reject(operator, "a", ID, new Reject(version(), "资料不符")).block(TIMEOUT));
            assertThat(JSON.writeValueAsString(saved())).isEqualTo(before);
        } finally {
            maintenance.finish("backup");
        }
    }

    private Mono<?> staffAction(String action, Actor actor, String scope, Link link, Content content) {
        return switch (action) {
            case "request" -> service.request(actor, scope, ID,
                new Request(UUID.randomUUID().toString(), version(), "核对地址", null));
            case "link" -> service.link(actor, scope, ID);
            case "submit" -> service.submit(actor, scope, ID, new StaffSubmit(link.correctionId(), version(), content));
            case "reject" -> service.reject(actor, scope, ID, new Reject(version(), "资料不符"));
            default -> throw new IllegalArgumentException(action);
        };
    }

    private Mono<?> correctionAction(String action, Link link) {
        var content = corrected(direct("更正收件人", "更正地址"));
        return switch (action) {
            case "request" -> service.request(operator, "a", ID,
                new Request(UUID.randomUUID().toString(), version(), "核对地址", null));
            case "reject" -> service.reject(operator, "a", ID, new Reject(version(), "资料不符"));
            case "public-submit" -> service.submit(new PublicSubmit(access(link), content));
            case "staff-submit" -> service.submit(operator, "a", ID,
                new StaffSubmit(link.correctionId(), version(), content));
            default -> throw new IllegalArgumentException(action);
        };
    }

    private CardApplication.Decision approve() {
        var application = saved();
        var decision = new CardApplication.Decision(State.APPROVED, "original-reviewer", START.minusSeconds(1), "原资料已核对");
        application.decide(decision);
        records.put(ID, copy(application));
        return decision;
    }

    private Link request(Instant deadline) {
        return service.request(operator, "a", ID,
            new Request(UUID.randomUUID().toString(), version(), "请核对收件地址", deadline)).block(TIMEOUT);
    }

    private Mono<BureauProposalModels.Status> prepare(ProposalCall call) {
        return Mono.defer(() -> {
            proposalAttempts++;
            if (failProposal) { return Mono.error(new IllegalStateException("proposal unavailable")); }
            String id = call.correctionId() == null ? BureauProposal.idFor(call.applicationId())
                : BureauProposal.idFor(call.applicationId(), call.correctionId());
            preparedProposals.putIfAbsent(id, call);
            return Mono.just(new BureauProposalModels.Status(id, call.scope(), call.applicationId(),
                BureauProposal.State.PENDING, null, false));
        });
    }

    private CardApplication saved() { return copy(records.get(ID)); }
    private long version() { return records.get(ID).getMetadata().getVersion(); }

    private static Access access(Link link) {
        return new Access(link.applicationId(), link.correctionId(), link.token());
    }

    private static Content corrected(Delivery delivery) {
        return new Content(UUID.randomUUID().toString(), delivery, "已补充核对");
    }

    private static Delivery direct(String recipient, String addressLine2) {
        return new Delivery(Route.DIRECT, new Contact(recipient, "上海市浦东新区", addressLine2, null, null, null), null, null);
    }

    private static Delivery proposed(String name) {
        return new Delivery(Route.PROPOSED_BUREAU, null, null,
            new BureauProposalModels.Details(name, "中国", "收件组", null, "完整中转地址", null, null, null, null));
    }

    private static CardApplication initial() {
        var value = new CardApplication();
        value.setMetadata(RequestIdentity.metadata(ID));
        value.getMetadata().setVersion(1L);
        value.setSpec(new CardApplication.Spec("a", Kind.QSL, "BI1AAA/P", "BG1ABC/MM", START.minusSeconds(60),
            List.of(new CardApplication.Selection("qso-a", "revision-a", null, "design-a", "原卡款", "v1")),
            direct("原收件人", "原地址"), "original@example.test", "原始留言", "permanent-original-digest"));
        value.setProgressToken(PROGRESS_TOKEN);
        return value;
    }

    private static CardApplication copy(CardApplication value) {
        return value == null ? null : JSON.readValue(JSON.writeValueAsString(value), CardApplication.class);
    }

    private static CallsignInstance instance(String id, boolean blocked) {
        var value = new CallsignInstance();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new CallsignInstance.Spec("BI1AAA", "owner", "default-" + id, true, blocked,
            "owner", Instant.EPOCH, "owner", Instant.EPOCH, Instant.EPOCH, 0));
        return value;
    }

    private static void assertStatus(int expected, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }

    private record ProposalCall(String scope, String applicationId, String correctionId,
                                BureauProposalModels.Details details, Instant submittedAt) { }

    private static final class MutableClock extends Clock {
        private Instant now;
        private MutableClock(Instant now) { this.now = now; }
        void set(Instant value) { now = value; }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
