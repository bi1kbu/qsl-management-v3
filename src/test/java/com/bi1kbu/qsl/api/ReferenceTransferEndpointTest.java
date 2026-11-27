package com.bi1kbu.qsl.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.reference.EquipmentCatalogFile;
import com.bi1kbu.qsl.reference.EquipmentService;
import com.bi1kbu.qsl.reference.ReferenceDataTransfer;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

class ReferenceTransferEndpointTest {
    private static final String EQUIPMENT = "/equipment-catalog";
    private static final String BUREAUS = "/reference-transfers/bureaus";
    private static final String PROFILES = "/reference-transfers/profiles";
    private final Actor admin = new Actor("admin", true, true, true);
    private final AccessControl access = mock(AccessControl.class);
    private final EquipmentService equipment = mock(EquipmentService.class);
    private final ReferenceDataTransfer transfer = mock(ReferenceDataTransfer.class);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(
        new ReferenceTransferEndpoint(access, equipment, transfer).endpoint()).build();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void neitherOperatorsNorCallsignAdministratorsCanReadOrWriteFiles(boolean callsignAdmin) {
        when(access.currentActor()).thenReturn(Mono.just(new Actor("operator", false, callsignAdmin, true)));
        for (String path : List.of(EQUIPMENT, BUREAUS, PROFILES)) {
            http.get().uri(path).exchange().expectStatus().isForbidden()
                .expectHeader().valueEquals("Cache-Control", "no-store");
            http.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange()
                .expectStatus().isForbidden();
        }
        verifyNoInteractions(equipment, transfer);
    }

    @Test
    void equipmentCatalogKeepsItsFileFormatAtTheExistingPath() {
        when(access.currentActor()).thenReturn(Mono.just(admin));
        String catalog = "{\"version\":1,\"brands\":[],\"models\":[]}";
        byte[] bytes = catalog.getBytes(StandardCharsets.UTF_8);
        when(equipment.importCatalog(admin, bytes)).thenReturn(Mono.just(new EquipmentCatalogFile.ImportResult(0, 0, 2, 1)));
        when(equipment.exportCatalog(admin)).thenReturn(Mono.just(bytes));

        http.post().uri(EQUIPMENT).contentType(MediaType.APPLICATION_JSON).bodyValue(catalog).exchange()
            .expectStatus().isOk().expectBody().jsonPath("modelsAdded").isEqualTo(2);
        verify(equipment).importCatalog(admin, bytes);
        http.get().uri(EQUIPMENT).exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Content-Disposition", "attachment; filename=\"qsl-equipment-catalog.json\"")
            .expectBody().json(catalog);
    }

    @Test
    void readsFileBytesAndReturnsSkippedProfileRows() {
        when(access.currentActor()).thenReturn(Mono.just(admin));
        String source = "{\"version\":1,\"kind\":\"qsl-shared-profiles\",\"entries\":[]}";
        byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
        when(transfer.importProfiles(admin, bytes)).thenReturn(Mono.just(new ReferenceDataTransfer.ImportResult(0,
            List.of(new ReferenceDataTransfer.Skipped(1, "BA1ABC", "已有档案")))));
        when(transfer.exportProfiles(admin)).thenReturn(Mono.just(bytes));

        http.post().uri(PROFILES).contentType(MediaType.APPLICATION_JSON).bodyValue(source).exchange()
            .expectStatus().isOk().expectBody().jsonPath("skipped[0].name").isEqualTo("BA1ABC");
        http.get().uri(PROFILES).exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Content-Disposition", "attachment; filename=\"qsl-shared-profiles.json\"")
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody(byte[].class).isEqualTo(bytes);
    }
}
