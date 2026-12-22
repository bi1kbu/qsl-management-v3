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
import com.bi1kbu.qsl.application.ApplicationReviewService.Approve;
import com.bi1kbu.qsl.application.CardApplication.Delivery;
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
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.reference.Bureau;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ApplicationReviewServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ID = "application-a";
    private static final Instant NOW = Instant.parse("2026-11-11T03:04:05.123456Z");
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final BureauProposalService proposals = mock(BureauProposalService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, ApplicationTestSupport.cards(maintenance));
    private final ApplicationSubmissionService submissions = new ApplicationSubmissionService(client, operations,
        mock(ApplicationSettingsService.class), mock(ApplicationSelectionReader.class), proposals, audit, callsigns, mock(ApplicationReservations.class), mock(StockService.class), ApplicationNotificationTestSupport.notifications(), mock(ApplicationEmailVerification.class));
    private final QsoOperations qsoOperations = new QsoOperations(maintenance);
    private final ApplicationSourceChanges sources = new ApplicationSourceChanges(client, operations, submissions,
        qsoOperations, ApplicationNotificationTestSupport.notifications(), Clock.fixed(NOW, ZoneOffset.UTC));
    private final ApplicationSettingsService settings = mock(ApplicationSettingsService.class);
    private final ApplicationStationNotificationService stationNotifications = mock(ApplicationStationNotificationService.class);
    private final StockService stock = mock(StockService.class);
    private final ApplicationReviewService service = new ApplicationReviewService(client, operations, callsigns,
        submissions, proposals, sources, ApplicationNotificationTestSupport.notifications(), settings,
        stationNotifications, stock, Clock.fixed(NOW, ZoneOffset.UTC));
    private final Actor operator = actor("operator");
    private final Map<String, CardApplication> records = new LinkedHashMap<>();
    private final Map<String, BureauProposalModels.Status> statuses = new LinkedHashMap<>();
    private final Map<String, Bureau> bureaus = new LinkedHashMap<>();
    private final List<Card> existingCards = new ArrayList<>();
    private final List<Card> occupyingCards = new ArrayList<>();
    private final Map<String, Qso> qsos = new LinkedHashMap<>();
    private final List<AuditEvent> attempts = new ArrayList<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private boolean revoked;
    private boolean failAudit;
    private int fetched;
    private int writes;

    @BeforeEach
    void storage() {
        operations.indexesReady();
        qsoOperations.indexesReady();
        qsos.put("qso-a", qso());
        records.put(ID, application());
        bureaus.put("bureau-a", bureau("available"));
        when(callsigns.requireOperation(any(Actor.class), anyString(), eq(PermissionNode.P03)))
            .thenAnswer(call -> Mono.defer(() -> {
                Actor current = call.getArgument(0);
                if (revoked || !List.of("operator", "manager").contains(current.username())) {
                    return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "P03 operation required"));
                }
                var instance = new CallsignInstance();
                instance.setMetadata(RequestIdentity.metadata(call.getArgument(1)));
                return Mono.just(instance);
            }));
        when(client.fetch(eq(CardApplication.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> {
                fetched++;
                return copy(records.get(call.getArgument(1)));
            }));
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> qsos.get(call.getArgument(1))));
        when(client.fetch(eq(Bureau.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> bureaus.get(call.getArgument(1))));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> {
                var expected = ListOptions.builder().andQuery(equal("spec.callsignId", "a"))
                    .andQuery(equal("applicationId", ID)).build();
                var actual = call.<ListOptions>getArgument(1).getFieldSelector().query();
                if (actual.equals(expected.getFieldSelector().query())) { return Flux.fromIterable(existingCards); }
                var occupied = ListOptions.builder().andQuery(equal("spec.callsignId", "a"))
                    .andQuery(equal("spec.currentQsoIds", "qso-a")).build();
                assertThat(actual).isEqualTo(occupied.getFieldSelector().query());
                return Flux.fromIterable(occupyingCards);
            });
        when(client.update(any(CardApplication.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardApplication next = copy(call.getArgument(0));
            var previous = records.get(next.getMetadata().getName());
            if (previous == null || !previous.getMetadata().getVersion().equals(next.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale application");
            }
            next.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
            records.put(next.getMetadata().getName(), copy(next));
            writes++;
            return copy(next);
        }));
        when(proposals.readStatus(anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> statuses.get(call.getArgument(0))));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.defer(() -> {
            AuditEvent event = call.getArgument(0);
            attempts.add(event);
            if (failAudit) { return Mono.error(new IllegalStateException("audit unavailable")); }
            events.putIfAbsent(event.id(), event);
            return Mono.empty();
        }));
    }

    @ParameterizedTest
    @ValueSource(strings = {"operator", "manager"})
    void approvalRecordsTheReviewWithoutCreatingCardsOrChangingOriginalContentOrReservations(String username) {
        var original = saved();

        var result = service.approve(actor(username), "a", ID, new Approve(1L)).block(TIMEOUT);

        assertThat(result.state()).isEqualTo(State.APPROVED);
        assertThat(result.auditPending()).isFalse();
        assertThat(result.preparationPending()).isFalse();
        assertThat(saved().getSpec()).isEqualTo(original.getSpec());
        assertThat(saved().getProgressToken()).isEqualTo(original.getProgressToken());
        assertThat(saved().currentRequestKeys()).isEqualTo(original.currentRequestKeys());
        assertThat(saved().getDecisions()).containsExactly(new CardApplication.Decision(State.APPROVED,
            username, NOW, null));
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.id()).startsWith(ID + ":approve:");
            assertThat(event.action()).isEqualTo("APPROVE");
            assertThat(event.actor()).isEqualTo(username);
            assertThat(event.occurredAt()).isEqualTo(NOW);
            assertThat(event.callsignId()).isEqualTo("a");
            assertThat(event.objectId()).isEqualTo(ID);
            assertThat(event.changes()).containsExactly(new AuditEvent.Change("state", "PENDING", "APPROVED"));
        });
        assertThat(JSON.writeValueAsString(result)).doesNotContain("PRIVATE_", "decisions", "progressToken");
        assertThat(JSON.writeValueAsString(events.values())).doesNotContain("PRIVATE_");
        verifyNoInteractions(proposals);
        noPhysicalWrites();
    }

    @Test
    void correctedApplicationCanBeApprovedAgainWithoutReplacingItsEarlierReview() {
        var previous = new CardApplication.Decision(State.APPROVED, "previous-reviewer", NOW.minusSeconds(600), null);
        records.get(ID).setDecisions(List.of(previous));
        correct(new Delivery(Route.BUREAU, null, "bureau-a", null));
        var original = saved();

        var result = approve();

        assertThat(result.route()).isEqualTo(Route.BUREAU);
        assertThat(saved().getDecisions()).containsExactly(previous,
            new CardApplication.Decision(State.APPROVED, "operator", NOW, null));
        assertThat(saved().currentDecision()).isEqualTo(saved().getDecisions().getLast());
        assertThat(saved().getSpec()).isEqualTo(original.getSpec());
        assertThat(saved().getCorrections()).isEqualTo(original.getCorrections());
        noPhysicalWrites();
    }

    @Test
    void originalProposedBureauMustResolveToAnApprovedUsableOfficialBureau() {
        useDelivery(proposed());
        allowProposal(BureauProposal.idFor(ID));

        assertThat(approve().state()).isEqualTo(State.APPROVED);

        verify(proposals).readStatus(BureauProposal.idFor(ID));
        verify(client).fetch(Bureau.class, "bureau-a");
        noPhysicalWrites();
    }

    @Test
    void approvalUsesTheCurrentCorrectionProposalInsteadOfTheOriginalCandidate() {
        useDelivery(proposed());
        String originalId = BureauProposal.idFor(ID);
        statuses.put(originalId, status(originalId, "a", ID, BureauProposal.State.PENDING, false));
        correct(proposed());
        String correctedId = saved().currentBureauProposalId();
        allowProposal(correctedId);

        assertThat(approve().state()).isEqualTo(State.APPROVED);

        assertThat(correctedId).isNotEqualTo(originalId);
        verify(proposals).readStatus(correctedId);
        verify(proposals, never()).readStatus(originalId);
    }

    @Test
    void correctionToDirectDeliveryDoesNotRequireTheOldProposalToBeApproved() {
        useDelivery(proposed());
        correct(direct());

        assertThat(approve().route()).isEqualTo(Route.DIRECT);

        verifyNoInteractions(proposals);
        verify(client, never()).fetch(eq(Bureau.class), anyString());
    }

    @ParameterizedTest
    @EnumSource(value = BureauProposal.State.class, names = {"PENDING", "APPROVING_NEW", "REJECTED"})
    void proposalWithoutCompletedApprovalPreventsApplicationApproval(BureauProposal.State state) {
        useDelivery(proposed());
        String proposalId = saved().currentBureauProposalId();
        statuses.put(proposalId, status(proposalId, "a", ID, state, false));

        assertStatus(409, this::approve);

        unchangedPending();
        verify(client, never()).fetch(eq(Bureau.class), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"scope", "application", "audit"})
    void approvedCandidateMustBelongToThisApplicationAndHaveItsAuditCompleted(String problem) {
        useDelivery(proposed());
        String proposalId = saved().currentBureauProposalId();
        statuses.put(proposalId, status(proposalId, problem.equals("scope") ? "b" : "a",
            problem.equals("application") ? "other-application" : ID, BureauProposal.State.APPROVED,
            problem.equals("audit")));

        assertStatus(409, this::approve);

        unchangedPending();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingCandidateCannotBeTreatedAsApproved(boolean notFound) {
        useDelivery(proposed());
        if (notFound) {
            when(proposals.readStatus(anyString())).thenReturn(Mono.error(
                new ResponseStatusException(HttpStatus.NOT_FOUND, "missing candidate")));
        }

        assertStatus(409, this::approve);

        unchangedPending();
    }

    @ParameterizedTest
    @CsvSource({"BUREAU,missing", "BUREAU,disabled", "BUREAU,deleted", "BUREAU,audit",
        "PROPOSED_BUREAU,missing", "PROPOSED_BUREAU,disabled", "PROPOSED_BUREAU,deleted", "PROPOSED_BUREAU,audit"})
    void officialBureauMustRemainAvailableForBothBureauRoutes(Route route, String problem) {
        useDelivery(route == Route.BUREAU ? new Delivery(route, null, "bureau-a", null) : proposed());
        if (route == Route.PROPOSED_BUREAU) { allowProposal(saved().currentBureauProposalId()); }
        if (problem.equals("missing")) { bureaus.clear(); }
        else { bureaus.put("bureau-a", bureau(problem)); }

        assertStatus(409, this::approve);

        unchangedPending();
    }

    @Test
    void approvedCandidateWithoutAnOfficialBureauIsNotReady() {
        useDelivery(proposed());
        String proposalId = saved().currentBureauProposalId();
        statuses.put(proposalId, new BureauProposalModels.Status(proposalId, "a", ID,
            BureauProposal.State.APPROVED, null, false));

        assertStatus(409, this::approve);

        unchangedPending();
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = "PENDING", mode = EnumSource.Mode.EXCLUDE)
    void onlyPendingApplicationsCanReceiveANewApproval(State state) {
        records.get(ID).setState(state);
        String original = JSON.writeValueAsString(saved());

        assertStatus(409, this::approve);

        assertThat(JSON.writeValueAsString(saved())).isEqualTo(original);
        assertThat(writes).isZero();
        verifyNoInteractions(audit, proposals);
    }

    @ParameterizedTest
    @ValueSource(strings = {"preparation", "audit"})
    void unfinishedAcceptanceMustBeCompletedBeforeApproval(String problem) {
        if (problem.equals("preparation")) { records.get(ID).setPreparationPending(true); }
        else { records.get(ID).setPendingAudit(event("SUBMIT")); }

        assertStatus(409, this::approve);

        unchangedPending();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = -1)
    void missingOrNegativeVersionIsInvalid(Long version) {
        assertStatus(400, () -> service.approve(operator, "a", ID, new Approve(version)).block(TIMEOUT));
        unchangedPending();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 2})
    void staleVersionDoesNotChangeTheReview(long version) {
        assertStatus(409, () -> service.approve(operator, "a", ID, new Approve(version)).block(TIMEOUT));
        unchangedPending();
    }

    @Test
    void missingApprovalInputIsInvalid() {
        assertStatus(400, () -> service.approve(operator, "a", ID, null).block(TIMEOUT));
        unchangedPending();
    }

    @ParameterizedTest
    @ValueSource(strings = {"viewer", "audit-only", "revoked"})
    void currentP03PermissionIsRequiredBeforeReadingTheApplication(String username) {
        if (username.equals("revoked")) { revoked = true; }
        var current = username.equals("revoked") ? operator : actor(username);

        assertStatus(403, () -> service.approve(current, "a", ID, new Approve(1L)).block(TIMEOUT));

        assertThat(fetched).isZero();
        unchangedPending();
    }

    @Test
    void permissionsAreCheckedAgainWhenAnApprovalPublisherIsResubscribed() {
        var action = service.approve(operator, "a", ID, new Approve(1L));
        assertThat(action.block(TIMEOUT).state()).isEqualTo(State.APPROVED);
        revoked = true;

        assertStatus(403, () -> action.block(TIMEOUT));

        assertThat(saved().getDecisions()).hasSize(1);
        assertThat(fetched).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"b,application-a", "a,missing"})
    void missingAndCrossInstanceApplicationsReturnNotFound(String scope, String id) {
        assertStatus(404, () -> service.approve(operator, scope, id, new Approve(1L)).block(TIMEOUT));
        unchangedPending();
    }

    @ParameterizedTest
    @ValueSource(strings = {"deleted", "released", "voided"})
    void anyHistoricalCardPreventsApprovalEvenIfNoCurrentCardRemains(String status) {
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata("historical-card"));
        card.setApplicationSource(new Card.ApplicationSource(ID, "historical-command", 1));
        card.setSpec(new Card.Spec("a", "design-a", "原卡款", List.of(), Card.Stage.CREATION,
            status.equals("released"), status.equals("deleted"), null, null, "operator", NOW, "operator", NOW));
        if (status.equals("voided")) { card.setVoiding(new Card.Voiding(1L, "已作废", "operator", NOW)); }
        existingCards.add(card);

        assertStatus(409, this::approve);

        unchangedPending();
    }

    @Test
    void auditFailurePreservesTheDecisionAndRecoveryReusesItsOriginalEventAndTime() {
        failAudit = true;

        assertStatus(503, this::approve);

        var decision = saved().currentDecision();
        var pending = saved().getPendingAudit();
        assertThat(saved().getState()).isEqualTo(State.APPROVED);
        assertThat(decision).isEqualTo(new CardApplication.Decision(State.APPROVED, "operator", NOW, null));
        assertThat(pending.action()).isEqualTo("APPROVE");
        assertThat(events).isEmpty();
        assertStatus(409, this::approve);
        assertThat(attempts).containsExactly(pending);
        failAudit = false;

        var recovered = submissions.resume(actor("manager"), "a", ID).block(TIMEOUT);

        assertThat(recovered.state()).isEqualTo(State.APPROVED);
        assertThat(recovered.auditPending()).isFalse();
        assertThat(saved().getPendingAudit()).isNull();
        assertThat(saved().getDecisions()).containsExactly(decision);
        assertThat(attempts).containsExactly(pending, pending);
        assertThat(events).containsOnlyKeys(pending.id()).containsEntry(pending.id(), pending);
        noPhysicalWrites();
    }

    @ParameterizedTest
    @ValueSource(strings = {"application", "cards", "proposal", "bureau"})
    void failedReadsRemainErrorsAndCannotProduceAnApproval(String resource) {
        var failure = new IllegalStateException("storage unavailable");
        switch (resource) {
            case "application" -> when(client.fetch(CardApplication.class, ID)).thenReturn(Mono.error(failure));
            case "cards" -> when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
                .thenReturn(Flux.error(failure));
            case "proposal" -> {
                useDelivery(proposed());
                when(proposals.readStatus(anyString())).thenReturn(Mono.error(failure));
            }
            case "bureau" -> {
                useDelivery(new Delivery(Route.BUREAU, null, "bureau-a", null));
                when(client.fetch(Bureau.class, "bureau-a")).thenReturn(Mono.error(failure));
            }
            default -> throw new IllegalArgumentException(resource);
        }

        assertThatThrownBy(this::approve).isSameAs(failure);

        unchangedPending();
    }

    @ParameterizedTest
    @ValueSource(strings = {"maintenance", "indexes"})
    void maintenanceAndUnavailableIndexesPreventApproval(String hold) {
        if (hold.equals("maintenance")) { maintenance.begin("backup").block(TIMEOUT); }
        else { operations.indexesStopped(); }
        try {
            assertStatus(503, this::approve);
            assertThat(fetched).isZero();
            unchangedPending();
        } finally {
            if (hold.equals("maintenance")) { maintenance.finish("backup"); }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"revision", "deleted", "occupied"})
    void approvalDetectsSourceChangesImmediatelyAndPersistsSystemRejection(String change) {
        if (change.equals("revision")) { qsos.get("qso-a").setBusinessRevision("changed"); }
        else if (change.equals("deleted")) { qsos.get("qso-a").setDeleted(true); }
        else { occupyingCards.add(new Card()); }

        assertThatThrownBy(this::approve).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode().value()).isEqualTo(409);
            assertThat(error.getReason()).isEqualTo(ApplicationSourceChanges.REASON);
        });

        assertThat(saved().getState()).isEqualTo(State.REJECTED);
        assertThat(saved().currentDecision()).isEqualTo(new CardApplication.Decision(State.REJECTED,
            "system:qsl-applications", NOW, ApplicationSourceChanges.REASON));
        assertThat(saved().getPendingAudit()).isNull();
        assertThat(saved().currentRequestKeys()).isEmpty();
        assertThat(events.values()).singleElement().extracting(AuditEvent::action).isEqualTo("SOURCE_CHANGED");
        assertStatus(409, this::approve);
        assertThat(saved().getDecisions()).hasSize(1);
        noPhysicalWrites();
    }

    @ParameterizedTest
    @EnumSource(CardApplication.Kind.class)
    void automaticApprovalRecordsSystemDecisionWithoutCreatingCardsOrReallocatingStock(CardApplication.Kind kind) {
        allowAutomatic(kind);
        var before = saved();
        var result = service.autoApproveNew("a", ID).block(TIMEOUT);
        assertThat(result.getState()).isEqualTo(State.APPROVED);
        assertThat(saved().getSpec()).isEqualTo(before.getSpec());
        assertThat(saved().getAllocations()).isEqualTo(before.getAllocations());
        assertThat(saved().getDecisions()).containsExactly(new CardApplication.Decision(State.APPROVED,
            "system:qsl-applications", NOW, null));
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.id()).isEqualTo(ID + ":auto-approve");
            assertThat(event.action()).isEqualTo("AUTO_APPROVE");
            assertThat(event.actor()).isEqualTo("system:qsl-applications");
        });
        verifyNoInteractions(callsigns);
        noPhysicalWrites();
    }

    @Test
    void automaticReviewUsesTheCurrentPolicyInsteadOfThePolicyAtSubmission() {
        allowAutomatic(CardApplication.Kind.QSL);
        when(settings.automaticWithinOperation("a", CardApplication.Kind.QSL)).thenReturn(Mono.empty());
        assertThat(service.autoApproveNew("a", ID).block(TIMEOUT).getState()).isEqualTo(State.PENDING);
        unchangedPending();
        verifyNoInteractions(stock);
    }

    @ParameterizedTest
    @ValueSource(strings = {"correction", "decision", "preparation", "audit"})
    void existingReviewOrIncompleteAcceptanceNeverBecomesAnAutomaticApproval(String reason) {
        allowAutomatic(CardApplication.Kind.QSL);
        if (reason.equals("correction")) { correct(direct()); }
        else if (reason.equals("decision")) {
            records.get(ID).setDecisions(List.of(new CardApplication.Decision(State.APPROVED, "operator", NOW, null)));
        } else if (reason.equals("preparation")) { records.get(ID).setPreparationPending(true); }
        else { records.get(ID).setPendingAudit(event("SUBMIT")); }
        String before = JSON.writeValueAsString(saved());
        assertThat(service.autoApproveNew("a", ID).block(TIMEOUT).getState()).isEqualTo(State.PENDING);
        assertThat(JSON.writeValueAsString(saved())).isEqualTo(before);
        assertThat(writes).isZero();
        verify(settings, never()).automaticWithinOperation(anyString(), any());
    }

    @Test
    void pendingNewBureauStaysPendingForManualReview() {
        allowAutomatic(CardApplication.Kind.EYEBALL);
        useDelivery(proposed());
        String proposal = saved().currentBureauProposalId();
        statuses.put(proposal, status(proposal, "a", ID, BureauProposal.State.PENDING, false));
        assertThat(service.autoApproveNew("a", ID).block(TIMEOUT).getState()).isEqualTo(State.PENDING);
        unchangedPending();
        verifyNoInteractions(stock);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "disabled", "deleted", "audit"})
    void unavailableBureauDefersToManualReview(String reason) {
        allowAutomatic(CardApplication.Kind.EYEBALL);
        useDelivery(new Delivery(Route.BUREAU, null, "bureau-a", null));
        if (reason.equals("missing")) { bureaus.clear(); }
        else { bureaus.put("bureau-a", bureau(reason)); }
        assertThat(service.autoApproveNew("a", ID).block(TIMEOUT).getState()).isEqualTo(State.PENDING);
        unchangedPending();
    }

    @ParameterizedTest
    @ValueSource(strings = {"revision", "deleted", "occupied"})
    void sourceChangeDuringAcceptanceNoticeProducesTheExistingSystemRejection(String reason) {
        allowAutomatic(CardApplication.Kind.QSL);
        if (reason.equals("revision")) { qsos.get("qso-a").setBusinessRevision("new-revision"); }
        else if (reason.equals("deleted")) { qsos.get("qso-a").setDeleted(true); }
        else { occupyingCards.add(new Card()); }
        assertThat(service.autoApproveNew("a", ID).block(TIMEOUT).getState()).isEqualTo(State.REJECTED);
        assertThat(saved().currentDecision().reason()).isEqualTo(ApplicationSourceChanges.REASON);
        assertThat(events.values()).singleElement().extracting(AuditEvent::action).isEqualTo("SOURCE_CHANGED");
        verifyNoInteractions(stock);
        noPhysicalWrites();
    }

    @ParameterizedTest
    @ValueSource(strings = {"design", "inventory", "reservation"})
    void unavailableDesignOrStockLeavesTheSavedApplicationForManualReview(String reason) {
        allowAutomatic(CardApplication.Kind.EYEBALL);
        if (reason.equals("design")) { when(client.fetch(CardDesign.class, "design-a")).thenReturn(Mono.empty()); }
        else { when(stock.inventory(any(CardDesign.class))).thenReturn(Mono.just(
            new com.bi1kbu.qsl.card.StockModels.DesignInventory("design-a", 10, 0, 0, 0, 0,
                reason.equals("reservation") ? 0 : 2, 8, 10, reason.equals("inventory")))); }
        assertThat(service.autoApproveNew("a", ID).block(TIMEOUT).getState()).isEqualTo(State.PENDING);
        unchangedPending();
    }

    @Test
    void automaticApprovalStorageFailureIsNotReportedAsManualPolicy() {
        allowAutomatic(CardApplication.Kind.QSL);
        when(stock.inventory(any(CardDesign.class))).thenReturn(Mono.error(new IllegalStateException("stock read failed")));
        assertThatThrownBy(() -> service.autoApproveNew("a", ID).block(TIMEOUT)).hasMessage("stock read failed");
        unchangedPending();
    }

    @Test
    void automaticApprovalAuditFailureKeepsItsDecisionAndNeverApprovesItAgain() {
        allowAutomatic(CardApplication.Kind.QSL);
        failAudit = true;
        assertStatus(503, () -> service.autoApproveNew("a", ID).block(TIMEOUT));
        var original = saved().currentDecision();
        assertThat(saved().getState()).isEqualTo(State.APPROVED);
        assertThat(saved().getPendingAudit().action()).isEqualTo("AUTO_APPROVE");
        assertThat(service.autoApproveNew("a", ID).block(TIMEOUT).getState()).isEqualTo(State.APPROVED);
        assertThat(saved().getDecisions()).containsExactly(original);
        assertThat(attempts).hasSize(1);
        failAudit = false;
        assertThat(submissions.resume(actor("manager"), "a", ID).block(TIMEOUT).auditPending()).isFalse();
        assertThat(events.values()).singleElement().extracting(AuditEvent::action).isEqualTo("AUTO_APPROVE");
        noPhysicalWrites();
    }

    private void allowAutomatic(CardApplication.Kind kind) {
        when(stationNotifications.complete(any())).thenAnswer(call -> {
            java.util.function.Function<ApplicationStationNotificationService.Attempt, Mono<CardApplication>> action = call.getArgument(0);
            return Mono.defer(() -> action.apply(new ApplicationStationNotificationService.Attempt()));
        });
        var value = records.get(ID);
        var spec = value.getSpec();
        value.setSpec(new CardApplication.Spec(spec.callsignId(), kind, spec.stationCallsign(), spec.call(),
            spec.submittedAt(), kind == CardApplication.Kind.EYEBALL
                ? List.of(new CardApplication.Selection(null, null, null, "design-a", "眼球卡款", "初版")) : spec.selections(),
            spec.delivery(), spec.email(), spec.message(), spec.submissionDigest()));
        value.setAllocations(List.of(new ApplicationAllocation(1, "design-a", List.of())));
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata("a"));
        when(settings.automaticWithinOperation("a", kind)).thenReturn(Mono.just(new ApplicationSettingsService.OpenInstance(
            instance, 2, false, ApplicationSettings.ReviewMode.AUTO_APPROVE, ApplicationSettings.ReviewMode.AUTO_APPROVE, 5, false)));
        var design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata("design-a"));
        design.setSpec(new CardDesign.Spec("a", "卡款", new CardDesign.Usages(true, true, true), "初版",
            true, false, 1L, 10, "owner", NOW, "owner", NOW));
        when(client.fetch(CardDesign.class, "design-a")).thenReturn(Mono.just(design));
        when(stock.inventory(any(CardDesign.class))).thenReturn(Mono.just(
            new com.bi1kbu.qsl.card.StockModels.DesignInventory("design-a", 10, 0, 0, 0, 0, 1, 9, 10, false)));
    }

    private static Qso qso() {
        var value = new Qso();
        value.setMetadata(RequestIdentity.metadata("qso-a"));
        value.setSpec(new Qso.Spec("a", "activity", null, "operator", NOW, "operator", NOW));
        value.setBusinessRevision("revision-a");
        return value;
    }

    private ApplicationReadModels.Summary approve() {
        return service.approve(operator, "a", ID, new Approve(1L)).block(TIMEOUT);
    }

    private void unchangedPending() {
        assertThat(saved().getState()).isEqualTo(State.PENDING);
        assertThat(saved().getDecisions()).isEmpty();
        assertThat(writes).isZero();
        assertThat(attempts).isEmpty();
        noPhysicalWrites();
    }

    private void noPhysicalWrites() {
        verify(client, never()).create(any());
        verify(client, never()).update(any(Card.class));
        verify(client, never()).update(any(CardDesign.class));
    }

    private void useDelivery(Delivery delivery) {
        var value = records.get(ID);
        var s = value.getSpec();
        value.setSpec(new CardApplication.Spec(s.callsignId(), s.kind(), s.stationCallsign(), s.call(), s.submittedAt(),
            s.selections(), delivery, s.email(), s.message(), s.submissionDigest()));
    }

    private void correct(Delivery delivery) {
        records.get(ID).setCorrections(List.of(new ApplicationCorrection("correction-a", "PRIVATE_COMMAND_DIGEST",
            "PRIVATE_CORRECTION_TOKEN", "reviewer", NOW.minusSeconds(300), NOW.plusSeconds(300), "PRIVATE_INSTRUCTIONS",
            new ApplicationCorrection.Submission("request-a", "PRIVATE_DIGEST", "anonymous", NOW.minusSeconds(60),
                delivery, "PRIVATE_EXPLANATION"))));
    }

    private void allowProposal(String id) {
        statuses.put(id, status(id, "a", ID, BureauProposal.State.APPROVED, false));
    }

    private static BureauProposalModels.Status status(String id, String scope, String application,
                                                       BureauProposal.State state, boolean auditPending) {
        return new BureauProposalModels.Status(id, scope, application, state, "bureau-a", auditPending);
    }

    private CardApplication saved() { return copy(records.get(ID)); }

    private static CardApplication application() {
        var value = new CardApplication();
        value.setMetadata(RequestIdentity.metadata(ID));
        value.getMetadata().setVersion(1L);
        value.setSpec(new CardApplication.Spec("a", CardApplication.Kind.QSL, "BI1AAA", "BG1ABC/P", NOW.minusSeconds(3600),
            List.of(new CardApplication.Selection("qso-a", "revision-a", null, "design-a", "卡款", "初版")),
            direct(), "PRIVATE_EMAIL@example.test", "PRIVATE_MESSAGE", "PRIVATE_SUBMISSION_DIGEST"));
        value.setProgressToken("PRIVATE_PROGRESS_TOKEN");
        return value;
    }

    private static Delivery direct() {
        return new Delivery(Route.DIRECT, new CardApplication.Contact("PRIVATE_RECIPIENT", null, "PRIVATE_ADDRESS",
            null, null, null), null, null);
    }

    private static Delivery proposed() {
        return new Delivery(Route.PROPOSED_BUREAU, null, null, new BureauProposalModels.Details("候选局", "中国",
            "收件组", null, "完整中转地址", null, null, null, null));
    }

    private static Bureau bureau(String status) {
        var value = new Bureau();
        value.setMetadata(RequestIdentity.metadata("bureau-a"));
        value.setSpec(new Bureau.Spec("正式局", "中国", "收件组", null, "完整地址", null, null, null, null,
            null, null, !status.equals("disabled"), status.equals("deleted"), "manager", NOW, "manager", NOW));
        if (status.equals("audit")) { value.setPendingAudit(event("UPDATE")); }
        return value;
    }

    private static AuditEvent event(String action) {
        return new AuditEvent("pending-event", NOW, "operator", "a", "CardApplication", ID, action, List.of());
    }

    private static CardApplication copy(CardApplication value) {
        return value == null ? null : JSON.readValue(JSON.writeValueAsString(value), CardApplication.class);
    }

    private static Actor actor(String username) { return new Actor(username, false, false, true); }

    private static void assertStatus(int expected, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
