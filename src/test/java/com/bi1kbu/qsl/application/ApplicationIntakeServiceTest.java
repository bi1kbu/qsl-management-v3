package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.backup.QslMaintenance;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class ApplicationIntakeServiceTest {
    private final ApplicationSubmissionService submissions = mock(ApplicationSubmissionService.class);
    private final ApplicationReviewService reviews = mock(ApplicationReviewService.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ApplicationIntakeService service = new ApplicationIntakeService(submissions, reviews, maintenance);

    @ParameterizedTest
    @EnumSource(CardApplication.Kind.class)
    void bothEntryKindsWaitForAcceptanceCompletionBeforeAutomaticApproval(CardApplication.Kind kind) {
        var acceptance = Sinks.<ApplicationSubmissionService.Accepted>one();
        when(submissions.acceptPublic("scope", null, null)).thenReturn(acceptance.asMono());
        var value = application(kind);
        when(reviews.autoApproveNew("scope", "request")).thenAnswer(call -> {
            value.setState(CardApplication.State.APPROVED);
            return Mono.just(value);
        });
        var response = service.submitPublic("scope", null, null).toFuture();
        verify(reviews, never()).autoApproveNew(any(), any());
        acceptance.tryEmitValue(new ApplicationSubmissionService.Accepted(value, true, ApplicationSettings.ReviewMode.AUTO_APPROVE));
        assertThat(response.join().state()).isEqualTo(CardApplication.State.APPROVED);
        verify(reviews).autoApproveNew("scope", "request");
    }

    @Test
    void replayAndManualSubmissionNeverScheduleAutomaticReview() {
        var saved = application(CardApplication.Kind.EYEBALL);
        when(submissions.accept("scope", null)).thenReturn(Mono.just(new ApplicationSubmissionService.Accepted(saved, false,
            ApplicationSettings.ReviewMode.AUTO_APPROVE)));
        assertThat(service.submit("scope", null).block().state()).isEqualTo(CardApplication.State.PENDING);
        when(submissions.accept("scope", null)).thenReturn(Mono.just(new ApplicationSubmissionService.Accepted(saved, true,
            ApplicationSettings.ReviewMode.MANUAL)));
        service.submit("scope", null).block();
        verify(reviews, never()).autoApproveNew(any(), any());
    }

    @Test
    void acceptanceFailureNeverStartsReviewAndReviewFailureExplicitlyRetainsTheSavedApplication() {
        when(submissions.accept("scope", null)).thenReturn(Mono.error(new IllegalStateException("acceptance write failed")));
        assertThatThrownBy(() -> service.submit("scope", null).block()).hasMessageContaining("acceptance write failed");
        verify(reviews, never()).autoApproveNew(any(), any());
        when(submissions.accept("scope", null)).thenReturn(Mono.just(new ApplicationSubmissionService.Accepted(
            application(CardApplication.Kind.QSL), true, ApplicationSettings.ReviewMode.AUTO_APPROVE)));
        when(reviews.autoApproveNew("scope", "request")).thenReturn(Mono.error(new IllegalStateException("private failure")));
        assertThatThrownBy(() -> service.submit("scope", null).block())
            .isInstanceOf(ApplicationIntakeService.ReviewPending.class).hasMessageContaining("申请已受理")
            .hasMessageNotContaining("private failure");
    }

    @Test
    void httpDisconnectDoesNotDropAutomaticReviewAndRestoreWaitsForTheWholeInvocation() throws Exception {
        var accepted = Sinks.<ApplicationSubmissionService.Accepted>one();
        var approved = Sinks.<CardApplication>one();
        var value = application(CardApplication.Kind.EYEBALL);
        when(submissions.accept("scope", null)).thenReturn(accepted.asMono());
        when(reviews.autoApproveNew("scope", "request")).thenAnswer(call -> maintenance.run(approved::asMono));
        var http = service.submit("scope", null).subscribe();
        try (var task = maintenance.reserveTask("restore")) {
            var drained = maintenance.begin("restore").toFuture();
            assertThat(drained).isNotDone();
            http.dispose();
            accepted.tryEmitValue(new ApplicationSubmissionService.Accepted(value, true, ApplicationSettings.ReviewMode.AUTO_APPROVE));
            verify(reviews).autoApproveNew("scope", "request");
            assertThat(drained).isNotDone();
            value.setState(CardApplication.State.APPROVED);
            approved.tryEmitValue(value);
            drained.get(2, TimeUnit.SECONDS);
            maintenance.finish("restore");
        }
    }

    private static CardApplication application(CardApplication.Kind kind) {
        var value = new CardApplication();
        value.setMetadata(RequestIdentity.metadata("request"));
        value.setSpec(new CardApplication.Spec("scope", kind, "BI1ABC", "BG1ABC", Instant.EPOCH,
            List.of(), null, "visitor@example.invalid", null, "digest"));
        return value;
    }
}
