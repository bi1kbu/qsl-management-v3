package com.bi1kbu.qsl.printing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignProfile;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunctions;
import reactor.core.publisher.Mono;
import run.halo.app.plugin.PluginContext;

class PrintEndpointTest {
    private final AccessControl accounts = mock(AccessControl.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final AccessControl.Actor actor = new AccessControl.Actor("owner", false, true, true, true);
    private WebTestClient http;

    @BeforeEach
    void setup() {
        var context = mock(PluginContext.class);
        when(context.getVersion()).thenReturn("3.0.57");
        when(accounts.currentActor()).thenReturn(Mono.just(actor));
        var api = new PrintEndpoint(new PrintAccess(accounts), callsigns, audit, context);
        http = WebTestClient.bindToRouterFunction(api.endpoint()).build();
    }

    @Test
    void currentRoleIsRequiredEvenForAnAlreadyAuthenticatedAccount() {
        http.get().uri("/print-info").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody()
            .jsonPath("$.username").isEqualTo("owner")
            .jsonPath("$.pluginVersion").isEqualTo("3.0.57").jsonPath("$.apiVersion").isEqualTo(1)
            .jsonPath("$.printConfigCapabilities.systemFields").isEqualTo(true)
            .jsonPath("$.printConfigCapabilities.maxImagePixels").isEqualTo(25_000_000)
            .jsonPath("$.printConfigCapabilities.maxVerificationSheets").isEqualTo(10)
            .jsonPath("$.printConfigCapabilities.numericPaperSource").isEqualTo(true)
            .jsonPath("$.printConfigCapabilities.cardTemplateBindings").isEqualTo(true);
        when(accounts.currentActor()).thenReturn(Mono.just(new AccessControl.Actor("owner", false, false, true)));
        for (var route : List.of("/print-info", "/print-instances", "/print-instances/a/sender")) {
            http.get().uri(route).exchange().expectStatus().isForbidden()
                .expectHeader().valueEquals("Cache-Control", "no-store");
        }
        verifyNoInteractions(callsigns, audit);
    }

    @Test
    void instancesAreMinimalAndOnlyTheAuditedSenderIncludesPostalData() {
        var profile = new CallsignProfile(null, "北京市海淀区", "示例路  12号", "张三", "010000", "中国", "101",
            "hidden@example.invalid", null, "18 Test Road", "Zhang", "010000", "China", null, "secret@example.invalid");
        var instance = new ApiModels.Instance("a", "BI1AAA", "private", null, null, null, 3L,
            profile, null, null, false, false);
        when(callsigns.listCardInstances(actor)).thenReturn(Mono.just(new ApiModels.Instances(
            List.of(instance), List.of(), true, false, false, false)));
        http.get().uri("/print-instances").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].callsignId").isEqualTo("a")
            .jsonPath("$.items[0].profile").doesNotExist()
            .jsonPath("$.items[0].addressLine1").doesNotHaveJsonPath()
            .jsonPath("$.items[0].addressLine2En").doesNotHaveJsonPath()
            .jsonPath("$.items[0].ownerUsername").doesNotExist();
        verifyNoInteractions(audit);

        when(callsigns.get(actor, "a")).thenReturn(Mono.just(instance));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> {
            AuditEvent event = call.getArgument(0);
            assertThat(event.actor()).isEqualTo("owner");
            assertThat(event.callsignId()).isEqualTo("a");
            assertThat(event.action()).isEqualTo("READ_CONTACT");
            assertThat(event.changes()).isEmpty();
            return Mono.empty();
        }).thenReturn(Mono.error(new IllegalStateException("offline")));
        String path = "/print-instances/a/sender";
        http.get().uri(path).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.recipient").isEqualTo("张三")
            .jsonPath("$.addressLine1").isEqualTo("北京市海淀区")
            .jsonPath("$.addressLine2").isEqualTo("示例路  12号")
            .jsonPath("$.addressLine1En").hasJsonPath().jsonPath("$.addressLine1En").isEmpty()
            .jsonPath("$.addressLine2En").isEqualTo("18 Test Road")
            .jsonPath("$.country").isEqualTo("中国").jsonPath("$.countryEn").isEqualTo("China")
            .jsonPath("$.address").doesNotHaveJsonPath().jsonPath("$.addressEn").doesNotHaveJsonPath()
            .jsonPath("$.phone").isEqualTo("101").jsonPath("$.postalCode").isEqualTo("010000")
            .jsonPath("$.email").doesNotExist().jsonPath("$.emailEn").doesNotExist();
        http.get().uri(path).exchange().expectStatus().isEqualTo(503).expectBody()
            .jsonPath("$.addressLine1").doesNotHaveJsonPath().jsonPath("$.addressLine2En").doesNotHaveJsonPath();
    }

    private final WebTestClient batch = WebTestClient.bindToRouterFunction(RouterFunctions.route()
        .GET("/batch", request -> PrintAccess.respond(Mono.fromSupplier(() -> PrintAccess.ids(request))))
        .build()).build();

    @Test
    void batchAllowsThirtyDifferentIdsInSelectionOrder() {
        var ids = IntStream.rangeClosed(1, 30).mapToObj(n -> "card-" + n).toList();
        batch.get().uri("/batch?ids=" + String.join(",", ids)).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$").value(value -> assertThat(value).isEqualTo(ids));
        batch.get().uri("/batch?ids=" + String.join(",", ids) + ",extra").exchange().expectStatus().isBadRequest();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?ids", "?ids=", "?ids=a,a", "?ids=,b", "?ids=a,", "?ids=a/b", "?ids=a&ids=b"})
    void invalidBatchesFailExplicitly(String query) {
        batch.get().uri("/batch" + query).exchange().expectStatus().isBadRequest();
    }
}
