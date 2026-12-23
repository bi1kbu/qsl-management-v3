package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.eyeball.EyeballActivity;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.printing.PrintAccess;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.security.AccessControl;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class PrintCardEndpointTest {
    private static final String ROOT = "/print-instances/home/";
    private static final Instant CREATED = Instant.parse("2026-12-21T23:59:59.999999999Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final AccessControl access = mock(AccessControl.class);
    private final AccessControl.Actor actor = new AccessControl.Actor("printer", false, false, true, true);
    private final StockService stock = mock(StockService.class);
    private final Map<String, Card> records = new HashMap<>();
    private final List<AuditEvent> reads = new ArrayList<>();
    private WebTestClient http;

    @BeforeEach
    void setup() {
        var maintenance = new QslMaintenance();
        var operations = new CardOperations(maintenance);
        operations.indexesReady();
        var cards = new CardService(client, callsigns, stock, operations, audit, new CardImageService(client),
            new QsoOperations(maintenance), new ReceivedOperations(maintenance), (actor, mail) -> Mono.empty());
        when(access.currentActor()).thenReturn(Mono.just(actor));
        when(callsigns.requireCardAccessible(actor, "home")).thenReturn(Mono.just(new CallsignInstance()));
        when(client.fetch(eq(Card.class), anyString())).thenAnswer(call ->
            Mono.justOrEmpty(records.get(call.getArgument(1))));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call ->
            Mono.fromRunnable(() -> reads.add(call.getArgument(0))));
        http = WebTestClient.bindToRouterFunction(
            new PrintCardEndpoint(new PrintAccess(access), cards, stock).endpoint()).build();
    }

    @Test
    void batchKeepsCardAndSnapshotOrderAcrossTypesWithoutMailOrPrivateNotes() {
        var first = JsonUtils.jsonToObject("""
            {"stationCallsign":"BI1ABC/P","call":"BG1XYZ/MM","freq":14.270,"txLevel":"L",
             "address":"PRIVATE","details":{"rstSent":"59","qslmsg":"远方问候",
             "notes":"PRIVATE","addressIntl":"PRIVATE","comment":"PRIVATE"}}
            """, QsoFields.class);
        var second = JsonUtils.jsonToObject("""
            {"stationCallsign":"BI1ABC","call":"BG1XYZ/MM","txPwr":100,"timeOn":"08:33"}
            """, QsoFields.class);
        var made = card("z", "home", Card.Stage.MADE, List.of(
            new Card.QsoSnapshot("second", null, first, "通联活动"),
            new Card.QsoSnapshot("first", null, second, null)));
        made.setImage(new CardImage("old", "/old.png"));
        made.setPrintImage(new CardImage("old-back", "/old-back.png"));
        made.setPrintSide(CardDesign.Side.BACK);
        made.setDesignLayoutKey("dl1-original");
        made.setNote(new Card.Note("PRIVATE", "admin", CREATED));
        made.setProduction(new Card.Production(Card.ProductionMethod.EXTERNAL_PRINT, "admin", CREATED));
        when(client.fetch(Attachment.class, "old")).thenReturn(Mono.empty());
        when(client.fetch(Attachment.class, "old-back")).thenReturn(Mono.empty());
        var eye = card("a", "home", Card.Stage.CREATION, List.of());
        eye.setEyeball(new Card.EyeballSnapshot("exchange", new EyeballFields("BI1ABC", "BG2XYZ/P",
            "2026-12-21", "22:23", "会场", "欢迎", "北京", "Beijing"),
            EyeballExchange.Kind.OFFLINE, null, new EyeballActivity.Snapshot("activity", "现场活动")));
        var before = JsonUtils.objectToJson(made);

        http.get().uri(ROOT + "card-contents?ids=z,a").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody()
            .jsonPath("$.items.length()").isEqualTo(2)
            .jsonPath("$.items[0].stage").isEqualTo("MADE")
            .jsonPath("$.items[0].image.path").isEqualTo("/old.png")
            .jsonPath("$.items[0].image.unavailableReason").isNotEmpty()
            .jsonPath("$.items[0].printImage.path").isEqualTo("/old-back.png")
            .jsonPath("$.items[0].printImage.unavailableReason").isNotEmpty()
            .jsonPath("$.items[0].printSide").isEqualTo("BACK")
            .jsonPath("$.items[0].designLayoutKey").isEqualTo("dl1-original")
            .jsonPath("$.items[1].designLayoutKey").hasJsonPath()
            .jsonPath("$.items[1].designLayoutKey").isEmpty()
            .jsonPath("$.items[1].printSide").isEmpty()
            .jsonPath("$.items[1].printImage").isEmpty()
            .jsonPath("$.items[0].qsos.length()").isEqualTo(2)
            .jsonPath("$.items[0].qsos[0].stationCallsign").isEqualTo("BI1ABC/P")
            .jsonPath("$.items[0].qsos[0].call").isEqualTo("BG1XYZ/MM")
            .jsonPath("$.items[0].qsos[0].rstSent").isEqualTo("59")
            .jsonPath("$.items[0].qsos[0].qslmsg").isEqualTo("远方问候")
            .jsonPath("$.items[0].qsos[0].txPwr").isEqualTo("L")
            .jsonPath("$.items[0].qsos[1].txPwr").isEqualTo("100")
            .jsonPath("$.items[0].qsos[1].timeOn").isEqualTo("08:33")
            .jsonPath("$.items[0].qsos[1].qsoDate").isEmpty()
            .jsonPath("$.items[1].type").isEqualTo("EYEBALL_OFFLINE")
            .jsonPath("$.items[1].eyeball.call").isEqualTo("BG2XYZ/P")
            .jsonPath("$.items[1].eyeball.activityName").isEqualTo("现场活动")
            .jsonPath("$.items[1].eyeball.message").isEqualTo("欢迎")
            .consumeWith(result -> assertThat(new String(result.getResponseBody(), java.nio.charset.StandardCharsets.UTF_8))
                .doesNotContain("PRIVATE", "admin", "createdBy", "address", "notes", "production", "preissue", "email"));
        assertThat(reads).extracting(AuditEvent::objectId).containsExactly("z", "a");
        assertThat(reads).allSatisfy(event -> {
            assertThat(event.actor()).isEqualTo("printer");
            assertThat(event.callsignId()).isEqualTo("home");
            assertThat(event.action()).isEqualTo("READ_CONTENT");
        });
        assertThat(JsonUtils.objectToJson(made)).isEqualTo(before);
        verify(client, never()).update(any(Card.class));
    }

    @Test
    void singleAndBatchCannotRecoverHiddenForeignOrUnassignedCards() {
        var deleted = card("deleted", "home", Card.Stage.CREATION, List.of());
        deleted.setSpec(deleted.getSpec().deletedBy("admin", CREATED));
        var released = card("released", "home", Card.Stage.CREATION, List.of());
        released.setSpec(released.getSpec().releasedBy("admin", CREATED));
        card("void", "home", Card.Stage.MADE, List.of())
            .setVoiding(new Card.Voiding(1L, "reason", "admin", CREATED));
        card("blank", "home", Card.Stage.CREATION, List.of())
            .setPreissue(new Card.Preissue("request", "digest", 1, 0, null));
        card("foreign", "other", Card.Stage.MADE, List.of());
        for (String id : records.keySet()) {
            http.get().uri(ROOT + "cards/" + id).exchange().expectStatus().isNotFound();
            http.get().uri(ROOT + "card-contents?ids=" + id).exchange().expectStatus().isNotFound();
        }
        verifyNoInteractions(audit);
    }

    @Test
    void failureInSecondAuditReturnsNoPartialBatch() {
        card("one", "home", Card.Stage.CREATION, List.of());
        card("two", "home", Card.Stage.MADE, List.of());
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.empty())
            .thenReturn(Mono.error(new IllegalStateException("audit offline")));
        http.get().uri(ROOT + "card-contents?ids=one,two").exchange()
            .expectStatus().isEqualTo(503).expectBody().jsonPath("$.items").doesNotExist();
    }

    @Test
    void cardSelectionIsScopedAndDoesNotExposeContentBeforeAuditedRead() {
        var fields = JsonUtils.jsonToObject("""
            {"call":"BG1XYZ/MM","stationCallsign":"BI1ABC/P","mode":"SSB"}
            """, QsoFields.class);
        var row = card("c", "home", Card.Stage.CREATION, List.of(new Card.QsoSnapshot("id", null, fields, null)));
        row.setDesignLayoutKey("dl1-c");
        when(client.listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 20, 1, List.of(row))));
        http.get().uri(ROOT + "cards?from=2026-12-21&to=2026-12-21&keyword=BG1XYZ")
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].calls[0]").isEqualTo("BG1XYZ")
            .jsonPath("$.items[0].qsoCount").isEqualTo(1)
            .jsonPath("$.items[0].designLayoutKey").isEqualTo("dl1-c")
            .jsonPath("$.items[0].printImage").doesNotExist()
            .jsonPath("$.items[0].qsos").doesNotExist()
            .jsonPath("$.items[0].createdBy").doesNotExist();
        verifyNoInteractions(audit);
        when(callsigns.requireCardAccessible(actor, "home"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        http.get().uri(ROOT + "cards/c").exchange().expectStatus().isForbidden();
        verify(client, never()).fetch(Card.class, "c");
    }

    @ParameterizedTest
    @ValueSource(strings = {"stage=INVALID", "stage=", "type=EQSL", "idOrder=DOWN", "size=101",
        "from=2026-02-29", "to=2026-2-1", "from=2026-12-21&to=2026-12-20"})
    void invalidFiltersCannotQueryCards(String query) {
        http.get().uri(ROOT + "cards?" + query).exchange().expectStatus().isBadRequest();
        verifyNoInteractions(client, audit);
    }

    @Test
    void designSelectorDoesNotExposeInventoryOrAdministration() {
        var usages = new CardDesign.Usages(true, false, true);
        var design = new StockModels.DesignView("d", "home", 1L, "保留旧版", usages, "v1", false,
            false, 2, "admin", CREATED, "admin", CREATED, true, null, 700, null, null,
            CardDesign.Side.FRONT, CardDesign.Side.BACK, null, "dl1-example");
        when(stock.listDesigns(actor, "home", 1, 20)).thenReturn(Mono.just(
            new StockModels.Designs(List.of(design), 1, 20, 1)));
        http.get().uri(ROOT + "designs").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].name").isEqualTo("保留旧版")
            .jsonPath("$.items[0].usages.qsl").isEqualTo(true)
            .jsonPath("$.items[0].usages.eyeballOnline").isEqualTo(false)
            .jsonPath("$.items[0].usages.eyeballOffline").isEqualTo(true)
            .jsonPath("$.items[0].auditPending").isEqualTo(true)
            .jsonPath("$.items[0].displaySide").isEqualTo("FRONT")
            .jsonPath("$.items[0].printSide").isEqualTo("BACK")
            .jsonPath("$.items[0].printImage").hasJsonPath()
            .jsonPath("$.items[0].designLayoutKey").isEqualTo("dl1-example")
            .jsonPath("$.items[0].totalQuantity").doesNotExist()
            .jsonPath("$.items[0].createdBy").doesNotExist();
    }

    private Card card(String id, String scope, Card.Stage stage, List<Card.QsoSnapshot> snapshots) {
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata(id));
        card.getMetadata().setVersion(1L);
        card.setSpec(new Card.Spec(scope, "d", "原版卡", snapshots, stage, false, false,
            null, null, "admin", CREATED, "admin", CREATED));
        records.put(id, card);
        return card;
    }
}
