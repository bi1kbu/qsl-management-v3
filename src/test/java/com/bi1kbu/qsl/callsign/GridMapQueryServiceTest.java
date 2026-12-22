package com.bi1kbu.qsl.callsign;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationOperations;
import com.bi1kbu.qsl.application.ApplicationSiteSettingsService;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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

class GridMapQueryServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ApplicationSiteSettingsService site = mock(ApplicationSiteSettingsService.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final CallsignOperations callsigns = new CallsignOperations(maintenance);
    private final CardOperations cards = new CardOperations(maintenance);
    private final ApplicationOperations applications = new ApplicationOperations(maintenance, cards);
    private final QsoOperations qsos = new QsoOperations(maintenance);
    private final GridMapQueryService service = new GridMapQueryService(client, callsigns, applications, qsos, site);
    private final Map<String, CallsignInstance> instances = new LinkedHashMap<>();
    private final List<Qso> records = new ArrayList<>();
    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void storage() {
        callsigns.indexesReady(); cards.indexesReady(); applications.indexesReady(); qsos.indexesReady();
        when(client.listAll(eq(CallsignInstance.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.fromIterable(instances.values()));
        when(client.fetch(eq(CallsignInstance.class), anyString()))
            .thenAnswer(call -> Mono.justOrEmpty(instances.get(call.getArgument(1))));
        when(client.listAll(eq(Qso.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.fromIterable(records));
        when(site.gridMapShowsCallsignsWithinOperation()).thenReturn(Mono.just(false));
        when(site.resolveWithinOperation(null)).thenReturn(Mono.just("one"));
        instance("one", "BI1KBU", true, false, null);
        instance("two", "BG1ABC", true, false, null);
    }

    @Test
    void instanceUsesCounterpartGridAndPublishesOnlyTheFourCharacterProjection() {
        qso("one", "om89ab23", "bg4test");
        qso("one", "OM89cd", "BG4TEST");
        qso("one", "PM01", "JA1ABC/P");
        qso("one", "OM", "PRIVATE_SHORT");
        qso("one", "ZZ90", "PRIVATE_INVALID");
        qso("two", "AA00", "PRIVATE_OTHER");
        qso("one", "AA00", "PRIVATE_DELETED").setDeleted(true);

        var result = service.query(" bi1kbu ").block();

        assertThat(result.totalRecords()).isEqualTo(3);
        assertThat(result.totalGrids()).isEqualTo(2);
        assertThat(result.homeGrid()).isEqualTo("OM80");
        assertThat(result.scope()).isEqualTo("INSTANCE");
        assertThat(result.items()).containsExactly(new GridMapQueryService.Cell("OM89", 2, List.of("BG4TEST")),
            new GridMapQueryService.Cell("PM01", 1, List.of("JA1ABC")));
        assertThat(json.writeValueAsString(result)).doesNotContain("PRIVATE_", "address", "qth", "metadata",
            "callsignId", "qsoId", "OM89AB23");
    }

    @Test
    void suffixSelectorAndCounterpartVariantsUseSubjectsWithoutReducingQsoCounts() {
        qso("one", "OM89", "BG4ABC");
        qso("one", "OM89", "BG4ABC/P");
        qso("one", "OM89", "BG4ABC/MM");
        qso("one", "OM89", "EA8/BG4UNKNOWN/P");
        var original = json.writeValueAsString(records);
        var result = service.query(" bi1kbu/p ").block();
        assertThat(result.callsign()).isEqualTo("BI1KBU");
        assertThat(result.items()).containsExactly(new GridMapQueryService.Cell("OM89", 4, List.of("BG4ABC")));
        assertThat(json.writeValueAsString(records)).isEqualTo(original);
    }

    @Test
    void legacyQthGridIsCountedWithoutChangingStoredFieldsOrExposingQthText() {
        qso("one", null, "BG4AAA", " om89 ");
        qso("one", "", "BG4BBB", "OM89ab");
        qso("one", "  ", "BG4CCC", "OM89cd23");
        qso("one", null, "PRIVATE_ADDRESS_CALL", "北京 OM89ab23");
        qso("one", null, "PRIVATE_SHORT_CALL", "OM");
        qso("one", null, "PRIVATE_INVALID_CALL", "ZZ99");
        qso("one", null, "PRIVATE_DELETED_CALL", "AA00").setDeleted(true);
        qso("two", null, "PRIVATE_OTHER_CALL", "AA00");
        var original = json.writeValueAsString(records);

        var result = service.query("BI1KBU").block();

        assertThat(result.items()).containsExactly(new GridMapQueryService.Cell("OM89", 3,
            List.of("BG4AAA", "BG4BBB", "BG4CCC")));
        assertThat(result.totalRecords()).isEqualTo(3);
        assertThat(result.totalGrids()).isEqualTo(1);
        assertThat(json.writeValueAsString(result)).doesNotContain("PRIVATE_", "北京", "OM89CD23", "qth");
        assertThat(json.writeValueAsString(records)).isEqualTo(original);
        var siteResult = service.query("all").block();
        assertThat(siteResult.totalRecords()).isEqualTo(4);
        assertThat(siteResult.items()).allSatisfy(cell -> assertThat(cell.callSigns()).isEmpty());
    }

    @Test
    void explicitGridAlwaysWinsAndShortOrInvalidExplicitGridDoesNotFallBackToQth() {
        qso("one", "PM01ab", "BG4AAA", "OM89");
        qso("one", "OM", "PRIVATE_SHORT_CALL", "OM89");
        qso("one", "ZZ99", "PRIVATE_INVALID_CALL", "OM89");

        var result = service.query("BI1KBU").block();

        assertThat(result.items()).containsExactly(new GridMapQueryService.Cell("PM01", 1, List.of("BG4AAA")));
        assertThat(result.totalRecords()).isEqualTo(1);
    }

    @Test
    void allIncludesClosedAndBlockedInstancesAndCountsEveryRecordButHidesCallsByDefault() {
        instance("one", "BI1KBU", true, true, false);
        instance("pending", "BG2ABC", false, false, null);
        qso("one", "OM89", "BG4SAME");
        qso("two", "OM89", "BG4SAME");
        qso("pending", "AA00", "PRIVATE_PENDING");
        qso("missing", "AA00", "PRIVATE_ORPHAN");
        var result = service.query("ALL").block();

        assertThat(result.scope()).isEqualTo("ALL");
        assertThat(result.callsign()).isNull();
        assertThat(result.homeGrid()).isNull();
        assertThat(result.totalRecords()).isEqualTo(2);
        assertThat(result.showCallsigns()).isFalse();
        assertThat(result.items()).containsExactly(new GridMapQueryService.Cell("OM89", 2, List.of()));
        assertThat(json.writeValueAsString(result)).doesNotContain("BG4SAME", "PRIVATE_", "BI1KBU", "BG1ABC");
    }

    @Test
    void siteDisclosureSwitchAffectsAllOnlyAndDoesNotChangeRecordCounts() {
        qso("one", "OM89", "BG4SAME"); qso("two", "OM89", "BG4SAME");
        when(site.gridMapShowsCallsignsWithinOperation()).thenReturn(Mono.just(true));
        var result = service.query("all").block();
        assertThat(result.totalRecords()).isEqualTo(2);
        assertThat(result.items().getFirst().callSigns()).containsExactly("BG4SAME");
        when(site.gridMapShowsCallsignsWithinOperation()).thenReturn(Mono.just(false));
        assertThat(service.query("BI1KBU").block().items().getFirst().callSigns()).containsExactly("BG4SAME");
    }

    @Test
    void absentSelectorUsesTheExistingDefaultResolverWithoutChoosingAnotherInstance() {
        qso("one", "OM89", "BG4SAME");
        assertThat(service.query(null).block().callsign()).isEqualTo("BI1KBU");
        verify(site).resolveWithinOperation(null);
        instances.get("one").setGridMapEnabled(false);
        status(404, () -> service.query(null).block());
    }

    @ParameterizedTest
    @ValueSource(strings = {"closed", "blocked", "incomplete", "audit", "missing"})
    void instanceUnavailableStatesCannotExposeItsRecords(String state) {
        qso("one", "OM89", "PRIVATE_CALL");
        if (state.equals("closed")) { instances.get("one").setGridMapEnabled(false); }
        if (state.equals("blocked")) { instance("one", "BI1KBU", true, true, null); }
        if (state.equals("incomplete")) { instance("one", "BI1KBU", false, false, null); }
        if (state.equals("audit")) { instances.get("one").setPendingAudit(new AuditEvent("pending", Instant.EPOCH,
            "actor", "one", "CallsignInstance", "one", "UPDATE", List.of())); }
        if (state.equals("missing")) { instances.remove("one"); }
        status(404, () -> service.query("BI1KBU").block());
    }

    @Test
    void oldDuplicateCallsignsAreNotSilentlyResolvedToTheFirstInstance() {
        instance("duplicate", " bi1kbu ", true, false, null);
        status(409, () -> service.query("BI1KBU").block());
    }

    @Test
    void queryFailureAndMaintenanceAreNeverPresentedAsAnEmptyMap() {
        when(client.listAll(eq(Qso.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("private-storage-error")));
        assertThatThrownBy(() -> service.query("BI1KBU").block()).hasMessageContaining("private-storage-error");
        maintenance.begin("backup").block();
        status(503, () -> service.query("BI1KBU").block());
    }

    @Test
    void allDoesNotRequireAnyDefaultOrInstanceAndDoesNotCreateData() {
        instances.clear();
        assertThat(service.query("all").block().totalRecords()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"EA8/BI1KBU/P", "BI1KBU\nX"})
    void invalidSelectorIsRejected(String selector) { status(400, () -> service.query(selector).block()); }

    private void instance(String id, String call, boolean ready, boolean blocked, Boolean enabled) {
        var value = new CallsignInstance();
        value.setMetadata(RequestIdentity.metadata(id));
        value.getMetadata().setVersion(1L);
        value.setSpec(new CallsignInstance.Spec(call, "owner", "default-" + id, ready, blocked, "owner",
            Instant.EPOCH, "owner", Instant.EPOCH, Instant.EPOCH, 0));
        value.setProfile(new CallsignProfile("OM80ab", null, null, null, null, null, null, null,
            null, null, null, null, null, null, null));
        value.setGridMapEnabled(enabled);
        instances.put(id, value);
    }

    private Qso qso(String id, String grid, String call) {
        return qso(id, grid, call, "PRIVATE_QTH");
    }

    private Qso qso(String id, String grid, String call, String qth) {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("PRIVATE_QSO_" + records.size()));
        qso.setSpec(new Qso.Spec(id, "PRIVATE_ACTIVITY", new QsoFields(null, null, "PRIVATE_STATION", call,
            null, null, null, "PRIVATE_CITY", "AA00", qth, "PRIVATE_ADDRESS", grid,
            null, null, null, null, null, null, null, null, null), "PRIVATE_ACTOR", Instant.EPOCH, "PRIVATE_ACTOR", Instant.EPOCH));
        records.add(qso);
        return qso;
    }

    private static void status(int expected, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
