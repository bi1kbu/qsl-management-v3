package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.backup.QslMaintenance;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

/** Acceptance and its one-time notice finish before any automatic review starts. */
@Component
public class ApplicationIntakeService {
    private final ApplicationSubmissionService submissions;
    private final ApplicationReviewService reviews;
    private final QslMaintenance maintenance;

    public ApplicationIntakeService(ApplicationSubmissionService submissions, ApplicationReviewService reviews, QslMaintenance maintenance) {
        this.submissions = submissions;
        this.reviews = reviews;
        this.maintenance = maintenance;
    }

    public Mono<ApplicationSubmissionService.Receipt> submit(String scope, ApplicationSubmission input) {
        return maintenance.run(() -> submissions.accept(scope, input).flatMap(this::reviewNew));
    }

    public Mono<ApplicationSubmissionService.Receipt> submitPublic(String scope, PublicModels.Submission input, String proof) {
        return maintenance.run(() -> submissions.acceptPublic(scope, input, proof).flatMap(this::reviewNew));
    }

    private Mono<ApplicationSubmissionService.Receipt> reviewNew(ApplicationSubmissionService.Accepted accepted) {
        if (!accepted.newlyCreated() || accepted.mode() != ApplicationSettings.ReviewMode.AUTO_APPROVE) {
            return Mono.just(accepted.receipt());
        }
        var application = accepted.application();
        return reviews.autoApproveNew(application.getSpec().callsignId(), application.getMetadata().getName())
            .map(ApplicationSubmissionService.Receipt::from)
            .onErrorMap(ReviewPending::new);
    }

    public static final class ReviewPending extends ResponseStatusException {
        public ReviewPending(Throwable cause) {
            super(HttpStatus.SERVICE_UNAVAILABLE,
                "申请已受理，自动审核结果待核对；请查询原申请或联系办理人员，勿重新申请", cause);
        }
    }
}
