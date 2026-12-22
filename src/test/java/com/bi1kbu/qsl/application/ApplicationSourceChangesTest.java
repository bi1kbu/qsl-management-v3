package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.CardApplication.State;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ApplicationSourceChangesTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ID = "application-a";
    private static final Instant NOW = Instant.parse("2026-11-11T12:00:00Z");
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final BureauProposalService proposals = mock(BureauProposalService.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final CardOperations cards = ApplicationTestSupport.cards(maintenance);
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, cards);
    private final QsoOperations qsoOperations = new QsoOperations(maintenance);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final ApplicationSubmissionService submissions = new ApplicationSubmissionService(client, operations,
        mock(ApplicationSettingsService.class), mock(ApplicationSelectionReader.class), proposals, audit, callsigns,
        mock(ApplicationReservations.class), mock(StockService.class), ApplicationNotificationTestSupport.notifications(), mock(ApplicationEmailVerification.class));
    private final ApplicationSourceChanges service = new ApplicationSourceChanges(client, operations, submissions,
        qsoOperations, ApplicationNotificationTestSupport.notifications(), clock);
    private final Map<String, Qso> qsos = new LinkedHashMap<>();
    private final List<Card> storedCards = new ArrayList<>();
    private final List<AuditEvent> attempts = new ArrayList<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private CardApplication stored;
    private String failedAuditAction;
    private boolean failRejectionWriteAfterSave;
    private int writes;

    @BeforeEach
    void setup() {
        operations.indexesReady();
        qsoOperations.indexesReady();
        stored = application();
        qsos.put("qso-a", qso("qso-a", "a", "revision-a"));
        qsos.put("qso-b", qso("qso-b", "a", "revision-b"));
        when(client.fetch(CardApplication.class, ID)).thenAnswer(call -> Mono.fromSupplier(() -> copy(stored)));
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> qsos.get(call.getArgument(1))));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> Flux.defer(() -> {
            var actual = call.<ListOptions>getArgument(1).getFieldSelector().query();
            var related = options("applicationId", ID).getFieldSelector().query();
            if (actual.equals(related)) {
                return Flux.fromIterable(storedCards).filter(card -> "a".equals(card.getSpec().callsignId())
                    && card.getApplicationSource() != null && ID.equals(card.getApplicationSource().applicationId()));
            }
            for (String qsoId : List.of("qso-a", "qso-b")) {
                if (actual.equals(options("spec.currentQsoIds", qsoId).getFieldSelector().query())) {
                    return Flux.fromIterable(storedCards).filter(card -> "a".equals(card.getSpec().callsignId())
                        && card.currentQsoIds().contains(qsoId));
                }
            }
            throw new AssertionError("Unexpected card relation query: " + actual);
        }));
        when(client.update(any(CardApplication.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardApplication next = copy(call.getArgument(0));
            if (!stored.getMetadata().getVersion().equals(next.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale application");
            }
            next.getMetadata().setVersion(next.getMetadata().getVersion() + 1);
            stored = copy(next);
            writes++;
            if (failRejectionWriteAfterSave && next.getState() == State.REJECTED) {
                throw new IllegalStateException("PRIVATE_WRITE_OUTCOME");
            }
            return copy(next);
        }));
        when(audit.append(any())).thenAnswer(call -> Mono.defer(() -> {
            AuditEvent event = call.getArgument(0);
            attempts.add(event);
            if (event.action().equals(failedAuditAction)) { return Mono.error(new IllegalStateException("audit unavailable")); }
            events.putIfAbsent(event.id(), event);
            return Mono.empty();
        }));
        when(callsigns.requireOperation(any(Actor.class), eq("a"), eq(PermissionNode.P03)))
            .thenReturn(Mono.just(new CallsignInstance()));
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"PENDING", "WAITING_CORRECTION", "APPROVED"})
    void changedQsoRejectsEveryUnstartedStateAndRetainsReviewHistory(State state) {
        stored.setState(state);
        var prior = new CardApplication.Decision(State.APPROVED, "reviewer", NOW.minusSeconds(50), null);
        stored.setDecisions(List.of(prior));
        var original = copy(stored);
        qsos.get("qso-b").setBusinessRevision("changed");

        assertThat(reject()).isTrue();

        assertThat(stored.getState()).isEqualTo(State.REJECTED);
        assertThat(stored.getDecisions()).containsExactly(prior, new CardApplication.Decision(State.REJECTED,
            "system:qsl-applications", NOW, "数据发生变化系统自动拒绝，需重新发起申请"));
        assertThat(stored.getSpec()).isEqualTo(original.getSpec());
        assertThat(stored.getCorrections()).isEqualTo(original.getCorrections());
        assertThat(stored.getAllocations()).isEqualTo(original.getAllocations());
        assertThat(stored.currentRequestKeys()).isEmpty();
        assertThat(stored.reservedDesignIds()).isEmpty();
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.actor()).isEqualTo("system:qsl-applications");
            assertThat(event.action()).isEqualTo("SOURCE_CHANGED");
            assertThat(event.changes()).contains(new AuditEvent.Change("state", state.name(), "REJECTED"));
            assertThat(JSON.writeValueAsString(event)).doesNotContain("PRIVATE_", "token", "address", "email");
        });
        verify(client, never()).create(any());
        verify(client, never()).update(any(Card.class));
        verifyNoInteractions(proposals);
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"PENDING", "WAITING_CORRECTION", "APPROVED"})
    void suppressedQsoRejectsEveryUnstartedStateEvenWhenItsRevisionIsUnchanged(State state) {
        stored.setState(state);
        var original = copy(stored);
        qsos.get("qso-a").setCardSuppressed(true);

        assertThat(reject()).isTrue();

        assertThat(stored.getState()).isEqualTo(State.REJECTED);
        assertThat(stored.currentDecision()).isEqualTo(new CardApplication.Decision(State.REJECTED,
            "system:qsl-applications", NOW, ApplicationSourceChanges.REASON));
        assertThat(stored.getSpec()).isEqualTo(original.getSpec());
        assertThat(stored.getAllocations()).isEqualTo(original.getAllocations());
        assertThat(qsos.get("qso-a").getBusinessRevision()).isEqualTo("revision-a");
        assertThat(stored.currentRequestKeys()).isEmpty();
        assertThat(stored.reservedDesignIds()).isEmpty();
        assertThat(events.values()).singleElement().satisfies(event ->
            assertThat(event.action()).isEqualTo("SOURCE_CHANGED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"deleted", "missing", "wrong-scope", "occupied", "soft-deleted-card", "pending-void"})
    void unusableQsoOrCurrentCardRelationRejectsTheRequest(String change) {
        switch (change) {
            case "deleted" -> qsos.get("qso-a").setDeleted(true);
            case "missing" -> qsos.remove("qso-a");
            case "wrong-scope" -> qsos.put("qso-a", qso("qso-a", "b", "revision-a"));
            default -> storedCards.add(card(change, false));
        }

        assertThat(reject()).isTrue();
        assertThat(stored.currentDecision().reason()).isEqualTo(ApplicationSourceChanges.REASON);
    }

    @ParameterizedTest
    @ValueSource(strings = {"unchanged", "metadata-only", "released", "voided", "unrelated-scope", "design-change"})
    void changesOutsideTheSelectedBusinessFactsDoNotReject(String change) {
        if (change.equals("metadata-only")) { qsos.get("qso-a").getMetadata().setVersion(99L); }
        if (List.of("released", "voided", "unrelated-scope").contains(change)) { storedCards.add(card(change, false)); }
        if (change.equals("design-change")) {
            when(client.fetch(eq(CardDesign.class), anyString()))
                .thenReturn(Mono.error(new AssertionError("Source checks must not read card designs")));
        }

        assertThat(reject()).isFalse();

        assertThat(stored.getState()).isEqualTo(State.PENDING);
        assertThat(writes).isZero();
        assertThat(attempts).isEmpty();
        verify(client, never()).fetch(eq(CardDesign.class), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"run", "made-card", "released", "voided", "soft-deleted-card"})
    void confirmedRunOrAnyRealHistoricalApplicationCardPreventsWholeRequestRejection(String started) {
        qsos.get("qso-a").setDeleted(true);
        stored.setState(State.APPROVED);
        if (started.equals("run")) {
            stored.setFulfilment(new ApplicationFulfilment.Run("operator", NOW.minusSeconds(100), NOW.minusSeconds(1),
                List.of(), ApplicationFulfilment.State.PAUSED, "old-session", "paused"));
        } else { storedCards.add(card(started, true)); }

        assertThat(reject()).isFalse();

        assertThat(stored.getState()).isEqualTo(State.APPROVED);
        assertThat(writes).isZero();
        verify(client, never()).fetch(eq(Qso.class), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"run", "made-card", "released", "voided", "soft-deleted-card"})
    void suppressionAfterStartingOrCreatingAnyCardDoesNotRejectTheWholeRequest(String started) {
        qsos.get("qso-a").setCardSuppressed(true);
        stored.setState(State.APPROVED);
        if (started.equals("run")) {
            stored.setFulfilment(new ApplicationFulfilment.Run("operator", NOW.minusSeconds(100), NOW.minusSeconds(1),
                List.of(), ApplicationFulfilment.State.PAUSED, "old-session", "paused"));
        } else { storedCards.add(card(started, true)); }

        assertThat(reject()).isFalse();

        assertThat(stored.getState()).isEqualTo(State.APPROVED);
        assertThat(writes).isZero();
        assertThat(attempts).isEmpty();
        verify(client, never()).fetch(eq(Qso.class), anyString());
    }

    @Test
    void eyeballRequestsHaveNoQsoDependency() {
        var s = stored.getSpec();
        stored.setSpec(new CardApplication.Spec(s.callsignId(), CardApplication.Kind.EYEBALL, s.stationCallsign(), s.call(),
            s.submittedAt(), List.of(new CardApplication.Selection(null, null, null, "design", "旧名称", "旧版本")),
            s.delivery(), s.email(), s.message(), s.submissionDigest()));

        assertThat(reject()).isFalse();

        assertThat(writes).isZero();
        verify(client, never()).fetch(eq(Qso.class), anyString());
    }

    @Test
    void pendingSourceAuditRecoversWithItsOriginalIdentityAfterRestart() {
        qsos.get("qso-a").setDeleted(true);
        failedAuditAction = "SOURCE_CHANGED";
        assertStatus(503, this::reject);
        var pending = stored.getPendingAudit();
        var decisions = stored.getDecisions();
        assertThat(stored.currentRequestKeys()).isNotEmpty();
        assertThat(stored.reservedDesignIds()).containsExactly("design");
        failedAuditAction = null;
        var restarted = new ApplicationSourceChanges(client, operations, submissions, qsoOperations, ApplicationNotificationTestSupport.notifications(),
            Clock.fixed(NOW.plusSeconds(600), ZoneOffset.UTC));

        assertThat(restarted.rejectChanged(ID).block(TIMEOUT)).isTrue();

        assertThat(stored.getDecisions()).isEqualTo(decisions);
        assertThat(stored.getPendingAudit()).isNull();
        assertThat(attempts).containsExactly(pending, pending);
        assertThat(events).containsOnlyKeys(pending.id());
        assertThat(stored.reservedDesignIds()).isEmpty();
        assertThat(reject()).isFalse();
        assertThat(attempts).hasSize(2);
    }

    @Test
    void priorAuditIsRecoveredBeforeRejectionAndFailedBureauPreparationIsEndedWithoutResubmitting() {
        var originalAudit = new AuditEvent("original-event", NOW.minusSeconds(60), "original-operator", "a",
            "CardApplication", ID, "SUBMIT", List.of());
        stored.setPendingAudit(originalAudit);
        stored.setPreparationPending(true);
        qsos.get("qso-a").setDeleted(true);
        failedAuditAction = "SUBMIT";
        assertStatus(503, this::reject);
        assertThat(stored.getState()).isEqualTo(State.PENDING);
        assertThat(stored.getPendingAudit()).isEqualTo(originalAudit);
        failedAuditAction = null;

        assertThat(reject()).isTrue();

        assertThat(attempts.subList(0, 2)).containsExactly(originalAudit, originalAudit);
        assertThat(stored.getPreparationPending()).isFalse();
        assertThat(events.values()).last().satisfies(event -> assertThat(event.changes())
            .contains(new AuditEvent.Change("preparationPending", "true", "false")));
        verifyNoInteractions(proposals);
    }

    @Test
    void unknownRejectionWriteStopsBothGatesUntilRestartAndDoesNotInventAnotherDecision() {
        qsos.get("qso-a").setDeleted(true);
        failRejectionWriteAfterSave = true;
        assertStatus(503, this::reject);
        var pending = stored.getPendingAudit();
        failRejectionWriteAfterSave = false;
        assertStatus(503, this::reject);
        assertStatus(503, () -> cards.run(() -> Mono.just(true)).block(TIMEOUT));
        assertThat(writes).isEqualTo(1);
        assertThat(attempts).isEmpty();
        operations.indexesReady();
        cards.indexesReady();

        assertThat(reject()).isTrue();

        assertThat(stored.getDecisions()).hasSize(1);
        assertThat(attempts).containsExactly(pending);
    }

    @ParameterizedTest
    @ValueSource(strings = {"application", "qso", "cards"})
    void readFailuresRemainFailuresAndNeverBecomeRejection(String resource) {
        var failure = new IllegalStateException("PRIVATE_STORAGE_ERROR");
        switch (resource) {
            case "application" -> when(client.fetch(CardApplication.class, ID)).thenReturn(Mono.error(failure));
            case "qso" -> when(client.fetch(Qso.class, "qso-a")).thenReturn(Mono.error(failure));
            case "cards" -> when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
                .thenReturn(Flux.error(failure));
            default -> throw new AssertionError(resource);
        }

        assertThatThrownBy(this::reject).isSameAs(failure);
        assertThat(writes).isZero();
        assertThat(stored.getDecisions()).isEmpty();
    }

    @Test
    void sourceCheckWaitsForAnAdmittedQsoChangeAndReadsItsCommittedRevision() throws Exception {
        var release = Sinks.<Void>one();
        var preceding = qsoOperations.run(() -> release.asMono().doOnSuccess(ignored ->
            qsos.get("qso-a").setBusinessRevision("new-revision"))).toFuture();
        var checking = service.rejectChanged(ID).toFuture();
        assertThat(checking.isDone()).isFalse();

        release.tryEmitEmpty();
        preceding.get(2, TimeUnit.SECONDS);

        assertThat(checking.get(2, TimeUnit.SECONDS)).isTrue();
        assertThat(stored.getState()).isEqualTo(State.REJECTED);
    }

    @Test
    void unavailableQsoIndexesCannotBeUsedToRejectAnApplication() {
        qsoOperations.indexesStopped();
        assertStatus(503, this::reject);
        assertThat(writes).isZero();
        verify(client, never()).fetch(eq(Qso.class), anyString());
    }

    @Test
    void savedRejectionCannotBeRevivedByOldCorrectionReplayOrNewCorrectionRequest() {
        var content = new ApplicationCorrectionModels.Content(UUID.randomUUID().toString(), stored.currentDelivery(), "补充");
        var submission = new ApplicationCorrection.Submission(content.requestId(),
            RequestIdentity.digest("anonymous", JSON.writeValueAsString(content)), "anonymous", NOW.minusSeconds(10),
            content.delivery(), content.explanation());
        String token = "A".repeat(43);
        stored.setCorrections(List.of(new ApplicationCorrection("round", "digest", token, "reviewer",
            NOW.minusSeconds(60), NOW.plusSeconds(600), "补正要求", submission)));
        qsos.get("qso-a").setDeleted(true);
        assertThat(reject()).isTrue();
        int rejectedWrites = writes;
        var corrections = new ApplicationCorrectionService(client, operations, callsigns, submissions, audit, new ApplicationProgressService(client, operations), ApplicationNotificationTestSupport.notifications(), clock);
        var actor = new Actor("operator", false, false, true);

        var replay = corrections.submit(new ApplicationCorrectionModels.PublicSubmit(
            new ApplicationCorrectionModels.Access(ID, "round", token), content)).block(TIMEOUT);
        var resumed = submissions.resume(actor, "a", ID).block(TIMEOUT);
        assertStatus(409, () -> corrections.request(actor, "a", ID, new ApplicationCorrectionModels.Request(
            UUID.randomUUID().toString(), stored.getMetadata().getVersion(), "新要求", null)).block(TIMEOUT));

        assertThat(replay.state()).isEqualTo(State.REJECTED);
        assertThat(resumed.state()).isEqualTo(State.REJECTED);
        assertThat(stored.getState()).isEqualTo(State.REJECTED);
        assertThat(stored.getDecisions()).hasSize(1);
        assertThat(stored.lastCorrection().submission()).isEqualTo(submission);
        assertThat(writes).isEqualTo(rejectedWrites);
    }

    private Boolean reject() { return service.rejectChanged(ID).block(TIMEOUT); }

    private static ListOptions options(String index, String value) {
        return ListOptions.builder().andQuery(equal("spec.callsignId", "a")).andQuery(equal(index, value)).build();
    }

    private static Qso qso(String id, String scope, String revision) {
        var value = new Qso();
        value.setMetadata(RequestIdentity.metadata(id));
        value.getMetadata().setVersion(1L);
        value.setSpec(new Qso.Spec(scope, "activity", null, "operator", NOW, "operator", NOW));
        value.setBusinessRevision(revision);
        return value;
    }

    private static CardApplication application() {
        var value = new CardApplication();
        value.setMetadata(RequestIdentity.metadata(ID));
        value.getMetadata().setVersion(1L);
        value.setSpec(new CardApplication.Spec("a", CardApplication.Kind.QSL, "BI1AAA", "BG1ABC", NOW.minusSeconds(60),
            List.of(new CardApplication.Selection("qso-a", "revision-a", null, "design", "卡款", "初版"),
                new CardApplication.Selection("qso-b", "revision-b", null, "design", "卡款", "初版")),
            new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("PRIVATE_RECIPIENT", null, "PRIVATE_ADDRESS", null, null, null), null, null),
            "PRIVATE_EMAIL@example.test", "PRIVATE_MESSAGE", "PRIVATE_DIGEST"));
        value.setAllocations(List.of(new ApplicationAllocation(1, "design", List.of())));
        value.setProgressToken("PRIVATE_TOKEN");
        return value;
    }

    private static Card card(String state, boolean related) {
        var value = new Card();
        value.setMetadata(RequestIdentity.metadata("card-" + state));
        value.setSpec(new Card.Spec(state.equals("unrelated-scope") ? "b" : "a", "design", "卡款",
            List.of(new Card.QsoSnapshot("qso-a", "activity", null, null)), Card.Stage.MADE,
            state.equals("released"), state.equals("soft-deleted-card"), null, null, "operator", NOW, "operator", NOW));
        if (related) { value.setApplicationSource(new Card.ApplicationSource(ID, "command", 1)); }
        if (state.equals("voided") || state.equals("pending-void")) {
            value.setVoiding(new Card.Voiding(1L, "reason", "operator", NOW));
        }
        if (state.equals("pending-void")) {
            value.setPendingAudit(new AuditEvent("void", NOW, "operator", "a", "Card", "card", "VOID", List.of()));
        }
        return value;
    }

    private static CardApplication copy(CardApplication value) {
        return JSON.readValue(JSON.writeValueAsString(value), CardApplication.class);
    }

    private static void assertStatus(int expected, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
