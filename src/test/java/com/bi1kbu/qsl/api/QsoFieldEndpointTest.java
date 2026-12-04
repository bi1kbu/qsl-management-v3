package com.bi1kbu.qsl.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.security.AccessControl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

class QsoFieldEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final AccessControl.Actor actor = new AccessControl.Actor("operator", false, false, true);
    private WebTestClient http;

    @BeforeEach
    void setUp() {
        when(access.currentActor()).thenReturn(Mono.just(actor));
        http = WebTestClient.bindToRouterFunction(new QsoFieldEndpoint(access).endpoint()).build();
    }

    @Test
    void returnsStableAdifOptionsWithoutScientificFrequencyNotation() {
        http.get().uri("/qso-field-options").exchange()
            .expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().contentTypeCompatibleWith("application/json")
            .expectBody()
            .jsonPath("version").isEqualTo("3.1.8")
            .jsonPath("modes.FT8").isEmpty()
            .jsonPath("modes.MFSK[?(@ == 'MFSK128L')]").exists()
            .jsonPath("bands[8].name").isEqualTo("20m")
            .jsonPath("bands[8].from").isEqualTo("14")
            .jsonPath("bands[8].to").isEqualTo("14.35")
            .jsonPath("propModes[?(@ == 'EME')]").exists()
            .jsonPath("continents[?(@ == 'AN')]").exists()
            .jsonPath("arrlSections[?(@ == 'WMA')]").exists();
        verify(access).currentActor();
    }

    @Test
    void returnsOfficialAdifDataTypesForPresetChoices() {
        http.get().uri("/contest-field-catalog").exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("SRX").isEqualTo("Integer")
            .jsonPath("TX_PWR").isEqualTo("Number")
            .jsonPath("SRX_STRING").isEqualTo("String")
            .jsonPath("QSO_RANDOM").isEqualTo("Boolean")
            .jsonPath("PROP_MODE").isEqualTo("Enumeration")
            .jsonPath("ANTENNA").isEqualTo("String")
            .jsonPath("USERDEF1").doesNotExist();
    }

    @Test
    void readsTheStarterCoreRowsAndWidthsFromTheFieldEndpoint() {
        http.get().uri("/activity-preset-default").exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("version").isEqualTo(1)
            .jsonPath("fields[0].adifKey").isEqualTo("QSO_DATE")
            .jsonPath("fields[0].row").isEqualTo(1)
            .jsonPath("fields[0].width").isEqualTo("1/2")
            .jsonPath("fields[1].adifKey").isEqualTo("TIME_ON")
            .jsonPath("fields[1].row").isEqualTo(1)
            .jsonPath("fields[1].width").isEqualTo("1/2")
            .jsonPath("fields[2].adifKey").isEqualTo("CALL")
            .jsonPath("fields[2].row").isEqualTo(2)
            .jsonPath("fields[2].width").isEqualTo("1")
            .jsonPath("fields[3].adifKey").isEqualTo("FREQ")
            .jsonPath("fields[3].row").isEqualTo(3)
            .jsonPath("fields[3].width").isEqualTo("1/2")
            .jsonPath("fields[4].adifKey").isEqualTo("MODE")
            .jsonPath("fields[4].row").isEqualTo(3)
            .jsonPath("fields[4].width").isEqualTo("1/2")
            .jsonPath("fields[?(@.adifKey == 'MY_CITY')]").exists()
            .jsonPath("fields[?(@.adifKey == 'GRIDSQUARE')]").exists()
            .jsonPath("fields[?(@.adifKey == 'RST_RCVD')]").exists()
            .jsonPath("fields[?(@.adifKey == 'ANTENNA')]").exists()
            .jsonPath("fields[?(@.adifKey == 'BAND')]").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/qso-field-options", "/contest-field-catalog", "/activity-preset-default"})
    void preservesAuthorizationErrorProtocol(String path) {
        when(access.currentActor()).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "需要操作员权限")));
        http.get().uri(path).exchange()
            .expectStatus().isForbidden()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(403)
            .jsonPath("message").isEqualTo("需要操作员权限");
    }
}
