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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardDesignOrder;
import com.bi1kbu.qsl.card.CardDesignOrdering;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.reference.ReferenceContribution;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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

class PublicQsoQueryServiceTest {
    private static final String SCOPE = "PRIVATE_INSTANCE";
    private static final String CALL = "JA1ABC/QRP";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ApplicationSettingsService settings = mock(ApplicationSettingsService.class);
    private final StockService stock = mock(StockService.class);
    private final CardImageService images = mock(CardImageService.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final com.bi1kbu.qsl.card.CardOperations cardsGate = ApplicationTestSupport.cards(maintenance);
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, cardsGate);
    private final QsoOperations qsosGate = new QsoOperations(maintenance);
    private final CardDesignOrdering ordering = new CardDesignOrdering(client, mock(CallsignService.class),
        cardsGate, mock(AuditWriter.class));
    private final PublicQsoQueryService service = new PublicQsoQueryService(client, operations, settings, qsosGate,
        stock, ordering, images);
    private final List<Qso> pageItems = new ArrayList<>();
    private final List<Card> cards = new ArrayList<>();
    private final List<CardApplication> applications = new ArrayList<>();
    private final List<CardDesign> designs = new ArrayList<>();
    private long total = 123;

    @BeforeEach
    void setup() {
        operations.indexesReady();
        qsosGate.indexesReady();
        pageItems.add(qso("PRIVATE_QSO_1"));
        when(settings.openWithinOperation(eq(SCOPE), any(ApplicationSettingsService.Kind.class)))
            .thenReturn(Mono.just(new ApplicationSettingsService.OpenInstance(mock(CallsignInstance.class), 2, false)));
        when(client.listBy(eq(Qso.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call -> {
            assertQuery(call.getArgument(1), ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE))
                .andQuery(equal("callSubject", "JA1ABC")).andQuery(equal("deleted", "false")).build());
            PageRequest request = call.getArgument(2);
            assertThat(request.getSort()).isEqualTo(Sort.by(Sort.Order.desc("occurredAt"), Sort.Order.asc("metadata.name")));
            return Mono.just(new ListResult<>(request.getPageNumber(), request.getPageSize(), total, List.copyOf(pageItems)));
        });
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            var ids = pageItems.stream().map(qso -> qso.getMetadata().getName()).sorted().toList();
            assertQuery(call.getArgument(1), ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE))
                .andQuery(in("spec.currentQsoIds", ids)).build());
            return Flux.fromIterable(cards).filter(card -> card.currentQsoIds().stream().anyMatch(ids::contains));
        });
        when(client.listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            var keys = pageItems.stream().map(qso -> CardApplication.qsoKey(SCOPE, qso.getMetadata().getName())).sorted().toList();
            assertQuery(call.getArgument(1), ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE))
                .andQuery(in("currentRequestKeys", keys)).build());
            return Flux.fromIterable(applications).filter(value -> value.currentRequestKeys().stream().anyMatch(keys::contains));
        });
        when(client.fetch(eq(CardDesignOrder.class), anyString())).thenReturn(Mono.empty());
        when(client.listAll(eq(CardDesign.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.fromIterable(designs));
        when(stock.inventory(any(CardDesign.class))).thenAnswer(call -> {
            CardDesign design = call.getArgument(0);
            return Mono.just(new StockModels.DesignInventory(design.getMetadata().getName(), 10, 3, 3, 0, 0, 2, 5, 5, false));
        });
        when(images.view(any())).thenAnswer(call -> call.getArgument(0) == null ? Mono.empty()
            : Mono.just(new CardImageService.ImageView("PRIVATE_ATTACHMENT", "/PRIVATE_PATH",
                "https://example.test/card.png", null)));
    }

    @Test
    void pagesBySubjectAndExposesOnlyReferenceAndConfirmedPublicFields() {
        var result = service.query(SCOPE, " ja1abc/qrp ", 3, 20).block();

        assertThat(result.page()).isEqualTo(3);
        assertThat(result.size()).isEqualTo(20);
        assertThat(result.total()).isEqualTo(123);
        assertThat(result.call()).isEqualTo("JA1ABC");
        assertThat(result.items()).singleElement().satisfies(item -> {
            assertThat(item.ref()).isEqualTo(PublicReferences.qso(SCOPE, "PRIVATE_QSO_1", "PRIVATE_REVISION"));
            assertThat(item.canApply()).isTrue();
            assertThat(item.reason()).isNull();
            assertThat(item.fields().call()).isEqualTo(CALL);
            assertThat(item.fields().qth()).isEqualTo("上海");
        });
        String json = JSON.writeValueAsString(result);
        assertThat(json).doesNotContain("PRIVATE_", "address", "myCity", "actor", "qsoId", "businessRevision", "metadata");
        assertThat(JSON.readTree(json).get("items").get(0).propertyNames())
            .containsExactlyInAnyOrder("ref", "fields", "canApply", "reason");
        verify(client, times(1)).listBy(eq(Qso.class), any(ListOptions.class), any(PageRequest.class));
        verify(client, times(1)).listAll(eq(Card.class), any(ListOptions.class), any(Sort.class));
        verify(client, times(1)).listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class));
        verify(client, never()).fetch(eq(Qso.class), anyString());
    }

    @Test
    void mixedSuffixesAndAnExplicitComplexSubjectKeepTheOriginalCallInEachRow() {
        addCall("plain", "JA1ABC", null);
        addCall("mobile", "JA1ABC/MM", null);
        addCall("complex", "EA8/JA1ABC/P", "JA1ABC");

        var result = service.query(SCOPE, "JA1ABC", 1, 20).block();

        assertThat(result.items()).extracting(item -> item.fields().call())
            .containsExactly(CALL, "JA1ABC", "JA1ABC/MM", "EA8/JA1ABC/P");
    }

    @Test
    void pendingMissingRevisionOccupiedAndReservedRowsStayVisibleWithReasonsAndTwoBatchLookups() {
        for (int number = 2; number <= 6; number++) { pageItems.add(qso("PRIVATE_QSO_" + number)); }
        pageItems.get(1).setPendingAudit(audit());
        pageItems.get(2).setPendingReference(new ReferenceContribution("PRIVATE_REFERENCE", CALL, "PRIVATE_ACTOR",
            Instant.EPOCH, List.of(), Map.of()));
        pageItems.get(3).setBusinessRevision(null);
        cards.add(card("PRIVATE_QSO_5", true));
        applications.add(application("PRIVATE_QSO_6"));

        var result = service.query(SCOPE, CALL, 1, 20).block();

        assertThat(result.items()).hasSize(6);
        assertThat(result.items().getFirst().canApply()).isTrue();
        assertThat(result.items().subList(1, 6)).allSatisfy(item -> {
            assertThat(item.canApply()).isFalse();
            assertThat(item.reason()).isNotBlank();
        });
        assertThat(result.items().get(3).ref()).isNull();
        assertThat(result.items().get(4).reason()).contains("有效卡片");
        assertThat(result.items().get(5).reason()).contains("申请");
        verify(client, times(1)).listAll(eq(Card.class), any(ListOptions.class), any(Sort.class));
        verify(client, times(1)).listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class));
        assertThat(JSON.writeValueAsString(result)).doesNotContain("PRIVATE_");
    }

    @Test
    void suppressedQsoRemainsVisibleButCannotBeAppliedFor() {
        pageItems.getFirst().setCardSuppressed(true);

        var result = service.query(SCOPE, CALL, 1, 20).block();

        assertThat(result.items()).singleElement().satisfies(item -> {
            assertThat(item.ref()).isEqualTo(PublicReferences.qso(SCOPE, "PRIVATE_QSO_1", "PRIVATE_REVISION"));
            assertThat(item.fields()).isEqualTo(PublicQsoFields.from(pageItems.getFirst().getSpec().fields()));
            assertThat(item.canApply()).isFalse();
            assertThat(item.reason()).isEqualTo("此通联暂不发纸质卡，不接受纸质卡申请");
        });
        assertThat(JSON.writeValueAsString(result)).doesNotContain("PRIVATE_", "cardSuppressed");
    }

    @Test
    void terminalApplicationKeepsBlockingUntilItsAuditIsComplete() {
        var application = application("PRIVATE_QSO_1");
        application.setState(CardApplication.State.REJECTED);
        application.setPendingAudit(audit());
        applications.add(application);
        assertThat(service.query(SCOPE, CALL, 1, 20).block().items().getFirst().canApply()).isFalse();

        application.setPendingAudit(null);
        assertThat(service.query(SCOPE, CALL, 1, 20).block().items().getFirst().canApply()).isTrue();
    }

    @Test
    void emptyPagePreservesTrueTotalWithoutRunningOccupancyQueries() {
        pageItems.clear();
        var result = service.query(SCOPE, CALL, 8, 20).block();
        assertThat(result.items()).isEmpty();
        assertThat(result.total()).isEqualTo(123);
        verify(client, never()).listAll(eq(Card.class), any(ListOptions.class), any(Sort.class));
        verify(client, never()).listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class));
    }

    @ParameterizedTest
    @CsvSource({"0,20", "1,0", "1,101", "-1,20"})
    void invalidPaginationDoesNotQueryData(int page, int size) {
        status(400, () -> service.query(SCOPE, CALL, page, size).block());
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"scope", "subject", "deleted"})
    void unexpectedRowsCannotLeakAcrossInstanceOrSubjectBoundaries(String change) {
        var original = pageItems.getFirst();
        if (change.equals("deleted")) { original.setDeleted(true); }
        else {
            var spec = original.getSpec();
            original.setSpec(new Qso.Spec(change.equals("scope") ? "PRIVATE_OTHER_INSTANCE" : SCOPE,
                spec.activityId(), fields(change.equals("subject") ? "JA1ABCD/P" : CALL), spec.createdBy(),
                spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        }
        status(503, () -> service.query(SCOPE, CALL, 1, 20).block());
    }

    private void addCall(String id, String call, String subject) {
        var value = qso(id);
        var spec = value.getSpec();
        value.setSpec(new Qso.Spec(SCOPE, spec.activityId(), fields(call, subject), spec.createdBy(),
            spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        pageItems.add(value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"qso", "card", "application", "empty"})
    void queryFailuresAreNotReportedAsEmptyPagesOrAvailableChoices(String source) {
        var failure = new IllegalStateException("PRIVATE_FAILURE");
        switch (source) {
            case "qso" -> when(client.listBy(eq(Qso.class), any(ListOptions.class), any(PageRequest.class))).thenReturn(Mono.error(failure));
            case "empty" -> when(client.listBy(eq(Qso.class), any(ListOptions.class), any(PageRequest.class))).thenReturn(Mono.empty());
            case "card" -> when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.error(failure));
            case "application" -> when(client.listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.error(failure));
            default -> throw new AssertionError(source);
        }
        if (source.equals("empty")) { status(503, () -> service.query(SCOPE, CALL, 1, 20).block()); }
        else { assertThatThrownBy(() -> service.query(SCOPE, CALL, 1, 20).block()).isSameAs(failure); }
    }

    @Test
    void closedEntryAndMaintenanceRejectBeforeReadingAnyPublicData() {
        when(settings.openWithinOperation(eq(SCOPE), any(ApplicationSettingsService.Kind.class)))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND)));
        status(404, () -> service.query(SCOPE, CALL, 1, 20).block());
        status(404, () -> service.designs(SCOPE, CardApplication.Kind.QSL).block());
        verifyNoInteractions(client);
        maintenance.begin("backup").block();
        try {
            status(503, () -> service.query(SCOPE, CALL, 1, 20).block());
            status(503, () -> service.designs(SCOPE, CardApplication.Kind.QSL).block());
        } finally { maintenance.finish("backup"); }
    }

    @Test
    void designChoicesReuseSavedOrderAndInventoryWithoutExposingStorageOrAttachmentIdentifiers() {
        designs.add(design("PRIVATE_DESIGN_A", Instant.EPOCH));
        designs.add(design("PRIVATE_DESIGN_B", Instant.EPOCH.plusSeconds(1)));
        designs.getFirst().setImage(new CardImage("PRIVATE_ATTACHMENT", "/PRIVATE_PATH"));
        var order = new CardDesignOrder();
        order.setMetadata(RequestIdentity.metadata("PRIVATE_ORDER"));
        order.setSpec(new CardDesignOrder.Spec(SCOPE, List.of("PRIVATE_DESIGN_B", "PRIVATE_DESIGN_A"), "PRIVATE_ACTOR", Instant.EPOCH));
        when(client.fetch(eq(CardDesignOrder.class), anyString())).thenReturn(Mono.just(order));

        var result = service.designs(SCOPE, CardApplication.Kind.QSL).block();

        assertThat(result.items()).extracting(PublicModels.Design::ref).containsExactly(
            PublicReferences.design(SCOPE, "PRIVATE_DESIGN_B"), PublicReferences.design(SCOPE, "PRIVATE_DESIGN_A"));
        assertThat(result.items()).allSatisfy(value -> assertThat(value.available()).isEqualTo(5));
        assertThat(result.items().get(1).image().url()).isEqualTo("https://example.test/card.png");
        var json = JSON.writeValueAsString(result);
        assertThat(json).doesNotContain("PRIVATE_", "attachmentName", "cardDesignId", "callsignId", "createdBy", "path");
        assertThat(JSON.readTree(json).get("items").get(0).propertyNames())
            .containsExactlyInAnyOrder("ref", "name", "version", "capacity", "image", "available");
        verify(client).listAll(eq(CardDesign.class), eq(ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE))
            .andQuery(equal("deleted", "false")).andQuery(equal("enabled", "true")).andQuery(equal("auditPending", "false"))
            .andQuery(equal("usages", "QSL")).build()), eq(Sort.unsorted()));
    }

    @Test
    void publicDesignsOnlyReadTheChosenDisplaySideWithoutFallingBackToThePrintSide() {
        var design = design("PRIVATE_DESIGN", Instant.EPOCH);
        var front = new CardImage("private-print", "/private-print.png");
        var back = new CardImage("selected-display", "/chosen.png");
        design.setImage(front);
        design.setPrintSide(CardDesign.Side.FRONT);
        design.setDisplaySide(CardDesign.Side.BACK);
        designs.add(design);
        assertThat(service.designs(SCOPE, CardApplication.Kind.QSL).block().items().getFirst().image()).isNull();
        design.setBackImage(back);
        assertThat(service.designs(SCOPE, CardApplication.Kind.QSL).block().items().getFirst().image().url())
            .isEqualTo("https://example.test/card.png");
        verify(images).view(back);
        verify(images, never()).view(front);
    }

    @Test
    void failedInventoryDoesNotMasqueradeAsSoldOutOrAnEmptyDesignList() {
        designs.add(design("PRIVATE_DESIGN_A", Instant.EPOCH));
        var failure = new IllegalStateException("PRIVATE_STOCK_FAILURE");
        when(stock.inventory(any(CardDesign.class))).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> service.designs(SCOPE, CardApplication.Kind.QSL).block()).isSameAs(failure);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlineEyeballChoicesUseOnlineUsageIndependentlyOfOfflineUsage(boolean offline) {
        var design = design("PRIVATE_DESIGN_A", Instant.EPOCH);
        var spec = design.getSpec();
        design.setSpec(new CardDesign.Spec(SCOPE, spec.name(), new CardDesign.Usages(false, true, offline),
            spec.designVersion(), true, false, spec.qsoCapacity(), spec.totalQuantity(),
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        designs.add(design);

        var result = service.designs(SCOPE, CardApplication.Kind.EYEBALL).block();

        assertThat(result.items()).singleElement().satisfies(value ->
            assertThat(value.ref()).isEqualTo(PublicReferences.design(SCOPE, "PRIVATE_DESIGN_A")));
        verify(client).listAll(eq(CardDesign.class), eq(ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE))
            .andQuery(equal("deleted", "false")).andQuery(equal("enabled", "true")).andQuery(equal("auditPending", "false"))
            .andQuery(equal("usages", "EYEBALL_ONLINE")).build()), eq(Sort.unsorted()));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,true"})
    void projectionCannotExposeOfflineOnlyOrAllDisabledDesignAsAnOnlineChoice(boolean qsl, boolean offline) {
        var design = design("PRIVATE_DESIGN_A", Instant.EPOCH);
        var spec = design.getSpec();
        design.setSpec(new CardDesign.Spec(SCOPE, spec.name(), new CardDesign.Usages(qsl, false, offline),
            spec.designVersion(), true, false, spec.qsoCapacity(), spec.totalQuantity(),
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        designs.add(design);

        status(503, () -> service.designs(SCOPE, CardApplication.Kind.EYEBALL).block());

        verifyNoInteractions(stock);
    }

    @ParameterizedTest
    @ValueSource(strings = {"scope", "usages", "disabled", "deleted", "audit"})
    void publicDesignProjectionRejectsRowsOutsideItsCurrentEntryAndUsages(String change) {
        var design = design("PRIVATE_DESIGN_A", Instant.EPOCH);
        var spec = design.getSpec();
        design.setSpec(new CardDesign.Spec(change.equals("scope") ? "PRIVATE_OTHER_INSTANCE" : SCOPE, spec.name(),
            change.equals("usages") ? new CardDesign.Usages(false, true, true) : new CardDesign.Usages(true, false, false), spec.designVersion(),
            !change.equals("disabled"), change.equals("deleted"), spec.qsoCapacity(), spec.totalQuantity(),
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        if (change.equals("audit")) { design.setPendingAudit(audit()); }
        designs.add(design);

        status(503, () -> service.designs(SCOPE, CardApplication.Kind.QSL).block());
        verifyNoInteractions(stock, images);
    }

    private static Qso qso(String id) {
        var value = new Qso();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setBusinessRevision("PRIVATE_REVISION");
        value.setSpec(new Qso.Spec(SCOPE, "PRIVATE_ACTIVITY", fields(CALL), "PRIVATE_ACTOR", Instant.EPOCH,
            "PRIVATE_ACTOR", Instant.EPOCH));
        return value;
    }

    private static QsoFields fields(String call) {
        return fields(call, null);
    }

    private static QsoFields fields(String call, String subject) {
        return new QsoFields(LocalDate.of(2026, 11, 11), "12:34:56.123456789", "BI1ABC/P", call, "CW", "20m",
            new BigDecimal("14.050"), "PRIVATE_MY_CITY", "PRIVATE_MY_GRID", "上海", "PRIVATE_ADDRESS", "PRIVATE_GRID",
            subject, "PRIVATE_RIG", null, null, null, null, null, null, null);
    }

    private static Card card(String qsoId, boolean deleted) {
        var value = new Card();
        value.setMetadata(RequestIdentity.metadata("PRIVATE_CARD"));
        value.setSpec(new Card.Spec(SCOPE, "PRIVATE_DESIGN", "比赛卡", List.of(new Card.QsoSnapshot(qsoId, null, fields(CALL), null)),
            Card.Stage.CREATION, false, deleted, null, null, "PRIVATE_ACTOR", Instant.EPOCH, "PRIVATE_ACTOR", Instant.EPOCH));
        return value;
    }

    private static CardApplication application(String qsoId) {
        var value = new CardApplication();
        value.setMetadata(RequestIdentity.metadata("PRIVATE_APPLICATION"));
        value.setSpec(new CardApplication.Spec(SCOPE, CardApplication.Kind.QSL, "BI1ABC/P", CALL, Instant.EPOCH,
            List.of(new CardApplication.Selection(qsoId, "PRIVATE_REVISION", null, "PRIVATE_DESIGN", "比赛卡", "v1")),
            new CardApplication.Delivery(CardApplication.Route.BUREAU, null, "PRIVATE_BUREAU", null),
            "PRIVATE_EMAIL", "PRIVATE_MESSAGE", "PRIVATE_DIGEST"));
        return value;
    }

    private static CardDesign design(String id, Instant at) {
        var value = new CardDesign();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new CardDesign.Spec(SCOPE, "比赛卡", new CardDesign.Usages(true, false, false), "v1", true, false, 2L, 10,
            "PRIVATE_ACTOR", at, "PRIVATE_ACTOR", at));
        return value;
    }

    private static AuditEvent audit() {
        return new AuditEvent("PRIVATE_AUDIT", Instant.EPOCH, "PRIVATE_ACTOR", SCOPE, "Qso", "PRIVATE_ID", "UPDATE", List.of());
    }

    private static void assertQuery(ListOptions actual, ListOptions expected) {
        assertThat(actual.getFieldSelector().query()).isEqualTo(expected.getFieldSelector().query());
    }

    private static void status(int code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(code));
    }
}
