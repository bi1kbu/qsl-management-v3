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
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.CardApplication.Kind;
import com.bi1kbu.qsl.application.CardApplication.Selection;
import com.bi1kbu.qsl.application.CardApplication.State;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

class ApplicationReservationsTest {
    private static final String INSTANCE = "instance-a";
    private static final String DESIGN = "design-a";
    private static final Instant AT = Instant.parse("2026-11-11T01:02:03Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ApplicationReservations reservations = new ApplicationReservations(client);
    private final Map<String, CardDesign> designs = new LinkedHashMap<>();
    private final Map<String, CardApplication> applications = new LinkedHashMap<>();
    private final Map<String, Card> cards = new LinkedHashMap<>();
    private final List<String> cardQueries = new ArrayList<>();
    private final IllegalStateException readFailure = new IllegalStateException("storage unavailable");
    private boolean failDesignRead;
    private boolean failApplicationRead;
    private String failCardReadFor;

    @BeforeEach
    void storage() {
        when(client.fetch(eq(CardDesign.class), anyString())).thenAnswer(call -> Mono.defer(() ->
            failDesignRead ? Mono.error(readFailure) : Mono.justOrEmpty(designs.get(call.getArgument(1)))));
        when(client.listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> {
                assertQuery(call.getArgument(1), applicationQuery());
                assertThat((Sort) call.getArgument(2)).isEqualTo(Sort.unsorted());
                if (failApplicationRead) { return Flux.error(readFailure); }
                return Flux.fromStream(applications.values().stream()
                    .filter(application -> INSTANCE.equals(application.getSpec().callsignId()))
                    .filter(application -> application.reservedDesignIds().contains(DESIGN)));
            }));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> {
                ListOptions actual = call.getArgument(1);
                var application = applications.values().stream()
                    .filter(value -> cardQuery(value).equals(actual)).findFirst().orElseThrow(() ->
                        new AssertionError("Card query must constrain instance, application and design only"));
                assertThat((Sort) call.getArgument(2)).isEqualTo(Sort.unsorted());
                String id = application.getMetadata().getName();
                cardQueries.add(id);
                if (id.equals(failCardReadFor)) { return Flux.error(readFailure); }
                return Flux.fromStream(cards.values().stream()
                    .filter(card -> application.getSpec().callsignId().equals(card.getSpec().callsignId()))
                    .filter(card -> DESIGN.equals(card.getSpec().cardDesignId()))
                    .filter(card -> card.getApplicationSource() != null)
                    .filter(card -> id.equals(card.getApplicationSource().applicationId())));
            }));
    }

    @AfterEach
    void neverWritesOrChangesStoredReservations() {
        verify(client, never()).create(any(AbstractExtension.class));
        verify(client, never()).update(any(AbstractExtension.class));
        verify(client, never()).delete(any(AbstractExtension.class));
    }

    @Test
    void qslPlanUsesBothFullCallsignsAndDesignCapacityAndKeepsFrozenGroups() {
        designs.put(DESIGN, design(DESIGN, INSTANCE, 2));
        designs.put("design-b", design("design-b", INSTANCE, 4));
        var choices = List.of(
            selection("late", DESIGN, "BI1ABC/P", "BG1ABC", "2026-11-03"),
            selection("early", DESIGN, " bi1abc/p ", "bg1abc", "2026-11-01"),
            selection("other-design", "design-b", "BI1ABC/P", "BG1ABC", "2026-11-01"),
            selection("middle", DESIGN, "BI1ABC/P", "BG1ABC", "2026-11-02"),
            selection("other-station", DESIGN, "BI1ABC", "BG1ABC", "2026-11-01"),
            selection("other-call", DESIGN, "BI1ABC/P", "BG1ABC/P", "2026-11-01"));

        var plan = reservations.plan(INSTANCE, Kind.QSL, choices).block();

        assertThat(plan).extracting(ApplicationAllocation::number).containsExactly(1, 2, 3, 4, 5);
        assertThat(plan).extracting(ApplicationAllocation::cardDesignId)
            .containsExactly(DESIGN, DESIGN, DESIGN, DESIGN, "design-b");
        assertThat(plan.stream().map(item -> item.qsos().stream().map(CardBuildTask.QsoHint::qsoId).toList())
            .toList()).containsExactly(List.of("other-station"), List.of("early", "middle"),
                List.of("late"), List.of("other-call"), List.of("other-design"));
        var early = plan.get(1).qsos().getFirst();
        assertThat(early.stationCallsign()).isEqualTo(" bi1abc/p ");
        assertThat(early.call()).isEqualTo("bg1abc");
        assertThat(early.businessRevision()).isEqualTo("early-revision");
        assertThat(early.timeOn()).isEqualTo("12:34:56.123456789");
        assertThat(early.freq()).isEqualTo("14.050");
        var application = application("request-a", INSTANCE, Kind.QSL, choices, plan);
        applications.put("request-a", application);

        designs.put(DESIGN, design(DESIGN, INSTANCE, 1));

        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(4L);
        assertThat(application.getAllocations()).isEqualTo(plan);
        assertThat(application.getSpec().selections()).isEqualTo(choices);
        verify(client, times(1)).fetch(CardDesign.class, DESIGN);
        verify(client, times(1)).fetch(CardDesign.class, "design-b");
    }

    @Test
    void eyeballPlanReservesOnePhysicalCardForEachSelectedDesignWithoutInventingQsos() {
        var plan = reservations.plan(INSTANCE, Kind.EYEBALL,
            List.of(eyeballSelection(DESIGN), eyeballSelection("design-b"))).block();

        assertThat(plan).containsExactly(new ApplicationAllocation(1, DESIGN, List.of()),
            new ApplicationAllocation(2, "design-b", List.of()));
        verify(client, never()).fetch(eq(CardDesign.class), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "foreign-instance"})
    void qslPlanRejectsMissingOrForeignInstanceDesigns(String unavailable) {
        if (unavailable.equals("foreign-instance")) {
            designs.put(DESIGN, design(DESIGN, "instance-b", 2));
        }

        assertThatThrownBy(() -> reservations.plan(INSTANCE, Kind.QSL, List.of(qsoSelection("qso-a"))).block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("卡款不存在");
    }

    @Test
    void qslPlanPropagatesDesignQueryFailureInsteadOfGuessingCapacity() {
        failDesignRead = true;

        assertThatThrownBy(() -> reservations.plan(INSTANCE, Kind.QSL, List.of(qsoSelection("qso-a"))).block())
            .isSameAs(readFailure);
    }

    @ParameterizedTest
    @ValueSource(strings = {"station", "call"})
    void qslPlanRejectsExcludedIncompleteCallsigns(String missing) {
        designs.put(DESIGN, design(DESIGN, INSTANCE, 2));
        var selected = selection("qso-a", DESIGN, missing.equals("station") ? null : "BI1ABC/P",
            missing.equals("call") ? null : "BG1ABC/P", "2026-11-11");

        assertThatThrownBy(() -> reservations.plan(INSTANCE, Kind.QSL, List.of(selected)).block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("双方实际完整呼号有缺项");
    }

    @Test
    void qslPlanRejectsDuplicateQsoSelectionsInsteadOfReservingTwice() {
        designs.put(DESIGN, design(DESIGN, INSTANCE, 2));

        assertThatThrownBy(() -> reservations.plan(INSTANCE, Kind.QSL,
            List.of(qsoSelection("qso-a"), qsoSelection("qso-a"))).block())
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("重复选择");
    }

    @Test
    void noMatchingApplicationsHasNoReservation() {
        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isZero();
        assertThat(cardQueries).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"PENDING", "WAITING_CORRECTION", "APPROVED"})
    void pendingCorrectionAndApprovedApplicationsRetainSavedReservations(State state) {
        var application = saved("request-a", INSTANCE, allocation(1, DESIGN), allocation(2, DESIGN));
        application.setState(state);

        assertThat(application.reservedDesignIds()).containsExactly(DESIGN);
        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(2L);
        application.setPendingAudit(audit("request-a"));
        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(2L);
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"REJECTED", "COMPLETED"})
    void terminalDecisionsReleaseReservationsOnlyAfterTheirDurableAuditCompletes(State state) {
        var application = saved("request-a", INSTANCE, allocation(1, DESIGN), allocation(2, "design-b"));
        application.setState(state);
        application.setPendingAudit(audit("request-a"));

        assertThat(application.reservedDesignIds()).containsExactlyInAnyOrder(DESIGN, "design-b");
        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(1L);
        application.setPendingAudit(null);

        assertThat(application.reservedDesignIds()).isEmpty();
        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isZero();
        assertThat(application.getAllocations()).containsExactly(allocation(1, DESIGN), allocation(2, "design-b"));
        assertThat(cardQueries).containsExactly("request-a");
    }

    @Test
    void remainingIsIsolatedByInstanceApplicationAndDesign() {
        var own = saved("request-a", INSTANCE, allocation(1, DESIGN), allocation(2, "design-b"));
        saved("foreign-request", "instance-b", allocation(1, DESIGN), allocation(2, DESIGN));
        saved("other-design-request", INSTANCE, allocation(1, "design-b"));
        var source = source(own, own.getAllocations().getFirst());
        cards.put("foreign-instance", card("foreign-instance", "instance-b", DESIGN, source));
        cards.put("foreign-design", card("foreign-design", INSTANCE, "design-b", source));
        cards.put("foreign-application", card("foreign-application", INSTANCE, DESIGN,
            new Card.ApplicationSource("foreign-request", source.commandId(), source.item())));
        cards.put("manual-card", card("manual-card", INSTANCE, DESIGN, null));

        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(1L);
        assertThat(cardQueries).containsExactly("request-a");
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "soft-deleted", "released", "voided"})
    void anyPreviouslyCreatedSourceCardPermanentlyConvertsItsReservation(String state) {
        var application = saved("request-a", INSTANCE, allocation(1, DESIGN), allocation(2, DESIGN));
        var card = card("converted", INSTANCE, DESIGN, source(application, application.getAllocations().getFirst()));
        if (state.equals("soft-deleted")) { card.setSpec(card.getSpec().deletedBy("operator", AT)); }
        if (state.equals("released")) { card.setSpec(card.getSpec().releasedBy("operator", AT)); }
        if (state.equals("voided")) { card.setVoiding(new Card.Voiding(1L, "作废", "operator", AT)); }
        cards.put("converted", card);

        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(1L);
        assertThat(application.getAllocations()).hasSize(2);
        assertThat(application.reservedDesignIds()).containsExactly(DESIGN);
    }

    @Test
    void conversionUsesTheSavedGlobalItemNumberAndDoesNotRenumberPerDesign() {
        var application = saved("request-a", INSTANCE,
            allocation(1, DESIGN), allocation(2, "design-b"), allocation(3, DESIGN));
        cards.put("third", card("third", INSTANCE, DESIGN, source(application, application.getAllocations().get(2))));

        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(1L);

        cards.put("first", card("first", INSTANCE, DESIGN, source(application, application.getAllocations().getFirst())));

        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isZero();
        assertThat(application.getAllocations()).hasSize(3);
    }

    @Test
    void sumsUnconvertedCardsAcrossApplications() {
        var first = saved("request-a", INSTANCE, allocation(1, DESIGN), allocation(2, DESIGN));
        saved("request-b", INSTANCE, allocation(1, DESIGN));
        cards.put("first", card("first", INSTANCE, DESIGN, source(first, first.getAllocations().getFirst())));

        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(2L);
    }

    @Test
    void applicationQueryFailureIsNotTreatedAsNoReservations() {
        failApplicationRead = true;

        assertThatThrownBy(() -> reservations.remaining(INSTANCE, DESIGN).block()).isSameAs(readFailure);
        assertThat(cardQueries).isEmpty();
    }

    @Test
    void failedCardQueryDoesNotReturnAnEarlierApplicationsPartialTotal() {
        saved("request-a", INSTANCE, allocation(1, DESIGN));
        saved("request-b", INSTANCE, allocation(1, DESIGN));
        failCardReadFor = "request-b";

        assertThatThrownBy(() -> reservations.remaining(INSTANCE, DESIGN).block()).isSameAs(readFailure);
        assertThat(cardQueries).containsExactly("request-a", "request-b");
    }

    @Test
    void twoRealCardsClaimingOneAllocationFailInsteadOfProducingNegativeReservation() {
        var application = saved("request-a", INSTANCE, allocation(1, DESIGN));
        var source = source(application, application.getAllocations().getFirst());
        cards.put("first", card("first", INSTANCE, DESIGN, source));
        var historical = card("second", INSTANCE, DESIGN, source);
        historical.setSpec(historical.getSpec().releasedBy("operator", AT));
        cards.put("second", historical);

        assertThatThrownBy(() -> reservations.remaining(INSTANCE, DESIGN).block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("转换身份冲突");
    }

    @Test
    void sourceCommandMustMatchTheFixedCommandOfThatApplicationAndAllocation() {
        var application = saved("request-a", INSTANCE, allocation(1, DESIGN));
        cards.put("wrong-command", card("wrong-command", INSTANCE, DESIGN,
            new Card.ApplicationSource("request-a", application.getAllocations().getFirst().commandId("request-b"), 1)));

        assertThatThrownBy(() -> reservations.remaining(INSTANCE, DESIGN).block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("转换身份冲突");
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 99})
    void sourceItemMustBelongToTheApplicationsSavedAllocationForThisDesign(int item) {
        saved("request-a", INSTANCE, allocation(1, DESIGN), allocation(2, "design-b"));
        cards.put("wrong-item", card("wrong-item", INSTANCE, DESIGN,
            new Card.ApplicationSource("request-a", allocation(item, DESIGN).commandId("request-a"), item)));

        assertThatThrownBy(() -> reservations.remaining(INSTANCE, DESIGN).block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("不属于预占计划");
    }

    @Test
    void finalizedEndedItemsReleaseOnlyTheirSavedNumbersWithoutChangingThePlan() {
        var application = saved("request-a", INSTANCE,
            allocation(1, DESIGN), allocation(2, "design-b"), allocation(3, DESIGN));
        application.setState(State.APPROVED);
        application.setItemResults(List.of(ended(1), ended(2)));

        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(1L);
        assertThat(reservations.unconverted(INSTANCE, DESIGN).block()).containsExactly(
            new ApplicationReservations.Unconverted(Kind.QSL, application.getAllocations().get(2)));
        assertThat(application.getAllocations()).containsExactly(allocation(1, DESIGN), allocation(2, "design-b"), allocation(3, DESIGN));
        assertThat(application.getItemResults()).containsExactly(ended(1), ended(2));
    }

    @Test
    void createdReceiptWithoutAnActualSourceCardCannotReleaseReservation() {
        var application = saved("request-a", INSTANCE, allocation(1, DESIGN), allocation(2, DESIGN));
        application.setState(State.APPROVED);
        application.setItemResults(List.of(new ApplicationFulfilment.Result(1,
            ApplicationFulfilment.ItemState.CREATED, "created-card", null, "operator", AT)));

        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(2L);
        assertThat(reservations.unconverted(INSTANCE, DESIGN).block()).hasSize(2);

        cards.put("created-card", card("created-card", INSTANCE, DESIGN,
            source(application, application.getAllocations().getFirst())));

        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(1L);
        assertThat(reservations.unconverted(INSTANCE, DESIGN).block()).containsExactly(
            new ApplicationReservations.Unconverted(Kind.QSL, application.getAllocations().getLast()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void pendingEndStillReservesBeforeAndAfterAuditUntilItsFinalResultIsSaved(boolean auditPending) {
        var application = saved("request-a", INSTANCE, allocation(1, DESIGN), allocation(2, DESIGN));
        application.setState(State.APPROVED);
        application.setPendingEnd(new ApplicationFulfilment.PendingEnd(1, "不再办理此项", "operator", AT));
        if (auditPending) { application.setPendingAudit(audit("request-a")); }

        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(2L);
        assertThat(reservations.unconverted(INSTANCE, DESIGN).block()).hasSize(2);
        assertThat(application.getItemResults()).isEmpty();
    }

    @Test
    void laterPendingEndAndCompletionAuditsCannotReviveAnAlreadyEndedReservation() {
        var application = saved("request-a", INSTANCE, allocation(1, DESIGN), allocation(2, DESIGN));
        application.setState(State.APPROVED);
        application.setItemResults(List.of(ended(1)));
        application.setPendingEnd(new ApplicationFulfilment.PendingEnd(2, "结束第二项", "operator", AT));
        application.setPendingAudit(audit("request-a"));

        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isEqualTo(1L);

        application.setPendingEnd(null);
        application.setItemResults(List.of(ended(1), ended(2)));
        application.setState(State.COMPLETED);

        assertThat(reservations.remaining(INSTANCE, DESIGN).block()).isZero();
        assertThat(reservations.unconverted(INSTANCE, DESIGN).block()).isEmpty();
        assertThat(cardQueries).hasSize(3);
    }

    @Test
    void allEndedItemsStillRequireTheHistoricalSourceQueryToSucceed() {
        var application = saved("request-a", INSTANCE, allocation(1, DESIGN));
        application.setState(State.APPROVED);
        application.setItemResults(List.of(ended(1)));
        failCardReadFor = "request-a";

        assertThatThrownBy(() -> reservations.remaining(INSTANCE, DESIGN).block()).isSameAs(readFailure);
        assertThatThrownBy(() -> reservations.unconverted(INSTANCE, DESIGN).block()).isSameAs(readFailure);
        assertThat(cardQueries).containsExactly("request-a", "request-a");
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong-command", "wrong-item", "duplicate-source"})
    void endedItemsNeverSuppressInvalidHistoricalCardSources(String invalid) {
        var application = saved("request-a", INSTANCE, allocation(1, DESIGN));
        application.setState(State.APPROVED);
        application.setItemResults(List.of(ended(1)));
        var source = source(application, application.getAllocations().getFirst());
        if (invalid.equals("wrong-command")) {
            source = new Card.ApplicationSource("request-a", "wrong-command", 1);
        } else if (invalid.equals("wrong-item")) {
            source = new Card.ApplicationSource("request-a", source.commandId(), 99);
        }
        var historical = card("historical", INSTANCE, DESIGN, source);
        historical.setSpec(historical.getSpec().releasedBy("operator", AT));
        cards.put("historical", historical);
        if (invalid.equals("duplicate-source")) {
            cards.put("duplicate", card("duplicate", INSTANCE, DESIGN, source));
        }

        String message = invalid.equals("wrong-item") ? "不属于预占计划" : "转换身份冲突";
        assertThatThrownBy(() -> reservations.remaining(INSTANCE, DESIGN).block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining(message);
        assertThatThrownBy(() -> reservations.unconverted(INSTANCE, DESIGN).block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining(message);
    }

    private static ApplicationFulfilment.Result ended(int number) {
        return new ApplicationFulfilment.Result(number, ApplicationFulfilment.ItemState.ENDED,
            null, "不再办理此项", "operator", AT);
    }

    private CardApplication saved(String id, String instance, ApplicationAllocation... plan) {
        var allocations = List.of(plan);
        var choices = allocations.stream().map(item -> selection("qso-" + item.number(), item.cardDesignId(),
            "BI1ABC/P", "BG1ABC/P", "2026-11-11")).toList();
        var application = application(id, instance, Kind.QSL, choices, allocations);
        applications.put(id, application);
        return application;
    }

    private static CardApplication application(String id, String instance, Kind kind,
                                                List<Selection> choices, List<ApplicationAllocation> plan) {
        var application = new CardApplication();
        application.setMetadata(RequestIdentity.metadata(id));
        application.setSpec(new CardApplication.Spec(instance, kind, "BI1ABC/P", "BG1ABC/P", AT, choices,
            new CardApplication.Delivery(CardApplication.Route.BUREAU, null, "bureau-a", null),
            "visitor@example.test", null, "submission-digest"));
        application.setAllocations(plan);
        return application;
    }

    private static ApplicationAllocation allocation(int number, String design) {
        String qsoId = "qso-" + number;
        return new ApplicationAllocation(number, design, List.of(new CardBuildTask.QsoHint(qsoId,
            qsoId + "-revision", "BI1ABC/P", "BG1ABC/P", "2026-11-11", "12:34:56.123456789",
            "CW", "20m", "14.050")));
    }

    private static Card.ApplicationSource source(CardApplication application, ApplicationAllocation allocation) {
        String id = application.getMetadata().getName();
        return new Card.ApplicationSource(id, allocation.commandId(id), allocation.number());
    }

    private static Card card(String id, String instance, String design, Card.ApplicationSource source) {
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata(id));
        card.setSpec(new Card.Spec(instance, design, "卡款", List.of(), Card.Stage.CREATION,
            false, false, null, null, "operator", AT, "operator", AT));
        card.setApplicationSource(source);
        return card;
    }

    private static CardDesign design(String id, String instance, long capacity) {
        var design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata(id));
        design.setSpec(new CardDesign.Spec(instance, "卡款", new CardDesign.Usages(true, true, true), "v1", true, false,
            capacity, 100, "operator", AT, "operator", AT));
        return design;
    }

    private static Selection qsoSelection(String id) {
        return selection(id, DESIGN, "BI1ABC/P", "BG1ABC/P", "2026-11-11");
    }

    private static Selection selection(String id, String design, String station, String call, String date) {
        return new Selection(id, id + "-revision",
            new PublicQsoFields(station, call, date, "12:34:56.123456789", "CW", "20m", "14.050", "北京"),
            design, "卡款", "v1");
    }

    private static Selection eyeballSelection(String design) {
        return new Selection(null, null, null, design, "卡款", "v1");
    }

    private static AuditEvent audit(String id) {
        return new AuditEvent("audit-" + id, AT, "operator", INSTANCE, "CardApplication", id, "DECIDE", List.of());
    }

    private static ListOptions applicationQuery() {
        return ListOptions.builder().andQuery(equal("spec.callsignId", INSTANCE))
            .andQuery(equal("reservedDesignIds", DESIGN)).build();
    }

    private static ListOptions cardQuery(CardApplication application) {
        return ListOptions.builder().andQuery(equal("spec.callsignId", application.getSpec().callsignId()))
            .andQuery(equal("applicationId", application.getMetadata().getName()))
            .andQuery(equal("spec.cardDesignId", DESIGN)).build();
    }

    private static void assertQuery(ListOptions actual, ListOptions expected) {
        assertThat(actual.getFieldSelector().query()).isEqualTo(expected.getFieldSelector().query());
    }
}
