package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationAllocation;
import com.bi1kbu.qsl.application.ApplicationFulfilment;
import com.bi1kbu.qsl.application.ApplicationOperations;
import com.bi1kbu.qsl.application.ApplicationReservations;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.application.PublicQsoFields;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class CardApplicationCardsTest {
    private static final String SCOPE = "instance-a";
    private static final String APPLICATION = "application-a";
    private static final String DESIGN = "design-a";
    private static final String REVISION = "design-business-revision";
    private static final Instant SUBMITTED = Instant.parse("2026-11-11T23:59:58.765432100Z");
    private static final Instant IDENTITY = Instant.parse("2025-01-01T00:00:00Z");
    private final Actor runner = new Actor("runner", false, true, true);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final CardOperations cardsGate = new CardOperations(maintenance);
    private final ApplicationOperations applicationsGate = new ApplicationOperations(maintenance, cardsGate);
    private final QsoOperations qsoGate = new QsoOperations(maintenance);
    private final ReceivedOperations receivedGate = new ReceivedOperations(maintenance);
    private final CardImageService images = new CardImageService(client);
    private final ApplicationReservations reservations = new ApplicationReservations(client);
    private final StockService stock = new StockService(client, callsigns, cardsGate, audit, images, reservations);
    private final CardService service = new CardService(client, callsigns, stock, cardsGate, audit, images, qsoGate, receivedGate, (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
    private final Map<String, Card> cards = new LinkedHashMap<>();
    private final Map<String, Qso> qsos = new LinkedHashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private CardApplication application;
    private CardDesign design;
    private int creates;
    private boolean failCreateAudit;
    private boolean failSourceQuery;
    private boolean failAfterCreate;

    @BeforeEach
    void storage() {
        cardsGate.indexesReady();
        applicationsGate.indexesReady();
        qsoGate.indexesReady();
        receivedGate.indexesReady();
        design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata(DESIGN));
        design.getMetadata().setVersion(5L);
        design.setBusinessRevision(REVISION);
        design.setSpec(new CardDesign.Spec(SCOPE, "申请卡款", new CardDesign.Usages(true, true, true), "v1", true, false,
            2L, 1L, runner.username(), SUBMITTED, runner.username(), SUBMITTED));
        qsos.put("qso-a", qso("qso-a"));
        qsos.put("qso-b", qso("qso-b"));
        application = application(CardApplication.Kind.QSL);
        when(callsigns.requireOperation(any(Actor.class), anyString(), eq(PermissionNode.P03)))
            .thenAnswer(call -> Mono.just(instance(call.getArgument(1))));
        when(client.fetch(eq(CardApplication.class), anyString())).thenAnswer(call -> Mono.defer(() ->
            APPLICATION.equals(call.getArgument(1)) ? Mono.just(copy(application, CardApplication.class)) : Mono.empty()));
        when(client.fetch(eq(CardDesign.class), anyString())).thenAnswer(call -> Mono.defer(() ->
            DESIGN.equals(call.getArgument(1)) ? Mono.just(copy(design, CardDesign.class)) : Mono.empty()));
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(call -> Mono.defer(() ->
            Mono.justOrEmpty(qsos.get(call.getArgument(1))).map(value -> copy(value, Qso.class))));
        when(client.fetch(eq(Card.class), anyString())).thenAnswer(call -> Mono.defer(() ->
            Mono.justOrEmpty(cards.get(call.getArgument(1))).map(value -> copy(value, Card.class))));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> {
                var expected = ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE))
                    .andQuery(equal("reservedDesignIds", DESIGN)).build();
                assertThat(call.<ListOptions>getArgument(1)).isEqualTo(expected);
                return application.reservedDesignIds().contains(DESIGN)
                    ? Flux.just(copy(application, CardApplication.class)) : Flux.empty();
            }));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> {
                var source = ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE))
                    .andQuery(equal("applicationId", APPLICATION)).build();
                var reserved = ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE))
                    .andQuery(equal("applicationId", APPLICATION)).andQuery(equal("spec.cardDesignId", DESIGN)).build();
                ListOptions actual = call.getArgument(1);
                assertThat(actual).isIn(source, reserved);
                if (failSourceQuery) { return Flux.error(new IllegalStateException("source query failed")); }
                return Flux.fromStream(cards.values().stream()
                    .filter(card -> SCOPE.equals(card.getSpec().callsignId()))
                    .filter(card -> card.getApplicationSource() != null
                        && APPLICATION.equals(card.getApplicationSource().applicationId()))
                    .filter(card -> actual.equals(source) || DESIGN.equals(card.getSpec().cardDesignId()))
                    .map(card -> copy(card, Card.class)));
            }));
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            ListOptions actual = call.getArgument(1);
            for (String qsoId : qsos.keySet()) {
                if (actual.equals(ListOptions.builder().andQuery(equal("spec.currentQsoIds", qsoId)).build())) {
                    return cards.values().stream().filter(card -> card.currentQsoIds().contains(qsoId)).count();
                }
            }
            var usages = new Card.Type[] {null, Card.Type.EYEBALL_ONLINE, Card.Type.EYEBALL_OFFLINE};
            for (var type : usages) {
                var options = ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE))
                    .andQuery(equal("spec.cardDesignId", DESIGN)).andQuery(equal("spec.released", "false"));
                if (type != null) { options.andQuery(equal("type", type.name())); }
                if (actual.equals(options.build())) {
                    return cards.values().stream().filter(card -> SCOPE.equals(card.getSpec().callsignId())
                        && DESIGN.equals(card.getSpec().cardDesignId()) && !card.getSpec().released())
                        .filter(card -> type == null || card.type() == type).count();
                }
            }
            throw new AssertionError("Unexpected card count query");
        }));
        when(client.create(any(Card.class))).thenAnswer(call -> Mono.defer(() -> {
            creates++;
            var value = persist(call.getArgument(0), 1L);
            return failAfterCreate ? Mono.error(new IllegalStateException("write response lost")) : Mono.just(value);
        }));
        when(client.update(any(Card.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            Card value = call.getArgument(0);
            return persist(value, value.getMetadata().getVersion() + 1);
        }));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.defer(() -> {
            AuditEvent event = call.getArgument(0);
            if (failCreateAudit && event.action().equals("CREATE")) {
                return Mono.error(new IllegalStateException("audit unavailable"));
            }
            events.putIfAbsent(event.id(), event);
            return Mono.empty();
        }));
    }

    @ParameterizedTest
    @EnumSource(CardApplication.Kind.class)
    void convertsItsOwnReservationWhenOrdinaryAvailableStockIsZeroWithoutReenteringTheCardGate(CardApplication.Kind kind) {
        application = application(kind);
        assertThat(inventory().available()).isZero();
        assertThat(inventory().reserved()).isEqualTo(1);
        assertThatThrownBy(() -> cardsGate.run(() -> stock.forNewCard(SCOPE, DESIGN, 5L,
            kind == CardApplication.Kind.QSL ? Card.Type.QSL : Card.Type.EYEBALL_ONLINE)).block())
            .isInstanceOf(CardCreationConflict.class).hasMessageContaining("申请预占不可用于普通建卡");

        var result = create();

        assertThat(result.cardId()).isEqualTo(cardId());
        assertThat(creates).isEqualTo(1);
        assertThat(inventory().occupied()).isEqualTo(1);
        assertThat(inventory().reserved()).isZero();
        assertThat(inventory().available()).isZero();
        var stored = cards.get(cardId());
        assertThat(stored.getApplicationSource()).isEqualTo(source());
        assertThat(stored.getPendingAudit()).isNull();
        assertThat(events.values()).filteredOn(event -> event.action().equals("CREATE")).singleElement()
            .satisfies(event -> assertThat(event.changes()).contains(
                new AuditEvent.Change("applicationSource.applicationId", null, APPLICATION),
                new AuditEvent.Change("applicationSource.commandId", null, source().commandId()),
                new AuditEvent.Change("applicationSource.item", null, "1")));
        if (kind == CardApplication.Kind.QSL) {
            assertThat(stored.getSpec().qsoSnapshots()).extracting(Card.QsoSnapshot::qsoId).containsExactly("qso-a", "qso-b");
            assertThat(stored.getSpec().qsoSnapshots().getFirst().fields()).isEqualTo(qsos.get("qso-a").getSpec().fields());
        } else {
            assertThat(stored.type()).isEqualTo(Card.Type.EYEBALL_ONLINE);
            assertThat(stored.getEyeball().exchangeId()).isNull();
            assertThat(stored.getEyeball().fields()).isEqualTo(new EyeballFields("BI1ABC/P", "BG1ABC/QRP",
                "2026-11-11", "23:59:58", null, "来自申请的留言", "线上", "online"));
            assertThat(stored.getSpec().qsoSnapshots()).isEmpty();
            verify(client, never()).fetch(eq(EyeballExchange.class), anyString());
        }
    }

    @Test
    void complexEyeballApplicationRetainsItsConfirmedSubjectAndOriginalCallOnTheCard() {
        application = application(CardApplication.Kind.EYEBALL);
        var before = application.getSpec();
        application.setSpec(new CardApplication.Spec(before.callsignId(), before.kind(), before.stationCallsign(),
            "F/BG1ABC/P", before.submittedAt(), before.selections(), before.delivery(), before.email(),
            before.message(), before.submissionDigest()));
        application.setConfirmedCallSubject("BG1ABC");

        var result = create();
        var card = cards.get(result.cardId());

        assertThat(card.getEyeball().fields().call()).isEqualTo("F/BG1ABC/P");
        assertThat(card.getEyeball().fields().callSubject()).isEqualTo("BG1ABC");
        assertThat(card.counterpartSubjects()).containsExactly("BG1ABC");
        assertThat(create().cardId()).isEqualTo(result.cardId());
        assertThat(creates).isEqualTo(1);
    }

    @Test
    void replayReturnsTheSameCardWithoutRecheckingChangedQsoOrDesign() {
        var first = create();
        design.setBusinessRevision("changed-after-create");
        qsos.get("qso-a").setBusinessRevision("changed-after-create");

        var replay = create();

        assertThat(replay.cardId()).isEqualTo(first.cardId());
        assertThat(replay.qsoSnapshots()).isEqualTo(first.qsoSnapshots());
        assertThat(creates).isEqualTo(1);
        assertThat(events.values()).filteredOn(event -> event.action().equals("CREATE")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"released", "deleted", "voided"})
    void historicalCardIsNeverRecreatedOrConvertedBackToReservation(String state) {
        create();
        var card = cards.get(cardId());
        if (state.equals("released")) { card.setSpec(card.getSpec().releasedBy("manager", SUBMITTED)); }
        if (state.equals("deleted")) { card.setSpec(card.getSpec().deletedBy("manager", SUBMITTED)); }
        if (state.equals("voided")) { card.setVoiding(new Card.Voiding(2L, "历史作废", "manager", SUBMITTED)); }
        var before = copy(card, Card.class);
        design.setBusinessRevision("changed-after-create");

        assertThat(create().cardId()).isEqualTo(cardId());

        assertThat(creates).isEqualTo(1);
        assertThat(cards.get(cardId()).getSpec()).isEqualTo(before.getSpec());
        assertThat(cards.get(cardId()).getVoiding()).isEqualTo(before.getVoiding());
        assertThat(inventory().reserved()).isZero();
    }

    @Test
    void createAuditFailureKeepsTheSourceAndRetryCompletesTheOriginalAudit() {
        failCreateAudit = true;

        assertStatus(503, this::create);

        var pending = cards.get(cardId()).getPendingAudit();
        assertThat(pending.action()).isEqualTo("CREATE");
        assertThat(cards.get(cardId()).getApplicationSource()).isEqualTo(source());
        assertThat(inventory().reserved()).isZero();
        failCreateAudit = false;

        assertThat(create().cardId()).isEqualTo(cardId());

        assertThat(creates).isEqualTo(1);
        assertThat(events.get(pending.id())).isEqualTo(pending);
        assertThat(cards.get(cardId()).getPendingAudit()).isNull();
    }

    @Test
    void unknownCreateOutcomeStopsTheGateThenRecoversTheAlreadySavedCardAfterIndexRebuild() {
        failAfterCreate = true;
        assertStatus(503, this::create);
        assertThat(cards).containsOnlyKeys(cardId());
        assertStatus(503, this::create);
        assertThat(creates).isEqualTo(1);
        failAfterCreate = false;
        cardsGate.indexesReady();

        assertThat(create().cardId()).isEqualTo(cardId());
        assertThat(creates).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"source", "application", "command", "item", "scope", "design", "runner", "type", "qso"})
    void replayRejectsARealCardWhoseSourceTypeOrAssociationDoesNotMatchTheFrozenItem(String mismatch) {
        create();
        var card = cards.get(cardId());
        var expected = source();
        switch (mismatch) {
            case "source" -> card.setApplicationSource(null);
            case "application" -> card.setApplicationSource(new Card.ApplicationSource("other", expected.commandId(), 1));
            case "command" -> card.setApplicationSource(new Card.ApplicationSource(APPLICATION, "other", 1));
            case "item" -> card.setApplicationSource(new Card.ApplicationSource(APPLICATION, expected.commandId(), 2));
            case "type" -> card.setEyeball(new Card.EyeballSnapshot(null,
                EyeballFields.fromApplication("BI1ABC/P", "BG1ABC/QRP", SUBMITTED, null), EyeballExchange.Kind.ONLINE, null));
            default -> {
                var old = card.getSpec();
                card.setSpec(new Card.Spec(mismatch.equals("scope") ? "other" : old.callsignId(),
                    mismatch.equals("design") ? "other" : old.cardDesignId(), old.designName(),
                    mismatch.equals("qso") ? List.of() : old.qsoSnapshots(), old.stage(), old.released(), old.deleted(),
                    old.release(), old.deletion(), mismatch.equals("runner") ? "other" : old.createdBy(), old.createdAt(),
                    old.updatedBy(), old.updatedAt()));
            }
        }

        assertStatus(409, this::create);
        assertThat(creates).isEqualTo(1);
    }

    @Test
    void eyeballReplayRejectsAnInventedExchangeAssociation() {
        application = application(CardApplication.Kind.EYEBALL);
        create();
        var card = cards.get(cardId());
        card.setEyeball(new Card.EyeballSnapshot("invented-exchange", card.getEyeball().fields(), EyeballExchange.Kind.ONLINE, null));

        assertStatus(409, this::create);
        assertThat(creates).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"revision", "missing-revision", "missing-qso", "deleted-qso", "occupied-qso"})
    void qslCreationNeverSilentlyAdoptsChangedOrUnavailableFrozenQsos(String change) {
        if (change.equals("revision")) { qsos.get("qso-b").setBusinessRevision("new-qso-revision"); }
        if (change.equals("missing-revision")) {
            var hints = application.getAllocations().getFirst().qsos();
            var old = hints.getLast();
            application.setAllocations(List.of(new ApplicationAllocation(1, DESIGN, List.of(hints.getFirst(),
                new CardBuildTask.QsoHint(old.qsoId(), null, old.stationCallsign(), old.call(), old.qsoDate(),
                    old.timeOn(), old.mode(), old.band(), old.freq())))));
        }
        if (change.equals("missing-qso")) { qsos.remove("qso-b"); }
        if (change.equals("deleted-qso")) { qsos.get("qso-b").setDeleted(true); }
        if (change.equals("occupied-qso")) {
            var manual = new Card();
            manual.setMetadata(RequestIdentity.metadata("manual"));
            manual.setSpec(new Card.Spec(SCOPE, "another-design", "另一卡款",
                List.of(new Card.QsoSnapshot("qso-b", "activity", qsos.get("qso-b").getSpec().fields(), "活动")),
                Card.Stage.CREATION, false, false, null, null, "operator", SUBMITTED, "operator", SUBMITTED));
            cards.put("manual", manual);
        }

        assertThatThrownBy(this::create).isInstanceOf(CardCreationConflict.class);
        assertThat(creates).isZero();
    }

    @Test
    void currentDesignRevisionIsStillRequiredForANewReservedCard() {
        design.setBusinessRevision("new-design-revision");

        assertThatThrownBy(this::create).isInstanceOfSatisfying(CardCreationConflict.class,
            error -> assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_CHANGED));
        assertThat(creates).isZero();
    }

    @Test
    void aCallerCannotAdoptAnUnconfirmedDesignRevision() {
        design.setBusinessRevision("new-design-revision");

        assertStatus(409, () -> within(runner, SCOPE, new ApplicationFulfilment.ReservedCard(APPLICATION, 1, "new-design-revision")));
        assertThat(creates).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"pending", "rejected", "completed", "audit", "preparation", "no-run", "paused", "pending-end"})
    void onlyApprovedAndReadyRunningApplicationsMayCreateCards(String condition) {
        switch (condition) {
            case "pending" -> application.setState(CardApplication.State.PENDING);
            case "rejected" -> application.setState(CardApplication.State.REJECTED);
            case "completed" -> application.setState(CardApplication.State.COMPLETED);
            case "audit" -> application.setPendingAudit(new AuditEvent("pending", SUBMITTED, "reviewer", SCOPE,
                "CardApplication", APPLICATION, "APPROVE", List.of()));
            case "preparation" -> application.setPreparationPending(true);
            case "no-run" -> application.setFulfilment(null);
            case "paused" -> application.setFulfilment(application.getFulfilment().status(ApplicationFulfilment.State.PAUSED, null, "暂停"));
            case "pending-end" -> application.setPendingEnd(new ApplicationFulfilment.PendingEnd(1, "结束", "reviewer", SUBMITTED));
            default -> throw new AssertionError(condition);
        }

        assertStatus(409, this::create);
        assertThat(creates).isZero();
    }

    @Test
    void endedItemsCannotBeReplayedAndSuccessfulMissingCardsCannotBeRecreated() {
        application.setItemResults(List.of(new ApplicationFulfilment.Result(1, ApplicationFulfilment.ItemState.ENDED,
            null, "停止此项", "reviewer", SUBMITTED)));
        assertStatus(409, this::create);
        application.setItemResults(List.of(new ApplicationFulfilment.Result(1, ApplicationFulfilment.ItemState.CREATED,
            cardId(), null, runner.username(), SUBMITTED)));
        assertStatus(409, this::create);
        assertThat(creates).isZero();
    }

    @Test
    void anotherAuthorizedOperatorCannotBecomeTheOriginalRunner() {
        assertStatus(403, () -> within(new Actor("other", false, true, true), SCOPE, command()));
        assertThat(creates).isZero();
    }

    @Test
    void currentPermissionAndInstanceIsolationAreEnforcedBeforeAnyCardWrite() {
        when(callsigns.requireOperation(runner, SCOPE, PermissionNode.P03))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertStatus(403, this::create);
        verify(client, never()).fetch(eq(CardApplication.class), anyString());
        assertStatus(404, () -> within(runner, "instance-b", command()));
        assertThat(creates).isZero();
    }

    @Test
    void unplannedItemCannotBorrowAnotherReservationsQuota() {
        assertStatus(409, () -> within(runner, SCOPE, new ApplicationFulfilment.ReservedCard(APPLICATION, 2, REVISION)));
        assertThat(creates).isZero();
    }

    @Test
    void aPreviouslyConvertedItemUnderAnotherCardIdIsNotConvertedTwice() {
        create();
        var original = cards.remove(cardId());
        original.setMetadata(RequestIdentity.metadata("unexpected-card-id"));
        cards.put("unexpected-card-id", original);

        assertStatus(409, this::create);
        assertThat(creates).isEqualTo(1);
    }

    @Test
    void sourceQueryFailureDoesNotPermitASecondConversion() {
        failSourceQuery = true;

        assertThatThrownBy(this::create).hasMessageContaining("source query failed");
        assertThat(creates).isZero();
    }

    private CardModels.CardView create() { return within(runner, SCOPE, command()); }

    private CardModels.CardView within(Actor actor, String scope, ApplicationFulfilment.ReservedCard command) {
        return applicationsGate.run(() -> service.createReservedWithinOperation(actor, scope, command))
            .block(Duration.ofSeconds(3));
    }

    private StockModels.DesignInventory inventory() {
        return cardsGate.run(() -> stock.inventory(design)).block(Duration.ofSeconds(3));
    }

    private ApplicationFulfilment.ReservedCard command() {
        return new ApplicationFulfilment.ReservedCard(APPLICATION, 1, REVISION);
    }

    private Card.ApplicationSource source() {
        return new Card.ApplicationSource(APPLICATION, application.getAllocations().getFirst().commandId(APPLICATION), 1);
    }

    private String cardId() { return RequestIdentity.name("application-card", SCOPE, source().commandId()); }

    private Card persist(Card value, long version) {
        var stored = copy(value, Card.class);
        stored.getMetadata().setVersion(version);
        cards.put(stored.getMetadata().getName(), stored);
        return copy(stored, Card.class);
    }

    private CardApplication application(CardApplication.Kind kind) {
        var hints = kind == CardApplication.Kind.EYEBALL ? List.<CardBuildTask.QsoHint>of()
            : qsos.values().stream().map(qso -> new CardBuildTask.QsoHint(qso.getMetadata().getName(),
                qso.getBusinessRevision(), "BI1ABC/P", "BG1ABC/QRP", "2026-11-10", "12:34:56", "CW", "20m", "14.050")).toList();
        var selections = kind == CardApplication.Kind.EYEBALL
            ? List.of(new CardApplication.Selection(null, null, null, DESIGN, "申请卡款", "v1"))
            : qsos.values().stream().map(qso -> new CardApplication.Selection(qso.getMetadata().getName(),
                qso.getBusinessRevision(), PublicQsoFields.from(qso.getSpec().fields()), DESIGN, "申请卡款", "v1")).toList();
        var value = new CardApplication();
        value.setMetadata(RequestIdentity.metadata(APPLICATION));
        value.setSpec(new CardApplication.Spec(SCOPE, kind, "BI1ABC/P", "BG1ABC/QRP", SUBMITTED, selections,
            new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("收件人", null, "PRIVATE_ADDRESS", "中国", null, null), null, null),
            "private@example.test", "来自申请的留言", "digest"));
        value.setState(CardApplication.State.APPROVED);
        value.setAllocations(List.of(new ApplicationAllocation(1, DESIGN, hints)));
        value.setFulfilment(new ApplicationFulfilment.Run(runner.username(), IDENTITY, SUBMITTED.plusSeconds(60),
            List.of(new ApplicationFulfilment.Design(DESIGN, REVISION)), ApplicationFulfilment.State.RUNNING, "session", null));
        return value;
    }

    private static Qso qso(String id) {
        var value = new Qso();
        value.setMetadata(RequestIdentity.metadata(id));
        value.getMetadata().setVersion(2L);
        value.setBusinessRevision(id + "-revision");
        value.setSpec(new Qso.Spec(SCOPE, "activity", new QsoFields(LocalDate.of(2026, 11, 10), "12:34:56",
            "BI1ABC/P", "BG1ABC/QRP", "CW", "20m", new BigDecimal("14.050"), null, null, "北京",
            "PRIVATE_QSO_ADDRESS", null, null, null, null, null, null, null, null, null, null, null),
            "operator", SUBMITTED, "operator", SUBMITTED));
        return value;
    }

    private static CallsignInstance instance(String id) {
        var value = new CallsignInstance();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new CallsignInstance.Spec("BI1ABC", "runner", "activity", true, false,
            "runner", IDENTITY, "runner", IDENTITY, IDENTITY, 0));
        return value;
    }

    private static <T> T copy(T value, Class<T> type) {
        try {
            var mapper = JsonUtils.mapper();
            return mapper.treeToValue(mapper.valueToTree(value), type);
        } catch (Exception error) {
            throw new IllegalStateException("Test storage JSON round trip failed", error);
        }
    }

    private static void assertStatus(int expected, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
