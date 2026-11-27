package com.bi1kbu.qsl.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.callsign.ActivityModels;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.SharedContestPresetService;
import com.bi1kbu.qsl.security.AccessControl;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

class ActivityEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final ActivityService service = mock(ActivityService.class);
    private final SharedContestPresetService presets = mock(SharedContestPresetService.class);
    private final AccessControl.Actor actor = new AccessControl.Actor("alice", false, true, true);
    private WebTestClient http;
    private static final String PATH = "/instances/a/activities";

    @BeforeEach
    void setup() {
        when(access.currentActor()).thenReturn(Mono.just(actor));
        http = WebTestClient.bindToRouterFunction(new ActivityEndpoint(access, service, presets).endpoint()).build();
    }

    @Test
    void routesSharedPresetsBeforeActivityDetailsWithExplicitScope() {
        when(presets.listForActivity(actor, "a", 2, 20))
            .thenReturn(Mono.just(new SharedContestPresetService.Page(List.of(), 2, 20, 0)));
        http.get().uri(PATH + "/contest-presets?page=2").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody().jsonPath("page").isEqualTo(2);
        verify(presets).listForActivity(actor, "a", 2, 20);
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"?page=0", "?size=101", "?page=1.5", "?deleted=1", "?deleted="})
    void rejectsInvalidFiltersBeforeBusinessQuery(String suffix) {
        http.get().uri(PATH + suffix).exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @Test
    void usesExplicitScopeAndFilters() {
        when(service.list(actor, "a", "野外", true, 2, 20))
            .thenReturn(Mono.just(new ActivityModels.Page(List.of(), 2, 20, 0)));
        http.get().uri(builder -> builder.path(PATH).queryParam("query", "野外")
                .queryParam("deleted", true).queryParam("page", 2).build()).exchange()
            .expectStatus().isOk().expectBody().jsonPath("page").isEqualTo(2);
        verify(service).list(actor, "a", "野外", true, 2, 20);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{}", "{\"version\":1}", "{\"version\":1.5,\"deleted\":true}"})
    void missingStateCannotRestoreActivity(String json) {
        http.post().uri(PATH + "/id/state").contentType(MediaType.APPLICATION_JSON).bodyValue(json)
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"startsAt\":\"2026-10-21T12:34\"}", "{\"endsAt\":\"wrong\"}"})
    void rejectsInvalidOrUnzonedTimeWithoutGuessingTimezone(String json) {
        http.post().uri(PATH).contentType(MediaType.APPLICATION_JSON).bodyValue(json)
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.5", "\"2\""})
    void presetRowUsesExactJsonIntegers(String row) {
        String json = """
            {"regularPreset":{"version":1,"fields":[
              {"name":"对方完整呼号","adifKey":"CALL","type":"SYSTEM","required":true,"row":%s}]}}
            """.formatted(row);
        http.post().uri(PATH).contentType(MediaType.APPLICATION_JSON).bodyValue(json)
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(service);
    }
}
