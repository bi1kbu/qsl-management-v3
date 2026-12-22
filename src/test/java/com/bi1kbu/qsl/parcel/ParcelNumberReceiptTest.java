package com.bi1kbu.qsl.parcel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardOperations;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ParcelNumberReceiptTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");
    private static final String NUMBER = "2a5e4873-a747-4655-a2bb-37e6cfcf7b21";
    private static final String OTHER = "fc7e53d0-cb70-4fa3-8e65-99e359cb551d";
    private static final String TOKEN = "t".repeat(43);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardOperations operations = new CardOperations(new QslMaintenance());
    private final ParcelService service = new ParcelService(client, mock(CallsignService.class), operations, audit,
        new CardPacking(client), (actor, event) -> Mono.empty());
    private final Map<String, Parcel> parcels = new HashMap<>();
    private final Map<String, CallsignInstance> instances = new HashMap<>();
    private final List<AuditEvent> events = new ArrayList<>();
    private int updates;
    private boolean missingCard;

    @BeforeEach
    void setup() {
        operations.indexesReady();
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata("a"));
        instance.setSpec(new CallsignInstance.Spec("BI1AAA", "private-owner", "private-activity", true, false,
            "private-actor", NOW, "private-actor", NOW, NOW, 1));
        instances.put("a", instance);
        var parcel = new Parcel();
        parcel.setMetadata(RequestIdentity.metadata("physical-parcel"));
        parcel.getMetadata().setVersion(1L);
        parcel.setSpec(new Parcel.Spec(new Parcel.Contact("private-recipient", null, "private-address", null, null, null, null),
            "private-digest", List.of(
                new Parcel.ConfirmationGroup(NUMBER, "a", "BI1AAA", "BG4ABC", List.of("card-a"), TOKEN, null),
                new Parcel.ConfirmationGroup(OTHER, "b", "BI1BBB", "BG4ABC", List.of("card-b"), "u".repeat(43), null)),
            new Parcel.Dispatch("普通信函", "private-tracking", "private-actor", NOW), "private-actor", NOW, "private-actor", NOW));
        parcels.put("physical-parcel", parcel);
        when(client.fetch(eq(Parcel.class), anyString())).thenAnswer(call -> Mono.defer(() ->
            Mono.justOrEmpty(parcels.get(call.getArgument(1))).map(ParcelNumberReceiptTest::copy)));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call ->
            Flux.defer(() -> Flux.fromIterable(parcels.values()).filter(value -> value.getSpec().groups().stream()
                .anyMatch(group -> call.<ListOptions>getArgument(1).equals(ListOptions.builder()
                    .andQuery(equal("confirmationGroupIds", group.groupId())).build()))).map(ParcelNumberReceiptTest::copy)));
        when(client.fetch(eq(CallsignInstance.class), anyString())).thenAnswer(call ->
            Mono.defer(() -> Mono.justOrEmpty(instances.get(call.getArgument(1)))));
        when(client.fetch(eq(Card.class), anyString())).thenAnswer(call -> Mono.defer(() -> {
            if (missingCard) { return Mono.empty(); }
            var card = new Card();
            String id = call.getArgument(1);
            card.setMetadata(RequestIdentity.metadata(id));
            card.setSpec(new Card.Spec(id.equals("card-a") ? "a" : "b", "private-design", "卡款", List.of(),
                Card.Stage.MADE, false, false, null, null, "private-actor", NOW, "private-actor", NOW));
            return Mono.just(card);
        }));
        when(client.update(any(Parcel.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            Parcel changed = copy(call.getArgument(0));
            changed.getMetadata().setVersion(changed.getMetadata().getVersion() + 1);
            parcels.put(changed.getMetadata().getName(), changed);
            updates++;
            return copy(changed);
        }));
        successfulAudit();
    }

    @Test
    void normalizedCallAndNumberReadOnlyTheExactMixedParcelGroup() {
        var result = service.lookup(new ParcelModels.PublicNumberAccess("a", " bg4abc/P ", " " + NUMBER.toUpperCase() + " ", null)).block();
        assertThat(result.senderCallsign()).isEqualTo("BI1AAA");
        assertThat(result.recipientCallsign()).isEqualTo("BG4ABC");
        assertThat(result.cards()).extracting(ParcelModels.PublicCard::cardId).containsExactly("card-a");
        assertThat(JSON.valueToTree(result).toString())
            .doesNotContain(TOKEN, "private-", "BI1BBB", "card-b", "physical-parcel");
        assertThat(updates).isZero();
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.callsignId()).isEqualTo("a");
            assertThat(event.actor()).isEqualTo("receipt-number:" + NUMBER);
        });
    }

    @Test
    void numberAndTokenConfirmationShareOneFactWithoutChangingItsOriginalMethodOrTime() {
        var result = service.confirmByNumber(access("ALL_RECEIVED")).block();
        assertThat(receipt().method()).isEqualTo("NUMBER");
        assertThat(service.confirmByNumber(access("ALL_RECEIVED")).block()).isEqualTo(result);
        assertThat(service.confirm(token("ALL_RECEIVED")).block()).isEqualTo(result);
        assertThat(service.publicView(token(null)).block()).isEqualTo(result);
        assertThat(receipt().method()).isEqualTo("NUMBER");
        assertThat(events.stream().filter(event -> event.action().equals("CONFIRM_RECEIPT")).toList())
            .singleElement().satisfies(event -> assertThat(event.changes())
                .contains(new AuditEvent.Change("receipt.method", null, "NUMBER")));
        assertThat(parcels.get("physical-parcel").getSpec().groups().get(1).receipt()).isNull();
    }

    @Test
    void aPriorTokenConfirmationRemainsLinkWhenRepeatedByNumber() {
        var result = service.confirm(token("ALL_RECEIVED")).block();
        assertThat(service.confirmByNumber(access("ALL_RECEIVED")).block()).isEqualTo(result);
        assertThat(receipt().method()).isEqualTo("LINK");
        assertThat(events.stream().filter(event -> event.action().equals("CONFIRM_RECEIPT")).count()).isEqualTo(1);
    }

    @Test
    void aBlockedInstanceStillAllowsBothMethodsToContinueExistingCards() {
        var instance = instances.get("a");
        var s = instance.getSpec();
        instance.setSpec(new CallsignInstance.Spec(s.callsign(), s.ownerUsername(), s.defaultActivityId(), true, true,
            s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(), s.ownerAccountCreatedAt(), s.grantGeneration()));
        assertThat(service.lookup(access(null)).block().confirmedAt()).isNull();
        assertThat(service.confirmByNumber(access("ALL_RECEIVED")).block().confirmedAt()).isNotNull();
        assertThat(service.confirm(token("ALL_RECEIVED")).block().confirmedAt()).isEqualTo(receipt().at());
    }

    @Test
    void wrongScopeRecipientOrValidUnknownNumberNeverReadsOrConfirmsAnotherGroup() {
        for (var input : List.of(new ParcelModels.PublicNumberAccess("b", "BG4ABC", NUMBER, "ALL_RECEIVED"),
            new ParcelModels.PublicNumberAccess("a", "BG4XYZ", NUMBER, "ALL_RECEIVED"),
            new ParcelModels.PublicNumberAccess("a", "BG4ABC", "00000000-0000-4000-8000-000000000000", "ALL_RECEIVED"))) {
            status(404, () -> service.lookup(input).block());
            status(404, () -> service.confirmByNumber(input).block());
        }
        assertThat(updates).isZero();
        assertThat(events).isEmpty();
    }

    @Test
    void requiredInputsAndExplicitAcknowledgementAreCheckedWithoutDefaulting() {
        status(400, () -> service.lookup(null).block());
        for (var input : List.of(new ParcelModels.PublicNumberAccess(" ", "BG4ABC", NUMBER, null),
            new ParcelModels.PublicNumberAccess("a", " ", NUMBER, null),
            new ParcelModels.PublicNumberAccess("a", "BG4ABC", "physical-parcel", null),
            new ParcelModels.PublicNumberAccess("a", "BG4ABC", "1-1-1-1-1", null))) {
            status(400, () -> service.lookup(input).block());
        }
        status(400, () -> service.confirmByNumber(access(null)).block());
        status(400, () -> service.confirmByNumber(access("YES")).block());
        assertThat(updates).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"unready", "missing-instance", "deleted-instance", "unmailed", "deleted-parcel", "empty-group", "duplicate-group", "duplicate-index", "pending"})
    void unavailableAndAmbiguousRecordsFailClosedBeforeAnyConfirmation(String state) {
        var parcel = parcels.get("physical-parcel");
        var s = parcel.getSpec();
        if (state.equals("unready")) {
            var instance = instances.get("a");
            var old = instance.getSpec();
            instance.setSpec(new CallsignInstance.Spec(old.callsign(), old.ownerUsername(), old.defaultActivityId(), false, false,
                old.createdBy(), old.createdAt(), old.updatedBy(), old.updatedAt(), old.ownerAccountCreatedAt(), old.grantGeneration()));
        }
        if (state.equals("missing-instance")) { instances.remove("a"); }
        if (state.equals("deleted-instance")) { instances.get("a").getMetadata().setDeletionTimestamp(NOW); }
        if (state.equals("deleted-parcel")) { parcel.getMetadata().setDeletionTimestamp(NOW); }
        if (state.equals("unmailed")) { parcel.setSpec(new Parcel.Spec(s.contact(), s.creationDigest(), s.groups(), null,
            s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt())); }
        if (state.equals("empty-group")) { parcel.setSpec(s.returned("card-a", "actor", NOW)); }
        if (state.equals("duplicate-group")) { parcel.setSpec(new Parcel.Spec(s.contact(), s.creationDigest(),
            List.of(s.groups().getFirst(), s.groups().getFirst()), s.dispatch(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt())); }
        if (state.equals("duplicate-index")) {
            var duplicate = copy(parcel); duplicate.getMetadata().setName("duplicate"); parcels.put("duplicate", duplicate);
        }
        if (state.equals("pending")) { parcel.setPendingAudit(new AuditEvent("pending", NOW, "private", "a", "Parcel", "physical-parcel", "DISPATCH", List.of())); }
        status(404, () -> service.lookup(access(null)).block());
        status(404, () -> service.confirmByNumber(access("ALL_RECEIVED")).block());
        assertThat(updates).isZero();
        assertThat(events).isEmpty();
    }

    @Test
    void confirmRechecksInstanceAndCardAfterAnEarlierSuccessfulLookup() {
        service.lookup(access(null)).block();
        missingCard = true;
        status(404, () -> service.confirmByNumber(access("ALL_RECEIVED")).block());
        assertThat(receipt()).isNull();
        assertThat(updates).isZero();
        missingCard = false;
        instances.remove("a");
        status(404, () -> service.confirmByNumber(access("ALL_RECEIVED")).block());
        assertThat(updates).isZero();
    }

    @Test
    void numberConfirmationAuditRecoveryKeepsItsFirstMethodAndTimestampEvenWhenRetriedByToken() {
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit failure")));
        status(503, () -> service.confirmByNumber(access("ALL_RECEIVED")).block());
        var first = receipt();
        assertThat(first.method()).isEqualTo("NUMBER");
        status(404, () -> service.lookup(access(null)).block());
        successfulAudit();
        assertThat(service.confirm(token("ALL_RECEIVED")).block().confirmedAt()).isEqualTo(first.at());
        assertThat(receipt()).isEqualTo(first);
        assertThat(parcels.get("physical-parcel").getPendingAudit()).isNull();
    }

    @Test
    void indexFailureDoesNotFallBackToScanningOrToTokenAccess() {
        var failure = new IllegalStateException("index unavailable");
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.error(failure));
        assertThatThrownBy(() -> service.lookup(access(null)).block()).isSameAs(failure);
        assertThat(updates).isZero();
        assertThat(events).isEmpty();
    }

    @Test
    void tokenConfirmationAuditCanBeRecoveredByNumberWithoutRelabelingTheFact() {
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit failure")));
        status(503, () -> service.confirm(token("ALL_RECEIVED")).block());
        var first = receipt();
        successfulAudit();
        assertThat(service.confirmByNumber(access("ALL_RECEIVED")).block().confirmedAt()).isEqualTo(first.at());
        assertThat(receipt().method()).isEqualTo("LINK");
        assertThat(parcels.get("physical-parcel").getPendingAudit()).isNull();
    }

    @Test
    void concurrentNumberAndTokenConfirmationsRecordOneSharedFact() {
        var results = Mono.zip(service.confirmByNumber(access("ALL_RECEIVED")).subscribeOn(Schedulers.parallel()),
            service.confirm(token("ALL_RECEIVED")).subscribeOn(Schedulers.parallel())).block(Duration.ofSeconds(3));
        assertThat(results.getT1()).isEqualTo(results.getT2());
        assertThat(receipt().method()).isIn("NUMBER", "LINK");
        assertThat(events.stream().filter(event -> event.action().equals("CONFIRM_RECEIPT")).count()).isEqualTo(1);
    }

    @Test
    void aMissingLatestObjectCannotBeConfirmedFromAnIndexCandidate() {
        when(client.fetch(Parcel.class, "physical-parcel")).thenReturn(Mono.empty());
        status(404, () -> service.lookup(access(null)).block());
        status(404, () -> service.confirmByNumber(access("ALL_RECEIVED")).block());
        assertThat(updates).isZero();
        assertThat(events).isEmpty();
    }

    @Test
    void numberAccessDoesNotTrustIndexesBeforeTheyAreReady() {
        operations.indexesStopped();
        status(503, () -> service.lookup(access(null)).block());
        status(503, () -> service.confirmByNumber(access("ALL_RECEIVED")).block());
        assertThat(updates).isZero();
        assertThat(events).isEmpty();
    }

    private ParcelModels.PublicNumberAccess access(String acknowledgement) {
        return new ParcelModels.PublicNumberAccess("a", "BG4ABC", NUMBER, acknowledgement);
    }
    private ParcelModels.PublicAccess token(String acknowledgement) {
        return new ParcelModels.PublicAccess("physical-parcel", NUMBER, TOKEN, acknowledgement);
    }
    private Parcel.Receipt receipt() { return parcels.get("physical-parcel").getSpec().groups().getFirst().receipt(); }
    private void successfulAudit() {
        when(audit.append(any())).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            if (events.stream().noneMatch(old -> old.id().equals(event.id()))) { events.add(event); }
        }));
    }
    private static Parcel copy(Parcel value) {
        return JSON.treeToValue(JSON.valueToTree(value), Parcel.class);
    }
    private static void status(int code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(code));
    }
}
