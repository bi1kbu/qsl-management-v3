package com.bi1kbu.qsl.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;

class TelemetryLogServiceTest {
    @Test void paginatedHistoryAndDetailUseFreshSuperuserPermissionAndKeepExactPayload() {
        var client = mock(ReactiveExtensionClient.class); var access = mock(AccessControl.class);
        var operations = new TelemetryOperations(new QslMaintenance()); operations.indexesReady();
        var service = new TelemetryLogService(client, access, operations);
        var actor = new Actor("admin", true, true, true);
        when(access.requireSuperuser(actor)).thenReturn(Mono.just(actor));
        var log = new TelemetryReportLog(); String id = UUID.randomUUID().toString(); var at = Instant.parse("2026-12-07T12:00:00Z");
        log.setMetadata(RequestIdentity.metadata(id));
        log.setSpec(new TelemetryReportLog.Spec(UUID.randomUUID().toString(), "https://receiver.example", "https://site.example",
            new TelemetryModels.Report(2, id, 2, at, at,
                new TelemetryModels.Counts(100, 5, 40, 3, 8, 20, 2), "3.0.51"), TelemetryReportLog.Trigger.AUTOMATIC, at));
        log.setMessage("未确认");
        when(client.listBy(eq(TelemetryReportLog.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(2, 1, 3, List.of(log))));
        when(client.fetch(TelemetryReportLog.class, id)).thenReturn(Mono.just(log));
        var page = service.list(actor, 2, 1).block();
        assertThat(page.total()).isEqualTo(3); assertThat(page.hasNext()).isTrue(); assertThat(page.hasPrevious()).isTrue();
        assertThat(page.items()).singleElement().satisfies(view -> assertThat(view.report()).isEqualTo(log.getSpec().report()));
        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        assertThat(json.writeValueAsString(page)).doesNotContain("requestBody");
        var detail = service.get(actor, id).block();
        assertThat(detail.report()).isEqualTo(page.items().getFirst().report());
        assertThat(detail.requestBody()).isEqualTo(TelemetryReportBody.encode(log.getSpec().report()))
            .doesNotContain("site.example", "receiver.example", "X-QSL-Telemetry-Key", "siteId");
        assertThat(json.readTree(json.writeValueAsBytes(detail)).get("requestBody").stringValue())
            .isEqualTo(detail.requestBody());
        assertThatThrownBy(() -> service.list(actor, 0, 20).block()).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.list(actor, 1, 101).block()).isInstanceOf(ResponseStatusException.class);
        when(access.requireSuperuser(actor)).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertThatThrownBy(() -> service.list(actor, 1, 20).block()).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.get(actor, id).block()).isInstanceOf(ResponseStatusException.class);
    }
}
