package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class V2MigrationEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final V2MigrationService service = mock(V2MigrationService.class);
    private final V2MigrationArchive archive = mock(V2MigrationArchive.class);
    private final Actor admin = new Actor("admin", true, true, true);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(
        new V2MigrationEndpoint(access, service, archive).endpoint()).build();

    @BeforeEach void actor() { when(access.currentActor()).thenReturn(Mono.just(admin)); }

    @ParameterizedTest
    @ValueSource(strings = {"/v2-migration", "/v2-migration/task", "/v2-migration/task/archive", "/v2-migration/task/archive/0"})
    void unauthenticatedReadsDoNotExposePrivateMigrationRecords(String path) {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        http.get().uri(path).exchange().expectStatus().isUnauthorized()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service, archive);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v2-migration/preview", "/v2-migration/task/draft", "/v2-migration/task/confirm", "/v2-migration/task/continue"})
    void missingBodyNeverStartsOrResumesWork(String path) {
        http.post().uri(path).contentType(MediaType.APPLICATION_JSON).exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service, archive);
    }

    @ParameterizedTest
    @MethodSource("partialDrafts")
    void partialWizardDraftReachesTheService(String json, V2MigrationReview.Step step,
                                            V2MigrationReview.Values expected) {
        when(service.saveDraft(eq(admin), eq("task"), any(V2MigrationService.DraftInput.class)))
            .thenReturn(Mono.just(new V2MigrationService.Detail(null, null, Map.of(), Map.of(), null, Map.of())));

        http.post().uri("/v2-migration/task/draft").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"version\":3,\"step\":\"" + step.name() + "\",\"values\":" + json + "}")
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store");

        var input = ArgumentCaptor.forClass(V2MigrationService.DraftInput.class);
        verify(service).saveDraft(eq(admin), eq("task"), input.capture());
        assertThat(input.getValue()).isEqualTo(new V2MigrationService.DraftInput(3L, step, expected));
    }

    static Stream<Arguments> partialDrafts() {
        var designs = Map.of("design", new V2MigrationTargets.DesignChoice(
            new CardDesign.Usages(true, false, true), null, 1));
        var links = Map.of("received", new V2ReceivedLinkPlanning.Choice("card"));
        return Stream.of(
            Arguments.of("{\"confirmIgnored\":true}", V2MigrationReview.Step.SCOPE,
                new V2MigrationReview.Values(null, null, null, null, false, true)),
            Arguments.of("{\"callsign\":\"BI1OWN\"}", V2MigrationReview.Step.TARGET,
                new V2MigrationReview.Values("BI1OWN", null, null, null, false, false)),
            Arguments.of("""
                {"designs":{"design":{"usages":{"qsl":true,"eyeballOnline":false,"eyeballOffline":true},"order":1}}}
                """, V2MigrationReview.Step.DESIGNS,
                new V2MigrationReview.Values(null, null, designs, null, false, false)),
            Arguments.of("{\"receivedLinks\":{\"received\":{\"cardId\":\"card\"}}}", V2MigrationReview.Step.LINKS,
                new V2MigrationReview.Values(null, null, null, links, false, false)),
            Arguments.of("{\"confirmSnapshots\":true}", V2MigrationReview.Step.FINAL,
                new V2MigrationReview.Values(null, null, null, null, true, false)),
            Arguments.of("{}", V2MigrationReview.Step.SCOPE,
                new V2MigrationReview.Values(null, null, null, null, false, false)),
            Arguments.of("{\"confirmIgnored\":null,\"confirmSnapshots\":null}", V2MigrationReview.Step.FINAL,
                new V2MigrationReview.Values(null, null, null, null, false, false)));
    }

    @Test void archivePaginationDoesNotExposeOriginalText() {
        when(archive.list(admin, "task", 2, "StationCard", "DESC")).thenReturn(Mono.just(
            new V2MigrationArchive.Page(2, 21, List.of("StationCard"), List.of(new V2MigrationArchive.Row(20, "StationCard", "old")))));
        http.get().uri("/v2-migration/task/archive?page=2&kind=StationCard&order=DESC").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody()
            .jsonPath("items[0].ordinal").isEqualTo(20).jsonPath("items[0].originalJson").doesNotExist();
        verify(archive).list(admin, "task", 2, "StationCard", "DESC");
    }

    @Test void malformedOrdinalIsRejectedBeforeReadingSource() {
        http.get().uri("/v2-migration/task/archive/1.5").exchange().expectStatus().isBadRequest();
        verifyNoInteractions(archive);
    }
}
