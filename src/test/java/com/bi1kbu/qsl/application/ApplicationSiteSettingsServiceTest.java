package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ApplicationSiteSettingsServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AccessControl access = mock(AccessControl.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final CardOperations cards = ApplicationTestSupport.cards(maintenance);
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, cards);
    private final ApplicationSiteSettingsService service = new ApplicationSiteSettingsService(client, access, operations, audit);
    private final Actor admin = new Actor("admin", true, true, true);
    private final Map<String, CallsignInstance> instances = new LinkedHashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private ApplicationSiteSettings stored;
    private boolean failCandidates;

    @BeforeEach
    void storage() {
        operations.indexesReady();
        when(access.actorFor(anyString())).thenReturn(Mono.just(admin));
        when(client.fetch(ApplicationSiteSettings.class, ApplicationSiteSettings.NAME))
            .thenAnswer(call -> Mono.defer(() -> Mono.justOrEmpty(stored).map(ApplicationSiteSettingsServiceTest::copy)));
        when(client.fetch(eq(CallsignInstance.class), anyString())).thenAnswer(call ->
            Mono.defer(() -> Mono.justOrEmpty(instances.get(call.getArgument(1)))));
        when(client.listAll(eq(CallsignInstance.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            ListOptions options = call.getArgument(1);
            assertThat(options.getFieldSelector().query()).isEqualTo(ListOptions.builder()
                .andQuery(equal("createdBySuperuser", "true")).build().getFieldSelector().query());
            assertThat((Sort) call.getArgument(2)).isEqualTo(Sort.unsorted());
            return Flux.defer(() -> failCandidates ? Flux.error(new IllegalStateException("candidate index unavailable"))
                : Flux.fromStream(instances.values().stream().filter(value -> Boolean.TRUE.equals(value.getCreatedBySuperuser()))));
        });
        when(client.create(any(ApplicationSiteSettings.class))).thenAnswer(call -> persist(call.getArgument(0)));
        when(client.update(any(ApplicationSiteSettings.class))).thenAnswer(call -> persist(call.getArgument(0)));
        when(audit.append(any())).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            AuditEvent previous = events.putIfAbsent(event.id(), event);
            assertThat(previous == null || previous.equals(event)).isTrue();
        }));
    }

    @Test
    void readingAndRetryingAnEmptySiteNeverPopulatesARestoreTarget() {
        var expected = new ApplicationSiteSettingsService.View(0, null, null, true, false);
        assertThat(service.get(admin).block()).isEqualTo(expected);
        assertThat(service.retryAudit(admin).block()).isEqualTo(expected);
        status(404, () -> resolve(null));
        assertThat(stored).isNull();
        assertThat(events).isEmpty();
        verify(client, never()).create(any(ApplicationSiteSettings.class));
        verify(client, never()).update(any(ApplicationSiteSettings.class));
    }

    @Test
    void gridMapDefaultsHideCallsignsWithoutPopulatingTheRestoreTarget() {
        var expected = new ApplicationSiteSettingsService.GridMapView(0, false, false);
        assertThat(service.getGridMap(admin).block()).isEqualTo(expected);
        assertThat(service.retryGridMapAudit(admin).block()).isEqualTo(expected);
        assertThat(operations.run(service::gridMapShowsCallsignsWithinOperation).block()).isFalse();
        assertThat(stored).isNull();
        verify(client, never()).create(any(ApplicationSiteSettings.class));
    }

    @Test
    void gridDisclosureAndDefaultSelectionKeepEachOthersValuesAndShareVersionConflicts() {
        instance("target", true, 1, true, false);
        var visible = service.saveGridMap(admin, new ApplicationSiteSettingsService.GridMapEdit(0L, true)).block();
        assertThat(visible.showCallsigns()).isTrue();
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.callsignId()).isNull();
            assertThat(event.changes()).containsExactly(new AuditEvent.Change("gridMapShowCallsigns", "false", "true"));
        });
        status(409, () -> service.save(admin, new ApplicationSiteSettingsService.Edit(0L, "target")).block());
        var selected = service.save(admin, new ApplicationSiteSettingsService.Edit(visible.version(), "target")).block();
        assertThat(service.getGridMap(admin).block().showCallsigns()).isTrue();
        var hidden = service.saveGridMap(admin,
            new ApplicationSiteSettingsService.GridMapEdit(selected.version(), false)).block();
        assertThat(hidden.showCallsigns()).isFalse();
        assertThat(service.get(admin).block().defaultCallsignId()).isEqualTo("target");
    }

    @Test
    void onlyCurrentSuperuserCanReadWriteOrRetryGlobalMapDisclosure() {
        when(access.actorFor("admin")).thenReturn(Mono.just(new Actor("admin", false, true, true)));
        status(403, () -> service.getGridMap(admin).block());
        status(403, () -> service.saveGridMap(admin, new ApplicationSiteSettingsService.GridMapEdit(0L, true)).block());
        status(403, () -> service.retryGridMapAudit(admin).block());
        assertThat(stored).isNull();
    }

    @Test
    void failedDisclosureAuditCannotPublishCallsignsUntilTheOriginalEventCompletes() {
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        status(503, () -> service.saveGridMap(admin, new ApplicationSiteSettingsService.GridMapEdit(0L, true)).block());
        var event = stored.getPendingAudit();
        assertThat(service.getGridMap(admin).block().auditPending()).isTrue();
        status(503, () -> operations.run(service::gridMapShowsCallsignsWithinOperation).block());
        status(409, () -> service.saveGridMap(admin,
            new ApplicationSiteSettingsService.GridMapEdit(stored.getMetadata().getVersion(), false)).block());
        when(audit.append(any())).thenReturn(Mono.empty());
        assertThat(service.retryGridMapAudit(admin).block().auditPending()).isFalse();
        assertThat(operations.run(service::gridMapShowsCallsignsWithinOperation).block()).isTrue();
        verify(audit, times(2)).append(event);
    }

    @Test
    void automaticTargetUsesCreationFactsThenTimeAndIdRatherThanCurrentRolesOrReadiness() {
        instance("unknown-old", null, 0, true, false);
        instance("ordinary-old", false, 0, true, false);
        instance("z-first", true, 10, true, false);
        instance("later", true, 20, true, false);
        instance("a-first", true, 10, false, true);

        assertThat(resolve(null)).isEqualTo("a-first");
        assertThat(service.get(admin).block()).isEqualTo(
            new ApplicationSiteSettingsService.View(0, null, "a-first", true, false));
        assertThat(stored).isNull();
        verify(access, never()).actorFor("creator");
    }

    @ParameterizedTest
    @ValueSource(strings = {"blocked", "incomplete", "closed", "audit-pending"})
    void unusableFirstTargetDoesNotFallBackToAnotherOpenInstance(String state) {
        var first = instance("first", true, 1, !state.equals("incomplete"), state.equals("blocked"));
        instance("second", true, 2, true, false);
        if (state.equals("audit-pending")) { first.setPendingAudit(event()); }
        when(client.fetch(eq(ApplicationSettings.class), anyString())).thenAnswer(call -> {
            String id = call.getArgument(1);
            var settings = new ApplicationSettings();
            settings.setMetadata(RequestIdentity.metadata(id));
            boolean second = id.equals(ApplicationSettings.idFor("second"));
            settings.setSpec(new ApplicationSettings.Spec(second ? "second" : "first", second, second, 2, null, null, false));
            return Mono.just(settings);
        });
        var perInstance = new ApplicationSettingsService(client, mock(CallsignService.class), operations, audit, mock(ApplicationEmailConfiguration.class));

        assertThat(resolve(null)).isEqualTo("first");
        status(404, () -> operations.run(() -> service.resolveWithinOperation(null)
            .flatMap(id -> perInstance.openWithinOperation(id, ApplicationSettingsService.Kind.QSL))).block());
        assertThat(resolve(null)).isEqualTo("first");
    }

    @Test
    void unknownCreationFactsNeedExplicitSelectionEvenIfTheCreatorIsNowSuperuser() {
        instance("existing", null, 1, true, false);
        status(404, () -> resolve(null));
        var result = service.save(admin, new ApplicationSiteSettingsService.Edit(0L, "existing")).block();
        assertThat(result.defaultCallsignId()).isEqualTo("existing");
        assertThat(result.effectiveCallsignId()).isEqualTo("existing");
        assertThat(result.automatic()).isFalse();
        assertThat(instances.get("existing").getCreatedBySuperuser()).isNull();
    }

    @Test
    void explicitSelectionOverridesInitialTargetAndMayPointToAnIncompleteBlockedInstance() {
        instance("initial", true, 1, true, false);
        instance("selected", false, 2, false, true);
        var result = service.save(admin, new ApplicationSiteSettingsService.Edit(0L, "selected")).block();

        assertThat(result).isEqualTo(new ApplicationSiteSettingsService.View(2, "selected", "selected", false, false));
        assertThat(resolve(null)).isEqualTo("selected");
        assertThat(service.save(admin, new ApplicationSiteSettingsService.Edit(2L, "selected")).block()).isEqualTo(result);
        assertThat(events).hasSize(1);
        assertThat(events.values().iterator().next().callsignId()).isNull();
        assertThat(events.values().iterator().next().actor()).isEqualTo("admin");
        assertThat(events.values().iterator().next().changes()).containsExactly(
            new AuditEvent.Change("defaultCallsignId", null, "selected"));
        instances.remove("selected");
        assertThat(resolve(null)).isEqualTo("selected");
    }

    @Test
    void choosingTheAutomaticTargetStillPersistsAnExplicitChoice() {
        instance("initial", true, 1, true, false);
        assertThat(service.save(admin, new ApplicationSiteSettingsService.Edit(0L, "initial")).block().automatic()).isFalse();
        assertThat(stored.getSpec().defaultCallsignId()).isEqualTo("initial");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void missingOrBlankExplicitIdUsesTheDefault(String explicit) {
        instance("initial", true, 1, true, false);
        assertThat(resolve(explicit)).isEqualTo("initial");
    }

    @Test
    void explicitIdIsPreservedAndNeverConsultsSiteSettings() {
        when(client.fetch(ApplicationSiteSettings.class, ApplicationSiteSettings.NAME))
            .thenReturn(Mono.error(new IllegalStateException("settings unavailable")));
        assertThat(resolve(" explicit-id ")).isEqualTo(" explicit-id ");
        assertThat(resolve("x".repeat(128))).hasSize(128);
        status(400, () -> resolve("x".repeat(129)));
        verify(client, never()).listAll(eq(CallsignInstance.class), any(ListOptions.class), any(Sort.class));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {-1, 7})
    void missingNegativeOrStaleSettingsVersionsCannotWrite(Long version) {
        instance("target", true, 1, true, false);
        status(version != null && version == 7 ? 409 : 400,
            () -> service.save(admin, new ApplicationSiteSettingsService.Edit(version, "target")).block());
        assertThat(stored).isNull();
    }

    @Test
    void missingTargetInvalidIdAndClearingTheChoiceCannotWrite() {
        status(404, () -> service.save(admin, new ApplicationSiteSettingsService.Edit(0L, "missing")).block());
        status(400, () -> service.save(admin, new ApplicationSiteSettingsService.Edit(0L, " ")).block());
        status(400, () -> service.save(admin, new ApplicationSiteSettingsService.Edit(0L, "x".repeat(129))).block());
        status(400, () -> service.save(admin, null).block());
        assertThat(stored).isNull();
    }

    @Test
    void currentSuperuserAuthorityIsRequiredForEveryManagementOperation() {
        when(access.actorFor("admin")).thenReturn(Mono.just(new Actor("admin", false, true, true)));
        status(403, () -> service.get(admin).block());
        status(403, () -> service.save(admin, new ApplicationSiteSettingsService.Edit(0L, "target")).block());
        status(403, () -> service.retryAudit(admin).block());
        verify(client, never()).fetch(eq(ApplicationSiteSettings.class), anyString());
        verify(client, never()).fetch(eq(CallsignInstance.class), anyString());
    }

    @Test
    void auditFailureBlocksDefaultResolutionUntilOriginalEventIsRetried() {
        instance("target", true, 1, true, false);
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        status(503, () -> service.save(admin, new ApplicationSiteSettingsService.Edit(0L, "target")).block());
        var original = stored.getPendingAudit();
        assertThat(service.get(admin).block().auditPending()).isTrue();
        status(404, () -> resolve(null));
        status(409, () -> service.save(admin, new ApplicationSiteSettingsService.Edit(1L, "target")).block());
        assertThat(resolve("independent-explicit-target")).isEqualTo("independent-explicit-target");
        when(audit.append(any())).thenReturn(Mono.empty());

        assertThat(service.retryAudit(admin).block().auditPending()).isFalse();
        assertThat(resolve(null)).isEqualTo("target");
        verify(audit, times(2)).append(original);
    }

    @Test
    void candidateQueryFailureAndUnknownMarkedCreationTimeAreNeverTreatedAsNoDefault() {
        failCandidates = true;
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("candidate index unavailable");
        assertThatThrownBy(() -> service.get(admin).block()).hasMessageContaining("candidate index unavailable");
        failCandidates = false;
        var invalid = instance("invalid", true, 1, true, false);
        var s = invalid.getSpec();
        invalid.setSpec(new CallsignInstance.Spec(s.callsign(), s.ownerUsername(), s.defaultActivityId(), true, false,
            s.createdBy(), null, s.updatedBy(), s.updatedAt(), s.ownerAccountCreatedAt(), s.grantGeneration()));
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("缺少创建时刻");
        assertThat(stored).isNull();
    }

    @Test
    void failedWriteCannotReturnSuccessOrLeaveOtherReservationWritesTrusted() {
        instance("target", true, 1, true, false);
        when(client.create(any(ApplicationSiteSettings.class))).thenReturn(Mono.error(new IllegalStateException("unknown commit")));
        status(503, () -> service.save(admin, new ApplicationSiteSettingsService.Edit(0L, "target")).block());
        status(503, () -> service.get(admin).block());
        status(503, () -> cards.run(() -> Mono.just("unsafe")).block());
        assertThat(stored).isNull();
        assertThat(events).isEmpty();
    }

    @Test
    void optimisticConflictDoesNotPauseTheWholeGate() {
        instance("target", true, 1, true, false);
        when(client.create(any(ApplicationSiteSettings.class)))
            .thenReturn(Mono.error(new OptimisticLockingFailureException("conflict")));
        status(409, () -> service.save(admin, new ApplicationSiteSettingsService.Edit(0L, "target")).block());
        assertThat(service.get(admin).block().effectiveCallsignId()).isEqualTo("target");
        assertThat(stored).isNull();
    }

    @Test
    void maintenancePreventsDefaultSettingReadsAndWritesWithoutPopulatingTheTarget() {
        maintenance.begin("restore").block();
        status(503, () -> service.get(admin).block());
        status(503, () -> service.save(admin, new ApplicationSiteSettingsService.Edit(0L, "target")).block());
        assertThat(stored).isNull();
    }

    private CallsignInstance instance(String id, Boolean superuser, long second, boolean ready, boolean blocked) {
        var value = new CallsignInstance();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new CallsignInstance.Spec("BI1KBU", "creator", "default-" + id, ready, blocked,
            "creator", Instant.ofEpochSecond(second), "creator", Instant.ofEpochSecond(second), Instant.EPOCH, 0));
        value.setCreatedBySuperuser(superuser);
        instances.put(id, value);
        return value;
    }

    private String resolve(String explicit) {
        return operations.run(() -> service.resolveWithinOperation(explicit)).block();
    }

    private Mono<ApplicationSiteSettings> persist(ApplicationSiteSettings value) {
        return Mono.fromSupplier(() -> {
            var next = copy(value);
            next.getMetadata().setVersion(stored == null ? 1L : stored.getMetadata().getVersion() + 1);
            stored = copy(next);
            return copy(next);
        });
    }

    private static ApplicationSiteSettings copy(ApplicationSiteSettings value) {
        return JSON.readValue(JSON.writeValueAsString(value), ApplicationSiteSettings.class);
    }

    private static AuditEvent event() {
        return new AuditEvent("pending", Instant.EPOCH, "admin", "first", "CallsignInstance", "first", "CREATE", List.of());
    }

    private static void status(int expected, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
