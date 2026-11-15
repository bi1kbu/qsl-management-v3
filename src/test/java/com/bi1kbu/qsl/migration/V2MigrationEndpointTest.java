package com.bi1kbu.qsl.migration;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
    @ValueSource(strings = {"/v2-migration/preview", "/v2-migration/task/confirm", "/v2-migration/task/continue"})
    void missingBodyNeverStartsOrResumesWork(String path) {
        http.post().uri(path).contentType(MediaType.APPLICATION_JSON).exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service, archive);
    }

    @Test void archivePaginationDoesNotExposeOriginalText() {
        when(archive.list(admin, "task", 2, "StationCard")).thenReturn(Mono.just(
            new V2MigrationArchive.Page(2, 21, List.of("StationCard"), List.of(new V2MigrationArchive.Row(20, "StationCard", "old")))));
        http.get().uri("/v2-migration/task/archive?page=2&kind=StationCard").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody()
            .jsonPath("items[0].ordinal").isEqualTo(20).jsonPath("items[0].originalJson").doesNotExist();
        verify(archive).list(admin, "task", 2, "StationCard");
    }

    @Test void malformedOrdinalIsRejectedBeforeReadingSource() {
        http.get().uri("/v2-migration/task/archive/1.5").exchange().expectStatus().isBadRequest();
        verifyNoInteractions(archive);
    }
}
