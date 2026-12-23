package com.bi1kbu.qsl.printing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.security.AccessControl;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

class PrintTemplateBindingEndpointTest {
    private static final String PATH = "/print-instances/station/template-bindings";
    private final Map<String, PrintTemplateBinding> records = new LinkedHashMap<>();
    private final List<AuditEvent> events = new ArrayList<>();
    private final CardDesign design = new CardDesign();
    private final PrintConfiguration template = new PrintConfiguration();
    private final Map<String, Object> input = new LinkedHashMap<>();
    private boolean manager = true;
    private boolean blocked;
    private boolean auditDown;
    private WebTestClient http;

    @BeforeEach
    void setup() {
        var accounts = mock(AccessControl.class);
        var callsigns = mock(CallsignService.class);
        var audit = mock(AuditWriter.class);
        var client = mock(ReactiveExtensionClient.class);
        when(accounts.currentActor()).thenReturn(Mono.just(new AccessControl.Actor("user", false, false, true, true)));
        when(callsigns.get(any(), anyString())).thenAnswer(call -> {
            var grants = new ApiModels.InstancePermissions(false, false, false, false, manager, manager,
                false, false, false, false, false, false, false);
            return Mono.just(new ApiModels.Instance(call.getArgument(1), "ZZ9TST", "owner", null, null,
                grants, 1, null, null, null, false, blocked));
        });
        when(audit.append(any())).thenAnswer(call -> auditDown ? Mono.error(new IllegalStateException("offline"))
            : Mono.fromRunnable(() -> events.add(call.getArgument(0))));
        when(client.fetch(eq(PrintTemplateBinding.class), anyString()))
            .thenAnswer(call -> Mono.justOrEmpty(records.get((String) call.getArgument(1))));
        when(client.listAll(eq(PrintTemplateBinding.class), any(), any())).thenAnswer(call -> Flux.fromIterable(records.values()));
        when(client.listAll(eq(CardDesign.class), any(), any())).thenReturn(Flux.just(design));
        when(client.listAll(eq(PrintConfiguration.class), any(), any())).thenReturn(Flux.just(template));
        when(client.create(any(PrintTemplateBinding.class))).thenAnswer(call -> persist(call.getArgument(0)));
        when(client.update(any(PrintTemplateBinding.class))).thenAnswer(call -> persist(call.getArgument(0)));
        var maintenance = new QslMaintenance();
        var queue = new CallsignOperations(maintenance);
        queue.indexesReady();
        var cards = new CardOperations(maintenance);
        cards.indexesReady();
        var access = new PrintAccess(accounts);
        var service = new PrintTemplateBindingService(client, cards, queue, access, callsigns, audit);
        http = WebTestClient.bindToRouterFunction(new PrintTemplateBindingEndpoint(access, service).endpoint()).build();
        design.setMetadata(RequestIdentity.metadata("design"));
        design(1, true);
        template.setMetadata(RequestIdentity.metadata("template"));
        template.getMetadata().setVersion(6L);
        template("station", "card.cardId", false);
        input.putAll(Map.of("requestId", UUID.randomUUID().toString(), "cardDesignId", "design", "cardType", "QSL",
            "designLayoutKey", design.designLayoutKey(), "templateId", "template", "templateVersion", 6));
    }

    private Mono<PrintTemplateBinding> persist(PrintTemplateBinding value) {
        var metadata = value.getMetadata();
        metadata.setVersion(metadata.getVersion() == null ? 1L : metadata.getVersion() + 1);
        value.validateStored();
        records.put(metadata.getName(), value);
        return Mono.just(value);
    }

    private void design(long capacity, boolean enabled) {
        design.setSpec(new CardDesign.Spec("station", "Test", new CardDesign.Usages(true, true, false),
            "A", enabled, false, capacity, 10, "owner", Instant.EPOCH, "owner", Instant.EPOCH));
    }

    private void template(String scope, String key, boolean deleted) {
        var doc = PrintDocument.template(PrintUpload.parseJson("""
            {"format":"qsl-print-template","version":1,"id":"local","name":"Sample","unit":"mm",
             "page":{"width":175,"height":125},"assets":{},"background":null,
             "fields":[{"name":"test","type":"string","systemKey":"%s"}],
             "elements":[{"id":"box","type":"text","binding":"test","x":2,"y":4,"width":48,"height":10,
                "font":{"family":"Sample","sizePt":12}}]}
            """.formatted(key)));
        template.setSpec(new PrintConfiguration.Spec(scope, PrintConfiguration.Kind.TEMPLATE, doc, deleted,
            "owner", Instant.EPOCH, "owner", Instant.EPOCH));
    }

    private WebTestClient.ResponseSpec post(String path, Object body) {
        return http.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()
            .expectHeader().valueEquals("Cache-Control", "no-store");
    }

    private void state(String state) {
        http.get().uri(PATH).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].state").isEqualTo(state)
            .jsonPath("$.items[0].content").doesNotExist();
    }

    @Test
    void confirmsOnlyTheObservedRevisionAndNeverRevivesAnUnlinkedRecord() {
        post(PATH, input).expectStatus().isOk().expectBody().jsonPath("$.version").isEqualTo(2);
        var path = PATH + "/" + records.keySet().iterator().next();
        state("READY");
        template("station", "qsos[0].call", false);
        template.getMetadata().setVersion(8L);
        state("TEMPLATE_CHANGED");
        template("station", "card.cardId", false);
        state("READY");
        template("station", "qsos[0].call", false);
        design(2, true);
        state("DESIGN_CHANGED");
        design(1, false);
        state("DESIGN_UNAVAILABLE");
        design(1, true);
        template("station", "qsos[0].call", true);
        state("TEMPLATE_UNAVAILABLE");
        template("station", "qsos[0].call", false);
        var body = Map.of("version", 2, "designLayoutKey", design.designLayoutKey(),
            "templateId", "template", "templateVersion", 8);
        http.put().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()
            .expectStatus().isOk().expectBody().jsonPath("$.state").isEqualTo("READY");
        http.put().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()
            .expectStatus().isEqualTo(409);
        post(PATH, input).expectStatus().isOk().expectBody().jsonPath("$.version").isEqualTo(4);
        post(path + "/delete", Map.of("version", 4)).expectStatus().isOk();
        post(PATH, input).expectStatus().isOk().expectBody().jsonPath("$.deleted").isEqualTo(true);
        http.get().uri(PATH).exchange().expectStatus().isOk().expectBody().jsonPath("$.items").isEmpty();
        assertThat(events).extracting(AuditEvent::action).containsExactly("CREATE", "CONFIRM", "DELETE");
        assertThat(events.get(1).changes()).anyMatch(c -> c.field().equals("templateRevision") && !c.before().equals(c.after()));
    }

    @Test
    void pendingDeletionHoldsTheUniqueKeyUntilAManagerRepairsTheAudit() {
        auditDown = true;
        post(PATH, input).expectStatus().isEqualTo(503);
        state("AUDIT_PENDING");
        var path = PATH + "/" + records.keySet().iterator().next();
        auditDown = false;
        post(path + "/retry-audit", Map.of("version", 1)).expectStatus().isOk();
        auditDown = true;
        post(path + "/delete", Map.of("version", 2)).expectStatus().isEqualTo(503);
        state("AUDIT_PENDING");
        manager = false;
        http.get().uri(PATH).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.canManage").isEqualTo(false).jsonPath("$.items").isEmpty();
        post(path + "/retry-audit", Map.of("version", 3)).expectStatus().isForbidden();
        manager = true;
        auditDown = false;
        input.put("requestId", UUID.randomUUID().toString());
        post(PATH, input).expectStatus().isEqualTo(409);
        post(path + "/retry-audit", Map.of("version", 3)).expectStatus().isOk();
        post(PATH, input).expectStatus().isOk();
        assertThat(events).extracting(AuditEvent::action).containsExactly("CREATE", "DELETE", "CREATE");
    }

    @Test
    void enforcesScopeCapacityVersionAndStrictInputBeforeWriting() {
        manager = false;
        post(PATH, input).expectStatus().isForbidden();
        post(PATH, " ".repeat(4097)).expectStatus().value(code -> assertThat(code).isEqualTo(413)).expectBody()
            .jsonPath("$.message").isEqualTo("请求不能超过 4096 字节");
        manager = true;
        blocked = true;
        post(PATH, input).expectStatus().isForbidden();
        blocked = false;
        post(PATH.replace("station", "other"), input).expectStatus().isNotFound();
        template("other", "card.cardId", false);
        post(PATH, input).expectStatus().isNotFound();
        template("station", "sender.phone", false);
        post(PATH, input).expectStatus().isEqualTo(409);
        template("station", "card.cardId", false);
        design(2, true);
        post(PATH, input).expectStatus().isEqualTo(409);
        input.put("designLayoutKey", design.designLayoutKey());
        post(PATH, input).expectStatus().isEqualTo(409);
        input.put("cardType", "EYEBALL_OFFLINE");
        post(PATH, input).expectStatus().isEqualTo(409);
        input.put("cardType", "EYEBALL_ONLINE");
        input.put("templateVersion", 4);
        post(PATH, input).expectStatus().isEqualTo(409);
        input.put("templateVersion", "6");
        post(PATH, input).expectStatus().isBadRequest();
        input.put("templateVersion", 6);
        input.put("printer", "local");
        post(PATH, input).expectStatus().isBadRequest();
        input.remove("printer");
        assertThat(records).isEmpty();
        post(PATH, input).expectStatus().isOk();
        input.put("cardType", "QSL");
        post(PATH, input).expectStatus().isEqualTo(409);
    }
}
