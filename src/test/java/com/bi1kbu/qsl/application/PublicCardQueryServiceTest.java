package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.CardQuery.Delivery;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.received.ReceivedFields;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedOperations;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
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
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class PublicCardQueryServiceTest {
    private static final String SCOPE = "station-a";
    private static final String SUBJECT = "JA1ABC";
    private static final String CALL = SUBJECT + "/P";
    private static final Instant NOW = Instant.parse("2026-11-09T23:30:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ApplicationSiteSettingsService site = mock(ApplicationSiteSettingsService.class);
    private final ApplicationSettingsService settings = mock(ApplicationSettingsService.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final CardOperations cards = new CardOperations(maintenance);
    private final CallsignOperations callsigns = new CallsignOperations(maintenance);
    private final QsoOperations qsos = new QsoOperations(maintenance);
    private final ReceivedOperations received = new ReceivedOperations(maintenance);
    private final ApplicationOperations applications = new ApplicationOperations(maintenance, cards);
    private final PublicCardQueryService service = new PublicCardQueryService(client, applications, site, settings,
        callsigns, qsos, received);

    @BeforeEach
    void openInstance() {
        cards.indexesReady();
        callsigns.indexesReady();
        qsos.indexesReady();
        received.indexesReady();
        applications.indexesReady();
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata(SCOPE));
        instance.setSpec(new CallsignInstance.Spec("BI1ABC", "PRIVATE_OWNER", null,
            true, false, "PRIVATE_CREATOR", NOW, null, null, null, 0));
        when(site.resolveWithinOperation(null)).thenReturn(Mono.just(SCOPE));
        when(settings.requireQueryOpenWithinOperation(SCOPE)).thenReturn(Mono.just(instance));
    }

    @Test
    void subjectPagesPublishRawLogFieldsAndIndependentSendReceiptAndReceivedFacts() {
        var signed = card("signed", Card.Type.QSL, fields("F/JA1ABC/P", SUBJECT));
        var mailed = card("mailed", Card.Type.EYEBALL_OFFLINE, fields(SUBJECT + "/MM"));
        var handover = card("handover", Card.Type.EYEBALL_ONLINE);
        handover.setHandover(new Card.Handover(Card.HandoverStatus.HANDED_OVER, "2026-11-10", "09:00",
            "PRIVATE_ACTOR", NOW));
        var returned = card("returned", Card.Type.QSL);
        var unknown = card("unknown", Card.Type.EYEBALL_OFFLINE);
        unknown.getMetadata().setCreationTimestamp(NOW);
        var pending = card("pending", Card.Type.QSL);
        pending.setPendingAudit(audit("pending"));
        signed.setReceivedLinks(List.of(link("received-a"), link("received-b")));
        mailed.setReceivedLinks(List.of(link("received-a"), link("received-b")));
        returned.setReceivedLinks(List.of(link("hidden"), link("other-callsign"), link("other-kind")));
        unknown.setReceivedLinks(List.of(link("received-pending")));

        var simple = qso(SCOPE, CALL);
        var complex = qso(SCOPE, fields("F/JA1ABC/P", SUBJECT));
        complex.getMetadata().setName("PRIVATE_COMPLEX_QSO");
        qsoPage(21, List.of(simple, complex));
        cardPage(17, List.of(signed, mailed, handover, returned, unknown, pending));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenAnswer(invocation -> {
            assertQuery(invocation.getArgument(1), ListOptions.builder().andQuery(equal("callsignIds", SCOPE))
                .andQuery(in("allCardIds", List.of("handover", "mailed", "pending", "returned", "signed", "unknown"))).build());
            return Flux.fromIterable(parcels());
        });
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class))).thenAnswer(invocation -> {
            assertQuery(invocation.getArgument(1), receivedOptions()
                .andQuery(in("metadata.name", List.of("hidden", "other-callsign", "other-kind", "received-a", "received-b",
                    "received-pending"))).build());
            var pendingReceipt = receivedItem("received-pending", ReceivedItem.Kind.QSL);
            pendingReceipt.setPendingAudit(audit("received-pending"));
            return Flux.just(receivedItem("received-a", ReceivedItem.Kind.QSL, SUBJECT),
                receivedItem("received-b", ReceivedItem.Kind.EYEBALL, SUBJECT + "/AM"),
                receivedItem("other-callsign", ReceivedItem.Kind.QSL, "JA1ABCD/P"), pendingReceipt);
        });

        var result = service.records(SCOPE, " ja1abc/p ", 2, 3, 10).block();

        assertThat(result.call()).isEqualTo(SUBJECT);
        assertThat(result.qsos().page()).isEqualTo(2);
        assertThat(result.qsos().total()).isEqualTo(21);
        assertThat(result.qsos().items()).extracting(item -> item.fields().call()).containsExactly(CALL, "F/JA1ABC/P");
        assertThat(result.qsos().items()).allSatisfy(item -> {
            assertThat(item.fields().stationCallsign()).isEqualTo("BI1ABC/P");
            assertThat(item.fields().qth()).isEqualTo("连云港");
            assertThat(item.fields().freq()).isEqualTo("14.05");
        });
        assertThat(complex.getSpec().fields().call()).isEqualTo("F/JA1ABC/P");
        assertThat(result.cards().page()).isEqualTo(3);
        assertThat(result.cards().total()).isEqualTo(17);
        assertThat(result.cards().items()).containsExactly(
            new PublicCardQueryService.CardItem("signed", Card.Type.QSL, "2026-11-09", true, true, true, Delivery.RECEIVED),
            new PublicCardQueryService.CardItem("mailed", Card.Type.EYEBALL_OFFLINE, "2026-11-09", true, true, false,
                Delivery.DISPATCHED),
            new PublicCardQueryService.CardItem("handover", Card.Type.EYEBALL_ONLINE, "2026-11-09", true, false, false,
                Delivery.HANDED_OVER),
            new PublicCardQueryService.CardItem("returned", Card.Type.QSL, "2026-11-09", false, false, false,
                Delivery.WAITING_RESEND),
            new PublicCardQueryService.CardItem("unknown", Card.Type.EYEBALL_OFFLINE, null, null, null, null,
                Delivery.OFFLINE_UNKNOWN),
            new PublicCardQueryService.CardItem("pending", Card.Type.QSL, "2026-11-09", null, null, null,
                Delivery.OPERATION_PENDING));
        var mapper = JsonMapper.builder().build();
        assertThat(mapper.writeValueAsString(result)).doesNotContain("PRIVATE_", "callsignId", "trackingNumber",
            "token", "qsoId", "received-a", "received-b", "address");
        assertThat(mapper.valueToTree(result).at("/cards/items/4/createdDate").isNull()).isTrue();
        verifyNoInteractions(site);
    }

    @ParameterizedTest
    @ValueSource(strings = {"JA1ABC", "JA1ABC/P", "JA1ABC/M", "JA1ABC/MM", "JA1ABC/AM", "JA1ABC/QRP"})
    void subjectAndKnownSuffixInputsShareTheSameIndexedPages(String input) {
        qsoPage(1, List.of(qso(SCOPE, input)));
        cardPage(1, List.of(card("paper", Card.Type.EYEBALL_ONLINE, fields(input))));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());

        var result = service.records(SCOPE, input, 1, 1, 10).block();

        assertThat(result.call()).isEqualTo(SUBJECT);
        assertThat(result.qsos().items()).singleElement().satisfies(item -> assertThat(item.fields().call()).isEqualTo(input));
        assertThat(result.cards().total()).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(value = Card.Type.class, names = {"QSL", "EYEBALL_ONLINE"})
    void complexReceivedCallUsesOnlyThatCardsConfirmedSnapshotAndCurrentLink(Card.Type type) {
        var same = card("same", type, fields("F/JA1ABC/P", SUBJECT));
        same.setReceivedLinks(List.of(link("complex")));
        var different = card("different", type, fields("F/JA1ABC/M", SUBJECT));
        different.setReceivedLinks(List.of(link("complex")));
        var unlinked = card("unlinked", type, fields("F/JA1ABC/P", SUBJECT));
        unlinked.setReceivedLinks(List.of(link("complex").unlinked(
            new Card.ReceivedUnlink("PRIVATE_UNLINK", 1L, "PRIVATE_REASON", "PRIVATE_ACTOR", NOW))));
        var pending = card("audit", type, fields("F/JA1ABC/P", SUBJECT));
        pending.setReceivedLinks(List.of(link("complex-pending")));

        qsoPage(0, List.of());
        cardPage(4, List.of(same, different, unlinked, pending));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        var pendingReceipt = receivedItem("complex-pending", ReceivedItem.Kind.QSL, "F/JA1ABC/P");
        pendingReceipt.setPendingAudit(audit("complex-pending"));
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class))).thenAnswer(invocation -> {
            assertQuery(invocation.getArgument(1), receivedOptions()
                .andQuery(in("metadata.name", List.of("complex", "complex-pending"))).build());
            return Flux.just(receivedItem("complex", ReceivedItem.Kind.QSL, " f/ja1abc/p "), pendingReceipt);
        });

        var result = service.records(SCOPE, SUBJECT, 1, 1, 10).block();

        assertThat(result.cards().items()).extracting(PublicCardQueryService.CardItem::received)
            .containsExactly(true, false, false, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"F/JA1ABC/P", "JA1ABC/1", "JA1ABCP/JA1ABC", "JA1ABC//P", "ABC"})
    void unrecognizedInputAsksForTheCallsignWithoutSearchingForGuessedSubjects(String input) {
        assertThatThrownBy(() -> service.records(SCOPE, input, 1, 1, 10).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode().value()).isEqualTo(400);
                assertThat(error.getReason()).isEqualTo("请输入对方呼号，例如 BG4TEST");
            });
        verifyNoInteractions(client, settings);
    }

    @Test
    void selectedInstanceTotalsCountPhysicalCardsAndIndependentReceivedItemsOnce() {
        var signed = card("signed", Card.Type.QSL);
        var mailed = card("mailed", Card.Type.EYEBALL_OFFLINE);
        var returned = card("returned", Card.Type.QSL);
        var unknown = card("unknown", Card.Type.EYEBALL_OFFLINE);
        var handover = card("handover", Card.Type.EYEBALL_ONLINE);
        handover.setHandover(new Card.Handover(Card.HandoverStatus.HANDED_OVER, "2026-11-10", "09:00", null, NOW));
        var pending = card("pending", Card.Type.QSL);
        pending.setPendingAudit(audit("pending"));
        signed.setReceivedLinks(List.of(link("received-a"), link("received-b")));
        mailed.setReceivedLinks(List.of(link("received-a"), link("received-b")));
        summaryStorage(List.of(signed, mailed, returned, unknown, handover, pending));

        var result = service.entry(null).block();

        assertThat(result).isEqualTo(new PublicCardQueryService.Entry(SCOPE, "BI1ABC",
            new PublicCardQueryService.Summary(6, 13, 3, 3, 1, 1, 4)));
    }

    @Test
    void emptyResultPageKeepsTotalsAndMissingIndexedCountFails() {
        qsoPage(21, List.of());
        cardPage(17, List.of());

        var result = service.records(SCOPE, CALL, 8, 9, 10).block();
        assertThat(result.qsos()).isEqualTo(new PublicCardQueryService.Page<>(List.of(), 8, 10, 21));
        assertThat(result.cards()).isEqualTo(new PublicCardQueryService.Page<>(List.of(), 9, 10, 17));

        summaryStorage(List.of());
        when(client.countBy(eq(ReceivedItem.class), any(ListOptions.class))).thenReturn(Mono.empty());
        status(503, () -> service.entry(null).block());
    }

    @Test
    void closedExplicitInstanceNeverResolvesAnotherInstanceOrReadsBusinessRecords() {
        when(site.resolveWithinOperation("closed")).thenReturn(Mono.just("closed"));
        when(settings.requireQueryOpenWithinOperation("closed")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.NOT_FOUND)));

        status(404, () -> service.entry("closed").block());
        status(404, () -> service.records("closed", CALL, 1, 1, 20).block());
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"scope", "similar-subject", "unconfirmed-complex", "deleted", "released", "voided"})
    void unexpectedCardRowsDoNotLeakHiddenCardsOrUnrelatedSubjects(String mismatch) {
        var card = card("invalid", Card.Type.QSL, mismatch.equals("scope") ? "station-b" : SCOPE,
            mismatchFields(mismatch), mismatch.equals("deleted"), mismatch.equals("released"));
        if (mismatch.equals("voided")) { card.setVoiding(new Card.Voiding(1L, "PRIVATE_REASON", "PRIVATE_ACTOR", NOW)); }
        qsoPage(0, List.of());
        cardPage(1, List.of(card));

        status(503, () -> service.records(SCOPE, CALL, 1, 1, 10).block());
    }

    @ParameterizedTest
    @ValueSource(strings = {"scope", "similar-subject", "unconfirmed-complex", "deleted"})
    void unexpectedQsoRowsFailWithoutPublicProjection(String mismatch) {
        var qso = qso(mismatch.equals("scope") ? "station-b" : SCOPE, mismatchFields(mismatch));
        qso.setDeleted(mismatch.equals("deleted"));
        qsoPage(1, List.of(qso));
        cardPage(0, List.of());

        status(503, () -> service.records(SCOPE, CALL, 1, 1, 10).block());
    }

    private void qsoPage(long total, List<Qso> items) {
        when(client.listBy(eq(Qso.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(invocation -> {
            assertQuery(invocation.getArgument(1), qsoOptions().andQuery(equal("callSubject", SUBJECT)).build());
            PageRequest page = invocation.getArgument(2);
            assertThat(page.getSort()).isEqualTo(Sort.by(Sort.Order.desc("occurredAt"), Sort.Order.asc("metadata.name")));
            return Mono.just(new ListResult<>(page.getPageNumber(), page.getPageSize(), total, items));
        });
    }

    private void cardPage(long total, List<Card> items) {
        when(client.listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(invocation -> {
            assertQuery(invocation.getArgument(1), cardOptions().andQuery(equal("snapshotCallSubjects", SUBJECT)).build());
            PageRequest page = invocation.getArgument(2);
            assertThat(page.getSort()).isEqualTo(Sort.by(Sort.Order.desc("recordCreatedAt"), Sort.Order.asc("metadata.name")));
            return Mono.just(new ListResult<>(page.getPageNumber(), page.getPageSize(), total, items));
        });
    }

    private void summaryStorage(List<Card> values) {
        when(client.countBy(eq(Qso.class), any(ListOptions.class))).thenAnswer(invocation -> {
            assertQuery(invocation.getArgument(1), qsoOptions().build());
            return Mono.just(13L);
        });
        when(client.countBy(eq(ReceivedItem.class), any(ListOptions.class))).thenAnswer(invocation -> {
            assertQuery(invocation.getArgument(1), receivedOptions().build());
            return Mono.just(4L);
        });
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenAnswer(invocation -> {
            assertQuery(invocation.getArgument(1), cardOptions().build());
            return Flux.fromIterable(values);
        });
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenAnswer(invocation -> {
            assertQuery(invocation.getArgument(1), ListOptions.builder().andQuery(equal("callsignIds", SCOPE)).build());
            return Flux.fromIterable(parcels());
        });
    }

    private static List<Parcel> parcels() {
        var mixed = parcel("PRIVATE_MIXED", group("signed", SCOPE, true, "signed"),
            group("waiting", SCOPE, false, "mailed"), group("foreign", "station-b", true, "PRIVATE_OTHER_CARD"));
        var original = parcel("PRIVATE_ORIGINAL", group("returns", SCOPE, false, "returned"));
        original.setRecalls(List.of(new Parcel.Recall("PRIVATE_RECALL", "returned", 1L, 1L,
            "PRIVATE_ACTOR", NOW, null, null)));
        return List.of(mixed, original);
    }

    private static Parcel parcel(String id, Parcel.ConfirmationGroup... groups) {
        var parcel = new Parcel();
        parcel.setMetadata(RequestIdentity.metadata(id));
        parcel.setSpec(new Parcel.Spec(null, "private", List.of(groups),
            new Parcel.Dispatch("POST", "PRIVATE_TRACKING", "PRIVATE_ACTOR", NOW), "PRIVATE_ACTOR", NOW, null, null));
        return parcel;
    }

    private static Parcel.ConfirmationGroup group(String id, String scope, boolean signed, String cardId) {
        return new Parcel.ConfirmationGroup(id, scope, "BI1ABC", CALL, List.of(cardId), "PRIVATE_TOKEN",
            signed ? new Parcel.Receipt("LINK", NOW) : null);
    }

    private static Card card(String id, Card.Type type) {
        return card(id, type, fields(CALL));
    }

    private static Card card(String id, Card.Type type, QsoFields fields) {
        return card(id, type, SCOPE, fields, false, false);
    }

    private static Card card(String id, Card.Type type, String scope, QsoFields fields, boolean deleted, boolean released) {
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata(id));
        List<Card.QsoSnapshot> snapshots = type == Card.Type.QSL
            ? List.of(new Card.QsoSnapshot("PRIVATE_QSO", "PRIVATE_ACTIVITY", fields, "PRIVATE_ACTIVITY_NAME"))
            : List.of();
        var at = id.equals("unknown") ? null : NOW;
        card.setSpec(new Card.Spec(scope, "PRIVATE_DESIGN", "PRIVATE_DESIGN_NAME", snapshots, Card.Stage.MADE,
            released, deleted, null, null, "PRIVATE_ACTOR", at, null, null));
        if (type != Card.Type.QSL) {
            var kind = type == Card.Type.EYEBALL_ONLINE ? EyeballExchange.Kind.ONLINE : EyeballExchange.Kind.OFFLINE;
            card.setEyeball(new Card.EyeballSnapshot("PRIVATE_EXCHANGE",
                new EyeballFields("BI1ABC", fields.call(), "2026-11-01", "08:00", "PRIVATE_PLACE", "PRIVATE_MESSAGE",
                    null, null, fields.callSubject()),
                kind, "PRIVATE_OCCASION"));
        }
        return card;
    }

    private static Qso qso(String scope, String call) {
        return qso(scope, fields(call));
    }

    private static Qso qso(String scope, QsoFields fields) {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("PRIVATE_QSO"));
        qso.setSpec(new Qso.Spec(scope, "PRIVATE_ACTIVITY", fields, "PRIVATE_ACTOR", NOW, null, null));
        return qso;
    }

    private static QsoFields fields(String call) {
        return fields(call, null);
    }

    private static QsoFields fields(String call, String subject) {
        return new QsoFields(LocalDate.of(2026, 11, 8), "12:15", "BI1ABC/P", call, "CW", "20m",
            new BigDecimal("14.050"), "PRIVATE_MY_CITY", null, "连云港", "PRIVATE_ADDRESS", null, subject, null, null,
            null, null, null, null, null, null);
    }

    private static QsoFields mismatchFields(String mismatch) {
        return switch (mismatch) {
            case "similar-subject" -> fields("JA1ABCD/P");
            case "unconfirmed-complex" -> fields("F/JA1ABC/P");
            default -> fields(CALL);
        };
    }

    private static ReceivedItem receivedItem(String id, ReceivedItem.Kind kind) {
        return receivedItem(id, kind, CALL);
    }

    private static ReceivedItem receivedItem(String id, ReceivedItem.Kind kind, String call) {
        var item = new ReceivedItem();
        item.setMetadata(RequestIdentity.metadata(id));
        item.setSpec(new ReceivedItem.Spec(SCOPE, 1L, new ReceivedFields(kind, call, "2026-11-08", null,
            "PRIVATE_RECEIVED_NOTE"), "PRIVATE_ACTOR", NOW, null, null));
        return item;
    }

    private static Card.ReceivedLink link(String id) {
        return new Card.ReceivedLink("PRIVATE_REQUEST", id, "R-000001", 1L, 1L, null, "PRIVATE_ACTOR", NOW, null);
    }

    private static AuditEvent audit(String id) {
        return new AuditEvent("PRIVATE_AUDIT", NOW, "PRIVATE_ACTOR", SCOPE, "Card", id, "CREATE", List.of());
    }

    private static ListOptions.ListOptionsBuilder qsoOptions() {
        return ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE)).andQuery(equal("deleted", "false"));
    }

    private static ListOptions.ListOptionsBuilder cardOptions() {
        return ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE)).andQuery(equal("spec.deleted", "false"))
            .andQuery(equal("spec.released", "false")).andQuery(equal("voided", "false"));
    }

    private static ListOptions.ListOptionsBuilder receivedOptions() {
        return ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE)).andQuery(equal("softDeleted", "false"))
            .andQuery(in("spec.fields.kind", List.of("QSL", "EYEBALL")));
    }

    private static void assertQuery(ListOptions actual, ListOptions expected) {
        assertThat(actual.getFieldSelector().query()).isEqualTo(expected.getFieldSelector().query());
    }

    private static void status(int code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(code));
    }
}
