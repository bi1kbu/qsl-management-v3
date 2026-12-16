package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;
import static run.halo.app.extension.index.query.Queries.not;
import static run.halo.app.extension.index.query.Queries.or;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;

class CardRecordsQueryTest {
    final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    final CallsignService callsigns = mock(CallsignService.class);
    final CardService paper = mock(CardService.class);
    final EqslOperations gate = new EqslOperations(new QslMaintenance());
    final CardRecordsQuery query = new CardRecordsQuery(client, callsigns, paper, gate);
    final Actor actor = new Actor("operator", false, false, true);
    final EqslCard card = electronic("electronic", "scope", "qso", "BG1ABC");

    @BeforeEach void setup() {
        gate.indexesReady();
        when(callsigns.requireCardAccessible(any(), anyString())).thenReturn(Mono.just(mock(CallsignInstance.class)));
        var foreign = electronic("foreign", "other", "qso", "BG1DEF");
        when(client.listAll(eq(EqslCard.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(card, foreign));
        when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call -> {
            PageRequest page = call.getArgument(2);
            return Mono.just(new ListResult<>(page.getPageNumber(), page.getPageSize(), 1, List.of(card)));
        });
        when(client.listAll(eq(EqslSendAttempt.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(paper.recordProjection(eq(actor), eq("scope"), any(), eq(false), eq(false))).thenReturn(Mono.just(List.of()));
        when(paper.recordWindow(eq(actor), eq("scope"), any(), anyInt())).thenAnswer(call ->
            Mono.just(new CardModels.Cards(List.of(), 1, call.getArgument(3), 0)));
    }

    @Test void electronicIsScopedAndUnknownIsNotSent() {
        when(client.listAll(eq(EqslSendAttempt.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(attempt("unknown", "scope", EqslSendAttempt.State.UNKNOWN, 1),
                attempt("foreign", "other", EqslSendAttempt.State.ACCEPTED, 2)));
        var result = query.forQso(actor, "scope", "qso").block().items();
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().electronic().sent()).isFalse();
        assertThat(result.getFirst().electronic().lastAttempt()).isEqualTo(EqslSendAttempt.State.UNKNOWN);
        assertThat(result.getFirst().identity().calls()).containsExactly("BG1ABC");
        assertThat(query.forQso(actor, "scope", "different").block().items()).isEmpty();
    }

    @Test void laterFailureAndVoidingDoNotEraseEarlierAcceptance() {
        card.setVoided(true);
        when(client.listAll(eq(EqslSendAttempt.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(attempt("accepted", "scope", EqslSendAttempt.State.ACCEPTED, 1),
                attempt("failed", "scope", EqslSendAttempt.State.FAILED, 2)));
        var view = query.forQso(actor, "scope", "qso").block().items().getFirst();
        assertThat(view.electronic().sent()).isTrue();
        assertThat(view.electronic().voided()).isTrue();
        assertThat(view.electronic().lastAttempt()).isEqualTo(EqslSendAttempt.State.FAILED);
        assertThat(view.electronic().acceptedAt()).isEqualTo(Instant.EPOCH.plusSeconds(1));
    }

    @Test void unsentPageExcludesOnlyAcceptedCardsFromItsOwnInstanceBeforePagination() {
        when(client.listAll(eq(EqslSendAttempt.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(attempt("accepted", "scope", EqslSendAttempt.State.ACCEPTED, 1),
                attempt("later-failure", "scope", EqslSendAttempt.State.FAILED, 2),
                attempt("foreign", "other", EqslSendAttempt.State.ACCEPTED, 3)));
        when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call -> {
            PageRequest page = call.getArgument(2);
            assertThat(page.getPageNumber()).isEqualTo(2);
            assertThat(call.<ListOptions>getArgument(1).getFieldSelector().query()).isEqualTo(ListOptions.builder()
                .andQuery(equal("spec.callsignId", "scope"))
                .andQuery(not(in("metadata.name", List.<Object>of("electronic")))).build().getFieldSelector().query());
            return Mono.just(new ListResult<>(2, 1, 2, List.of(timed("unsent", 1))));
        });
        var result = query.listUnsent(actor, "scope", CardQuery.page(2, 1)).block();
        assertThat(result.total()).isEqualTo(2);
        assertThat(result.items()).extracting(CardRecordsQueryTest::recordId).containsExactly("unsent");
    }

    @Test void keywordIsCaseInsensitiveAndPhysicalOnlyFiltersDoNotInventElectronicStates() {
        var search = CardQuery.of(null, null, null, null, 1, 20, "QSL", null, "bg1");
        assertThat(query.list(actor, "scope", search, null, false, false).block().total()).isEqualTo(1);
        var released = CardQuery.of(null, null, "false", null, 1, 20);
        assertThat(query.list(actor, "scope", released, CardRecordsQuery.Form.ELECTRONIC, false, false).block().total()).isZero();
        var postal = CardQuery.of(null, null, null, "DISPATCHED", 1, 20);
        assertThat(query.list(actor, "scope", postal, CardRecordsQuery.Form.ELECTRONIC, false, false).block().total()).isZero();
        assertThat(query.list(actor, "scope", CardQuery.page(2, 1), null, false, false).block().items()).isEmpty();
        assertThat(query.list(actor, "scope", CardQuery.page(2, 1), null, false, false).block().total()).isEqualTo(1);
    }

    @Test void paperOnlyKeepsExistingPagedQueryAndDoesNotReadElectronicRecords() {
        var filter = CardQuery.page(3, 20);
        when(paper.list(actor, "scope", filter)).thenReturn(Mono.just(new CardModels.Cards(List.of(), 3, 20, 40)));
        assertThat(query.list(actor, "scope", filter, CardRecordsQuery.Form.PAPER, false, false).block().total()).isEqualTo(40);
        verifyNoInteractions(client);
    }

    @Test void mergedPageUsesBoundedPrefixesExactTotalsAndOnlyVisibleElectronicHistory() {
        var filter = CardQuery.page(2, 2);
        var paperCards = List.of(paperCard("p-7", 7), paperCard("p-5", 5), paperCard("p-3", 3), paperCard("p-1", 1));
        var electronicCards = List.of(timed("e-8", 8), timed("e-6", 6), timed("e-4", 4), timed("e-2", 2));
        when(paper.recordWindow(actor, "scope", filter, 4)).thenReturn(Mono.just(new CardModels.Cards(paperCards, 1, 4, 100)));
        when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call -> {
            PageRequest page = call.getArgument(2);
            assertThat(page.getPageNumber()).isEqualTo(1); assertThat(page.getPageSize()).isEqualTo(4);
            assertThat(page.getSort()).isEqualTo(Sort.by(Sort.Order.desc("recordCreatedAt"), Sort.Order.asc("metadata.name")));
            assertThat(call.<ListOptions>getArgument(1).getFieldSelector().query()).isEqualTo(
                ListOptions.builder().andQuery(equal("spec.callsignId", "scope")).build().getFieldSelector().query());
            return Mono.just(new ListResult<>(1, 4, 200, electronicCards));
        });
        var histories = new ArrayList<ListOptions>();
        when(client.listAll(eq(EqslSendAttempt.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            histories.add(call.getArgument(1)); return Flux.empty();
        });
        var result = query.list(actor, "scope", filter, null, false, false).block();
        assertThat(result.total()).isEqualTo(300);
        assertThat(result.items()).extracting(CardRecordsQueryTest::recordId).containsExactly("e-6", "p-5");
        assertThat(histories).hasSize(1);
        assertThat(histories.getFirst().getFieldSelector().query()).isEqualTo(ListOptions.builder()
            .andQuery(equal("spec.callsignId", "scope")).andQuery(equal("spec.cardId", "e-6")).build().getFieldSelector().query());
        verify(client, never()).listAll(eq(EqslCard.class), any(), any());
        verify(paper, never()).recordProjection(any(), any(), any(), anyBoolean(), anyBoolean());
    }

    @Test void businessTimeAndIdBreakTiesWithUnknownDatesLast() {
        var paperCards = List.of(paperCard("z-unknown", null), paperCard("a-same", 1));
        var electronicCards = List.of(timed("c-unknown", null), timed("b-same", 1));
        when(paper.recordWindow(eq(actor), eq("scope"), any(), eq(4)))
            .thenReturn(Mono.just(new CardModels.Cards(paperCards, 1, 4, 2)));
        when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 4, 2, electronicCards)));
        assertThat(query.list(actor, "scope", CardQuery.page(1, 4), null, false, false).block().items())
            .extracting(CardRecordsQueryTest::recordId).containsExactly("a-same", "b-same", "c-unknown", "z-unknown");
    }

    @Test void keywordIsAppliedByElectronicIndexBeforeWindowAndCount() {
        var filter = CardQuery.of(null, null, null, null, 2, 1, "QSL", null, "bg1abc/mm");
        when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call -> {
            var expected = ListOptions.builder().andQuery(equal("spec.callsignId", "scope"))
                .andQuery(or(contains("metadata.name", "bg1abc/mm"), contains("snapshotCallSubjectSearch", "BG1ABC"))).build();
            assertThat(call.<ListOptions>getArgument(1).getFieldSelector().query()).isEqualTo(expected.getFieldSelector().query());
            return Mono.just(new ListResult<>(1, 2, 101, List.of(card)));
        });
        var result = query.list(actor, "scope", filter, CardRecordsQuery.Form.ELECTRONIC, false, false).block();
        assertThat(result.total()).isEqualTo(101); assertThat(result.items()).isEmpty();
        verify(client, never()).listAll(eq(EqslSendAttempt.class), any(), any());
        verifyNoInteractions(paper);
        assertThat(CardRecordsQuery.snapshotCallSubjectSearch(card)).isEqualTo("BG1ABC\0BI1KBU");
    }

    @Test void pendingElectronicSearchUsesConfirmedSnapshotSubjectsAndKeepsStoredCallForDisplay() {
        var complex = electronic("complex", "scope", "qso-complex", "F/BG1ABC/P");
        when(complex.getCurrentSnapshot().qso().data().callSubject()).thenReturn("BG1ABC");
        when(complex.getCurrentSnapshot().qso().data().stationCallsign()).thenReturn("BI1KBU/MM");
        complex.setPendingAudit(new com.bi1kbu.qsl.audit.AuditEvent("audit", Instant.EPOCH, "actor", "scope",
            "EqslCard", "complex", "CREATE", List.of()));
        var expected = ListOptions.builder().andQuery(equal("spec.callsignId", "scope"))
            .andQuery(or(contains("metadata.name", "bg1abc/p"), contains("snapshotCallSubjectSearch", "BG1ABC"))).build();
        when(client.listAll(eq(EqslCard.class), eq(expected), any(Sort.class))).thenReturn(Flux.just(complex));
        var filter = CardQuery.of(null, null, null, null, 1, 20, null, null, "bg1abc/p");

        var result = query.list(actor, "scope", filter, CardRecordsQuery.Form.ELECTRONIC, false, true).block();

        assertThat(CardRecordsQuery.snapshotCallSubjectSearch(complex)).isEqualTo("BG1ABC\0BI1KBU");
        assertThat(result.total()).isEqualTo(1);
        assertThat(result.items()).singleElement().satisfies(value ->
            assertThat(((CardRecordsQuery.ElectronicRecord) value).identity().calls()).containsExactly("F/BG1ABC/P"));
    }

    @Test void pendingFallbackIncludesPendingAttemptAndKeepsAccurateFilteredCount() {
        when(paper.recordProjection(eq(actor), eq("scope"), any(), eq(false), eq(true))).thenReturn(Mono.just(List.of()));
        var pending = attempt("pending", "scope", EqslSendAttempt.State.FAILED, 1);
        pending.setPendingAudit(new com.bi1kbu.qsl.audit.AuditEvent("event", Instant.EPOCH, "actor", "scope", "EqslSendAttempt", "pending", "RESULT", List.of()));
        when(client.listAll(eq(EqslSendAttempt.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.just(pending));
        var result = query.list(actor, "scope", CardQuery.page(2, 1), null, false, true).block();
        assertThat(result.items()).isEmpty(); assertThat(result.total()).isEqualTo(1);
        verify(client, never()).listBy(eq(EqslCard.class), any(), any());
        verify(paper, never()).recordWindow(any(), any(), any(), anyInt());
    }

    @Test void windowFailureAndRevocationBeforeReturnDoNotBecomeEmptySuccessfulPages() {
        var failure = new IllegalStateException("index unavailable");
        when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class))).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> query.list(actor, "scope", CardQuery.page(1, 20), null, false, false).block()).isSameAs(failure);
        when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 20, 1, List.of(card))));
        when(client.listAll(eq(EqslSendAttempt.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.defer(() -> {
            when(callsigns.requireCardAccessible(actor, "scope"))
                .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
            return Flux.empty();
        }));
        assertThatThrownBy(() -> query.list(actor, "scope", CardQuery.page(1, 20), null, false, false).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(403));
    }

    @Test void oversizedWindowCannotOverflowIntoAFalseFirstPage() {
        when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call -> {
            PageRequest page = call.getArgument(2);
            assertThat(page.getPageSize()).isEqualTo(1000);
            return Mono.just(new ListResult<>(1, page.getPageSize(), 1, List.of(card)));
        });
        var result = query.list(actor, "scope", CardQuery.page(Integer.MAX_VALUE, 100), null, false, false).block();
        assertThat(result.items()).isEmpty(); assertThat(result.total()).isEqualTo(1);
        verify(paper).recordWindow(eq(actor), eq("scope"), any(), eq(Integer.MAX_VALUE));
        verify(client, never()).listAll(eq(EqslSendAttempt.class), any(), any());
    }

    @Test void pageFiftyOneReadsBeyondHalosThousandItemPageLimit() {
        var values = new ArrayList<EqslCard>();
        for (int number = 0; number < 1200; number++) {
            var value = new EqslCard(); value.setMetadata(RequestIdentity.metadata("electronic-" + number));
            value.setSpec(new EqslCard.Spec("scope", "qso", "actor", Instant.EPOCH.plusSeconds(2000 - number)));
            value.setCurrentSnapshot(card.getCurrentSnapshot()); values.add(value);
        }
        var requests = new ArrayList<PageRequest>();
        when(client.listBy(eq(EqslCard.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call -> {
            PageRequest page = call.getArgument(2); requests.add(page);
            // Use Halo's actual clamped request, rather than assuming the requested size survives.
            int from = (page.getPageNumber() - 1) * page.getPageSize();
            int to = Math.min(from + page.getPageSize(), values.size());
            return Mono.just(new ListResult<>(page.getPageNumber(), page.getPageSize(), values.size(), values.subList(from, to)));
        });
        var result = query.list(actor, "scope", CardQuery.page(51, 20), CardRecordsQuery.Form.ELECTRONIC, false, false).block();
        assertThat(result.total()).isEqualTo(1200); assertThat(result.items()).hasSize(20);
        assertThat(recordId(result.items().getFirst())).isEqualTo("electronic-1000");
        assertThat(recordId(result.items().getLast())).isEqualTo("electronic-1019");
        assertThat(requests).extracting(PageRequest::getPageNumber).containsExactly(1, 2);
        assertThat(requests).extracting(PageRequest::getPageSize).containsOnly(1000);
        verify(client, times(20)).listAll(eq(EqslSendAttempt.class), any(), any());
    }

    @Test void revokedAccessAndDatabaseFailureRemainErrors() {
        when(callsigns.requireCardAccessible(actor, "scope")).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertThatThrownBy(() -> query.forQso(actor, "scope", "qso").block()).isInstanceOf(ResponseStatusException.class);
        when(callsigns.requireCardAccessible(actor, "scope")).thenReturn(Mono.just(mock(CallsignInstance.class)));
        var error = new IllegalStateException("unavailable");
        when(client.listAll(eq(EqslSendAttempt.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.error(error));
        assertThatThrownBy(() -> query.forQso(actor, "scope", "qso").block()).isSameAs(error);
    }

    @Test void exportKeepsWholeFilterAcrossPagesAndTheOriginalSnapshotImage() {
        var data = card.getCurrentSnapshot();
        var png = new EqslCard.Png(new CardImage("png", "/files/card.png"), "digest", 10);
        card.setCurrentSnapshot(new EqslCard.Snapshot(data.snapshotId(), data.requestDigest(), data.qso(), data.template(), png,
            data.createdBy(), data.createdAt()));
        var result = query.exportRecords(actor, "scope", CardQuery.page(9, 1), CardRecordsQuery.Form.ELECTRONIC,
            false, false, false).block();
        assertThat(result).hasSize(1);
        var exported = (CardExportRecord.Electronic) result.getFirst();
        assertThat(exported.summary().cardId()).isEqualTo("electronic");
        assertThat(exported.image()).isSameAs(png);
        verify(client, never()).listBy(eq(EqslCard.class), any(), any());
    }

    @Test void exportUnsentUsesAcceptedHistoryAndDoesNotTreatUnknownAsAccepted() {
        when(client.listAll(eq(EqslSendAttempt.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(attempt("unknown", "scope", EqslSendAttempt.State.UNKNOWN, 1)));
        assertThat(query.exportRecords(actor, "scope", CardQuery.page(1, 20), CardRecordsQuery.Form.ELECTRONIC,
            false, false, true).block()).hasSize(1);
        when(client.listAll(eq(EqslSendAttempt.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(attempt("accepted", "scope", EqslSendAttempt.State.ACCEPTED, 1),
                attempt("failed", "scope", EqslSendAttempt.State.FAILED, 2)));
        assertThatThrownBy(() -> query.exportRecords(actor, "scope", CardQuery.page(1, 20), CardRecordsQuery.Form.ELECTRONIC,
            false, false, true).block()).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }

    @Test void exportLimitsTheWholeCombinedSelectionInsteadOfEachSourceOrPage() {
        var summaries = java.util.stream.IntStream.range(0, 5000)
            .mapToObj(index -> new CardExportRecord.Paper(paperCard("paper-" + index, 1), List.of(), List.of(), null, null, List.of())).toList();
        when(paper.recordExportProjection(eq(actor), eq("scope"), any(), eq(false), eq(false), eq(5001L)))
            .thenReturn(Mono.just(summaries));
        assertThat(query.exportRecords(actor, "scope", CardQuery.page(1, 20), CardRecordsQuery.Form.PAPER,
            false, false, false).block()).hasSize(5000);
        assertThatThrownBy(() -> query.exportRecords(actor, "scope", CardQuery.page(1, 20), null,
            false, false, false).block()).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }

    @Test void electronicExportStopsAtOneBeyondTheLimitAndFailsRatherThanTruncating() {
        var seen = new java.util.concurrent.atomic.AtomicInteger();
        when(client.listAll(eq(EqslCard.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.range(0, 6000).map(index -> card).doOnNext(value -> seen.incrementAndGet()));
        assertThatThrownBy(() -> query.exportRecords(actor, "scope", CardQuery.page(1, 20), CardRecordsQuery.Form.ELECTRONIC,
            false, false, false).block()).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
        assertThat(seen.get()).isEqualTo(5001);
    }

    @Test void exportPreservesDeletedAndPendingPrecedenceAndRejectsInvalidUnsentCombinations() {
        var filter = CardQuery.page(1, 100);
        when(paper.recordExportProjection(actor, "scope", filter, true, false, 5001L))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertThatThrownBy(() -> query.exportRecords(actor, "scope", filter, CardRecordsQuery.Form.PAPER,
            true, true, false).block()).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(403));
        assertThatThrownBy(() -> query.exportRecords(actor, "scope", filter, CardRecordsQuery.Form.PAPER,
            false, false, true).block()).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }

    private static EqslCard electronic(String id, String scope, String qsoId, String call) {
        var card = new EqslCard(); card.setMetadata(RequestIdentity.metadata(id));
        card.setSpec(new EqslCard.Spec(scope, qsoId, "actor", Instant.EPOCH));
        var data = mock(ApiModels.QsoView.class);
        when(data.call()).thenReturn(call); when(data.stationCallsign()).thenReturn("BI1KBU");
        card.setCurrentSnapshot(new EqslCard.Snapshot("snapshot", "digest", new EqslCard.QsoSnapshot(qsoId, "revision", data),
            new EqslTemplate.Snapshot("template", "rev", "模板", null, null), null, "actor", Instant.EPOCH));
        return card;
    }
    private static EqslCard timed(String id, Integer seconds) {
        var card = electronic(id, "scope", "qso-" + id, "BG1ABC");
        card.setSpec(new EqslCard.Spec("scope", "qso-" + id, "actor", seconds == null ? null : Instant.EPOCH.plusSeconds(seconds)));
        card.getMetadata().setCreationTimestamp(Instant.EPOCH.plusSeconds(1000));
        return card;
    }
    private static CardModels.CardListItem paperCard(String id, Integer seconds) {
        var card = new Card(); card.setMetadata(RequestIdentity.metadata(id));
        card.setSpec(new Card.Spec("scope", "design", "卡款", List.of(), Card.Stage.MADE, false, false,
            null, null, "actor", seconds == null ? null : Instant.EPOCH.plusSeconds(seconds), "actor", Instant.EPOCH));
        return CardModels.CardListItem.from(card, CardQuery.Delivery.UNPACKED);
    }
    private static String recordId(Object value) {
        return value instanceof CardRecordsQuery.ElectronicRecord electronic ? electronic.cardId() : ((CardModels.CardListItem) value).cardId();
    }
    private EqslSendAttempt attempt(String id, String scope, EqslSendAttempt.State state, int seconds) {
        var attempt = new EqslSendAttempt(); attempt.setMetadata(RequestIdentity.metadata(id));
        attempt.setSpec(new EqslSendAttempt.Spec(scope, "electronic", "task", 0, card.getCurrentSnapshot(), null,
            "private@example.test", "subject", "private body", "sender@example.test", "sender", "operator", Instant.EPOCH.plusSeconds(seconds)));
        attempt.setState(state);
        if (state == EqslSendAttempt.State.ACCEPTED) { attempt.setAcceptedAt(Instant.EPOCH.plusSeconds(seconds)); }
        return attempt;
    }
}
