package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationSubmission.Selection;
import com.bi1kbu.qsl.application.CardApplication.Contact;
import com.bi1kbu.qsl.application.CardApplication.Delivery;
import com.bi1kbu.qsl.application.CardApplication.Kind;
import com.bi1kbu.qsl.application.CardApplication.Route;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Queries;
import run.halo.app.extension.index.query.Query;
import tools.jackson.databind.json.JsonMapper;

class ApplicationSubmissionServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TOKEN = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private static final String OTHER_TOKEN = Base64.getUrlEncoder().withoutPadding()
        .encodeToString("01234567890123456789012345678901".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ApplicationSettingsService settings = mock(ApplicationSettingsService.class);
    private final ApplicationSelectionReader selections = mock(ApplicationSelectionReader.class);
    private final BureauProposalService proposals = mock(BureauProposalService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final ApplicationReservations reservations = new ApplicationReservations(client);
    private final StockService stock = mock(StockService.class);
    private final ApplicationEmailVerification verification = mock(ApplicationEmailVerification.class);
    private boolean verifyEmail;
    private int cooldownMinutes;
    private ApplicationSettings.ReviewMode reviewMode = ApplicationSettings.ReviewMode.MANUAL;
    private final Actor operator = new Actor("operator", false, false, true);
    private final Actor viewer = new Actor("viewer", false, false, true);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final com.bi1kbu.qsl.card.CardOperations cardOperations = ApplicationTestSupport.cards(maintenance);
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, cardOperations);
    private final ApplicationSubmissionService service = service();
    private final Map<String, CardApplication> records = new LinkedHashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private final List<String> execution = new ArrayList<>();
    private final Map<Query, Predicate<CardApplication>> expectedLookups = new LinkedHashMap<>();
    private RuntimeException duplicateFailure;
    private RuntimeException selectionFailure;
    private boolean closed;
    private int maximum = 2;
    private boolean failAudit;
    private boolean failProposal;
    private boolean loseCreateResponse;
    private boolean losePreparationResponse;
    private Sinks.One<Void> auditCompletion;
    private int settingsReads;
    private int duplicateReads;
    private int selectionReads;
    private int auditAttempts;
    private int proposalAttempts;
    private int creates;
    private int updates;
    private Instant proposalSubmittedAt;
    private String proposalApplicationId;
    private boolean revoked;

    @BeforeEach
    void storage() {
        cardOperations.indexesReady();
        operations.indexesReady();
        when(stock.requireReservationCapacityWithinOperation(anyString(), any())).thenReturn(Mono.empty());
        when(client.fetch(eq(CardDesign.class), anyString())).thenAnswer(call -> {
            var design = new CardDesign();
            design.setMetadata(RequestIdentity.metadata(call.getArgument(1)));
            design.setSpec(new CardDesign.Spec("a", "QSL", new CardDesign.Usages(true, false, false), null,
                true, false, 2L, 100, "owner", Instant.EPOCH, "owner", Instant.EPOCH));
            return Mono.just(design);
        });
        when(callsigns.requireOperation(any(Actor.class), anyString(), eq(PermissionNode.P03)))
            .thenAnswer(call -> Mono.defer(() -> {
                Actor actor = call.getArgument(0);
                return operator.equals(actor) && !revoked
                    ? Mono.just(instance(call.getArgument(1)))
                    : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "P03 operation required"));
            }));
        when(client.fetch(eq(CardApplication.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(records.get(call.getArgument(1)))));
        when(client.create(any(CardApplication.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            var result = persist(call.getArgument(0), true);
            if (loseCreateResponse) {
                loseCreateResponse = false;
                throw new IllegalStateException("create response lost after save");
            }
            return result;
        }));
        when(client.update(any(CardApplication.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardApplication value = call.getArgument(0);
            var result = persist(value, false);
            if (losePreparationResponse && !value.getPreparationPending()) {
                losePreparationResponse = false;
                throw new IllegalStateException("preparation response lost after save");
            }
            return result;
        }));
        when(client.listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> {
                duplicateReads++;
                execution.add("duplicates");
                if (duplicateFailure != null) { return Flux.error(duplicateFailure); }
                var query = ((ListOptions) call.getArgument(1)).getFieldSelector().query();
                var expected = expectedLookups.get(query);
                assertThat(expected).as("lookup must use this request's scoped keys through the public query API").isNotNull();
                return Flux.fromIterable(records.values())
                    .filter(expected)
                    .map(ApplicationSubmissionServiceTest::copy);
            }));
        when(settings.openWithinOperation(anyString(), any(ApplicationSettingsService.Kind.class)))
            .thenAnswer(call -> Mono.defer(() -> {
                String instanceId = call.getArgument(0);
                settingsReads++;
                execution.add("settings:" + instanceId + ":" + call.getArgument(1));
                if (closed || !List.of("a", "b").contains(instanceId)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "not open"));
                }
                return Mono.just(new ApplicationSettingsService.OpenInstance(instance(instanceId), maximum, verifyEmail,
                    reviewMode, reviewMode, cooldownMinutes, false));
            }));
        when(selections.read(anyString(), any(ApplicationSubmission.class))).thenAnswer(call -> Mono.defer(() -> {
            String instanceId = call.getArgument(0);
            ApplicationSubmission input = call.getArgument(1);
            selectionReads++;
            execution.add("selections:" + instanceId);
            if (selectionFailure != null) { return Mono.error(selectionFailure); }
            return Mono.just(input.selections().stream().map(choice -> new CardApplication.Selection(
                choice.qsoId(), choice.qsoId() == null ? null : "revision-" + choice.qsoId(),
                choice.qsoId() == null ? null : new PublicQsoFields(instance(instanceId).getSpec().callsign(),
                    input.call(), "2026-11-11", "12:34", "SSB", "20m", "14.25", "上海"),
                choice.designId(), "选入时卡款名称", "选入时版本")).toList());
        }));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.defer(() -> {
            AuditEvent event = call.getArgument(0);
            auditAttempts++;
            execution.add("audit");
            if (failAudit) { return Mono.error(new IllegalStateException("audit unavailable")); }
            var completion = auditCompletion == null ? Mono.<Void>empty() : auditCompletion.asMono();
            return completion.doOnSuccess(ignored -> events.putIfAbsent(event.id(), event));
        }));
        when(proposals.submit(anyString(), anyString(), any(BureauProposalModels.Details.class), any(Instant.class)))
            .thenAnswer(call -> Mono.defer(() -> {
                proposalAttempts++;
                execution.add("proposal");
                String instanceId = call.getArgument(0);
                proposalApplicationId = call.getArgument(1);
                proposalSubmittedAt = call.getArgument(3);
                if (failProposal) { return Mono.error(new IllegalStateException("proposal unavailable")); }
                return Mono.just(new BureauProposalModels.Status(BureauProposal.idFor(proposalApplicationId),
                    instanceId, proposalApplicationId, BureauProposal.State.PENDING, null, false));
            }));
    }

    @Test
    void freezesCapacityGroupsAndReservesPhysicalCardsRatherThanQsoCount() {
        var input = qsl("BG1ABC", "qso-1", "qso-2", "qso-3", "qso-4", "qso-5");
        var receipt = submit("a", input).block();
        var saved = onlyRecord();
        assertThat(saved.getAllocations()).hasSize(3);
        assertThat(saved.getAllocations().stream().map(item -> item.qsos().size()).toList())
            .containsExactly(2, 2, 1);
        assertThat(saved.reservedDesignIds()).containsExactly("qsl-design");
        org.mockito.Mockito.verify(stock).requireReservationCapacityWithinOperation("a", Map.of("qsl-design", 3L));
        // A retry only returns its saved receipt, even when today's remaining stock changed.
        when(stock.requireReservationCapacityWithinOperation(anyString(), any()))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "no remaining stock")));
        assertThat(submit("a", input).block()).isEqualTo(receipt);
        org.mockito.Mockito.verify(stock, org.mockito.Mockito.times(1))
            .requireReservationCapacityWithinOperation(anyString(), any());
        assertThat(onlyRecord().getAllocations()).isEqualTo(saved.getAllocations());
        assertThat(creates).isEqualTo(1);
    }

    @Test
    void insufficientQuotaRejectsTheWholeRequestBeforeAnyApplicationProposalOrAuditWrite() {
        when(stock.requireReservationCapacityWithinOperation("a", Map.of("design-1", 1L, "design-2", 1L)))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "design-2 exhausted")));
        assertStatus(409, () -> submit("a", proposedBureau(eyeball("BG1ABC", "design-1", "design-2"))).block());
        assertThat(records).isEmpty();
        assertThat(creates).isZero();
        assertThat(proposalAttempts).isZero();
        assertThat(auditAttempts).isZero();
    }

    @Test
    void persistsOneOriginalSubmissionAndNewServiceInstanceReplaysOnlyItsSavedReceipt() {
        var input = eyeball(" bg1abc/p ", "design-1", "design-2");
        Instant before = Instant.now();
        var receipt = submit("a", input).block();
        var stored = copy(records.get(receipt.applicationId()));
        var encoded = JSON.writeValueAsString(stored);

        assertThat(receipt.applicationId()).isEqualTo(RequestIdentity.name("application", "a", input.requestId()));
        assertThat(receipt.submittedAt()).isBetween(before, Instant.now());
        assertThat(receipt.state()).isEqualTo(CardApplication.State.PENDING);
        assertThat(receipt.auditPending()).isFalse();
        assertThat(receipt.preparationPending()).isFalse();
        assertThat(stored.getSpec().call()).isEqualTo("BG1ABC/P");
        assertThat(stored.getSpec().stationCallsign()).isEqualTo("BI1AAA");
        assertThat(stored.getSpec().selections()).hasSize(2);
        assertThat(stored.getSpec().selections()).allSatisfy(choice ->
            assertThat(choice.designName()).isEqualTo("选入时卡款名称"));
        assertThat(submit(service(), "a", input).block()).isEqualTo(receipt);
        assertThat(JSON.writeValueAsString(records.get(receipt.applicationId()))).isEqualTo(encoded);
        assertThat(creates).isEqualTo(1);
        assertThat(updates).isEqualTo(1);
        assertThat(settingsReads).isEqualTo(1);
        assertThat(duplicateReads).isEqualTo(1);
        assertThat(selectionReads).isEqualTo(1);
        assertThat(auditAttempts).isEqualTo(1);
        assertThat(proposalAttempts).isZero();
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.actor()).isEqualTo("anonymous");
            assertThat(event.occurredAt()).isEqualTo(receipt.submittedAt());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"closed", "quantity"})
    void originalRequestStillReplaysAfterOpeningOrQuantityPolicyChanges(String change) {
        var input = eyeball("BG1ABC", "design-1", "design-2");
        var receipt = submit("a", input).block();
        if (change.equals("closed")) { closed = true; } else { maximum = 1; }

        assertThat(submit("a", input).block()).isEqualTo(receipt);
        assertThat(settingsReads).isEqualTo(1);
        assertThat(selectionReads).isEqualTo(1);
        assertStatus(change.equals("closed") ? 404 : 400,
            () -> submit("a", newRequest(input)).block());
        assertThat(creates).isEqualTo(1);
        assertThat(records.get(receipt.applicationId()).getSpec().selections()).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"token", "message", "selections"})
    void requestIdCannotBeReusedWithDifferentCredentialsOrApplicationData(String field) {
        var input = eyeball("BG1ABC", "design-1");
        var receipt = submit("a", input).block();
        var original = JSON.writeValueAsString(records.get(receipt.applicationId()));
        var changed = new ApplicationSubmission(input.requestId(), field.equals("token") ? OTHER_TOKEN : TOKEN,
            input.kind(), input.call(), field.equals("selections") ? List.of(new Selection(null, "other-design"))
                : input.selections(), input.delivery(), input.email(), field.equals("message") ? "另一留言" : input.message());

        assertStatus(409, () -> submit("a", changed).block());
        assertThat(JSON.writeValueAsString(records.get(receipt.applicationId()))).isEqualTo(original);
        assertThat(creates).isEqualTo(1);
        assertThat(auditAttempts).isEqualTo(1);
        assertThat(settingsReads).isEqualTo(1);
    }

    @Test
    void duplicateLookupFailureIsPropagatedAndCannotBecomeAnEmptyResult() {
        duplicateFailure = new IllegalStateException("duplicate index unavailable");

        assertThatThrownBy(() -> submit("a", eyeball("BG1ABC", "design-1")).block())
            .isSameAs(duplicateFailure);
        assertThat(execution).containsExactly("settings:a:EYEBALL", "duplicates");
        assertThat(selectionReads).isZero();
        assertThat(creates).isZero();
        assertThat(records).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"closed", "missing"})
    void newRequestsCheckTheExplicitPublicScopeBeforeAnyBusinessLookup(String unavailable) {
        closed = unavailable.equals("closed");
        String instanceId = unavailable.equals("missing") ? "missing" : "a";

        assertStatus(404, () -> submit(instanceId, eyeball("BG1ABC", "design-1")).block());
        assertThat(execution).containsExactly("settings:" + instanceId + ":EYEBALL");
        assertThat(duplicateReads).isZero();
        assertThat(selectionReads).isZero();
        assertThat(creates).isZero();
        assertThat(proposalAttempts).isZero();
    }

    @Test
    void selectionScopeFailurePreventsPersistenceAndIsNotReplacedWithEmptyChoices() {
        selectionFailure = new ResponseStatusException(HttpStatus.CONFLICT, "selection belongs to another instance");
        var input = qsl("BG1ABC", "qso-from-b");

        assertStatus(409, () -> submit("a", input).block());
        assertThat(execution).containsExactly("settings:a:QSL", "duplicates", "selections:a");
        assertThat(records).isEmpty();
        assertThat(auditAttempts).isZero();
    }

    @Test
    void sameEyeSubjectCannotReserveAgainAcrossSuffixesOrDesignsButScopesStaySeparate() {
        var first = submit("a", eyeball(" bg1abc/p ", "design-1")).block();
        assertStatus(409, () -> submit("a", eyeball("BG1ABC/P", "design-2")).block());
        assertStatus(409, () -> submit("a", eyeball("BG1ABC/MM", "design-2")).block());
        assertThat(creates).isEqualTo(1);
        assertThat(selectionReads).isEqualTo(1);
        var anotherInstance = submit("b", eyeball("BG1ABC/P", "design-2")).block();
        var anotherSubject = submit("a", eyeball("BG1ABCD/MM", "design-2")).block();

        assertThat(records).hasSize(3);
        assertThat(records.get(first.applicationId()).getSpec().callsignId()).isEqualTo("a");
        assertThat(records.get(first.applicationId()).getSpec().call()).isEqualTo("BG1ABC/P");
        assertThat(records.get(anotherInstance.applicationId()).getSpec().callsignId()).isEqualTo("b");
        assertThat(records.get(anotherInstance.applicationId()).getSpec().stationCallsign()).isEqualTo("BI1BBB");
        assertThat(records.get(anotherSubject.applicationId()).getSpec().call()).isEqualTo("BG1ABCD/MM");
    }

    @Test
    void simultaneousEyeRequestsCannotReserveTwiceForOneSubject() throws Exception {
        auditCompletion = Sinks.one();
        var first = submit("a", eyeball("BG1ABC/P", "design-1")).toFuture();
        var competing = submit("a", eyeball("BG1ABC/MM", "design-2")).toFuture();
        try {
            assertThat(first.isDone()).isFalse();
            assertThat(competing.isDone()).isFalse();
            assertThat(records).hasSize(1);
        } finally {
            auditCompletion.tryEmitEmpty();
        }
        assertThat(first.get(2, TimeUnit.SECONDS)).isNotNull();
        assertStatus(409, () -> Mono.fromFuture(competing).block());
        assertThat(creates).isEqualTo(1);
    }

    @Test
    void oldLiveSuffixApplicationsKeepReservationsAndExactReplay() {
        var portable = eyeball("BG1ABC/P", "design-1");
        var maritime = eyeball("BG1ABC/MM", "design-2");
        var unknown = eyeball("EA8/BI1KBU/P", "design-1");
        var oldPortable = legacyEye(portable);
        var oldMaritime = legacyEye(maritime);
        var oldUnknown = legacyEye(unknown);
        var snapshot = JSON.writeValueAsString(records);

        assertStatus(409, () -> submit("a", eyeball("BG1ABC", "design-1")).block());
        assertThat(submit("a", portable).block().applicationId()).isEqualTo(oldPortable);
        assertThat(submit("a", maritime).block().applicationId()).isEqualTo(oldMaritime);
        assertThat(submit("a", unknown).block().applicationId()).isEqualTo(oldUnknown);
        assertThat(publicSubmit(service, "a", publicInput(unknown), null).block().applicationId()).isEqualTo(oldUnknown);
        assertThat(JSON.writeValueAsString(records)).isEqualTo(snapshot);
        assertThat(creates).isZero();
        assertThat(auditAttempts).isZero();
    }

    @Test
    void aNewComplexEyeCallRequiresAnExplicitSegmentAndPersistsItForDuplicatesAndReplay() {
        var input = eyeball("EA8/BI1KBU/P", "design-1");
        assertStatus(400, () -> submit("a", input).block());
        assertStatus(400, () -> submit("a", withSubject(input, "BI1KB")).block());

        var explicit = withSubject(input, " bi1kbu ");
        var result = submit("a", explicit).block();

        assertThat(onlyRecord().getSpec().call()).isEqualTo("EA8/BI1KBU/P");
        assertThat(onlyRecord().getConfirmedCallSubject()).isEqualTo("BI1KBU");
        assertThat(ApplicationReadModels.Detail.from(onlyRecord()).callSubject()).isEqualTo("BI1KBU");
        assertThat(events.values()).singleElement().satisfies(event ->
            assertThat(event.changes()).contains(new AuditEvent.Change("callSubject", null, "BI1KBU")));
        assertThat(submit("a", explicit).block()).isEqualTo(result);
        assertStatus(409, () -> submit("a", withSubject(input, "EA8")).block());
        assertStatus(409, () -> submit("a", eyeball("BI1KBU/MM", "design-2")).block());
        assertThat(creates).isEqualTo(1);
    }

    @Test
    void anyOverlappingQsoRejectsTheWholeNewApplicationWithoutCreatingItsOtherSelections() {
        submit("a", qsl("BG1ABC", "qso-1", "qso-2")).block();
        assertStatus(409, () -> submit("a", qsl("BG1ABC", "qso-2", "qso-3")).block());
        assertThat(records).hasSize(1);
        assertThat(selectionReads).isEqualTo(1);
        submit("a", qsl("BG1ABC", "qso-3")).block();
        assertThat(records).hasSize(2);
        assertThat(creates).isEqualTo(2);
    }

    @Test
    void auditFailureKeepsTheOriginalSubmissionAndReservationAndReplayDoesNotRepeatSideEffects() {
        failAudit = true;
        var input = proposedBureau(eyeball("BG1ABC", "design-1"));
        assertStatus(503, () -> submit("a", input).block());
        var stored = onlyRecord();
        var originalAudit = stored.getPendingAudit();
        var original = JSON.writeValueAsString(stored);
        assertThat(originalAudit).isNotNull();
        assertThat(stored.currentRequestKeys()).containsExactly(CardApplication.eyeballKey("a", "BG1ABC"));
        assertThat(stored.getPreparationPending()).isTrue();
        failAudit = false;

        var replay = submit("a", input).block();
        assertThat(replay.auditPending()).isTrue();
        assertThat(replay.preparationPending()).isTrue();
        assertThat(replay.submittedAt()).isEqualTo(stored.getSpec().submittedAt());
        assertThat(JSON.writeValueAsString(onlyRecord())).isEqualTo(original);
        assertStatus(409, () -> submit("a", newRequest(input)).block());
        assertThat(auditAttempts).isEqualTo(1);
        assertThat(proposalAttempts).isZero();
        assertThat(creates).isEqualTo(1);
    }

    @Test
    void failedCandidatePreparationRemainsPendingAndPublicReplayOnlyReadsTheSavedResult() {
        failProposal = true;
        var input = proposedBureau(eyeball("BG1ABC", "design-1"));
        assertStatus(503, () -> submit("a", input).block());
        var original = onlyRecord();
        assertThat(original.getPreparationPending()).isTrue();
        assertThat(original.getPendingAudit()).isNull();
        assertThat(proposalApplicationId).isEqualTo(original.getMetadata().getName());
        assertThat(proposalSubmittedAt).isEqualTo(original.getSpec().submittedAt());
        failProposal = false;
        int originalUpdates = updates;

        var replay = submit("a", input).block();
        assertThat(replay.preparationPending()).isTrue();
        assertThat(replay.auditPending()).isFalse();
        assertThat(replay.submittedAt()).isEqualTo(original.getSpec().submittedAt());
        assertThat(proposalAttempts).isEqualTo(1);
        assertThat(auditAttempts).isEqualTo(1);
        assertThat(updates).isEqualTo(originalUpdates);
        assertStatus(409, () -> submit("a", newRequest(input)).block());
        assertThat(records).hasSize(1);
    }

    @Test
    void preparedCandidateUsesOriginalApplicationIdentityAndIsNotSubmittedAgainOnReplay() {
        var input = proposedBureau(eyeball("BG1ABC", "design-1"));
        var receipt = submit("a", input).block();

        assertThat(receipt.preparationPending()).isFalse();
        assertThat(proposalApplicationId).isEqualTo(receipt.applicationId());
        assertThat(proposalSubmittedAt).isEqualTo(receipt.submittedAt());
        assertThat(submit("a", input).block()).isEqualTo(receipt);
        assertThat(proposalAttempts).isEqualTo(1);
        assertThat(auditAttempts).isEqualTo(1);
        assertThat(creates).isEqualTo(1);
        assertThat(updates).isEqualTo(2);
    }

    @Test
    void authorizedContinuationFinishesCandidatePreparationWithoutCreatingAnotherApplication() {
        failProposal = true;
        var input = proposedBureau(eyeball("BG1ABC", "design-1"));
        assertStatus(503, () -> submit("a", input).block());
        var original = onlyRecord();
        failProposal = false;

        var completed = service.resume(operator, "a", original.getMetadata().getName()).block();
        var saved = onlyRecord();
        assertThat(completed.applicationId()).isEqualTo(original.getMetadata().getName());
        assertThat(completed.submittedAt()).isEqualTo(original.getSpec().submittedAt());
        assertThat(completed.preparationPending()).isFalse();
        assertThat(completed.auditPending()).isFalse();
        assertThat(saved.getSpec()).isEqualTo(original.getSpec());
        assertThat(saved.getProgressToken()).isEqualTo(original.getProgressToken());
        assertThat(saved.currentRequestKeys()).isEqualTo(original.currentRequestKeys());
        assertThat(creates).isEqualTo(1);
        assertThat(proposalAttempts).isEqualTo(2);
        assertThat(auditAttempts).isEqualTo(1);
        assertThat(service.resume(operator, "a", completed.applicationId()).block()).isEqualTo(completed);
        assertThat(submit("a", input).block()).isEqualTo(completed);
        assertThat(proposalAttempts).isEqualTo(2);
        assertThat(creates).isEqualTo(1);
    }

    @Test
    void authorizedContinuationCompletesTheOriginalAnonymousAuditBeforePreparingTheCandidate() {
        failAudit = true;
        var input = proposedBureau(eyeball("BG1ABC", "design-1"));
        assertStatus(503, () -> submit("a", input).block());
        var original = onlyRecord();
        var pendingAudit = original.getPendingAudit();
        failAudit = false;
        execution.clear();

        var completed = service.resume(operator, "a", original.getMetadata().getName()).block();

        assertThat(completed.auditPending()).isFalse();
        assertThat(completed.preparationPending()).isFalse();
        assertThat(execution).containsExactly("audit", "proposal");
        assertThat(events.values()).containsExactly(pendingAudit);
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.actor()).isEqualTo("anonymous");
            assertThat(event.occurredAt()).isEqualTo(original.getSpec().submittedAt());
        });
        assertThat(onlyRecord().getSpec()).isEqualTo(original.getSpec());
        assertThat(creates).isEqualTo(1);
        assertThat(proposalAttempts).isEqualTo(1);
    }

    @Test
    void continuationRejectsReadOnlyOrRevokedUsersAndCrossInstanceIdsWithoutChangingTheSavedRequest() {
        failProposal = true;
        var input = proposedBureau(eyeball("BG1ABC", "design-1"));
        assertStatus(503, () -> submit("a", input).block());
        var original = onlyRecord();
        String originalJson = JSON.writeValueAsString(original);
        String id = original.getMetadata().getName();
        failProposal = false;

        assertStatus(403, () -> service.resume(viewer, "a", id).block());
        revoked = true;
        assertStatus(403, () -> service.resume(operator, "a", id).block());
        revoked = false;
        assertStatus(404, () -> service.resume(operator, "b", id).block());
        assertThat(JSON.writeValueAsString(onlyRecord())).isEqualTo(originalJson);
        assertThat(proposalAttempts).isEqualTo(1);
        assertThat(auditAttempts).isEqualTo(1);
        assertThat(creates).isEqualTo(1);
    }

    @Test
    void savedSubmissionWithLostCreateResponseRequiresIndexRecoveryAndThenReplaysWithoutAnotherCreate() {
        loseCreateResponse = true;
        var input = eyeball("BG1ABC", "design-1");
        assertStatus(503, () -> submit("a", input).block());
        assertThat(records).hasSize(1);
        assertStatus(503, () -> submit("a", input).block());
        cardOperations.indexesReady();
        operations.indexesReady();

        var replay = submit("a", input).block();
        assertThat(replay.auditPending()).isTrue();
        assertThat(replay.submittedAt()).isEqualTo(onlyRecord().getSpec().submittedAt());
        assertThat(creates).isEqualTo(1);
        assertThat(auditAttempts).isZero();
    }

    @Test
    void savedCandidateCompletionWithLostResponseReplaysWithoutCreatingTheProposalAgain() {
        losePreparationResponse = true;
        var input = proposedBureau(eyeball("BG1ABC", "design-1"));
        assertStatus(503, () -> submit("a", input).block());
        cardOperations.indexesReady();
        operations.indexesReady();

        var replay = submit("a", input).block();
        assertThat(replay.preparationPending()).isFalse();
        assertThat(replay.auditPending()).isFalse();
        assertThat(proposalAttempts).isEqualTo(1);
        assertThat(creates).isEqualTo(1);
    }

    @Test
    void maintenanceRejectsNewSubmissionsAndReceiptReadsUntilItsHoldEnds() {
        var input = eyeball("BG1ABC", "design-1");
        var receipt = submit("a", input).block();
        int originalSettingsReads = settingsReads;
        maintenance.begin("backup").block();
        try {
            assertStatus(503, () -> submit("a", input).block());
            assertStatus(503, () -> submit("a", eyeball("BG1XYZ", "design-1")).block());
            assertStatus(503, () -> service.resume(operator, "a", receipt.applicationId()).block());
            assertThat(settingsReads).isEqualTo(originalSettingsReads);
            assertThat(records).hasSize(1);
        } finally {
            maintenance.finish("backup");
        }
        assertThat(submit("a", input).block()).isEqualTo(receipt);
    }

    @Test
    void maintenanceWaitsForAnAdmittedSubmissionToFinishItsAuditAndWrite() throws Exception {
        auditCompletion = Sinks.one();
        var input = eyeball("BG1ABC", "design-1");
        var submitted = submit("a", input).toFuture();
        assertThat(submitted.isDone()).isFalse();
        assertThat(onlyRecord().getPendingAudit()).isNotNull();
        var drained = maintenance.begin("backup").toFuture();
        try {
            assertThat(drained.isDone()).isFalse();
            assertStatus(503, () -> submit("a", eyeball("BG1XYZ", "design-1")).block());
            auditCompletion.tryEmitEmpty();
            var receipt = submitted.get(2, TimeUnit.SECONDS);
            drained.get(2, TimeUnit.SECONDS);
            assertThat(receipt.auditPending()).isFalse();
            assertThat(onlyRecord().getPendingAudit()).isNull();
            assertThat(updates).isEqualTo(1);
        } finally {
            maintenance.finish("backup");
        }
    }

    @Test
    void publicProofUsesCurrentSettingOnlyForFirstSubmissionAndSavedReplayDoesNotReverify() {
        verifyEmail = true;
        var input = qsl("BG1ABC/P", "qso-a");
        var publicInput = preparePublic(input);
        when(verification.assertVerifiedWithinOperation(anyString(), anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.empty());
        var receipt = publicSubmit(service, "a", publicInput, "proof-value").block();
        verify(verification).assertVerifiedWithinOperation("a", input.requestId(), input.email(), input.progressToken(), "proof-value");
        closed = true;
        assertThat(publicSubmit(service, "a", publicInput, null).block()).isEqualTo(receipt);
        verify(verification, times(1)).assertVerifiedWithinOperation(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void enabledVerificationRejectsBeforeResolvingChoicesOrSavingApplication() {
        verifyEmail = true;
        var input = qsl("BG1ABC/P", "qso-a");
        var publicInput = preparePublic(input);
        when(verification.assertVerifiedWithinOperation("a", input.requestId(), input.email(), input.progressToken(), null))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "proof required")));

        assertStatus(400, () -> publicSubmit(service, "a", publicInput, null).block());

        assertThat(creates).isZero();
        verify(selections, never()).resolvePublic(anyString(), any(PublicModels.Submission.class));
    }

    @Test
    void invalidCurrentOwnerRejectsVerifiedNewSubmissionBeforeSelectionsOrPersistence() {
        verifyEmail = true;
        var input = qsl("BG1ABC/P", "qso-a");
        var publicInput = preparePublic(input);
        when(verification.assertVerifiedWithinOperation("a", input.requestId(), input.email(), input.progressToken(), "proof-value"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "owner unavailable")));
        assertStatus(503, () -> publicSubmit(service, "a", publicInput, "proof-value").block());
        assertThat(creates).isZero();
        verify(selections, never()).resolvePublic(anyString(), any(PublicModels.Submission.class));
    }

    @Test
    void acceptedMailWaitsForPersistedAuditAndOriginalRequestRetryNeverResends() throws Exception {
        var gateway = mock(ApplicationMailGateway.class);
        var urls = mock(run.halo.app.infra.ExternalUrlSupplier.class);
        when(urls.getRaw()).thenReturn(java.net.URI.create("https://example.test/").toURL());
        when(gateway.subscribeNewApplication(anyString(), anyString())).thenReturn(Mono.just(
            new ApplicationMailGateway.SubscriptionIdentity("subscription", "anonymousUser#fixed@example.test")));
        when(gateway.submit(any(), any(run.halo.app.notification.UserIdentity.class)))
            .thenReturn(Mono.just(ApplicationMailGateway.SubmissionResult.SUBMITTED_TO_HALO));
        var authors = mock(ApplicationNotificationAuthor.class);
        when(authors.resolve("a")).thenReturn(Mono.just(run.halo.app.notification.UserIdentity.of("owner")));
        var notifications = new ApplicationNotificationService(client, operations, maintenance, gateway, urls, authors);
        var real = new ApplicationSubmissionService(client, operations, settings, selections, proposals, audit,
            callsigns, reservations, stock, notifications, verification);
        var input = qsl("BG1ABC/P", "qso-a");
        rememberLookup("a", input);
        failAudit = true;
        assertStatus(503, () -> submit(real, "a", input).block());
        assertThat(onlyRecord().getNotifications()).singleElement()
            .satisfies(event -> assertThat(event.state()).isEqualTo(ApplicationNotification.State.WAITING_BUSINESS));
        verify(gateway, never()).subscribeNewApplication(anyString(), anyString());
        failAudit = false;
        var resumed = real.resume(operator, "a", onlyRecord().getMetadata().getName()).block();
        assertThat(onlyRecord().getNotifications()).singleElement()
            .satisfies(event -> assertThat(event.state()).isEqualTo(ApplicationNotification.State.SUBMITTED_TO_HALO));
        assertThat(submit(real, "a", input).block()).isEqualTo(resumed);
        verify(gateway, times(1)).subscribeNewApplication(onlyRecord().getMetadata().getName(), input.email());
        verify(gateway, times(1)).submit(any(), any(run.halo.app.notification.UserIdentity.class));
    }

    @Test
    void concurrentDifferentQsoRequestsShareTheSavedSubjectCooldownAndReplayDoesNotRecheckIt() throws Exception {
        enableCooldown();
        auditCompletion = Sinks.one();
        var firstInput = qsl("BG1ABC/P", "qso-a");
        var nextInput = qsl("BG1ABC/MM", "qso-b");
        var first = submit("a", firstInput).toFuture();
        var next = submit("a", nextInput).toFuture();
        assertThat(records).hasSize(1);
        assertThat(first).isNotDone();
        assertThat(next).isNotDone();
        auditCompletion.tryEmitEmpty();
        var accepted = first.get(2, TimeUnit.SECONDS);
        assertThatThrownBy(() -> next.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(ApplicationCooldownException.class);
        assertThat(records).hasSize(1);
        assertThat(submit("a", firstInput).block()).isEqualTo(accepted);
        assertThat(onlyRecord().getSpec().call()).isEqualTo("BG1ABC/P");
        verify(client, times(2)).listBy(eq(CardApplication.class), any(ListOptions.class), any(run.halo.app.extension.PageRequest.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = CardApplication.State.class, names = {"REJECTED", "COMPLETED"})
    void endedApplicationStillBlocksNewRequestsUntilTheSubmissionCooldownExpires(CardApplication.State state) {
        enableCooldown();
        var original = submit("a", qsl("BG1ABC/P", "qso-a")).block();
        records.get(original.applicationId()).setState(state);
        assertStatus(429, () -> submit("a", qsl("BG1ABC/MM", "qso-b")).block());
        assertThat(creates).isEqualTo(1);
    }

    @Test
    void acceptanceNoticeFinishesBeforeAutomaticApprovalNoticeAndReplayDoesNotSendEitherAgain() throws Exception {
        reviewMode = ApplicationSettings.ReviewMode.AUTO_APPROVE;
        var gateway = mock(ApplicationMailGateway.class);
        var urls = mock(run.halo.app.infra.ExternalUrlSupplier.class);
        when(urls.getRaw()).thenReturn(java.net.URI.create("https://example.test/").toURL());
        var acceptedNotice = Sinks.<ApplicationMailGateway.SubmissionResult>one();
        var sent = new ArrayList<ApplicationMailGateway.Status>();
        when(gateway.subscribeNewApplication(anyString(), anyString())).thenReturn(Mono.just(
            new ApplicationMailGateway.SubscriptionIdentity("subscription", "anonymousUser#fixed@example.test")));
        when(gateway.submit(any(), any(run.halo.app.notification.UserIdentity.class))).thenAnswer(call -> {
            ApplicationMailGateway.Notice notice = call.getArgument(0);
            sent.add(notice.status());
            return notice.status() == ApplicationMailGateway.Status.ACCEPTED ? acceptedNotice.asMono()
                : Mono.just(ApplicationMailGateway.SubmissionResult.SUBMITTED_TO_HALO);
        });
        var authors = mock(ApplicationNotificationAuthor.class);
        when(authors.resolve("a")).thenReturn(Mono.just(run.halo.app.notification.UserIdentity.of("owner")));
        var notifications = new ApplicationNotificationService(client, operations, maintenance, gateway, urls, authors);
        var realSubmissions = new ApplicationSubmissionService(client, operations, settings, selections, proposals, audit,
            callsigns, reservations, stock, notifications, verification);
        var sources = mock(ApplicationSourceChanges.class);
        when(sources.rejectChangedInOperation(any(), any())).thenAnswer(call -> Mono.just(call.<CardApplication>getArgument(0)));
        when(client.listAll(eq(com.bi1kbu.qsl.card.Card.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(settings.automaticWithinOperation("a", Kind.QSL)).thenReturn(Mono.just(
            new ApplicationSettingsService.OpenInstance(instance("a"), 2, false, reviewMode, reviewMode, 0, false)));
        when(stock.inventory(any(CardDesign.class))).thenReturn(Mono.just(
            new com.bi1kbu.qsl.card.StockModels.DesignInventory("qsl-design", 100, 0, 0, 0, 0, 1, 99, 100, false)));
        var station = mock(ApplicationStationNotificationService.class);
        when(station.complete(any())).thenAnswer(call -> {
            java.util.function.Function<ApplicationStationNotificationService.Attempt, Mono<CardApplication>> business = call.getArgument(0);
            return Mono.defer(() -> business.apply(new ApplicationStationNotificationService.Attempt()));
        });
        var reviews = new ApplicationReviewService(client, operations, callsigns, realSubmissions, proposals, sources,
            notifications, settings, station, stock);
        var intake = new ApplicationIntakeService(realSubmissions, reviews, maintenance);
        var input = qsl("BG1ABC/P", "qso-a");
        rememberLookup("a", input);
        var result = intake.submit("a", input).toFuture();
        assertThat(sent).containsExactly(ApplicationMailGateway.Status.ACCEPTED);
        assertThat(onlyRecord().getState()).isEqualTo(CardApplication.State.PENDING);
        assertThat(result).isNotDone();
        acceptedNotice.tryEmitValue(ApplicationMailGateway.SubmissionResult.SUBMITTED_TO_HALO);
        var approved = result.get(2, TimeUnit.SECONDS);
        assertThat(approved.state()).isEqualTo(CardApplication.State.APPROVED);
        assertThat(sent).containsExactly(ApplicationMailGateway.Status.ACCEPTED, ApplicationMailGateway.Status.APPROVED);
        assertThat(onlyRecord().getNotifications()).hasSize(2).allSatisfy(notification ->
            assertThat(notification.state()).isEqualTo(ApplicationNotification.State.SUBMITTED_TO_HALO));
        assertThat(intake.submit("a", input).block()).isEqualTo(approved);
        verify(gateway, times(1)).subscribeNewApplication(anyString(), anyString());
        verify(gateway, times(2)).submit(any(), any(run.halo.app.notification.UserIdentity.class));
        assertThat(creates).isEqualTo(1);
    }

    private void enableCooldown() {
        cooldownMinutes = 5;
        when(client.listBy(eq(CardApplication.class), any(ListOptions.class), any(run.halo.app.extension.PageRequest.class)))
            .thenAnswer(call -> Mono.fromSupplier(() -> {
                var latest = records.values().stream().filter(value -> value.getSpec().submittedAt() != null)
                    .sorted(java.util.Comparator.comparing((CardApplication value) -> value.getSpec().submittedAt()).reversed())
                    .limit(1).map(ApplicationSubmissionServiceTest::copy).toList();
                return new run.halo.app.extension.ListResult<>(1, 1, latest.size(), latest);
            }));
    }

    @Test
    void publicSubmissionResolvesOpaqueChoicesAndChecksTheResolvedRevisionBeforeSaving() {
        var input = qsl("BG1ABC/P", "qso-a");
        var publicInput = preparePublic(input);

        var receipt = publicSubmit(service, "a", publicInput, null).block();

        assertThat(receipt.applicationId()).isEqualTo(onlyRecord().getMetadata().getName());
        assertThat(onlyRecord().getSpec().selections()).singleElement().satisfies(choice -> {
            assertThat(choice.qsoId()).isEqualTo("qso-a");
            assertThat(choice.qsoRevision()).isEqualTo("revision-qso-a");
            assertThat(choice.designId()).isEqualTo("qsl-design");
        });
        verify(selections).read("a", input, Map.of("qso-a", "revision-qso-a"));
        assertThat(creates).isEqualTo(1);
        assertThat(auditAttempts).isEqualTo(1);
    }

    @Test
    void publicResponseRetryUsesOnlySavedReferencesAfterEntryClosureSourceDeletionAndPolicyChange() {
        var input = qsl("BG1ABC/P", "qso-a");
        var publicInput = preparePublic(input);
        var original = publicSubmit(service, "a", publicInput, null).block();
        var saved = JSON.writeValueAsString(onlyRecord());
        int originalReads = settingsReads;
        closed = true;
        maximum = 1;
        selectionFailure = new IllegalStateException("source was changed or deleted");
        when(selections.resolvePublic(anyString(), any(PublicModels.Submission.class)))
            .thenReturn(Mono.error(selectionFailure));

        assertThat(publicSubmit(service, "a", publicInput, null).block()).isEqualTo(original);
        assertThat(JSON.writeValueAsString(onlyRecord())).isEqualTo(saved);
        assertThat(settingsReads).isEqualTo(originalReads);
        assertThat(creates).isEqualTo(1);
        assertThat(auditAttempts).isEqualTo(1);
        assertThat(selectionReads).isEqualTo(1);
        verify(selections, times(1)).resolvePublic(eq("a"), any(PublicModels.Submission.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"token", "qsoRevision", "design", "email", "call"})
    void publicRetryCannotReplaceTheOriginalCredentialSelectionOrData(String change) {
        var input = qsl("BG1ABC/P", "qso-a");
        var initial = preparePublic(input);
        publicSubmit(service, "a", initial, null).block();
        var choice = initial.selections().getFirst();
        var changed = new PublicModels.Submission(initial.requestId(), change.equals("token") ? OTHER_TOKEN : TOKEN,
            initial.kind(), change.equals("call") ? "BG1ABC" : initial.call(),
            List.of(new PublicModels.Selection(change.equals("qsoRevision")
                ? PublicReferences.qso("a", "qso-a", "new-revision") : choice.qsoRef(),
                change.equals("design") ? PublicReferences.design("a", "other-design") : choice.designRef())),
            initial.delivery(), change.equals("email") ? "other@example.test" : initial.email(), initial.message());

        assertStatus(409, () -> publicSubmit(service, "a", changed, null).block());
        assertThat(creates).isEqualTo(1);
        assertThat(auditAttempts).isEqualTo(1);
        assertThat(onlyRecord().getSpec().email()).isEqualTo(input.email());
    }

    @Test
    void publicSubmissionChecksTheExplicitEntryBeforeResolvingReferencesAndNeverFallsBack() {
        var publicInput = publicInput(qsl("BG1ABC/P", "qso-a"));
        closed = true;

        assertStatus(404, () -> publicSubmit(service, "b", publicInput, null).block());
        verify(settings).openWithinOperation("b", ApplicationSettingsService.Kind.QSL);
        verify(selections, never()).resolvePublic(anyString(), any(PublicModels.Submission.class));
        assertThat(records).isEmpty();
    }

    @Test
    void publicEyeballRetryKeepsOriginalQuantityAfterMaximumIsLoweredAndDesignsDisappear() {
        var input = eyeball("BG1ABC/P", "design-a", "design-b");
        var original = submit("a", input).block();
        maximum = 1;
        closed = true;

        assertThat(publicSubmit(service, "a", publicInput(input), null).block()).isEqualTo(original);
        assertThat(onlyRecord().getSpec().selections()).hasSize(2);
        assertThat(creates).isEqualTo(1);
        assertThat(settingsReads).isEqualTo(1);
        verify(selections, never()).resolvePublic(anyString(), any(PublicModels.Submission.class));
    }

    @Test
    void publicSubmissionRejectsAnInvalidReferenceOrMoreThanTwentySelectionsBeforeSourceQueries() {
        var original = publicInput(qsl("BG1ABC/P", "qso-a"));
        var malformed = new PublicModels.Submission(original.requestId(), TOKEN, original.kind(), original.call(),
            List.of(new PublicModels.Selection("qso-a", original.selections().getFirst().designRef())),
            original.delivery(), original.email(), original.message());
        assertStatus(400, () -> publicSubmit(service, "a", malformed, null).block());
        var tooMany = new PublicModels.Submission(original.requestId(), TOKEN, original.kind(), original.call(),
            java.util.stream.IntStream.range(0, 21).mapToObj(index -> new PublicModels.Selection(
                PublicReferences.qso("a", "qso-" + index, "revision"), PublicReferences.design("a", "qsl-design"))).toList(),
            original.delivery(), original.email(), original.message());
        assertStatus(400, () -> publicSubmit(service, "a", tooMany, null).block());
        verify(selections, never()).resolvePublic(anyString(), any(PublicModels.Submission.class));
        assertThat(records).isEmpty();
    }

    @Test
    void aRevisionChangeBetweenResolutionAndSelectionReadNeverSavesAReplacementSnapshot() {
        var input = qsl("BG1ABC/P", "qso-a");
        var publicInput = preparePublic(input);
        when(selections.read(eq("a"), eq(input), any(Map.class)))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "source revision changed")));

        assertStatus(409, () -> publicSubmit(service, "a", publicInput, null).block());
        assertThat(records).isEmpty();
        assertThat(auditAttempts).isZero();
    }

    private PublicModels.Submission preparePublic(ApplicationSubmission input) {
        rememberLookup("a", input);
        var revisions = input.selections().stream().collect(Collectors.toMap(Selection::qsoId,
            choice -> "revision-" + choice.qsoId()));
        when(selections.resolvePublic(eq("a"), any(PublicModels.Submission.class)))
            .thenReturn(Mono.just(new ApplicationSelectionReader.Resolved(input, revisions)));
        when(selections.read(eq("a"), eq(input), eq(revisions))).thenAnswer(call -> selections.read("a", input));
        return publicInput(input);
    }

    private static PublicModels.Submission publicInput(ApplicationSubmission input) {
        return new PublicModels.Submission(input.requestId(), input.progressToken(), input.kind(), input.call(),
            input.selections().stream().map(choice -> new PublicModels.Selection(choice.qsoId() == null ? null
                : PublicReferences.qso("a", choice.qsoId(), "revision-" + choice.qsoId()),
                PublicReferences.design("a", choice.designId()))).toList(), input.delivery(), input.email(), input.message(),
            input.callSubject());
    }

    private Mono<ApplicationSubmissionService.Receipt> submit(String instance, ApplicationSubmission input) {
        return submit(service, instance, input);
    }

    private Mono<ApplicationSubmissionService.Receipt> submit(ApplicationSubmissionService target, String instance,
                                                              ApplicationSubmission input) {
        rememberLookup(instance, input);
        return target.accept(instance, input).map(ApplicationSubmissionService.Accepted::receipt);
    }

    private Mono<ApplicationSubmissionService.Receipt> publicSubmit(ApplicationSubmissionService target, String scope,
                                                                   PublicModels.Submission input, String proof) {
        return target.acceptPublic(scope, input, proof).map(ApplicationSubmissionService.Accepted::receipt);
    }

    private void rememberLookup(String instance, ApplicationSubmission input) {
        if (input.kind() == Kind.EYEBALL) {
            String subject = input.callSubject() == null ? CallsignSubject.suggestion(input.call())
                : input.callSubject().strip().toUpperCase(java.util.Locale.ROOT);
            if (subject != null) {
                var lookup = ListOptions.builder().andQuery(Queries.equal("spec.callsignId", instance))
                    .andQuery(Queries.equal("spec.kind", Kind.EYEBALL.name())).andQuery(Queries.equal("callSubject", subject)).build();
                expectedLookups.put(lookup.getFieldSelector().query(), value ->
                    instance.equals(value.getSpec().callsignId()) && value.getSpec().kind() == Kind.EYEBALL
                        && subject.equals(value.callSubject()));
            }
            return;
        }
        Set<String> keys = input.selections().stream().map(choice -> CardApplication.qsoKey(instance, choice.qsoId()))
            .collect(Collectors.toSet());
        expectedLookups.put(Queries.in("currentRequestKeys", new ArrayList<>(keys)),
            value -> value.currentRequestKeys().stream().anyMatch(keys::contains));
    }

    private String legacyEye(ApplicationSubmission input) {
        var original = new LinkedHashMap<String, Object>();
        original.put("requestId", input.requestId());
        original.put("progressToken", input.progressToken());
        original.put("kind", input.kind());
        original.put("call", input.call());
        original.put("selections", input.selections());
        original.put("delivery", input.delivery());
        original.put("email", input.email());
        original.put("message", input.message());
        String id = RequestIdentity.name("application", "a", input.requestId());
        var saved = new CardApplication();
        saved.setMetadata(RequestIdentity.metadata(id));
        saved.setProgressToken(input.progressToken());
        saved.setSpec(new CardApplication.Spec("a", Kind.EYEBALL, "BI1AAA", input.call(), Instant.EPOCH,
            input.selections().stream().map(selection -> new CardApplication.Selection(null, null, null,
                selection.designId(), "旧申请卡款", null)).toList(), input.delivery(), input.email(), input.message(),
            RequestIdentity.digest(JSON.writeValueAsString(original))));
        records.put(id, saved);
        return id;
    }

    private static ApplicationSubmission withSubject(ApplicationSubmission input, String subject) {
        return new ApplicationSubmission(input.requestId(), input.progressToken(), input.kind(), input.call(),
            input.selections(), input.delivery(), input.email(), input.message(), subject);
    }

    private ApplicationSubmissionService service() {
        return new ApplicationSubmissionService(client, operations, settings, selections, proposals, audit, callsigns, reservations, stock, ApplicationNotificationTestSupport.notifications(), verification);
    }

    private CardApplication persist(CardApplication source, boolean create) {
        var value = copy(source);
        String id = value.getMetadata().getName();
        var previous = records.get(id);
        if (create) {
            if (previous != null) { throw new DuplicateKeyException("existing application"); }
            creates++;
            value.getMetadata().setVersion(1L);
        } else {
            if (previous == null || !previous.getMetadata().getVersion().equals(value.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale application");
            }
            updates++;
            value.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
        }
        records.put(id, copy(value));
        return copy(value);
    }

    private CardApplication onlyRecord() {
        assertThat(records).hasSize(1);
        return copy(records.values().iterator().next());
    }

    private static CardApplication copy(CardApplication value) {
        return value == null ? null : JSON.readValue(JSON.writeValueAsString(value), CardApplication.class);
    }

    private static CallsignInstance instance(String id) {
        var value = new CallsignInstance();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new CallsignInstance.Spec(id.equals("a") ? "BI1AAA" : "BI1BBB", "owner", "default-" + id,
            true, false, "owner", Instant.EPOCH, "owner", Instant.EPOCH, Instant.EPOCH, 0));
        return value;
    }

    private static ApplicationSubmission eyeball(String call, String... designs) {
        return command(Kind.EYEBALL, call, java.util.Arrays.stream(designs).map(id -> new Selection(null, id)).toList());
    }

    private static ApplicationSubmission qsl(String call, String... qsos) {
        return command(Kind.QSL, call, java.util.Arrays.stream(qsos).map(id -> new Selection(id, "qsl-design")).toList());
    }

    private static ApplicationSubmission command(Kind kind, String call, List<Selection> selections) {
        return new ApplicationSubmission(UUID.randomUUID().toString(), TOKEN, kind, call, selections,
            new Delivery(Route.DIRECT, new Contact("收件人", null, "完整地址", null, null, null), null, null),
            "visitor@example.test", "申请留言");
    }

    private static ApplicationSubmission newRequest(ApplicationSubmission input) {
        return new ApplicationSubmission(UUID.randomUUID().toString(), input.progressToken(), input.kind(), input.call(),
            input.selections(), input.delivery(), input.email(), input.message());
    }

    private static ApplicationSubmission proposedBureau(ApplicationSubmission input) {
        return new ApplicationSubmission(input.requestId(), input.progressToken(), input.kind(), input.call(), input.selections(),
            new Delivery(Route.PROPOSED_BUREAU, null, null, new BureauProposalModels.Details("测试局", "中国",
                "收件组", null, "中转路一号", null, null, null, null)), input.email(), input.message());
    }

    private static void assertStatus(int expected, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
