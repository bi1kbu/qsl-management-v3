package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardQuery;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.parcel.Parcel;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ApplicationProgressServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TOKEN = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, ApplicationTestSupport.cards(maintenance));
    private final ApplicationProgressService service = new ApplicationProgressService(client, operations);
    private final List<Card> actualCards = new ArrayList<>();
    private final List<Parcel> parcels = new ArrayList<>();
    private CardApplication application;

    @BeforeEach
    void setup() {
        operations.indexesReady();
        application = new CardApplication();
        application.setMetadata(RequestIdentity.metadata("PRIVATE_APPLICATION_ID"));
        application.setSpec(new CardApplication.Spec("PRIVATE_INSTANCE_ID", CardApplication.Kind.QSL,
            "BI1ABC/P", "BG1ABC", Instant.parse("2010-01-01T12:00:01Z"), List.of(
                new CardApplication.Selection("PRIVATE_QSO_ID_1", "PRIVATE_REVISION", null, "PRIVATE_DESIGN_ID", "比赛卡", "首版"),
                new CardApplication.Selection("PRIVATE_QSO_ID_2", "PRIVATE_REVISION", null, "PRIVATE_DESIGN_ID", "比赛卡", "首版")),
            new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("PRIVATE_RECIPIENT", null, "PRIVATE_ADDRESS", "PRIVATE_COUNTRY", "PRIVATE_POSTAL", "PRIVATE_PHONE"),
                null, null), "PRIVATE_EMAIL@example.test", "PRIVATE_MESSAGE", "PRIVATE_DIGEST"));
        application.setProgressToken(TOKEN);
        application.decide(new CardApplication.Decision(CardApplication.State.APPROVED,
            "PRIVATE_EARLIER_REVIEWER", Instant.EPOCH.minusSeconds(1), "PRIVATE_EARLIER_REVIEW_REASON"));
        application.decide(new CardApplication.Decision(CardApplication.State.REJECTED,
            "PRIVATE_REVIEWER", Instant.EPOCH, "所选通联无法核对"));
        when(client.fetch(eq(CardApplication.class), anyString())).thenAnswer(call ->
            Mono.justOrEmpty("PRIVATE_APPLICATION_ID".equals(call.getArgument(1)) ? application : null));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            assertQuery(call.getArgument(1), ListOptions.builder()
                .andQuery(equal("spec.callsignId", "PRIVATE_INSTANCE_ID"))
                .andQuery(equal("applicationId", "PRIVATE_APPLICATION_ID")).build());
            return Flux.fromIterable(actualCards);
        });
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            assertQuery(call.getArgument(1), ListOptions.builder()
                .andQuery(equal("callsignIds", "PRIVATE_INSTANCE_ID")).build());
            return Flux.fromIterable(parcels);
        });
    }

    @Test
    void exposesOnlyAnExplicitPublicProjectionAndAggregatesSelectedQsoCountsWithoutGuessingCardCounts() {
        var result = service.get(access(TOKEN)).block();
        var json = JSON.writeValueAsString(result);

        assertThat(json).doesNotContain("PRIVATE_", TOKEN, "progressToken", "delivery", "email", "message",
            "reviewer", "decisions", "qsoId", "applicationId");
        assertThat(result.stationCallsign()).isEqualTo("BI1ABC/P");
        assertThat(result.submittedAt()).isEqualTo(application.getSpec().submittedAt());
        assertThat(result.choices()).containsExactly(new ApplicationProgress.Choice("比赛卡", "首版", 2, 0));
        assertThat(result.reviewedAt()).isEqualTo(Instant.EPOCH);
        assertThat(result.correctionDeadline()).isNull();
        assertThat(result.rejectionReason()).isEqualTo("所选通联无法核对");
        assertThat(result.correctionInstructions()).isNull();
        assertThat(result.cards()).isEmpty();
        assertThat(JSON.readTree(json).properties().stream().map(java.util.Map.Entry::getKey).toList())
            .containsExactlyInAnyOrder("stationCallsign", "call", "kind", "submittedAt", "choices", "state",
                "reviewedAt", "processing", "correctionDeadline", "rejectionReason", "correctionInstructions", "cards");
        verify(client).fetch(CardApplication.class, "PRIVATE_APPLICATION_ID");
        verifyNoMoreInteractions(client);
    }

    @ParameterizedTest
    @EnumSource(CardApplication.State.class)
    void oldAndFinishedRequestsRemainReadOnlyWithoutRecheckingNewApplicationSettings(CardApplication.State state) {
        application.setState(state);
        var before = JSON.writeValueAsString(application);

        var result = service.get(access(TOKEN)).block();
        assertThat(result.state()).isEqualTo(state);
        assertThat(result.reviewedAt()).isEqualTo(state == CardApplication.State.PENDING
            || state == CardApplication.State.WAITING_CORRECTION ? null : Instant.EPOCH);
        assertThat(JSON.writeValueAsString(application)).isEqualTo(before);
        verify(client).fetch(CardApplication.class, "PRIVATE_APPLICATION_ID");
        verifyNoMoreInteractions(client);
    }

    @ParameterizedTest
    @EnumSource(CardApplication.State.class)
    void onlyWaitingCorrectionExposesCurrentDeadlineAndInstructionsWithoutPrivateHistoryOrChangingTheApplication(
        CardApplication.State state) {
        Instant requestedAt = Instant.parse("2026-11-11T03:04:05Z");
        Instant deadline = requestedAt.plusSeconds(604800);
        application.setCorrections(List.of(new ApplicationCorrection("PRIVATE_FIRST_CORRECTION", "PRIVATE_COMMAND_DIGEST",
            "PRIVATE_FIRST_TOKEN", "PRIVATE_REVIEWER", requestedAt.minusSeconds(604800), requestedAt, "PRIVATE_INSTRUCTIONS",
            new ApplicationCorrection.Submission("PRIVATE_SUBMISSION_ID", "PRIVATE_SUBMISSION_DIGEST", "PRIVATE_ACTOR",
                requestedAt.minusSeconds(30), application.getSpec().delivery(), "PRIVATE_EXPLANATION")),
            new ApplicationCorrection("PRIVATE_CURRENT_CORRECTION", "PRIVATE_CURRENT_DIGEST", "PRIVATE_CURRENT_TOKEN",
                "PRIVATE_REVIEWER", requestedAt, deadline, "请补充完整邮编", null)));
        application.setState(state);
        String original = JSON.writeValueAsString(application);

        var result = service.get(access(TOKEN)).block();

        assertThat(result.state()).isEqualTo(state);
        assertThat(result.correctionDeadline())
            .isEqualTo(state == CardApplication.State.WAITING_CORRECTION ? deadline : null);
        assertThat(result.correctionInstructions())
            .isEqualTo(state == CardApplication.State.WAITING_CORRECTION ? "请补充完整邮编" : null);
        assertThat(result.rejectionReason())
            .isEqualTo(state == CardApplication.State.REJECTED ? "所选通联无法核对" : null);
        assertThat(JSON.writeValueAsString(result)).doesNotContain("PRIVATE_", TOKEN, "corrections",
            "explanation", "token", "digest", "delivery", "email", "requestId", "submittedBy", "requestedBy",
            "decisions", "reviewer");
        assertThat(JSON.writeValueAsString(application)).isEqualTo(original);
        verify(client).fetch(CardApplication.class, "PRIVATE_APPLICATION_ID");
        verifyNoMoreInteractions(client);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "A", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA!", "BAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"})
    void badOrDifferentCredentialsDoNotDiscloseWhetherARequestExists(String token) {
        denied(() -> service.get(access(token)).block());
        denied(() -> service.get(new ApplicationProgressService.Access("missing", token)).block());
    }

    @ParameterizedTest
    @EnumSource(CardApplication.State.class)
    void applicationsWithoutPublicCredentialsReturnUnavailableForEveryBusinessState(CardApplication.State state) {
        application.setProgressToken(null);
        application.setState(state);
        String before = JSON.writeValueAsString(application);

        denied(() -> service.get(access(TOKEN)).block());

        assertThat(JSON.writeValueAsString(application)).isEqualTo(before);
        verify(client).fetch(CardApplication.class, "PRIVATE_APPLICATION_ID");
        verifyNoMoreInteractions(client);
    }

    @Test
    void missingAndOversizedAccessUsesTheSameUnavailableResponse() {
        denied(() -> service.get(null).block());
        denied(() -> service.get(new ApplicationProgressService.Access("a".repeat(129), TOKEN)).block());
        denied(() -> service.get(new ApplicationProgressService.Access(null, TOKEN)).block());
        denied(() -> service.get(new ApplicationProgressService.Access("", TOKEN)).block());
        verifyNoMoreInteractions(client);
    }

    @Test
    void pendingPreparationOrAuditIsShownAsProcessingWithoutLeakingInternalFailureOrEventDetails() {
        application.setPreparationPending(true);
        assertThat(service.get(access(TOKEN)).block().processing()).isTrue();
        application.setPreparationPending(false);
        application.setPendingAudit(new AuditEvent("PRIVATE_EVENT", Instant.EPOCH, "PRIVATE_ACTOR", "PRIVATE_INSTANCE",
            "CardApplication", "PRIVATE_ID", "SUBMIT", List.of(new AuditEvent.Change("private", null, "PRIVATE_VALUE"))));
        var view = service.get(access(TOKEN)).block();
        assertThat(view.processing()).isTrue();
        assertThat(JSON.writeValueAsString(view)).doesNotContain("PRIVATE_");
    }

    @Test
    void persistenceFailuresAreNotReportedAsMissingOrAsSuccessfulEmptyProgress() {
        var failure = new IllegalStateException("database unavailable");
        when(client.fetch(CardApplication.class, "PRIVATE_APPLICATION_ID")).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> service.get(access(TOKEN)).block()).isSameAs(failure);
    }

    @Test
    void partialProgressDistinguishesCreatedEndedAndStillReservedItemsUsingFrozenPlanOrder() {
        plan(3);
        var card = actual(1);
        actualCards.add(card);
        application.setItemResults(List.of(created(card, 1), ended(2)));
        String original = JSON.writeValueAsString(application);

        var result = service.get(access(TOKEN)).block();

        assertThat(result.cards()).containsExactly(
            new ApplicationProgress.Item(1, "比赛卡", "首版", 1, ApplicationProgress.ItemState.CREATED,
                null, Card.Stage.CREATION, CardQuery.Delivery.UNPACKED, false),
            new ApplicationProgress.Item(2, "比赛卡", "首版", 1, ApplicationProgress.ItemState.ENDED,
                "此项不再办理", null, null, false),
            new ApplicationProgress.Item(3, "比赛卡", "首版", 1, ApplicationProgress.ItemState.RESERVED,
                null, null, null, false));
        assertThat(JSON.writeValueAsString(application)).isEqualTo(original);
        assertPublicItemFields(result);
    }

    @Test
    void realCardIsVisibleBeforeItsResultReceiptAndReadDoesNotWriteTheMissingReceipt() {
        plan(1);
        var card = actual(1);
        card.setSpec(card.getSpec().completedBy("PRIVATE_MAKER", Instant.EPOCH));
        actualCards.add(card);

        var result = service.get(access(TOKEN)).block();

        assertThat(result.cards()).singleElement().satisfies(item -> {
            assertThat(item.state()).isEqualTo(ApplicationProgress.ItemState.CREATED);
            assertThat(item.stage()).isEqualTo(Card.Stage.MADE);
            assertThat(item.qsoCount()).isEqualTo(1);
        });
        assertThat(application.getItemResults()).isEmpty();
        verify(client).fetch(CardApplication.class, "PRIVATE_APPLICATION_ID");
        verify(client).listAll(eq(Card.class), any(ListOptions.class), eq(Sort.unsorted()));
        verify(client).listAll(eq(Parcel.class), any(ListOptions.class), eq(Sort.unsorted()));
        verifyNoMoreInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"released", "deleted", "voided"})
    void physicalCardHistoryNeverReturnsToReservedEvenWhenReceiptIsMissing(String history) {
        plan(1);
        var card = actual(1);
        switch (history) {
            case "released" -> card.setSpec(card.getSpec().releasedBy("PRIVATE_RELEASER", Instant.EPOCH));
            case "deleted" -> card.setSpec(card.getSpec().deletedBy("PRIVATE_DELETER", Instant.EPOCH));
            case "voided" -> card.setVoiding(new Card.Voiding(1L, "PRIVATE_VOID_NOTE", "PRIVATE_ACTOR", Instant.EPOCH));
            default -> throw new AssertionError(history);
        }
        actualCards.add(card);

        var result = service.get(access(TOKEN)).block();

        assertThat(result.cards()).singleElement().satisfies(item -> {
            assertThat(item.state()).isEqualTo(ApplicationProgress.ItemState.CREATED);
            assertThat(item.released()).isEqualTo(history.equals("released"));
            assertThat(item.delivery()).isEqualTo(history.equals("voided")
                ? CardQuery.Delivery.VOIDED : CardQuery.Delivery.UNPACKED);
        });
        assertPublicItemFields(result);
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWAITING_DISPATCH", "DISPATCHED", "RECEIVED", "OPERATION_PENDING", "WAITING_RESEND"})
    void currentParcelFactsArePublicWithoutContactsTokensTrackingOrPrivateNotes(String delivery) {
        plan(1);
        var card = actual(1);
        actualCards.add(card);
        var parcel = parcel(card);
        if (!delivery.equals("AWAITING_DISPATCH")) {
            parcel.setSpec(parcel.getSpec().dispatched(new Parcel.Dispatch("PRIVATE_METHOD", "PRIVATE_TRACKING",
                "PRIVATE_DISPATCHER", Instant.EPOCH)));
        }
        if (delivery.equals("RECEIVED")) {
            parcel.setSpec(parcel.getSpec().received("PRIVATE_GROUP", Instant.EPOCH));
        }
        if (delivery.equals("OPERATION_PENDING")) {
            parcel.setPendingAudit(audit("PRIVATE_PARCEL_AUDIT"));
        }
        if (delivery.equals("WAITING_RESEND")) {
            parcel.setRecalls(List.of(new Parcel.Recall("PRIVATE_RECALL", card.getMetadata().getName(), 1L, 1L,
                "PRIVATE_RECALLER", Instant.EPOCH, "PRIVATE_RECALL_NOTE", null)));
        }
        parcels.add(parcel);

        var result = service.get(access(TOKEN)).block();

        assertThat(result.cards()).singleElement().extracting(ApplicationProgress.Item::delivery)
            .isEqualTo(CardQuery.Delivery.valueOf(delivery));
        assertPublicItemFields(result);
    }

    @Test
    void receiptForAnotherGroupDoesNotConfirmTheApplicantsCard() {
        plan(1);
        var card = actual(1);
        actualCards.add(card);
        var parcel = parcel(card);
        var spec = parcel.getSpec();
        parcel.setSpec(new Parcel.Spec(spec.contact(), spec.creationDigest(), List.of(spec.groups().getFirst(),
            new Parcel.ConfirmationGroup("PRIVATE_OTHER_GROUP", "PRIVATE_OTHER_INSTANCE", "BI1XYZ", "BG1XYZ",
                List.of("PRIVATE_OTHER_CARD"), "PRIVATE_OTHER_TOKEN", new Parcel.Receipt("PRIVATE_METHOD", Instant.EPOCH))),
            new Parcel.Dispatch("PRIVATE_METHOD", "PRIVATE_TRACKING", "PRIVATE_ACTOR", Instant.EPOCH),
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        parcels.add(parcel);

        var result = service.get(access(TOKEN)).block();

        assertThat(result.cards()).singleElement().extracting(ApplicationProgress.Item::delivery)
            .isEqualTo(CardQuery.Delivery.DISPATCHED);
        assertPublicItemFields(result);
    }

    @Test
    void cardPostalReceiptIsUsedWhenThereIsNoParcel() {
        plan(1);
        var card = actual(1);
        card.setPostalDelivery(new Card.PostalDelivery(Instant.EPOCH,
            new Card.PostalReceipt("PRIVATE_RECEIPT", 1L, "PRIVATE_ACTOR", Instant.EPOCH), List.of()));
        actualCards.add(card);

        var result = service.get(access(TOKEN)).block();

        assertThat(result.cards()).singleElement().extracting(ApplicationProgress.Item::delivery)
            .isEqualTo(CardQuery.Delivery.RECEIVED);
        assertPublicItemFields(result);
    }

    @Test
    void rejectedUncreatedPlansAreCancelledInsteadOfClaimingToReserveQuota() {
        plan(2);
        application.decide(new CardApplication.Decision(CardApplication.State.REJECTED,
            "PRIVATE_REVIEWER", Instant.EPOCH, "所选通联无法核对"));

        var result = service.get(access(TOKEN)).block();

        assertThat(result.cards()).allSatisfy(item -> {
            assertThat(item.state().name()).isEqualTo("CANCELLED");
            assertThat(item.stage()).isNull();
            assertThat(item.delivery()).isNull();
        });
        assertThat(result.rejectionReason()).isEqualTo("所选通联无法核对");
    }

    @ParameterizedTest
    @ValueSource(strings = {"scope", "application", "command", "design", "number", "duplicate"})
    void corruptOrCrossInstanceSourceRelationsFailInsteadOfReturningAnotherCardsProgress(String corruption) {
        plan(1);
        var card = actual(1);
        var source = card.getApplicationSource();
        if (corruption.equals("scope") || corruption.equals("design")) {
            var spec = card.getSpec();
            card.setSpec(new Card.Spec(corruption.equals("scope") ? "PRIVATE_OTHER_INSTANCE" : spec.callsignId(),
                corruption.equals("design") ? "PRIVATE_OTHER_DESIGN" : spec.cardDesignId(), spec.designName(),
                spec.qsoSnapshots(), spec.stage(), false, false, null, null, spec.createdBy(), spec.createdAt(),
                spec.updatedBy(), spec.updatedAt()));
        } else if (!corruption.equals("duplicate")) {
            card.setApplicationSource(new Card.ApplicationSource(
                corruption.equals("application") ? "PRIVATE_OTHER_APPLICATION" : source.applicationId(),
                corruption.equals("command") ? "PRIVATE_OTHER_COMMAND" : source.commandId(),
                corruption.equals("number") ? 99 : source.item()));
        }
        actualCards.add(card);
        if (corruption.equals("duplicate")) { actualCards.add(actual(1)); }

        unavailable(() -> service.get(access(TOKEN)).block());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "different", "ended"})
    void persistedReceiptsMustAgreeWithRealCards(String mismatch) {
        plan(1);
        var card = actual(1);
        if (!mismatch.equals("missing")) { actualCards.add(card); }
        application.setItemResults(List.of(mismatch.equals("ended") ? ended(1)
            : new ApplicationFulfilment.Result(1, ApplicationFulfilment.ItemState.CREATED,
                mismatch.equals("different") ? "PRIVATE_OTHER_CARD" : card.getMetadata().getName(),
                null, "PRIVATE_ACTOR", Instant.EPOCH)));

        unavailable(() -> service.get(access(TOKEN)).block());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void relationIndexFailureCannotBecomeAnEmptySuccessfulProjection(boolean parcelIndex) {
        plan(1);
        var failure = new IllegalStateException("PRIVATE_INDEX_FAILURE");
        if (parcelIndex) {
            actualCards.add(actual(1));
            when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class)))
                .thenReturn(Flux.error(failure));
            assertThatThrownBy(() -> service.get(access(TOKEN)).block())
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                    assertThat(error.getStatusCode().value()).isEqualTo(503);
                    assertThat(error.getCause()).isSameAs(failure);
                });
        } else {
            when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
                .thenReturn(Flux.error(failure));
            assertThatThrownBy(() -> service.get(access(TOKEN)).block()).isSameAs(failure);
        }
    }

    private void plan(int count) {
        var allocations = new ArrayList<ApplicationAllocation>();
        var selections = new ArrayList<CardApplication.Selection>();
        for (int number = 1; number <= count; number++) {
            allocations.add(new ApplicationAllocation(number, "PRIVATE_DESIGN_ID", List.of(new CardBuildTask.QsoHint(
                "PRIVATE_QSO_ID_" + number, "PRIVATE_QSO_REVISION", "BI1ABC/P", "BG1ABC", "2010-01-01", "12:00:01",
                "CW", "20m", "14.050"))));
            selections.add(new CardApplication.Selection("PRIVATE_QSO_ID_" + number, "PRIVATE_QSO_REVISION", null,
                "PRIVATE_DESIGN_ID", "比赛卡", "首版"));
        }
        var spec = application.getSpec();
        application.setSpec(new CardApplication.Spec(spec.callsignId(), spec.kind(), spec.stationCallsign(), spec.call(),
            spec.submittedAt(), selections, spec.delivery(), spec.email(), spec.message(), spec.submissionDigest()));
        application.setAllocations(allocations);
        application.setDecisions(List.of(new CardApplication.Decision(CardApplication.State.APPROVED,
            "PRIVATE_REVIEWER", Instant.EPOCH, null)));
        application.setState(CardApplication.State.APPROVED);
    }

    private Card actual(int number) {
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata("PRIVATE_CARD_" + number));
        card.setSpec(new Card.Spec("PRIVATE_INSTANCE_ID", "PRIVATE_DESIGN_ID", "PRIVATE_LATER_DESIGN_NAME",
            List.of(new Card.QsoSnapshot("PRIVATE_QSO_ID_" + number, "PRIVATE_ACTIVITY_ID", null, "PRIVATE_ACTIVITY_NAME")),
            Card.Stage.CREATION, false, false, null, null, "PRIVATE_CREATOR", Instant.EPOCH,
            "PRIVATE_UPDATER", Instant.EPOCH));
        card.setNote(new Card.Note("PRIVATE_CARD_NOTE", "PRIVATE_NOTETAKER", Instant.EPOCH));
        var plan = application.getAllocations().stream().filter(item -> item.number() == number).findFirst().orElseThrow();
        card.setApplicationSource(new Card.ApplicationSource("PRIVATE_APPLICATION_ID",
            plan.commandId("PRIVATE_APPLICATION_ID"), number));
        return card;
    }

    private static Parcel parcel(Card card) {
        var parcel = new Parcel();
        parcel.setMetadata(RequestIdentity.metadata("PRIVATE_PARCEL"));
        parcel.setSpec(new Parcel.Spec(new Parcel.Contact("PRIVATE_RECIPIENT", null, "PRIVATE_ADDRESS", "PRIVATE_POSTAL",
            "PRIVATE_COUNTRY", "PRIVATE_PHONE", "PRIVATE_EMAIL@example.test"), "PRIVATE_PARCEL_DIGEST",
            List.of(new Parcel.ConfirmationGroup("PRIVATE_GROUP", "PRIVATE_INSTANCE_ID", "BI1ABC/P", "BG1ABC",
                List.of(card.getMetadata().getName()), "PRIVATE_RECEIPT_TOKEN", null)), null,
            "PRIVATE_PACKER", Instant.EPOCH, "PRIVATE_UPDATER", Instant.EPOCH));
        return parcel;
    }

    private static ApplicationFulfilment.Result created(Card card, int number) {
        return new ApplicationFulfilment.Result(number, ApplicationFulfilment.ItemState.CREATED,
            card.getMetadata().getName(), null, "PRIVATE_ACTOR", Instant.EPOCH);
    }

    private static ApplicationFulfilment.Result ended(int number) {
        return new ApplicationFulfilment.Result(number, ApplicationFulfilment.ItemState.ENDED,
            null, "此项不再办理", "PRIVATE_ACTOR", Instant.EPOCH);
    }

    private static AuditEvent audit(String id) {
        return new AuditEvent(id, Instant.EPOCH, "PRIVATE_ACTOR", "PRIVATE_INSTANCE_ID", "Parcel", "PRIVATE_PARCEL",
            "PRIVATE_ACTION", List.of(new AuditEvent.Change("private", null, "PRIVATE_VALUE")));
    }

    private static void assertPublicItemFields(ApplicationProgress result) {
        var json = JSON.writeValueAsString(result);
        assertThat(json).doesNotContain("PRIVATE_", TOKEN, "progressToken", "applicationId", "commandId", "cardId",
            "qsoId", "actor", "address", "email", "tracking", "note", "parcelId");
        for (var item : JSON.readTree(json).get("cards")) {
            assertThat(item.propertyNames()).containsExactlyInAnyOrder("number", "designName", "designVersion",
                "qsoCount", "state", "endReason", "stage", "delivery", "released");
        }
    }

    private static void assertQuery(ListOptions actual, ListOptions expected) {
        assertThat(actual.getFieldSelector().query()).isEqualTo(expected.getFieldSelector().query());
    }

    private static void unavailable(Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class, error ->
            assertThat(error.getStatusCode().value()).isEqualTo(503));
    }

    private static ApplicationProgressService.Access access(String token) {
        return new ApplicationProgressService.Access("PRIVATE_APPLICATION_ID", token);
    }

    private static void denied(Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode().value()).isEqualTo(404);
            assertThat(error.getReason()).isEqualTo("此申请进度链接不可用");
        });
    }
}
