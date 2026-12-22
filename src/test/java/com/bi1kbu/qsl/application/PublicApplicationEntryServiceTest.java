package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignProfile;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class PublicApplicationEntryServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, ApplicationTestSupport.cards(maintenance));
    private final ApplicationSettingsService settings = new ApplicationSettingsService(client,
        mock(CallsignService.class), operations, mock(AuditWriter.class), mock(ApplicationEmailConfiguration.class));
    private final ApplicationSiteSettingsService site = new ApplicationSiteSettingsService(client,
        mock(AccessControl.class), operations, mock(AuditWriter.class));
    private final PublicApplicationEntryService service = new PublicApplicationEntryService(operations, site, settings);
    private final Map<String, CallsignInstance> instances = new HashMap<>();
    private final Map<String, ApplicationSettings> entries = new HashMap<>();
    private ApplicationSiteSettings defaultSettings;

    @BeforeEach
    void setup() {
        operations.indexesReady();
        instances.put("a", instance("a", "BI1AAA"));
        instances.put("b", instance("b", "BI1BBB"));
        entries.put(ApplicationSettings.idFor("a"), setting("a", true, true));
        entries.put(ApplicationSettings.idFor("b"), setting("b", true, true));
        defaultSettings = new ApplicationSiteSettings();
        defaultSettings.setMetadata(RequestIdentity.metadata(ApplicationSiteSettings.NAME));
        defaultSettings.setSpec(new ApplicationSiteSettings.Spec("a", "PRIVATE_ADMIN", Instant.EPOCH));
        when(client.fetch(eq(ApplicationSiteSettings.class), eq(ApplicationSiteSettings.NAME)))
            .thenAnswer(call -> Mono.just(defaultSettings));
        when(client.fetch(eq(CallsignInstance.class), anyString()))
            .thenAnswer(call -> Mono.justOrEmpty(instances.get(call.getArgument(1))));
        when(client.fetch(eq(ApplicationSettings.class), anyString()))
            .thenAnswer(call -> Mono.justOrEmpty(entries.get(call.getArgument(1))));
    }

    @Test
    void defaultEntryReturnsOnlyTheSelectedInstancesApprovedReceivingFields() {
        var result = service.entry(null, CardApplication.Kind.QSL).block();

        assertThat(result.callsignId()).isEqualTo("a");
        assertThat(result.call()).isEqualTo("BI1AAA");
        assertThat(result.maxEyeballDesigns()).isEqualTo(2);
        assertThat(result.receiving()).isEqualTo(new PublicApplicationEntryService.Receiving("公开收件人",
            "北京市海淀区", "公开地址",
            "中国", "100000", "+86 123456", "public@example.test"));
        assertThat(result.receivingEn()).isEqualTo(new PublicApplicationEntryService.Receiving("English recipient",
            "Haidian, Beijing", "English address", "English country", "EN-123", "+44 987654", "english@example.test"));
        String json = JSON.writeValueAsString(result);
        assertThat(JSON.readTree(json).propertyNames()).containsExactlyInAnyOrder("callsignId", "call", "maxEyeballDesigns", "receiving", "receivingEn", "verificationRequired");
        assertThat(JSON.readTree(json).get("receiving").propertyNames())
            .containsExactlyInAnyOrder("recipient", "addressLine1", "addressLine2", "country", "postalCode", "phone", "email");
        assertThat(json).doesNotContain("PRIVATE_", "grid", "owner", "createdAt", "creationDigest", "metadata");
        verify(client, never()).fetch(CallsignInstance.class, "b");
    }

    @Test
    void entryShowsTheSelectedInstancesVerificationRequirement() {
        var value = entries.get(ApplicationSettings.idFor("a"));
        var previous = value.getSpec();
        value.setSpec(new ApplicationSettings.Spec("a", true, true, 2, previous.updatedBy(), previous.updatedAt(), true));
        assertThat(service.entry("a", CardApplication.Kind.QSL).block().verificationRequired()).isTrue();
        assertThat(service.entry("b", CardApplication.Kind.QSL).block().verificationRequired()).isFalse();
    }

    @Test
    void explicitEntryIgnoresTheDefaultAndRemainsBoundAfterTheDefaultChanges() {
        var shown = service.entry("b", CardApplication.Kind.EYEBALL).block();
        defaultSettings.setSpec(new ApplicationSiteSettings.Spec("missing", "PRIVATE_ADMIN", Instant.EPOCH));

        var repeated = service.entry(shown.callsignId(), CardApplication.Kind.EYEBALL).block();

        assertThat(repeated).isEqualTo(shown);
        assertThat(shown.call()).isEqualTo("BI1BBB");
        verify(client, never()).fetch(eq(ApplicationSiteSettings.class), anyString());
        verify(client, never()).fetch(CallsignInstance.class, "a");
    }

    @ParameterizedTest
    @ValueSource(strings = {"blocked", "unready", "instanceAudit", "settingsAudit", "disabled", "missing"})
    void unavailableDefaultNeverFallsBackToAnotherOpenInstance(String state) {
        var instance = instances.get("a");
        var spec = instance.getSpec();
        if (state.equals("blocked") || state.equals("unready")) {
            instance.setSpec(new CallsignInstance.Spec(spec.callsign(), spec.ownerUsername(), spec.defaultActivityId(),
                !state.equals("unready"), state.equals("blocked"), spec.createdBy(), spec.createdAt(), spec.updatedBy(),
                spec.updatedAt(), spec.ownerAccountCreatedAt(), spec.grantGeneration()));
        }
        if (state.equals("instanceAudit")) { instance.setPendingAudit(audit()); }
        if (state.equals("settingsAudit")) { entries.get(ApplicationSettings.idFor("a")).setPendingAudit(audit()); }
        if (state.equals("disabled")) { entries.put(ApplicationSettings.idFor("a"), setting("a", true, false)); }
        if (state.equals("missing")) { instances.remove("a"); }

        status(404, () -> service.entry(null, CardApplication.Kind.QSL).block());
        status(404, () -> service.entry("a", CardApplication.Kind.QSL).block());
        verify(client, never()).fetch(CallsignInstance.class, "b");
    }

    @Test
    void openingOneApplicationKindDoesNotOpenTheOther() {
        entries.put(ApplicationSettings.idFor("a"), setting("a", true, false));
        status(404, () -> service.entry("a", CardApplication.Kind.QSL).block());
        assertThat(service.entry("a", CardApplication.Kind.EYEBALL).block().callsignId()).isEqualTo("a");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingProfileFieldsStayNullWithoutInventingARecipientFromTheCallsign(boolean absentProfile) {
        instances.get("a").setProfile(absentProfile ? null : CallsignProfile.empty());
        var result = service.entry("a", CardApplication.Kind.QSL).block();
        assertThat(result.receiving()).isEqualTo(new PublicApplicationEntryService.Receiving(null, null, null, null, null, null, null));
        assertThat(result.receivingEn()).isEqualTo(new PublicApplicationEntryService.Receiving(null, null, null, null, null, null, null));
        var json = JSON.readTree(JSON.writeValueAsString(result)).get("receiving");
        assertThat(json.get("recipient").isNull()).isTrue();
        assertThat(json.get("addressLine1").isNull()).isTrue();
        assertThat(json.get("addressLine2").isNull()).isTrue();
    }

    @Test
    void failedResolutionIsNotAnEmptyOrFallbackEntry() {
        var failure = new IllegalStateException("PRIVATE_STORAGE_FAILURE");
        when(client.fetch(ApplicationSiteSettings.class, ApplicationSiteSettings.NAME)).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> service.entry(null, CardApplication.Kind.QSL).block()).isSameAs(failure);
        verify(client, never()).fetch(eq(CallsignInstance.class), anyString());
    }

    @Test
    void maintenanceAndMissingKindRejectBeforeReadingEntryData() {
        status(400, () -> service.entry("a", null).block());
        maintenance.begin("backup").block();
        try { status(503, () -> service.entry("a", CardApplication.Kind.QSL).block()); }
        finally { maintenance.finish("backup"); }
        verifyNoInteractions(client);
    }

    private static CallsignInstance instance(String id, String call) {
        var value = new CallsignInstance();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new CallsignInstance.Spec(call, "PRIVATE_OWNER", "PRIVATE_ACTIVITY", true, false,
            "PRIVATE_CREATOR", Instant.EPOCH, "PRIVATE_UPDATER", Instant.EPOCH, Instant.EPOCH, 19));
        value.setProfile(new CallsignProfile("PRIVATE_GRID", "北京市海淀区", "公开地址", "公开收件人", "100000", "中国",
            "+86 123456", "public@example.test", "Haidian, Beijing", "English address", "English recipient", "EN-123", "English country",
            "+44 987654", "english@example.test"));
        value.setCreationDigest("PRIVATE_DIGEST");
        return value;
    }

    private static ApplicationSettings setting(String scope, boolean eye, boolean qsl) {
        var value = new ApplicationSettings();
        value.setMetadata(RequestIdentity.metadata(ApplicationSettings.idFor(scope)));
        value.setSpec(new ApplicationSettings.Spec(scope, eye, qsl, 2, "PRIVATE_ACTOR", Instant.EPOCH, false));
        return value;
    }

    private static AuditEvent audit() {
        return new AuditEvent("PRIVATE_AUDIT", Instant.EPOCH, "PRIVATE_ACTOR", "a", "CallsignInstance", "a", "UPDATE", List.of());
    }

    private static void status(int code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(code));
    }
}
