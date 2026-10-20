package com.bi1kbu.qsl.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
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
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class AuditServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditService service = new AuditService(client, callsigns);
    private final Map<String, DailyAudit> days = new HashMap<>();
    private final Actor owner = new Actor("alice", false, true);
    private final Actor admin = new Actor("admin", true, false);
    private static final String DATE = "2026-10-18";
    private static final Instant TIME = Instant.parse("2026-10-18T00:00:00Z");

    @BeforeEach
    void storage() {
        when(client.fetch(eq(DailyAudit.class), anyString())).thenAnswer(invocation ->
            Mono.fromSupplier(() -> copy(days.get(invocation.getArgument(1)))));
        when(callsigns.requireAccessible(owner, "a")).thenReturn(Mono.just(new CallsignInstance()));
        when(callsigns.requireAccessible(owner, "b")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "other instance")));
    }

    @Test
    void filtersBeforePageAndCountWithoutExposingOtherInstance() {
        var day = new DailyAudit();
        day.setSpec(new DailyAudit.Spec(LocalDate.parse(DATE), List.of(
            event("1", "b", TIME), event("2", "a", TIME), event("3", "b", TIME), event("4", "a", TIME))));
        days.put("audit-" + DATE, day);
        var page = service.forInstance(owner, "a", DATE, null, 2, 1).block();
        assertThat(page.zone()).isEqualTo("UTC");
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).extracting(AuditEvent::id).containsExactly("4");
        assertThat(service.forInstance(owner, "a", DATE, "card-2", 1, 100).block().total()).isEqualTo(1);
        assertThat(service.forInstance(owner, "a", DATE, null, Integer.MAX_VALUE, 100).block().items()).isEmpty();
        assertThat(service.forSite(admin, DATE, null, 1, 100).block().total()).isEqualTo(4);
    }

    @Test
    void administratorRoleAloneDoesNotAuthorizeOtherInstanceOrSiteAudit() {
        assertStatus(403, () -> service.forSite(owner, DATE, null, 1, 20).block());
        assertStatus(403, () -> service.forInstance(owner, "b", DATE, null, 1, 20).block());
        assertStatus(403, () -> service.forInstance(new Actor("alice", false, false),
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
        when(client.fetch(eq(DailyAudit.class), anyString())).thenReturn(Mono.error(
            new IllegalStateException("storage unavailable")));
        assertThatThrownBy(() -> service.forSite(admin, DATE, null, 1, 20).block())
            .isInstanceOf(IllegalStateException.class).hasMessage("storage unavailable");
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
