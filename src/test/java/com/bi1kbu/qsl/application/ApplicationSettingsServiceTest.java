package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ApplicationSettingsServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final ApplicationEmailConfiguration emailConfiguration = mock(ApplicationEmailConfiguration.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, ApplicationTestSupport.cards(maintenance));
    private final ApplicationSettingsService service = new ApplicationSettingsService(client, callsigns, operations, audit, emailConfiguration);
    private final Map<String, ApplicationSettings> settings = new HashMap<>();
    private final Map<String, CallsignInstance> instances = new HashMap<>();
    private final Actor owner = new Actor("owner", false, true, true);

    @BeforeEach
    void setup() {
        operations.indexesReady();
        for (String id : List.of("a", "b")) {
            var instance = new CallsignInstance();
            instance.setMetadata(RequestIdentity.metadata(id));
            instance.setSpec(new CallsignInstance.Spec("BI1ABC", "owner", "default-" + id,
                true, false, "owner", Instant.EPOCH, "owner", Instant.EPOCH, Instant.EPOCH, 0));
            instances.put(id, instance);
        }
        when(callsigns.requireGrantManager(eq(owner), anyString())).thenAnswer(call ->
            Mono.justOrEmpty(instances.get(call.getArgument(1))));
        when(client.fetch(eq(CallsignInstance.class), anyString())).thenAnswer(call ->
            Mono.justOrEmpty(instances.get(call.getArgument(1))));
        when(client.fetch(eq(ApplicationSettings.class), anyString())).thenAnswer(call ->
            Mono.justOrEmpty(settings.get(call.getArgument(1))).map(ApplicationSettingsServiceTest::copy));
        when(client.create(any(ApplicationSettings.class))).thenAnswer(call -> store(call.getArgument(0)));
        when(client.update(any(ApplicationSettings.class))).thenAnswer(call -> store(call.getArgument(0)));
        when(audit.append(any())).thenReturn(Mono.empty());
    }

    @Test
    void defaultsAreClosedWithTwoDesignsAndDoNotPopulateAnEmptyBackupTarget() {
        assertThat(service.get(owner, "a").block())
            .isEqualTo(new ApplicationSettingsService.View("a", 0, false, false, 2, false, false, true));
        assertThat(settings).isEmpty();
        verify(client, never()).create(any(ApplicationSettings.class));
        status(404, () -> service.requireOpen("a", ApplicationSettingsService.Kind.QSL).block());
    }

    @Test
    void settingsArePerInstanceAndEachApplicationKindIsEnabledSeparately() {
        var saved = service.save(owner, "a", edit(0, true, false, 5)).block();

        assertThat(saved.maxEyeballDesigns()).isEqualTo(5);
        assertThat(service.requireOpen("a", ApplicationSettingsService.Kind.EYEBALL).block()
            .maxEyeballDesigns()).isEqualTo(5);
        status(404, () -> service.requireOpen("a", ApplicationSettingsService.Kind.QSL).block());
        status(404, () -> service.requireOpen("b", ApplicationSettingsService.Kind.EYEBALL).block());
        assertThat(service.get(owner, "b").block().maxEyeballDesigns()).isEqualTo(2);
    }

    @Test
    void rejectsStaleVersionAndNeverSilentlyDisablesAnOmittedKind() {
        service.save(owner, "a", edit(0, true, true, 3)).block();
        status(409, () -> service.save(owner, "a", edit(0, false, false, 1)).block());
        status(400, () -> service.save(owner, "b",
            new ApplicationSettingsService.Edit(0L, null, true, 2L, false)).block());
        assertThat(service.get(owner, "a").block().qslEnabled()).isTrue();
    }

    @Test
    void validatesConfiguredQuantityAndExactJsonIntegerInputs() {
        status(400, () -> service.save(owner, "a", edit(0, true, false, 0)).block());
        status(400, () -> service.save(owner, "a",
            new ApplicationSettingsService.Edit(0L, true, false, (long) Integer.MAX_VALUE + 1, false)).block());
        assertThatThrownBy(() -> JSON.readValue("""
            {"version":0,"eyeballEnabled":true,"qslEnabled":false,"maxEyeballDesigns":2.5}
            """, ApplicationSettingsService.Edit.class)).hasMessageContaining("整数");
        assertThatThrownBy(() -> JSON.readValue("""
            {"version":"0","eyeballEnabled":true,"qslEnabled":false,"maxEyeballDesigns":2}
            """, ApplicationSettingsService.Edit.class)).hasMessageContaining("整数");
        assertThat(settings).isEmpty();
    }

    @Test
    void checksCurrentOwnerAuthorityBeforeExposingOrChangingSettings() {
        when(callsigns.requireGrantManager(owner, "a"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));

        status(403, () -> service.get(owner, "a").block());
        status(403, () -> service.save(owner, "a", edit(0, true, true, 4)).block());
        assertThat(settings).isEmpty();
    }

    @Test
    void incompleteBlockedOrMissingInstancesCannotOpenEvenWhenConfigured() {
        service.save(owner, "a", edit(0, true, true, 2)).block();
        var instance = instances.get("a");
        var s = instance.getSpec();
        instance.setSpec(new CallsignInstance.Spec(s.callsign(), s.ownerUsername(), s.defaultActivityId(),
            true, true, s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(), s.ownerAccountCreatedAt(), 0));
        status(404, () -> service.requireOpen("a", ApplicationSettingsService.Kind.QSL).block());
        instance.setSpec(new CallsignInstance.Spec(s.callsign(), s.ownerUsername(), s.defaultActivityId(),
            false, false, s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(), s.ownerAccountCreatedAt(), 0));
        status(404, () -> service.requireOpen("a", ApplicationSettingsService.Kind.QSL).block());
        status(404, () -> service.requireOpen("unknown", ApplicationSettingsService.Kind.QSL).block());
    }

    @Test
    void auditFailureLeavesSettingsClosedUntilOriginalEventIsCompleted() {
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        status(503, () -> service.save(owner, "a", edit(0, true, false, 3)).block());
        var pending = settings.get(ApplicationSettings.idFor("a")).getPendingAudit();
        assertThat(pending.actor()).isEqualTo("owner");
        assertThat(service.get(owner, "a").block().auditPending()).isTrue();
        status(404, () -> service.requireOpen("a", ApplicationSettingsService.Kind.EYEBALL).block());
        when(audit.append(any())).thenReturn(Mono.empty());

        assertThat(service.retryAudit(owner, "a").block().auditPending()).isFalse();
        verify(audit, org.mockito.Mockito.times(2)).append(pending);
        assertThat(service.requireOpen("a", ApplicationSettingsService.Kind.EYEBALL).block()).isNotNull();
    }

    @Test
    void maintenanceRejectsChangesWithoutCreatingPartialSettings() {
        maintenance.begin("backup").block();
        status(503, () -> service.save(owner, "a", edit(0, true, true, 2)).block());
        assertThat(settings).isEmpty();
    }

    @Test
    void enablingEmailVerificationRequiresConfiguredMailBeforeAnySettingsWrite() {
        when(emailConfiguration.requireReady()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)));
        status(503, () -> service.save(owner, "a",
            new ApplicationSettingsService.Edit(0L, true, true, 2L, true)).block());
        assertThat(settings).isEmpty();
        verify(client, never()).create(any(ApplicationSettings.class));
        verify(audit, never()).append(any());
    }

    @Test
    void verificationSettingIsPerInstanceAuditedAndReturnedByOpeningTheInstance() {
        when(emailConfiguration.requireReady()).thenReturn(Mono.empty());
        var saved = service.save(owner, "a", new ApplicationSettingsService.Edit(0L, true, true, 2L, true)).block();
        assertThat(saved.verifyEmailEnabled()).isTrue();
        assertThat(service.requireOpen("a", ApplicationSettingsService.Kind.QSL).block().verifyEmailEnabled()).isTrue();
        assertThat(service.get(owner, "b").block().verifyEmailEnabled()).isFalse();
        var event = org.mockito.ArgumentCaptor.forClass(com.bi1kbu.qsl.audit.AuditEvent.class);
        verify(audit).append(event.capture());
        assertThat(event.getValue().changes()).contains(new com.bi1kbu.qsl.audit.AuditEvent.Change("verifyEmailEnabled", "false", "true"));
        service.save(owner, "a", new ApplicationSettingsService.Edit(saved.version(), true, true, 2L, false)).block();
        verify(emailConfiguration).requireReady();
        assertThat(service.requireOpen("a", ApplicationSettingsService.Kind.QSL).block().verifyEmailEnabled()).isFalse();
    }

    @Test
    void omittedVerificationChoiceCannotSilentlyDisableTheSetting() {
        status(400, () -> service.save(owner, "a",
            new ApplicationSettingsService.Edit(0L, true, true, 2L, null)).block());
        assertThat(settings).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(emailConfiguration);
    }

    @Test
    void publicQueriesDefaultOpenWithoutOpeningEitherApplicationKindOrWritingSettings() {
        assertThat(service.requireQueryOpenWithinOperation("a").block()).isEqualTo(instances.get("a"));
        assertThat(service.get(owner, "a").block().publicQueryEnabled()).isTrue();
        status(404, () -> service.requireOpen("a", ApplicationSettingsService.Kind.QSL).block());
        assertThat(settings).isEmpty();
        verify(client, never()).create(any(ApplicationSettings.class));
    }

    @Test
    void querySwitchIsIndependentPerInstanceAndOldClientsCannotReopenIt() {
        var closed = service.save(owner, "a",
            new ApplicationSettingsService.Edit(0L, false, true, 2L, false, false)).block();
        assertThat(closed.publicQueryEnabled()).isFalse();
        status(404, () -> service.requireQueryOpenWithinOperation("a").block());
        assertThat(service.requireOpen("a", ApplicationSettingsService.Kind.QSL).block()).isNotNull();
        assertThat(service.requireQueryOpenWithinOperation("b").block()).isNotNull();
        var edited = service.save(owner, "a", edit(closed.version(), true, false, 3)).block();
        assertThat(edited.publicQueryEnabled()).isFalse();
        status(404, () -> service.requireQueryOpenWithinOperation("a").block());
        var opened = service.save(owner, "a",
            new ApplicationSettingsService.Edit(edited.version(), false, false, 3L, false, true)).block();
        assertThat(opened.publicQueryEnabled()).isTrue();
        assertThat(service.requireQueryOpenWithinOperation("a").block()).isNotNull();
        status(404, () -> service.requireOpen("a", ApplicationSettingsService.Kind.QSL).block());
    }

    @Test
    void querySwitchRequiresOwnerAndAuditsBeforeQueriesResume() {
        when(callsigns.requireGrantManager(owner, "a"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        status(403, () -> service.save(owner, "a",
            new ApplicationSettingsService.Edit(0L, false, false, 2L, false, false)).block());
        assertThat(settings).isEmpty();
        when(callsigns.requireGrantManager(owner, "a")).thenReturn(Mono.just(instances.get("a")));
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        status(503, () -> service.save(owner, "a",
            new ApplicationSettingsService.Edit(0L, false, false, 2L, false, false)).block());
        var pending = settings.get(ApplicationSettings.idFor("a")).getPendingAudit();
        assertThat(pending.changes()).containsExactly(
            new com.bi1kbu.qsl.audit.AuditEvent.Change("publicQueryEnabled", "true", "false"));
        status(404, () -> service.requireQueryOpenWithinOperation("a").block());
        when(audit.append(any())).thenReturn(Mono.empty());
        assertThat(service.retryAudit(owner, "a").block().publicQueryEnabled()).isFalse();
        status(404, () -> service.requireQueryOpenWithinOperation("a").block());
    }

    @Test
    void queryDefaultNeverOpensMissingIncompleteOrBlockedInstances() {
        status(404, () -> service.requireQueryOpenWithinOperation("missing").block());
        var instance = instances.get("a");
        var s = instance.getSpec();
        instance.setSpec(new CallsignInstance.Spec(s.callsign(), s.ownerUsername(), s.defaultActivityId(),
            true, true, s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(), s.ownerAccountCreatedAt(), 0));
        status(404, () -> service.requireQueryOpenWithinOperation("a").block());
        instance.setSpec(new CallsignInstance.Spec(s.callsign(), s.ownerUsername(), s.defaultActivityId(),
            false, false, s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(), s.ownerAccountCreatedAt(), 0));
        status(404, () -> service.requireQueryOpenWithinOperation("a").block());
        instance.setSpec(s);
        instance.getMetadata().setDeletionTimestamp(Instant.EPOCH);
        status(404, () -> service.requireQueryOpenWithinOperation("a").block());
    }

    @Test
    void reviewPoliciesAreIndependentAuditedAndOmittedNewFieldsPreserveSavedChoices() {
        var saved = service.save(owner, "a", new ApplicationSettingsService.Edit(0L, true, true, 2L, false,
            true, ApplicationSettings.ReviewMode.AUTO_APPROVE, ApplicationSettings.ReviewMode.MANUAL, 17L, true)).block();
        assertThat(saved.eyeballReviewMode()).isEqualTo(ApplicationSettings.ReviewMode.AUTO_APPROVE);
        assertThat(saved.qslReviewMode()).isEqualTo(ApplicationSettings.ReviewMode.MANUAL);
        assertThat(saved.cooldownMinutes()).isEqualTo(17);
        assertThat(saved.notifyStationOnAutoApproval()).isTrue();
        assertThat(service.automaticWithinOperation("a", CardApplication.Kind.EYEBALL).block()).isNotNull();
        assertThat(service.automaticWithinOperation("a", CardApplication.Kind.QSL).block()).isNull();
        var event = org.mockito.ArgumentCaptor.forClass(com.bi1kbu.qsl.audit.AuditEvent.class);
        verify(audit).append(event.capture());
        assertThat(event.getValue().changes()).contains(
            new com.bi1kbu.qsl.audit.AuditEvent.Change("eyeballReviewMode", "MANUAL", "AUTO_APPROVE"),
            new com.bi1kbu.qsl.audit.AuditEvent.Change("cooldownMinutes", "5", "17"),
            new com.bi1kbu.qsl.audit.AuditEvent.Change("notifyStationOnAutoApproval", "false", "true"));
        var edited = service.save(owner, "a", edit(saved.version(), true, true, 3)).block();
        assertThat(edited.eyeballReviewMode()).isEqualTo(saved.eyeballReviewMode());
        assertThat(edited.cooldownMinutes()).isEqualTo(17);
        assertThat(edited.notifyStationOnAutoApproval()).isTrue();
        assertThat(service.get(owner, "b").block().eyeballReviewMode()).isEqualTo(ApplicationSettings.ReviewMode.MANUAL);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs = {0, 1440})
    void cooldownAcceptsItsInclusiveBounds(long minutes) {
        assertThat(service.save(owner, "a", new ApplicationSettingsService.Edit(0L, true, true, 2L, false,
            null, null, null, minutes, null)).block().cooldownMinutes()).isEqualTo((int) minutes);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs = {-1, 1441, Long.MAX_VALUE})
    void invalidCooldownCannotWriteSettings(long minutes) {
        status(400, () -> service.save(owner, "a", new ApplicationSettingsService.Edit(0L, true, true, 2L, false,
            null, null, null, minutes, null)).block());
        assertThat(settings).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"1", "\"UNKNOWN\"", "true"})
    void reviewModeCannotBeAnOrdinalOrAnUnknownValue(String value) {
        assertThatThrownBy(() -> JSON.readValue("{\"eyeballReviewMode\":" + value + "}",
            ApplicationSettingsService.Edit.class)).hasMessageContaining("审核方式");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"1.5", "\"5\""})
    void cooldownMustBeAnExactJsonInteger(String value) {
        assertThatThrownBy(() -> JSON.readValue("{\"cooldownMinutes\":" + value + "}",
            ApplicationSettingsService.Edit.class)).hasMessageContaining("整数");
    }

    @Test
    void currentPolicyAndInstanceAvailabilityAreRecheckedBeforeAutomaticReview() {
        var saved = service.save(owner, "a", new ApplicationSettingsService.Edit(0L, true, true, 2L, false,
            true, ApplicationSettings.ReviewMode.AUTO_APPROVE, ApplicationSettings.ReviewMode.AUTO_APPROVE, 5L, false)).block();
        assertThat(service.automaticWithinOperation("a", CardApplication.Kind.QSL).block()).isNotNull();
        instances.get("a").getMetadata().setDeletionTimestamp(Instant.EPOCH);
        assertThat(service.automaticWithinOperation("a", CardApplication.Kind.QSL).block()).isNull();
        instances.get("a").getMetadata().setDeletionTimestamp(null);
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        status(503, () -> service.save(owner, "a", new ApplicationSettingsService.Edit(saved.version(), true, true,
            2L, false, true, ApplicationSettings.ReviewMode.AUTO_APPROVE, ApplicationSettings.ReviewMode.AUTO_APPROVE,
            6L, false)).block());
        assertThat(service.automaticWithinOperation("a", CardApplication.Kind.QSL).block()).isNull();
        assertThat(service.automaticWithinOperation("missing", CardApplication.Kind.QSL).block()).isNull();
    }

    private Mono<ApplicationSettings> store(ApplicationSettings value) {
        var stored = copy(value);
        var previous = settings.get(stored.getMetadata().getName());
        stored.getMetadata().setVersion(previous == null ? 1L : previous.getMetadata().getVersion() + 1);
        settings.put(stored.getMetadata().getName(), stored);
        return Mono.just(copy(stored));
    }

    private static ApplicationSettings copy(ApplicationSettings value) {
        return JSON.readValue(JSON.writeValueAsString(value), ApplicationSettings.class);
    }

    private static ApplicationSettingsService.Edit edit(long version, boolean eyeball, boolean qsl, long maximum) {
        return new ApplicationSettingsService.Edit(version, eyeball, qsl, maximum, false);
    }

    private static void status(int expected, Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
