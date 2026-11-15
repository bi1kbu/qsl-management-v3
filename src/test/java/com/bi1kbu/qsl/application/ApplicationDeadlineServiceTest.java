package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationDeadlineService.Outcome;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ApplicationDeadlineServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-11T12:34:56Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ApplicationCorrectionService corrections = mock(ApplicationCorrectionService.class);
    private final ApplicationSourceChanges sources = mock(ApplicationSourceChanges.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, ApplicationTestSupport.cards(maintenance));
    private final Clock clock = mock(Clock.class);
    private final ApplicationDeadlineService service = new ApplicationDeadlineService(client, corrections, sources, maintenance, clock);
    private final Map<String, CardApplication> records = new LinkedHashMap<>();
    private final Map<String, Mono<Boolean>> expiryResults = new LinkedHashMap<>();
    private final Map<String, Mono<Boolean>> sourceResults = new LinkedHashMap<>();
    private final List<String> sourceAttempts = new ArrayList<>();
    private final List<String> attempted = new ArrayList<>();
    private RuntimeException queryFailure;
    private int queries;

    @BeforeEach
    void setup() {
        when(clock.instant()).thenReturn(NOW);
        operations.indexesReady();
        var expected = ListOptions.builder().andQuery(in("state", List.of("PENDING", "WAITING_CORRECTION", "APPROVED", "REJECTED"))).build();
        when(client.listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> {
                queries++;
                assertThat(call.<ListOptions>getArgument(1).getFieldSelector().query())
                    .isEqualTo(expected.getFieldSelector().query());
                if (queryFailure != null) { return Flux.error(queryFailure); }
                return Flux.fromIterable(new ArrayList<>(records.values()))
                    .filter(value -> value.getState() != CardApplication.State.COMPLETED);
            }));
        when(sources.rejectChanged(anyString())).thenAnswer(call -> {
            String id = call.getArgument(0);
            return operations.run(() -> {
                sourceAttempts.add(id);
                return sourceResults.getOrDefault(id, Mono.just(false));
            });
        });
        when(corrections.expire(anyString())).thenAnswer(call -> {
            String id = call.getArgument(0);
            return operations.run(() -> {
                attempted.add(id);
                return expiryResults.getOrDefault(id, Mono.just(true));
            });
        });
        service.start();
    }

    @AfterEach
    void stop() {
        service.stop();
        if (maintenance.isMaintaining()) { maintenance.finish("backup"); }
    }

    @Test
    void noCheckHasNoInventedTimestampOrSuccess() {
        assertThat(service.snapshot().checkedAt()).isNull();
        assertThat(service.snapshot().outcome()).isEqualTo(Outcome.NOT_CHECKED);
        verify(client, never()).listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class));
    }

    @Test
    void onlyCurrentlyWaitingApplicationsWhoseLatestDeadlineHasArrivedAreSubmittedForRecheck() {
        records.put("due", waiting("due", NOW.minusSeconds(1)));
        records.put("at-deadline", waiting("at-deadline", NOW));
        records.put("future", waiting("future", NOW.plusSeconds(1)));
        var changedRound = waiting("changed-round", NOW.minusSeconds(10));
        changedRound.setCorrections(List.of(changedRound.lastCorrection(), round("current", NOW.plusSeconds(10))));
        records.put("changed-round", changedRound);
        var returnedToReview = waiting("returned", NOW.minusSeconds(10));
        returnedToReview.setState(CardApplication.State.PENDING);
        records.put("returned", returnedToReview);

        var result = service.check().block();

        assertThat(attempted).containsExactly("due", "at-deadline");
        assertThat(result.expired()).isEqualTo(2);
        assertThat(result.failures()).isZero();
        assertThat(result.checkedAt()).isEqualTo(NOW);
        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(service.snapshot()).isEqualTo(result);
    }

    @Test
    void stateOrDeadlineChangedAfterTheScanIsNotCountedAsExpired() {
        records.put("changed", waiting("changed", NOW));
        expiryResults.put("changed", Mono.just(false));

        var result = service.check().block();

        assertThat(attempted).containsExactly("changed");
        assertThat(result.expired()).isZero();
        assertThat(result.failures()).isZero();
        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
    }

    @Test
    void queryFailureIsVisibleInsteadOfBecomingAnEmptySuccessfulSweep() {
        queryFailure = new IllegalStateException("PRIVATE_TOKEN_AND_ADDRESS");

        var failed = service.check().block();

        assertThat(failed.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(failed.failures()).isEqualTo(1);
        assertThat(failed.expired()).isZero();
        assertThat(failed.checkedAt()).isEqualTo(NOW);
        assertThat(attempted).isEmpty();
        assertThat(JsonMapper.builder().build().writeValueAsString(service.snapshot()))
            .doesNotContain("PRIVATE_TOKEN_AND_ADDRESS", "token", "address", "applicationId");
        queryFailure = null;
        when(clock.instant()).thenReturn(NOW.plusSeconds(60));

        var next = service.check().block();

        assertThat(next.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(next.failures()).isZero();
        assertThat(next.checkedAt()).isEqualTo(NOW.plusSeconds(60));
    }

    @ParameterizedTest
    @ValueSource(strings = {"error", "empty", "throw"})
    void oneFailedExpiryDoesNotPreventOtherApplicationsFromBeingChecked(String failure) {
        records.put("first", waiting("first", NOW));
        records.put("failed", waiting("failed", NOW));
        records.put("last", waiting("last", NOW));
        if (failure.equals("throw")) {
            when(corrections.expire("failed")).thenThrow(new IllegalStateException("private-marker"));
        } else {
            expiryResults.put("failed", failure.equals("empty") ? Mono.empty()
                : Mono.error(new IllegalStateException("private-marker")));
        }

        var result = service.check().block();

        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.failures()).isEqualTo(1);
        assertThat(result.expired()).isEqualTo(2);
        verify(corrections).expire("last");
    }

    @Test
    void maintenanceSkipsWithoutQueryOrWriteAndNextCheckCatchesUp() {
        records.put("due", waiting("due", NOW));
        maintenance.begin("backup").block();

        var skipped = service.check().block();

        assertThat(skipped.outcome()).isEqualTo(Outcome.SKIPPED_MAINTENANCE);
        assertThat(skipped.failures()).isZero();
        assertThat(queries).isZero();
        assertThat(attempted).isEmpty();
        maintenance.finish("backup");
        assertThat(service.check().block().expired()).isEqualTo(1);
    }

    @Test
    void maintenanceBeginningDuringOneExpiryWaitsForItAndPreventsTheNextExpiry() throws Exception {
        records.put("first", waiting("first", NOW));
        records.put("next", waiting("next", NOW));
        var write = Sinks.<Boolean>one();
        expiryResults.put("first", write.asMono());
        var check = service.check().toFuture();
        var drained = maintenance.begin("backup").toFuture();
        assertThat(drained.isDone()).isFalse();

        write.tryEmitValue(true);
        var result = check.get(2, TimeUnit.SECONDS);
        drained.get(2, TimeUnit.SECONDS);

        assertThat(result.expired()).isEqualTo(1);
        assertThat(result.outcome()).isEqualTo(Outcome.SKIPPED_MAINTENANCE);
        assertThat(attempted).containsExactly("first");
        verify(corrections, never()).expire("next");
    }

    @Test
    void stopDoesNotCancelAnAdmittedWriteAndDoesNotStartTheNextApplicationEvenAfterRestart() throws Exception {
        records.put("first", waiting("first", NOW));
        records.put("next", waiting("next", NOW));
        var write = Sinks.<Boolean>one();
        expiryResults.put("first", write.asMono());
        var check = service.check().toFuture();
        assertThat(attempted).containsExactly("first");

        service.stop();
        service.start();
        assertThat(check.isDone()).isFalse();
        write.tryEmitValue(true);
        var result = check.get(2, TimeUnit.SECONDS);

        assertThat(result.expired()).isEqualTo(1);
        assertThat(result.outcome()).isEqualTo(Outcome.STOPPED);
        assertThat(attempted).containsExactly("first");
        verify(corrections, never()).expire("next");
    }

    @Test
    void stopDuringQueryDoesNotTurnItsEventualResultsIntoNewWrites() throws Exception {
        var found = Sinks.<CardApplication>one();
        when(client.listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(found.asMono().flux());
        var check = service.check().toFuture();

        service.stop();
        found.tryEmitValue(waiting("due", NOW));

        assertThat(check.get(2, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.STOPPED);
        assertThat(attempted).isEmpty();
    }

    @Test
    void aStoppedServiceDoesNotQueryAgainAndRepeatedStartDoesNotOverlapChecks() throws Exception {
        records.put("due", waiting("due", NOW));
        var write = Sinks.<Boolean>one();
        expiryResults.put("due", write.asMono());
        var first = service.check().toFuture();
        service.start();

        assertThat(service.check().block()).isEqualTo(service.snapshot());
        assertThat(queries).isEqualTo(1);
        assertThat(attempted).containsExactly("due");
        write.tryEmitValue(true);
        var result = first.get(2, TimeUnit.SECONDS);
        service.stop();

        assertThat(service.check().block()).isEqualTo(result);
        assertThat(queries).isEqualTo(1);
    }

    @Test
    void sameSweepChecksAllUnstartedStatesAndRecoversOnlyPendingSourceRejections() {
        for (var state : List.of(CardApplication.State.PENDING, CardApplication.State.WAITING_CORRECTION,
            CardApplication.State.APPROVED)) {
            var value = waiting(state.name(), NOW);
            value.setState(state);
            records.put(state.name(), value);
            sourceResults.put(state.name(), Mono.just(true));
        }
        var pending = waiting("pending-rejection", NOW);
        pending.setState(CardApplication.State.REJECTED);
        pending.setPendingAudit(new AuditEvent("fixed-event", NOW, "system:qsl-applications", "a",
            "CardApplication", "pending-rejection", "SOURCE_CHANGED", List.of()));
        records.put("pending-rejection", pending);
        sourceResults.put("pending-rejection", Mono.just(true));
        var completed = waiting("completed", NOW);
        completed.setState(CardApplication.State.COMPLETED);
        records.put("completed", completed);
        var rejected = waiting("already-rejected", NOW);
        rejected.setState(CardApplication.State.REJECTED);
        records.put("already-rejected", rejected);

        var result = service.check().block();

        assertThat(sourceAttempts).containsExactly("PENDING", "WAITING_CORRECTION", "APPROVED", "pending-rejection");
        assertThat(result.sourcesRejected()).isEqualTo(4);
        assertThat(result.expired()).isZero();
        assertThat(attempted).isEmpty();
        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"error", "empty", "throw"})
    void aSourceFailureDoesNotBecomeAnExpiryOrPreventTheNextApplication(String failure) {
        records.put("failed", waiting("failed", NOW));
        records.put("next", waiting("next", NOW));
        if (failure.equals("throw")) {
            when(sources.rejectChanged("failed")).thenThrow(new IllegalStateException("PRIVATE_SOURCE"));
        } else {
            sourceResults.put("failed", failure.equals("empty") ? Mono.empty()
                : Mono.error(new IllegalStateException("PRIVATE_SOURCE")));
        }

        var result = service.check().block();

        assertThat(result.failures()).isEqualTo(1);
        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.expired()).isEqualTo(1);
        assertThat(result.sourcesRejected()).isZero();
        assertThat(attempted).containsExactly("next");
        assertThat(JsonMapper.builder().build().writeValueAsString(result)).doesNotContain("PRIVATE_SOURCE");
    }

    @Test
    void maintenanceDuringSourceCheckDrainsItBeforePreventingExpiryAndFurtherChecks() throws Exception {
        records.put("first", waiting("first", NOW));
        records.put("next", waiting("next", NOW));
        var write = Sinks.<Boolean>one();
        sourceResults.put("first", write.asMono());
        var check = service.check().toFuture();
        var drained = maintenance.begin("backup").toFuture();
        assertThat(drained.isDone()).isFalse();

        write.tryEmitValue(false);
        var result = check.get(2, TimeUnit.SECONDS);
        drained.get(2, TimeUnit.SECONDS);

        assertThat(result.outcome()).isEqualTo(Outcome.SKIPPED_MAINTENANCE);
        assertThat(sourceAttempts).containsExactly("first");
        assertThat(attempted).isEmpty();
    }

    private static CardApplication waiting(String id, Instant deadline) {
        var value = new CardApplication();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setState(CardApplication.State.WAITING_CORRECTION);
        value.setCorrections(List.of(round("round-" + id, deadline)));
        return value;
    }

    private static ApplicationCorrection round(String id, Instant deadline) {
        return new ApplicationCorrection(id, "digest-marker", "token-marker", "reviewer", NOW.minusSeconds(60),
            deadline, "private instructions", null);
    }
}
