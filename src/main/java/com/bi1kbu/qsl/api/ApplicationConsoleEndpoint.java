package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationReadService;
import com.bi1kbu.qsl.application.ApplicationReviewService;
import com.bi1kbu.qsl.application.ApplicationSettingsService;
import com.bi1kbu.qsl.application.ApplicationSubmissionService;
import com.bi1kbu.qsl.application.BureauProposalModels;
import com.bi1kbu.qsl.application.BureauProposalService;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.security.AccessControl;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/** Backend-only entry points; the public application boundary has separate projections and credentials. */
@Component
public class ApplicationConsoleEndpoint implements CustomEndpoint {
    private static final String APPLICATIONS = "/instances/{callsignId}/applications";
    private static final String SETTINGS = "/instances/{callsignId}/application-settings";
    private final AccessControl access;
    private final ApplicationReadService applications;
    private final ApplicationSettingsService settings;
    private final ApplicationSubmissionService submissions;
    private final BureauProposalService bureaus;
    private final ApplicationReviewService reviews;

    public ApplicationConsoleEndpoint(AccessControl access, ApplicationReadService applications,
                                       ApplicationSettingsService settings, ApplicationSubmissionService submissions,
                                       BureauProposalService bureaus, ApplicationReviewService reviews) {
        this.access = access;
        this.applications = applications;
        this.settings = settings;
        this.submissions = submissions;
        this.bureaus = bureaus;
        this.reviews = reviews;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET(APPLICATIONS, request -> json(access.currentActor().flatMap(actor -> applications.list(actor,
                scope(request), number(request, "page", 1), number(request, "size", 20),
                option(request, "kind", CardApplication.Kind.class), option(request, "state", CardApplication.State.class),
                request.queryParam("call").orElse(null), request.queryParam("order").orElse(null)))))
            .GET(APPLICATIONS + "/{id}", request -> json(access.currentActor()
                .flatMap(actor -> applications.get(actor, scope(request), id(request)))))
            .POST(APPLICATIONS + "/{id}/continue-submission", request -> json(access.currentActor()
                .flatMap(actor -> submissions.resume(actor, scope(request), id(request)))))
            .POST(APPLICATIONS + "/{id}/approve", request -> json(access.currentActor()
                .flatMap(actor -> body(request, ApplicationReviewService.Approve.class)
                    .flatMap(input -> reviews.approve(actor, scope(request), id(request), input)))))
            .GET(SETTINGS, request -> json(access.currentActor().flatMap(actor -> settings.get(actor, scope(request)))))
            .PUT(SETTINGS, request -> json(access.currentActor().flatMap(actor -> body(request, ApplicationSettingsService.Edit.class)
                .flatMap(input -> settings.save(actor, scope(request), input)))))
            .POST(SETTINGS + "/retry-audit", request -> json(access.currentActor()
                .flatMap(actor -> settings.retryAudit(actor, scope(request)))))
            .GET("/bureau-proposals", request -> json(access.currentActor().flatMap(actor -> bureaus.list(actor,
                number(request, "page", 1), number(request, "size", 20), includeReviewed(request)))))
            .GET("/bureau-proposals/{id}", request -> json(access.currentActor().flatMap(actor -> bureaus.get(actor, id(request)))))
            .POST("/bureau-proposals/{id}/approve-new", request -> json(access.currentActor()
                .flatMap(actor -> body(request, BureauProposalModels.ApproveNew.class)
                    .flatMap(input -> bureaus.approveNew(actor, id(request), input)))))
            .POST("/bureau-proposals/{id}/approve-existing", request -> json(access.currentActor()
                .flatMap(actor -> body(request, BureauProposalModels.ApproveExisting.class)
                    .flatMap(input -> bureaus.approveExisting(actor, id(request), input)))))
            .POST("/bureau-proposals/{id}/reject", request -> json(access.currentActor()
                .flatMap(actor -> body(request, BureauProposalModels.Reject.class)
                    .flatMap(input -> bureaus.reject(actor, id(request), input)))))
            .POST("/bureau-proposals/{id}/continue", request -> json(access.currentActor()
                .flatMap(actor -> bureaus.resume(actor, id(request)))))
            .POST("/bureau-proposals/{id}/retry-audit", request -> json(access.currentActor()
                .flatMap(actor -> bureaus.retryAudit(actor, id(request)))))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(),
                        error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static String scope(ServerRequest request) { return request.pathVariable("callsignId"); }
    private static String id(ServerRequest request) { return request.pathVariable("id"); }

    private static int number(ServerRequest request, String name, int fallback) {
        final int value;
        try { value = Integer.parseInt(request.queryParam(name).orElse(Integer.toString(fallback))); }
        catch (NumberFormatException error) { throw InputText.invalid(name + "须为整数"); }
        if (value < 1 || name.equals("size") && value > 100) { throw InputText.invalid("页码须大于0，每页条数须为1–100"); }
        return value;
    }

    private static boolean includeReviewed(ServerRequest request) {
        String raw = request.queryParam("includeReviewed").orElse("false");
        if (!raw.equals("true") && !raw.equals("false")) { throw InputText.invalid("includeReviewed须为true或false"); }
        return Boolean.parseBoolean(raw);
    }

    private static <E extends Enum<E>> E option(ServerRequest request, String name, Class<E> type) {
        String raw = request.queryParam(name).orElse(null);
        if (raw == null) { return null; }
        try { return Enum.valueOf(type, raw); }
        catch (IllegalArgumentException error) { throw InputText.invalid(name + "选项无效"); }
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type)
            .onErrorMap(ServerWebInputException.class, error -> InputText.invalid("请求格式无效，请核对字段类型"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static Mono<ServerResponse> json(Mono<?> value) {
        return value.flatMap(result -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(result));
    }
}
