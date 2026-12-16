package com.bi1kbu.qsl.parcel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationOperations;
import com.bi1kbu.qsl.application.ApplicationSiteSettings;
import com.bi1kbu.qsl.application.ApplicationSiteSettingsService;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.security.AccessControl;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ReceiptEntryServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final CardOperations cards = new CardOperations(maintenance);
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, cards);
    private final ApplicationSiteSettingsService site = new ApplicationSiteSettingsService(client,
        mock(AccessControl.class), operations, mock(AuditWriter.class));
    private final ReceiptEntryService service = new ReceiptEntryService(client, operations, site);
    private final Map<String, CallsignInstance> instances = new HashMap<>();
    private ApplicationSiteSettings defaults;

    @BeforeEach
    void setup() {
        cards.indexesReady(); operations.indexesReady();
        instances.put("a", instance("a", "BI1AAA", Instant.EPOCH, true));
        instances.put("b", instance("b", "BI1BBB", Instant.EPOCH.plusSeconds(1), true));
        defaults = new ApplicationSiteSettings();
        defaults.setMetadata(RequestIdentity.metadata(ApplicationSiteSettings.NAME));
        defaults.setSpec(new ApplicationSiteSettings.Spec("a", "private-admin", Instant.EPOCH));
        when(client.fetch(eq(ApplicationSiteSettings.class), anyString())).thenAnswer(call -> Mono.just(defaults));
        when(client.fetch(eq(CallsignInstance.class), anyString())).thenAnswer(call -> Mono.justOrEmpty(instances.get(call.getArgument(1))));
        when(client.listAll(eq(CallsignInstance.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call ->
            Flux.fromIterable(instances.values()).filter(value -> Boolean.TRUE.equals(value.getCreatedBySuperuser())));
    }

    @Test
    void blankEntryUsesDefaultAndReturnsNoProfileOrPrivateIdentity() {
        var expected = new ReceiptEntryService.Entry("a", "BI1AAA");
        assertThat(service.entry(null).block(Duration.ofSeconds(2))).isEqualTo(expected);
        assertThat(service.entry("").block(Duration.ofSeconds(2))).isEqualTo(expected);
        assertThat(service.entry(" ").block(Duration.ofSeconds(2))).isEqualTo(expected);
        assertThat(JsonMapper.builder().build().valueToTree(expected).toString())
            .isEqualTo("{\"callsignId\":\"a\",\"callsign\":\"BI1AAA\"}");
    }

    @Test
    void explicitScopeStaysBoundWhenTheSiteDefaultChanges() {
        var selected = service.entry("b").block(Duration.ofSeconds(2));
        defaults.setSpec(new ApplicationSiteSettings.Spec("missing", "private-admin", Instant.EPOCH));
        assertThat(service.entry(selected.callsignId()).block(Duration.ofSeconds(2))).isEqualTo(selected);
        status(404, () -> service.entry(null).block(Duration.ofSeconds(2)));
        status(404, () -> service.entry("missing").block(Duration.ofSeconds(2)));
    }

    @Test
    void unsetDefaultUsesEarliestSuperuserCreatedInstanceAndCanContinueBlockedCards() {
        defaults.setSpec(new ApplicationSiteSettings.Spec(null, null, null));
        instances.put("earlier-owner", instance("earlier-owner", "BG4ABC", Instant.EPOCH.minusSeconds(1), false));
        var a = instances.get("a");
        var s = a.getSpec();
        a.setSpec(new CallsignInstance.Spec(s.callsign(), s.ownerUsername(), s.defaultActivityId(), true, true,
            s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(), s.ownerAccountCreatedAt(), s.grantGeneration()));
        assertThat(service.entry(null).block(Duration.ofSeconds(2))).isEqualTo(new ReceiptEntryService.Entry("a", "BI1AAA"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "deleted", "unready"})
    void unavailableDefaultNeverFallsBackToAnotherInstance(String state) {
        var a = instances.get("a");
        if (state.equals("missing")) { instances.remove("a"); }
        if (state.equals("deleted")) { a.getMetadata().setDeletionTimestamp(Instant.EPOCH); }
        if (state.equals("unready")) {
            var s = a.getSpec();
            a.setSpec(new CallsignInstance.Spec(s.callsign(), s.ownerUsername(), s.defaultActivityId(), false, false,
                s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(), s.ownerAccountCreatedAt(), s.grantGeneration()));
        }
        status(404, () -> service.entry(null).block(Duration.ofSeconds(2)));
        assertThat(service.entry("b").block(Duration.ofSeconds(2)).callsignId()).isEqualTo("b");
    }

    @Test
    void invalidScopeAndUnavailablePlatformAreNotSilentlyDefaulted() {
        status(400, () -> service.entry("a".repeat(129)).block(Duration.ofSeconds(2)));
        cards.indexesStopped();
        status(503, () -> service.entry(null).block(Duration.ofSeconds(2)));
    }

    private static CallsignInstance instance(String id, String call, Instant createdAt, boolean superuser) {
        var value = new CallsignInstance();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new CallsignInstance.Spec(call, "private-owner", "private-activity", true, false,
            "private-actor", createdAt, "private-actor", createdAt, createdAt, 1));
        value.setCreatedBySuperuser(superuser);
        return value;
    }
    private static void status(int code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(code));
    }
}
