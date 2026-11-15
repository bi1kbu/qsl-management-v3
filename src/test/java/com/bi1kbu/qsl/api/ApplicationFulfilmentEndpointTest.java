package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationAllocation;
import com.bi1kbu.qsl.application.ApplicationFulfilment;
import com.bi1kbu.qsl.application.ApplicationFulfilmentService;
import com.bi1kbu.qsl.application.ApplicationReadModels;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.security.AccessControl;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import org.yaml.snakeyaml.Yaml;
import reactor.core.publisher.Mono;
import run.halo.app.extension.GroupVersion;

class ApplicationFulfilmentEndpointTest {
    private static final String ROOT = "/instances/instance-a/applications/application-b";
    private static final Instant NOW = Instant.parse("2026-11-11T12:00:00Z");
    private final AccessControl access = mock(AccessControl.class);
    private final ApplicationFulfilmentService fulfilment = mock(ApplicationFulfilmentService.class);
    private final AccessControl.Actor actor = new AccessControl.Actor("triggering-operator", false, false, true);
    private final ApplicationFulfilmentEndpoint endpoint = new ApplicationFulfilmentEndpoint(access, fulfilment);
    private WebTestClient http;

    @BeforeEach
    void setup() {
        when(access.currentActor()).thenReturn(Mono.just(actor));
        http = WebTestClient.bindToRouterFunction(endpoint.endpoint()).build();
    }

    @Test
    void endpointsBelongToTheAuthenticatedConsoleGroup() {
        assertThat(endpoint.groupVersion()).isEqualTo(new GroupVersion("console.api.qsl.halo.run", "v1alpha1"));
    }

    @ParameterizedTest
    @MethodSource("routes")
    void authenticationPrecedesDecodingAndBusinessCalls(HttpMethod method, String path) {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));

        http.method(method).uri(path + "?token=ignored").contentType(MediaType.APPLICATION_JSON).bodyValue("{")
            .exchange().expectStatus().isUnauthorized().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(401).jsonPath("message").isEqualTo("请先登录");

        verifyNoInteractions(fulfilment);
    }

    @Test
    void previewUsesPathScopeAndExposesTheSavedRunnerAndPerCardResults() {
        when(fulfilment.preview(actor, "instance-a", "application-b")).thenReturn(Mono.just(view()));

        http.get().uri(ROOT + "/build?callsignId=other&id=other-application")
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("application.id").isEqualTo("application-b")
            .jsonPath("application.callsignId").isEqualTo("instance-a")
            .jsonPath("runner").isEqualTo("original-runner")
            .jsonPath("state").isEqualTo("PAUSED")
            .jsonPath("hasCreatedCards").isEqualTo(true)
            .jsonPath("items[0].result.cardId").isEqualTo("card-a")
            .jsonPath("items[0].result.actor").isEqualTo("original-runner")
            .jsonPath("application.progressToken").doesNotExist()
            .jsonPath("application.submissionDigest").doesNotExist()
            .jsonPath("application.delivery").doesNotExist();

        verify(fulfilment).preview(actor, "instance-a", "application-b");
        verifyNoMoreInteractions(fulfilment);
    }

    @Test
    void firstPreviewExposesCurrentReservationsAndTheProposedGroupsWithoutAnExecutionSession() {
        var summary = new ApplicationReadModels.Summary("application-b", "instance-a", 8L, CardApplication.Kind.QSL,
            "BI1AAA", "BG1ABC", NOW.minusSeconds(60), CardApplication.State.APPROVED,
            CardApplication.Route.DIRECT, 3, false, false);
        var preview = new ApplicationFulfilmentService.View(summary, null, null, null, null, false, false,
            new ApplicationFulfilmentService.ReservationPlan(3, 2), List.of(
                new ApplicationFulfilmentService.Item(new ApplicationAllocation(4, "design-a", List.of()), null),
                new ApplicationFulfilmentService.Item(new ApplicationAllocation(5, "design-a", List.of()), null)), List.of());
        when(fulfilment.preview(actor, "instance-a", "application-b")).thenReturn(Mono.just(preview));

        http.get().uri(ROOT + "/build").exchange().expectStatus().isOk().expectBody()
            .jsonPath("reservationPlan.reservedCards").isEqualTo(3)
            .jsonPath("reservationPlan.plannedCards").isEqualTo(2)
            .jsonPath("items[0].plan.number").isEqualTo(4)
            .jsonPath("items[1].plan.number").isEqualTo(5)
            .jsonPath("hasCreatedCards").isEqualTo(false)
            .jsonPath("runner").isEmpty()
            .jsonPath("startedAt").isEmpty();
    }

    @Test
    void confirmationAndContinuationUseOnePostRouteAndFreshBodyVersions() {
        var input = new ApplicationFulfilmentService.Confirm(7L, Map.of("design-a", 9L, "design-b", 11L));
        when(fulfilment.confirm(actor, "instance-a", "application-b", input)).thenReturn(Mono.just(view()));

        http.post().uri(ROOT + "/build?version=99&callsignId=other&id=other-application")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("""
                {"version":7,"designVersions":{"design-a":9,"design-b":11}}
                """)
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("runner").isEqualTo("original-runner");

        verify(fulfilment).confirm(actor, "instance-a", "application-b", input);
        verifyNoMoreInteractions(fulfilment);
    }

    @Test
    void endingAnItemDecodesExactLongInputsAndKeepsThePathIdentity() {
        var input = new ApplicationFulfilmentService.EndItem(7L, 2L, "不再办理此卡款");
        when(fulfilment.endItem(actor, "instance-a", "application-b", input)).thenReturn(Mono.just(view()));

        http.post().uri(ROOT + "/end-item?number=99&callsignId=other&id=other-application")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("""
                {"version":7,"number":2,"reason":"不再办理此卡款"}
                """)
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store");

        verify(fulfilment).endItem(actor, "instance-a", "application-b", input);
        verifyNoMoreInteractions(fulfilment);
    }

    @ParameterizedTest
    @MethodSource("invalidBodies")
    void malformedBodiesAndNonintegerVersionsOrItemNumbersNeverReachTheService(String path, String body) {
        http.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
            .exchange().expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(400);

        verifyNoInteractions(fulfilment);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404, 409, 503})
    void servicePermissionsScopeAndStateErrorsKeepTheirStatus(int status) {
        var failure = new ResponseStatusException(HttpStatus.valueOf(status), "合成业务错误");
        when(fulfilment.preview(any(), anyString(), anyString())).thenReturn(Mono.error(failure));
        when(fulfilment.confirm(any(), anyString(), anyString(), any())).thenReturn(Mono.error(failure));
        when(fulfilment.endItem(any(), anyString(), anyString(), any())).thenReturn(Mono.error(failure));

        http.get().uri(ROOT + "/build").exchange().expectStatus().isEqualTo(status)
            .expectHeader().valueEquals("Cache-Control", "no-store");
        for (var path : List.of("/build", "/end-item")) {
            http.post().uri(ROOT + path).contentType(MediaType.APPLICATION_JSON).bodyValue("{\"version\":7}")
                .exchange().expectStatus().isEqualTo(status).expectHeader().valueEquals("Cache-Control", "no-store")
                .expectBody().jsonPath("status").isEqualTo(status).jsonPath("message").isEqualTo("合成业务错误");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"error", "empty", "throw"})
    void unknownOrEmptyResultsCannotLeakStorageDetailsOrBecomeSuccess(String failure) {
        if (failure.equals("throw")) {
            when(fulfilment.preview(actor, "instance-a", "application-b"))
                .thenThrow(new IllegalStateException("PRIVATE_STORAGE_TOKEN"));
        } else {
            when(fulfilment.preview(actor, "instance-a", "application-b")).thenReturn(failure.equals("empty")
                ? Mono.empty() : Mono.error(new IllegalStateException("PRIVATE_STORAGE_TOKEN")));
        }

        http.get().uri(ROOT + "/build").exchange().expectStatus().isEqualTo(503)
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody(String.class)
            .value(body -> assertThat(body).contains("503").doesNotContain("PRIVATE_STORAGE_TOKEN"));
    }

    @ParameterizedTest
    @MethodSource("absentRoutes")
    void onlyTheThreeAuthenticatedRoutesAreExposed(HttpMethod method, String path) {
        http.method(method).uri(path).exchange().expectStatus().isNotFound();
        verifyNoInteractions(access, fulfilment);
    }

    @Test
    void rolesGrantOnlyTheExactConsoleMethodsAndNeverAnonymousBuildAccess() throws IOException {
        var roles = new ArrayList<Map<?, ?>>();
        try (var input = getClass().getResourceAsStream("/extensions/qsl-roles.yaml")) {
            assertThat(input).isNotNull();
            new Yaml().loadAll(input).forEach(value -> roles.add((Map<?, ?>) value));
        }
        var operator = roles.stream().filter(role -> AccessControl.OPERATOR_ROLE.equals(
            ((Map<?, ?>) role.get("metadata")).get("name"))).findFirst().orElseThrow();
        assertThat(allows(operator, "instances/applications/build", "get")).isTrue();
        assertThat(allows(operator, "instances/applications/build", "create")).isTrue();
        assertThat(allows(operator, "instances/applications/end-item", "create")).isTrue();
        for (var verb : List.of("list", "update", "delete")) {
            assertThat(allows(operator, "instances/applications/build", verb)).isFalse();
            assertThat(allows(operator, "instances/applications/end-item", verb)).isFalse();
        }
        assertThat(allows(operator, "instances/applications/end-item", "get")).isFalse();
        for (var role : roles) {
            var labels = (Map<?, ?>) ((Map<?, ?>) role.get("metadata")).get("labels");
            if (!"true".equals(labels.get("rbac.authorization.halo.run/aggregate-to-anonymous"))) { continue; }
            for (var verb : List.of("get", "list", "create", "update", "delete")) {
                assertThat(allows(role, "instances/applications/build", verb)).isFalse();
                assertThat(allows(role, "instances/applications/end-item", verb)).isFalse();
            }
        }
    }

    private static boolean allows(Map<?, ?> role, String resource, String verb) {
        return ((List<?>) role.get("rules")).stream().map(value -> (Map<?, ?>) value)
            .anyMatch(rule -> List.of("console.api.qsl.halo.run").equals(rule.get("apiGroups"))
                && rule.get("resources") instanceof List<?> resources && resources.contains(resource)
                && ((List<?>) rule.get("verbs")).contains(verb));
    }

    private static Stream<Arguments> routes() {
        return Stream.of(Arguments.of(HttpMethod.GET, ROOT + "/build"),
            Arguments.of(HttpMethod.POST, ROOT + "/build"), Arguments.of(HttpMethod.POST, ROOT + "/end-item"));
    }

    private static Stream<Arguments> invalidBodies() {
        var malformed = Stream.of("/build", "/end-item").flatMap(path ->
            Stream.of("", "null", "{", "[]", "{\"version\":1.5}", "{\"version\":\"7\"}",
                "{\"version\":true}", "{\"version\":9223372036854775808}")
                .map(body -> Arguments.of(ROOT + path, body)));
        var invalidNumbers = Stream.of("1.5", "\"2\"", "true", "9223372036854775808").flatMap(number -> Stream.of(
            Arguments.of(ROOT + "/build", "{\"version\":7,\"designVersions\":{\"design-a\":" + number + "}}"),
            Arguments.of(ROOT + "/end-item", "{\"version\":7,\"number\":" + number + ",\"reason\":\"结束\"}")));
        return Stream.concat(malformed, invalidNumbers);
    }

    private static Stream<Arguments> absentRoutes() {
        return Stream.of(Arguments.of(HttpMethod.GET, ROOT + "/end-item"),
            Arguments.of(HttpMethod.PUT, ROOT + "/build"), Arguments.of(HttpMethod.DELETE, ROOT + "/build"),
            Arguments.of(HttpMethod.POST, ROOT + "/build/continue"), Arguments.of(HttpMethod.POST, ROOT + "/build/end-item"),
            Arguments.of(HttpMethod.POST, "/applications/application-b/build"),
            Arguments.of(HttpMethod.POST, "/application-progress/build"));
    }

    private static ApplicationFulfilmentService.View view() {
        var summary = new ApplicationReadModels.Summary("application-b", "instance-a", 8L, CardApplication.Kind.QSL,
            "BI1AAA", "BG1ABC", NOW.minusSeconds(60), CardApplication.State.APPROVED,
            CardApplication.Route.DIRECT, 1, false, false);
        var plan = new ApplicationAllocation(1, "design-a", List.of());
        var result = new ApplicationFulfilment.Result(1, ApplicationFulfilment.ItemState.CREATED, "card-a", null,
            "original-runner", NOW);
        return new ApplicationFulfilmentService.View(summary, "original-runner", NOW, ApplicationFulfilment.State.PAUSED,
            "等待核对卡款", false, true, null, List.of(new ApplicationFulfilmentService.Item(plan, result)), List.of());
    }
}
