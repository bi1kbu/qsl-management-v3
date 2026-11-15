package com.bi1kbu.qsl.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.ListOptions;
import run.halo.app.infra.utils.JsonUtils;

class AuditServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditService service = new AuditService(client, callsigns);
    private final Map<String, DailyAudit> days = new HashMap<>();
    private final Actor owner = new Actor("alice", false, true, true);
    private final Actor admin = new Actor("admin", true, false, true);
    private static final String DATE = "2026-10-18";
    private static final Instant TIME = Instant.parse("2026-10-18T00:00:00Z");

    @BeforeEach
    void storage() {
        rangeStorage();
        when(client.fetch(eq(DailyAudit.class), anyString())).thenAnswer(invocation ->
            Mono.fromSupplier(() -> copy(days.get(invocation.getArgument(1)))));
        when(callsigns.requireAuditAccess(owner, "a")).thenReturn(Mono.just(new CallsignInstance()));
        when(callsigns.requireAuditAccess(owner, "b")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "other instance")));
    }

    @Test
    void filtersBeforePageAndCountWithoutExposingOtherInstance() {
        var day = new DailyAudit();
        day.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata("audit-" + DATE));
        day.setSpec(new DailyAudit.Spec(LocalDate.parse(DATE), List.of(
            event("1", "b", TIME), event("2", "a", TIME), event("3", "b", TIME), event("4", "a", TIME))));
        days.put("audit-" + DATE, day);
        var page = service.forInstance(owner, "a", DATE, null, 2, 1).block();
        assertThat(page.zone()).isEqualTo("UTC");
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).extracting(AuditEvent::id).containsExactly("2");
        assertThat(service.forInstance(owner, "a", DATE, "card-2", 1, 100).block().total()).isEqualTo(1);
        assertThat(service.forInstance(owner, "a", DATE, null, Integer.MAX_VALUE, 100).block().items()).isEmpty();
        assertThat(service.forSite(admin, DATE, null, 1, 100).block().total()).isEqualTo(4);
    }

    @Test
    void administratorRoleAloneDoesNotAuthorizeOtherInstanceOrSiteAudit() {
        assertStatus(403, () -> service.forSite(owner, DATE, null, 1, 20).block());
        assertStatus(403, () -> service.forInstance(owner, "b", DATE, null, 1, 20).block());
        assertStatus(403, () -> service.forInstance(new Actor("alice", false, false, false),
            "a", DATE, null, 1, 20).block());
        verify(client, never()).fetch(eq(DailyAudit.class), anyString());
    }

    @Test
    void invalidDatesAndPagingFailButAbsentDayIsAnEmptyResult() {
        for (String date : new String[] {null, "2026-2-2", "2026-02-29", "2026-13-01", "", " 2026-10-18"}) {
            assertStatus(400, () -> service.forSite(admin, date, null, 1, 20).block());
        }
        assertStatus(400, () -> service.forSite(admin, DATE, null, 0, 20).block());
        assertStatus(400, () -> service.forSite(admin, DATE, null, 1, 101).block());
        assertStatus(400, () -> service.forSite(admin, DATE, null, 1, 0).block());
        assertThat(service.forSite(admin, "2024-02-29", null, 1, 20).block().total()).isZero();
    }

    @Test
    void queryFailureIsNotAnEmptyDay() {
        putDay(DATE, List.of(event("failure", "a", TIME)));
        when(client.listAll(eq(DailyAudit.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.error(
            new IllegalStateException("storage unavailable")));
        assertThatThrownBy(() -> service.forSite(admin, DATE, null, 1, 20).block())
            .isInstanceOf(IllegalStateException.class).hasMessage("storage unavailable");
    }

    @Test
    void rangeFiltersBeforeTotalsAndKeepsDescendingPageAcrossDays() {
        var at = TIME.plusSeconds(5);
        putDay(DATE, List.of(event("1", "a", at), event("2", "b", at),
            new AuditEvent("3", at, "alice", "a", "Qso", "shared-id", "CREATE", List.of()),
            new AuditEvent("4", at, "alice", "a", "Card", "shared-id", "CREATE", List.of())));
        putDay("2026-10-19", List.of(
            new AuditEvent("6", at.plusSeconds(86400), "alice", "a", "Card", "shared-id", "CREATE", List.of()),
            new AuditEvent("5", at.plusSeconds(86400), "alice", "a", "Card", "shared-id", "CREATE", List.of()),
            new AuditEvent("7", at.plusSeconds(86400), "bob", "a", "Card", "shared-id", "CREATE", List.of()),
            new AuditEvent("8", at.plusSeconds(86400), "alice", "b", "Card", "shared-id", "CREATE", List.of()),
            new AuditEvent("9", at.plusSeconds(86400), "alice", null, "Card", "shared-id", "CREATE", List.of())));
        rangeStorage();
        var query = AuditQuery.of(DATE, "2026-10-19", null, "alice", "Card", "CREATE", "shared-id", 2, 2);
        var result = service.forInstance(owner, "a", query).block();
        assertThat(result.items()).extracting(AuditEvent::id).containsExactly("4");
        assertThat(result.total()).isEqualTo(3);
        assertThat(result.zone()).isEqualTo("UTC");
        assertThat(service.forSite(admin, query).block().total()).isEqualTo(5);
        var siteScope = AuditQuery.of(DATE, "2026-10-19", "b", "alice", "Card", "CREATE", "shared-id", 1, 20);
        assertThat(service.forSite(admin, siteScope).block().items()).extracting(AuditEvent::id).containsExactly("8");
        var hugePage = AuditQuery.of(DATE, "2026-10-19", null, null, null, null, null, Integer.MAX_VALUE, 100);
        assertThat(service.forInstance(owner, "a", hugePage).block().items()).isEmpty();
    }

    @Test
    void keywordMatchesAnySummaryFieldWithinScopeAndExactFiltersBeforePagination() {
        putDay(DATE, List.of(
            new AuditEvent("1", TIME, "alice", "a", "Card", "target", "UPDATE", List.of()),
            new AuditEvent("2", TIME, "target", "a", "Card", "other", "UPDATE", List.of()),
            new AuditEvent("3", TIME, "target", "a", "Parcel", "other", "UPDATE", List.of()),
            new AuditEvent("4", TIME, "target", "b", "Card", "other", "UPDATE", List.of())));
        var query = AuditQuery.of(DATE, DATE, null, null, "Card", null, null, 2, 1, " aRGe ");
        var result = service.forInstance(owner, "a", query).block();
        assertThat(result.total()).isEqualTo(2);
        assertThat(result.items()).extracting(AuditEvent::id).containsExactly("1");
    }

    @Test
    void rangeDenialsNeverReadAuditAndInstanceFilterCannotExpandScope() {
        var query = AuditQuery.of(DATE, DATE, null, null, null, null, null, 1, 20);
        assertStatus(403, () -> service.forSite(owner, query).block());
        assertStatus(403, () -> service.forInstance(owner, "b", query).block());
        assertStatus(403, () -> service.forInstance(new Actor("alice", false, false, true), "a", query).block());
        var extraScope = AuditQuery.of(DATE, DATE, "b", null, null, null, null, 1, 20);
        assertStatus(400, () -> service.forInstance(owner, "a", extraScope).block());
        verify(client, never()).listAllNames(eq(DailyAudit.class), any(ListOptions.class), any(Sort.class));
        verify(client, never()).get(eq(DailyAudit.class), anyString());
    }

    @Test
    void occurrenceDateFindsLaterShardAndAppendOrderDoesNotSortByOccurrenceOrId() {
        putDay(DATE, List.of(event("zzz", "a", TIME)));
        putDay("2026-11-01", List.of(event("other-instance", "b", TIME),
            event("excluded-date", "a", TIME.plusSeconds(86400)),
            event("aaa", "a", TIME.minusSeconds(1))));
        var query = AuditQuery.of("2026-10-17", DATE, null, null, null, null, null, 1, 20);
        var page = service.forInstance(owner, "a", query).block();
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).extracting(AuditEvent::id).containsExactly("aaa", "zzz");
        assertThat(service.forInstance(owner, "a", "2026-10-17", null, 1, 20).block().items())
            .extracting(AuditEvent::id).containsExactly("aaa");
    }

    @Test
    void cleanupBetweenNameLookupAndFetchIsAnAbsentDocumentNotAQueryFailure() {
        when(client.listAllNames(eq(DailyAudit.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just("audit-2026-10-17", "audit-" + DATE));
        putDay(DATE, List.of(event("kept", "a", TIME)));
        var query = AuditQuery.of("2026-10-17", DATE, null, null, null, null, null, 1, 20);
        assertThat(service.forSite(admin, query).block().items()).extracting(AuditEvent::id).containsExactly("kept");
    }

    @Test
    void emptyAndUnknownRangeFiltersAreEmptyButNameAndDocumentFailuresPropagate() {
        rangeStorage();
        var query = AuditQuery.of("0000-01-01", "9999-12-31", null, "unknown", "Unknown", null, null, 1, 20);
        assertThat(service.forSite(admin, query).block().total()).isZero();
        putDay(DATE, List.of(event("1", "a", TIME)));
        assertThat(service.forSite(admin, query).block().total()).isZero();
        when(client.listAll(eq(DailyAudit.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.error(new IllegalStateException("day failed")));
        assertThatThrownBy(() -> service.forSite(admin, query).block()).hasMessage("day failed");
        when(client.listAllNames(eq(DailyAudit.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("index failed")));
        assertThatThrownBy(() -> service.forSite(admin, query).block()).hasMessage("index failed");
    }

    @Test
    void rangeValidatesDatesPagingAndFilterLengthsWithoutArbitraryRangeCap() {
        assertThat(AuditQuery.of("1900-01-01", "9999-12-31", null, null, null, null, null, 1, 100).to())
            .isEqualTo(LocalDate.of(9999, 12, 31));
        assertStatus(400, () -> AuditQuery.of(DATE, null, null, null, null, null, null, 1, 20));
        assertStatus(400, () -> AuditQuery.of("2026-10-19", DATE, null, null, null, null, null, 1, 20));
        assertStatus(400, () -> AuditQuery.of("2026-02-29", DATE, null, null, null, null, null, 1, 20));
        assertStatus(400, () -> AuditQuery.of(DATE, DATE, null, null, null, null, null, 0, 20));
        assertStatus(400, () -> AuditQuery.of(DATE, DATE, null, null, null, null, null, 1, 101));
        assertStatus(400, () -> AuditQuery.of(DATE, DATE, null, "a".repeat(254), null, null, null, 1, 20));
        assertStatus(400, () -> AuditQuery.of(DATE, DATE, null, null, "r".repeat(101), null, null, 1, 20));
        assertStatus(400, () -> AuditQuery.of(DATE, DATE, null, null, null, "a".repeat(101), null, 1, 20));
        assertStatus(400, () -> AuditQuery.of(DATE, DATE, null, null, null, null, "o".repeat(254), 1, 20));
    }

    @Test
    void summaryKeepsExactTotalAndLocatorWithoutSendingFieldValues() {
        var original = new AuditEvent("summary", TIME, "alice", "a", "Qso", "qso-a", "UPDATE",
            List.of(new AuditEvent.Change("address", "PRIVATE-BEFORE", "PRIVATE-AFTER")));
        putDay(DATE, List.of(original, event("foreign", "b", TIME)));
        var query = AuditQuery.of(DATE, DATE, null, null, null, null, null, 1, 20);
        var page = service.summaries(owner, "a", view(query)).block();
        assertThat(page.total()).isEqualTo(1);
        assertThat(page.loadedAt()).isNotNull();
        assertThat(JsonUtils.objectToJson(page)).doesNotContain("PRIVATE-BEFORE", "PRIVATE-AFTER", "\"changes\"");
        var summary = page.items().getFirst();
        assertThat(summary.changeCount()).isEqualTo(1);
        assertThat(service.detail(owner, "a", summary.shardName(), summary.entryIndex(), summary.id()).block())
            .isEqualTo(original);
        assertStatus(403, () -> service.summaries(owner, null, view(query)).block());
        assertStatus(403, () -> service.summaries(owner, "b", view(query)).block());
        assertStatus(400, () -> service.summaries(owner, "a",
            view(AuditQuery.of(DATE, DATE, "b", null, null, null, null, 1, 20))).block());
    }

    @Test
    void batchedReadRetainsAppendOrderAcrossMoreThanTwoBatches() {
        for (int i = 1; i <= 35; i++) {
            String name = "audit-" + DATE + "-" + String.format("%010d", i);
            var day = new DailyAudit();
            day.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(name));
            day.setSpec(new DailyAudit.Spec(LocalDate.parse(DATE), List.of(
                event("old-" + i, "a", TIME), event("new-" + i, "a", TIME))));
            days.put(name, day);
        }
        // The database stream deliberately disagrees with the ordered name stream.
        when(client.listAll(eq(DailyAudit.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.fromStream(days.keySet().stream().sorted().map(days::get)));
        var result = service.forInstance(owner, "a", DATE, null, 2, 32).block();
        assertThat(result.total()).isEqualTo(70);
        assertThat(result.items()).hasSize(32);
        assertThat(result.items().getFirst().id()).isEqualTo("new-19");
        assertThat(result.items().getLast().id()).isEqualTo("old-4");
    }

    @Test
    void detailRechecksScopeAndNeverReturnsAnotherEntryAfterCleanupOrWrongLocator() {
        putDay(DATE, List.of(event("own", "a", TIME), event("foreign", "b", TIME)));
        String shard = "audit-" + DATE;
        assertThat(service.detail(owner, "a", shard, 0, "own").block().changes()).hasSize(1);
        assertStatus(404, () -> service.detail(owner, "a", shard, 1, "foreign").block());
        assertStatus(404, () -> service.detail(owner, "a", shard, 1, "own").block());
        assertStatus(404, () -> service.detail(owner, "a", shard, 2, "own").block());
        assertStatus(400, () -> service.detail(owner, "a", shard, -1, "own").block());
        assertStatus(403, () -> service.detail(owner, null, shard, 0, "own").block());
        assertStatus(403, () -> service.detail(owner, "b", shard, 1, "foreign").block());
        when(callsigns.requireAuditAccess(owner, "a"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertStatus(403, () -> service.detail(owner, "a", shard, 0, "own").block());
        days.clear();
        assertStatus(404, () -> service.detail(admin, null, shard, 0, "own").block());
    }

    @Test
    void completeScopeAllowsChangingFiltersAndReversingOrderWithoutTruncation() {
        putDay(DATE, List.of(event("old", "a", TIME.plusSeconds(10)), event("new", "a", TIME),
            event("foreign", "b", TIME)));
        var query = AuditQuery.of(DATE, DATE, null, null, "Qso", null, null, 1, 20);
        var page = service.summaries(owner, "a", view(query)).block();
        assertThat(page.complete()).isTrue();
        assertThat(page.total()).isZero(); // No Qso matches, but the complete range may be filtered again locally.
        assertThat(page.items()).extracting(AuditEntrySummary::id).containsExactly("new", "old");
        var asc = service.summaries(owner, "a", new AuditViewQuery(query, null, null, AuditViewQuery.Order.ASC)).block();
        assertThat(asc.items()).extracting(AuditEntrySummary::id).containsExactly("old", "new");
        var fixed = service.summaries(owner, "a", new AuditViewQuery(
            AuditQuery.of(DATE, DATE, null, null, null, null, null, 1, 20), "Card", "card-old", AuditViewQuery.Order.DESC)).block();
        assertThat(fixed.items()).extracting(AuditEntrySummary::id).containsExactly("old");
    }

    @Test
    void countAndUtf8ByteLimitsFallBackToAnExactServerPage() {
        var events = new java.util.ArrayList<AuditEvent>();
        for (int i = 0; i < 2000; i++) { events.add(event("e-" + i, "a", TIME)); }
        putDay(DATE, events);
        var query = AuditQuery.of(DATE, DATE, null, null, null, null, null, 2, 20);
        var exact = service.summaries(owner, "a", view(query)).block();
        assertThat(exact.complete()).isTrue();
        assertThat(exact.items()).hasSize(2000);
        events.add(event("over", "a", TIME));
        putDay(DATE, events);
        var over = service.summaries(owner, "a", view(query)).block();
        assertThat(over.complete()).isFalse();
        assertThat(over.total()).isEqualTo(2001);
        assertThat(over.items()).hasSize(20);
        assertThat(over.items().getFirst().id()).isEqualTo("e-1980");
        events.clear();
        for (int i = 0; i < 600; i++) {
            events.add(new AuditEvent("字".repeat(400) + i, TIME, "汉".repeat(250), "a", "Card", "card", "UPDATE", List.of()));
        }
        putDay(DATE, events);
        var bytes = service.summaries(owner, "a", view(query)).block();
        assertThat(bytes.complete()).isFalse();
        assertThat(bytes.total()).isEqualTo(600);
        assertThat(bytes.items()).hasSize(20);
    }

    private static AuditViewQuery view(AuditQuery query) {
        return new AuditViewQuery(query, null, null, AuditViewQuery.Order.DESC);
    }

    private void putDay(String date, List<AuditEvent> entries) {
        var day = new DailyAudit();
        day.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata("audit-" + date));
        day.setSpec(new DailyAudit.Spec(LocalDate.parse(date), entries));
        days.put("audit-" + date, day);
    }

    private void rangeStorage() {
        when(client.listAll(eq(DailyAudit.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.fromIterable(days.values()).map(AuditServiceTest::copy));
        when(client.listAllNames(eq(DailyAudit.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> {
                Sort sort = call.getArgument(2);
                return Flux.fromStream(days.keySet().stream().sorted(sort.getOrderFor("spec.date").isAscending()
                    ? java.util.Comparator.naturalOrder() : java.util.Comparator.reverseOrder()));
            });
        when(client.fetch(eq(DailyAudit.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> copy(days.get(call.getArgument(1)))));
    }

    private static AuditEvent event(String id, String scope, Instant at) {
        return new AuditEvent(id, at, "alice", scope, "Card", "card-" + id, "RELEASE",
            List.of(new AuditEvent.Change("released", "false", "true")));
    }

    private static DailyAudit copy(DailyAudit day) {
        return day == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(day), DailyAudit.class);
    }

    private static void assertStatus(int status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
