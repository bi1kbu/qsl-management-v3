package com.bi1kbu.qsl.printing;

import static com.bi1kbu.qsl.printing.PrintConfigurationFixtures.calibration;
import static com.bi1kbu.qsl.printing.PrintConfigurationFixtures.template;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

class PrintConfigurationEndpointTest {
    private static final String TEMPLATES = "/print-instances/station/templates";
    private static final String PROFILES = "/print-instances/station/printer-profiles";
    private final Map<String, PrintConfiguration> records = new HashMap<>();
    private final List<AuditEvent> events = new ArrayList<>();
    private Actor actor = new Actor("helper", false, false, true, true);
    private boolean manager;
    private boolean blocked;
    private boolean auditDown;
    private WebTestClient http;

    @BeforeEach
    void setup() {
        var accounts = mock(AccessControl.class);
        var callsigns = mock(CallsignService.class);
        var audit = mock(AuditWriter.class);
        var client = mock(ReactiveExtensionClient.class);
        when(accounts.currentActor()).thenAnswer(call -> Mono.just(actor));
        when(callsigns.cardContext(any(), anyString())).thenAnswer(call -> {
            var grants = new ApiModels.InstancePermissions(false, false, false, false, manager, manager,
                false, false, false, false, false, false, false);
            return Mono.just(new ApiModels.Instance(call.getArgument(1), "ZZ9TST", "owner", null, null,
                grants, 1, null, null, null, false, blocked));
        });
        when(audit.append(any())).thenAnswer(call -> auditDown ? Mono.error(new IllegalStateException("offline"))
            : Mono.fromRunnable(() -> events.add(call.getArgument(0))));
        when(client.fetch(eq(PrintConfiguration.class), anyString()))
            .thenAnswer(call -> Mono.justOrEmpty(records.get((String) call.getArgument(1))));
        when(client.listAll(eq(PrintConfiguration.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.fromIterable(records.values()));
        when(client.create(any(PrintConfiguration.class))).thenAnswer(call -> persist(call.getArgument(0)));
        when(client.update(any(PrintConfiguration.class))).thenAnswer(call -> persist(call.getArgument(0)));
        var queue = new CallsignOperations(new QslMaintenance());
        queue.indexesReady();
        var access = new PrintAccess(accounts);
        var service = new PrintConfigurationService(client, queue, access, callsigns, audit);
        http = WebTestClient.bindToRouterFunction(new PrintConfigurationEndpoint(access, service).endpoint()).build();
    }

    private Mono<PrintConfiguration> persist(PrintConfiguration value) {
        var metadata = value.getMetadata();
        metadata.setVersion(metadata.getVersion() == null ? 1L : metadata.getVersion() + 1);
        value.validateStored();
        records.put(metadata.getName(), value);
        return Mono.just(value);
    }

    private WebTestClient.ResponseSpec post(String path, String body) {
        return http.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()
            .expectHeader().valueEquals("Cache-Control", "no-store");
    }

    private WebTestClient.ResponseSpec update(String path, String content, long version) {
        return http.put().uri(path).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"version\":" + version + ",\"content\":" + content + "}").exchange();
    }

    private static String createBody(String json) {
        return "{\"requestId\":\"" + UUID.randomUUID() + "\",\"content\":" + json + "}";
    }

    @Test
    void templateListingAndDetailGiveTheSameRevisionAndCapacityWithoutLeakingTheLayout() {
        var content = """
            {"format":"qsl-print-template","version":1,"id":"local","name":"单通联","unit":"mm",
             "page":{"width":175,"height":125},"assets":{},"background":null,
             "fields":[{"name":"对方","type":"string","systemKey":"qsos[0].call"}],
             "elements":[{"id":"call","type":"text","x":5,"y":10,"width":50,"height":15,
                          "font":{"family":"Sample","sizePt":12},"binding":"对方"}]}
            """;
        post(TEMPLATES, createBody(content)).expectStatus().isOk();
        var record = records.values().iterator().next();
        var revision = PrintTemplateMetadata.of(record).templateRevision();
        http.get().uri(TEMPLATES).exchange().expectStatus().isOk().expectBody()
            .jsonPath("items[0].templateRevision").isEqualTo(revision)
            .jsonPath("items[0].bindingHints.supportedTypes[0]").isEqualTo("QSL")
            .jsonPath("items[0].bindingHints.qsoCapacity").isEqualTo(1)
            .jsonPath("items[0].content").doesNotHaveJsonPath()
            .jsonPath("items[0].assets").doesNotHaveJsonPath();
        http.get().uri(TEMPLATES + "/" + record.getMetadata().getName()).exchange().expectStatus().isOk().expectBody()
            .jsonPath("summary.templateRevision").isEqualTo(revision)
            .jsonPath("summary.bindingHints.supportedTypes[0]").isEqualTo("QSL")
            .jsonPath("summary.bindingHints.qsoCapacity").isEqualTo(1)
            .jsonPath("content.elements[0].binding").isEqualTo("对方");
    }

    @Test
    void printReaderMayShareAndEditButOnlyManagerCanDelete() {
        var json = template().json();
        var request = createBody(json);
        post(TEMPLATES, request).expectStatus().isOk().expectBody().jsonPath("content").doesNotHaveJsonPath()
            .jsonPath("bindingHints.supportedTypes").isArray().jsonPath("bindingHints.supportedTypes").isEmpty()
            .jsonPath("bindingHints.qsoCapacity").hasJsonPath().jsonPath("bindingHints.qsoCapacity").isEmpty();
        String id = records.keySet().iterator().next();
        String path = TEMPLATES + "/" + id;
        post(TEMPLATES, request).expectStatus().isOk().expectBody().jsonPath("id").isEqualTo(id);
        post(TEMPLATES, request.replace("信封", "信纸")).expectStatus().isEqualTo(409);
        http.get().uri(TEMPLATES).exchange().expectStatus().isOk().expectBody()
            .jsonPath("canWrite").isEqualTo(true).jsonPath("canDelete").isEqualTo(false)
            .jsonPath("items.length()").isEqualTo(1).jsonPath("items[0].content").doesNotHaveJsonPath();
        http.get().uri(path).exchange().expectStatus().isOk().expectBody()
            .jsonPath("content.page.width").isEqualTo(175).jsonPath("summary.id").isEqualTo(id);
        http.get().uri(path.replace("station", "foreign")).exchange().expectStatus().isNotFound();
        http.get().uri(PROFILES + "/" + id).exchange().expectStatus().isNotFound();
        update(path.replace("station", "foreign"), json, 2).expectStatus().isNotFound();
        update(path, json.replace("信封", "信纸"), 2).expectStatus().isOk();
        update(path, json, 2).expectStatus().isEqualTo(409);
        post(path + "/delete", "{\"version\":4}").expectStatus().isForbidden();
        manager = true;
        blocked = true;
        update(path, json, 4).expectStatus().isForbidden();
        post(path + "/delete", "{\"version\":4}").expectStatus().isForbidden();
        blocked = false;
        post(path + "/delete", "{\"version\":4}").expectStatus().isOk();
        http.get().uri(path).exchange().expectStatus().isNotFound();
        assertThat(events).extracting(AuditEvent::action).containsExactly("CREATE", "READ", "UPDATE", "DELETE");
    }

    @Test
    void identicalModelAndPaperRequireExplicitUpdateAndAreIndependentByInstance() {
        var json = calibration().json();
        post(PROFILES, createBody(json)).expectStatus().isOk();
        String path = PROFILES + "/" + records.keySet().iterator().next();
        http.get().uri(PROFILES).exchange().expectStatus().isOk().expectBody()
            .jsonPath("items[0].templateRevision").doesNotHaveJsonPath()
            .jsonPath("items[0].bindingHints").doesNotHaveJsonPath();
        post(PROFILES, createBody(json.replace("Test Printer", "test printer"))).expectStatus().isEqualTo(409);
        post(PROFILES.replace("station", "foreign"), createBody(json)).expectStatus().isOk();
        post(PROFILES, createBody(json.replace("driver-default", "Manual"))).expectStatus().isOk();
        update(path, json.replace("landscape", "portrait"), 2).expectStatus().isEqualTo(409);
        update(path, json.replace("0.25", "0.35"), 2).expectStatus().isOk();
        http.get().uri(path).exchange().expectStatus().isOk().expectBody()
            .jsonPath("summary.templateRevision").doesNotHaveJsonPath()
            .jsonPath("summary.bindingHints").doesNotHaveJsonPath()
            .jsonPath("content.calibration.correctionMm.x").isEqualTo(0.35)
            .jsonPath("content.printer").doesNotHaveJsonPath();
        manager = true;
        post(path + "/delete", "{\"version\":4}").expectStatus().isOk();
        post(PROFILES, createBody(json)).expectStatus().isOk();
    }

    @Test
    void revokedRoleAndFailedAuditsNeverDeliverPrivateFiles() {
        auditDown = true;
        post(TEMPLATES, createBody(template().json())).expectStatus().isEqualTo(503);
        String path = TEMPLATES + "/" + records.keySet().iterator().next();
        http.get().uri(path).exchange().expectStatus().isEqualTo(409);
        auditDown = false;
        post(path + "/retry-audit", "{\"version\":1}").expectStatus().isOk();
        auditDown = true;
        http.get().uri(path).exchange().expectStatus().isEqualTo(503).expectBody()
            .jsonPath("content").doesNotHaveJsonPath();
        actor = new Actor("helper", false, false, true, false);
        http.get().uri(path).exchange().expectStatus().isForbidden();
        post(TEMPLATES, createBody(template().json())).expectStatus().isForbidden();
        assertThat(events).hasSize(1);
    }

    @Test
    void rejectsAmbiguousJsonAndNonIntegralVersions() {
        post(TEMPLATES, "{\"requestId\":\"x\",\"requestId\":\"y\"}").expectStatus().isBadRequest();
        post(TEMPLATES, createBody(template().json()) + "{}").expectStatus().isBadRequest();
        post(TEMPLATES + "/a/delete", "{\"version\":1.5}").expectStatus().isBadRequest();
        post(TEMPLATES, createBody(template().json()).replace("175", "175,\"width\":100"))
            .expectStatus().isBadRequest();
        assertThat(records).isEmpty();
    }
}
