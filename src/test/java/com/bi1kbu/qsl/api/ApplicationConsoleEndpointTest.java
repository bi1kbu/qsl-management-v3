package com.bi1kbu.qsl.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationReadModels;
import com.bi1kbu.qsl.application.ApplicationReadService;
import com.bi1kbu.qsl.application.ApplicationReviewService;
import com.bi1kbu.qsl.application.ApplicationSettingsService;
import com.bi1kbu.qsl.application.ApplicationSubmissionService;
import com.bi1kbu.qsl.application.BureauProposalModels;
import com.bi1kbu.qsl.application.BureauProposalService;
import com.bi1kbu.qsl.application.CardApplication.Kind;
import com.bi1kbu.qsl.application.CardApplication.Route;
import com.bi1kbu.qsl.application.CardApplication.State;
import com.bi1kbu.qsl.security.AccessControl;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class ApplicationConsoleEndpointTest {
    private static final String APPLICATIONS = "/instances/instance-a/applications";
    private static final String SETTINGS = "/instances/instance-a/application-settings";
    private final AccessControl access = mock(AccessControl.class);
    private final ApplicationReadService applications = mock(ApplicationReadService.class);
    private final ApplicationSettingsService settings = mock(ApplicationSettingsService.class);
    private final ApplicationSubmissionService submissions = mock(ApplicationSubmissionService.class);
    private final BureauProposalService bureaus = mock(BureauProposalService.class);
    private final ApplicationReviewService reviews = mock(ApplicationReviewService.class);
    private final AccessControl.Actor actor = new AccessControl.Actor("operator", false, false, true);
    private WebTestClient http;

    @BeforeEach
    void setUp() {
        when(access.currentActor()).thenReturn(Mono.just(actor));
        http = WebTestClient.bindToRouterFunction(new ApplicationConsoleEndpoint(access, applications,
            settings, submissions, bureaus, reviews).endpoint()).build();
    }

    @ParameterizedTest
    @MethodSource("privateRoutes")
    void allBackendRoutesAuthenticateBeforeParsingOrCallingBusinessServices(HttpMethod method, String path) {
        when(access.currentActor()).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));

        http.method(method).uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue("{")
            .exchange().expectStatus().isUnauthorized()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(401).jsonPath("message").isEqualTo("请先登录");
        verifyNoInteractions(applications, settings, submissions, bureaus, reviews);
    }

    @ParameterizedTest
    @ValueSource(strings = {"page=0", "page=-1", "page=1.5", "page=2147483648", "page=",
        "size=0", "size=101", "size=1.5", "size=wrong"})
    void invalidPaginationDoesNotReachEitherListService(String query) {
        for (String path : List.of(APPLICATIONS, "/bureau-proposals")) {
            http.get().uri(path + "?" + query).exchange().expectStatus().isBadRequest()
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectBody().jsonPath("status").isEqualTo(400);
        }
        verifyNoInteractions(applications, settings, submissions, bureaus);
    }

    @ParameterizedTest
    @ValueSource(strings = {"kind=unknown", "kind=qsl", "kind=", "state=unknown", "state=pending", "state="})
    void invalidApplicationEnumsCannotSilentlyWidenTheQuery(String query) {
        http.get().uri(APPLICATIONS + "?" + query).exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(400);
        verifyNoInteractions(applications, settings, submissions, bureaus);
    }

    @Test
    void applicationListKeepsThePathScopeAndExplicitFilters() {
        when(applications.list(actor, "instance-a", 2, 100, Kind.QSL, State.APPROVED, " bg1abc/p ", "ASC"))
            .thenReturn(Mono.just(new ApplicationReadModels.Page(List.of(), 2, 100, 0)));

        http.get().uri(builder -> builder.path(APPLICATIONS).queryParam("page", 2).queryParam("size", 100)
                .queryParam("kind", "QSL").queryParam("state", "APPROVED")
                .queryParam("call", " bg1abc/p ").queryParam("order", "ASC").queryParam("callsignId", "other-instance").build())
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("items").isEmpty().jsonPath("page").isEqualTo(2)
            .jsonPath("size").isEqualTo(100).jsonPath("total").isEqualTo(0);
        verify(applications).list(actor, "instance-a", 2, 100, Kind.QSL, State.APPROVED, " bg1abc/p ", "ASC");
        verifyNoMoreInteractions(applications);
        verifyNoInteractions(settings, submissions, bureaus);
    }

    @Test
    void applicationListUsesBoundedDefaultsAndNoImplicitKindOrState() {
        when(applications.list(actor, "instance-a", 1, 20, null, null, null, null))
            .thenReturn(Mono.just(new ApplicationReadModels.Page(List.of(), 1, 20, 0)));

        http.get().uri(APPLICATIONS).exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verify(applications).list(actor, "instance-a", 1, 20, null, null, null, null);
    }

    @Test
    void detailAndContinuationTakeBothIdentifiersFromThePath() {
        when(applications.get(actor, "instance-a", "application-b"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此申请")));
        when(submissions.resume(actor, "instance-a", "application-b"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "审计待补")));

        http.get().uri(APPLICATIONS + "/application-b?callsignId=other-instance&id=other-application")
            .exchange().expectStatus().isNotFound().expectHeader().valueEquals("Cache-Control", "no-store");
        http.post().uri(APPLICATIONS + "/application-b/continue-submission?callsignId=other-instance&id=other-application")
            .exchange().expectStatus().isEqualTo(503).expectHeader().valueEquals("Cache-Control", "no-store");
        verify(applications).get(actor, "instance-a", "application-b");
        verify(submissions).resume(actor, "instance-a", "application-b");
        verifyNoMoreInteractions(applications, submissions);
        verifyNoInteractions(settings, bureaus);
    }

    @Test
    void approvalUsesPathIdentifiersAndDecodedVersionAndReturnsANoStoreReviewSummary() {
        var input = new ApplicationReviewService.Approve(7L);
        var summary = new ApplicationReadModels.Summary("app-1", "instance-a", 8L, Kind.QSL,
            "BI1AAA", "BG1ABC/P", Instant.parse("2026-11-11T03:04:05Z"), State.APPROVED,
            Route.DIRECT, 1, false, false);
        when(reviews.approve(actor, "instance-a", "app-1", input)).thenReturn(Mono.just(summary));

        http.post().uri(APPLICATIONS + "/app-1/approve?callsignId=other-instance&id=other-application&version=99")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"version\":7}")
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("id").isEqualTo("app-1").jsonPath("callsignId").isEqualTo("instance-a")
            .jsonPath("version").isEqualTo(8).jsonPath("state").isEqualTo("APPROVED")
            .jsonPath("preparationPending").isEqualTo(false).jsonPath("auditPending").isEqualTo(false);

        verify(reviews).approve(actor, "instance-a", "app-1", input);
        verifyNoMoreInteractions(reviews);
        verifyNoInteractions(applications, settings, submissions, bureaus);
    }

    @Test
    void settingsReadUpdateAndAuditRetryStayInThePathInstance() {
        var view = new ApplicationSettingsService.View("instance-a", 7, true, false, 2, false, false, true);
        var edit = new ApplicationSettingsService.Edit(7L, true, false, 2L, false);
        when(settings.get(actor, "instance-a")).thenReturn(Mono.just(view));
        when(settings.save(actor, "instance-a", edit)).thenReturn(Mono.just(view));
        when(settings.retryAudit(actor, "instance-a")).thenReturn(Mono.just(view));

        http.get().uri(SETTINGS + "?callsignId=other-instance").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        http.put().uri(SETTINGS + "?callsignId=other-instance").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"version\":7,\"eyeballEnabled\":true,\"qslEnabled\":false,\"maxEyeballDesigns\":2,\"verifyEmailEnabled\":false}")
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store");
        http.post().uri(SETTINGS + "/retry-audit?callsignId=other-instance").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verify(settings).get(actor, "instance-a");
        verify(settings).save(actor, "instance-a", edit);
        verify(settings).retryAudit(actor, "instance-a");
        verifyNoMoreInteractions(settings);
        verifyNoInteractions(applications, submissions, bureaus);
    }

    @Test
    void bureauProposalListAndDetailUseTheirOwnRoutes() {
        when(bureaus.list(actor, 2, 100, false)).thenReturn(Mono.just(new BureauProposalModels.Page(List.of(), 2, 100, 0)));
        when(bureaus.get(actor, "proposal-a"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "候选不存在")));

        http.get().uri("/bureau-proposals?page=2&size=100").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        http.get().uri("/bureau-proposals/proposal-a?id=other-proposal").exchange().expectStatus().isNotFound()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verify(bureaus).list(actor, 2, 100, false);
        verify(bureaus).get(actor, "proposal-a");
        verifyNoMoreInteractions(bureaus);
        verifyNoInteractions(applications, settings, submissions);
    }

    @Test
    void reviewedProposalsRequireAnExplicitListOption() {
        when(bureaus.list(actor, 1, 20, true)).thenReturn(Mono.just(new BureauProposalModels.Page(List.of(), 1, 20, 0)));
        http.get().uri("/bureau-proposals?includeReviewed=true").exchange().expectStatus().isOk();
        verify(bureaus).list(actor, 1, 20, true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"yes", "1", "", "TRUE"})
    void malformedReviewedFlagDoesNotSilentlyBroadenPendingList(String value) {
        http.get().uri("/bureau-proposals?includeReviewed=" + value).exchange().expectStatus().isBadRequest();
        verifyNoInteractions(bureaus);
    }

    @Test
    void bureauProposalDecisionsDecodeIntegerVersionsAndKeepThePathId() {
        var details = new BureauProposalModels.Details("合成局", "中国", "收件人", null, "完整中转地址",
            null, null, null, null);
        var newBureau = new BureauProposalModels.ApproveNew(7L, details);
        var existingBureau = new BureauProposalModels.ApproveExisting(7L, "bureau-a");
        var rejected = new BureauProposalModels.Reject(7L, "资料不符");
        var denied = new ResponseStatusException(HttpStatus.FORBIDDEN, "需要呼号管理员权限");
        when(bureaus.approveNew(actor, "proposal-a", newBureau)).thenReturn(Mono.error(denied));
        when(bureaus.approveExisting(actor, "proposal-a", existingBureau)).thenReturn(Mono.error(denied));
        when(bureaus.reject(actor, "proposal-a", rejected)).thenReturn(Mono.error(denied));
        when(bureaus.resume(actor, "proposal-a")).thenReturn(Mono.error(denied));
        when(bureaus.retryAudit(actor, "proposal-a")).thenReturn(Mono.error(denied));

        http.post().uri("/bureau-proposals/proposal-a/approve-new?id=other-proposal")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("""
                {"version":7,"details":{"name":"合成局","country":"中国","recipient":"收件人","addressLine2":"完整中转地址"}}
                """).exchange().expectStatus().isForbidden().expectHeader().valueEquals("Cache-Control", "no-store");
        http.post().uri("/bureau-proposals/proposal-a/approve-existing?id=other-proposal")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"version\":7,\"bureauId\":\"bureau-a\"}")
            .exchange().expectStatus().isForbidden().expectHeader().valueEquals("Cache-Control", "no-store");
        http.post().uri("/bureau-proposals/proposal-a/reject?id=other-proposal")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"version\":7,\"reason\":\"资料不符\"}")
            .exchange().expectStatus().isForbidden().expectHeader().valueEquals("Cache-Control", "no-store");
        for (String action : List.of("continue", "retry-audit")) {
            http.post().uri("/bureau-proposals/proposal-a/" + action + "?id=other-proposal")
                .exchange().expectStatus().isForbidden().expectHeader().valueEquals("Cache-Control", "no-store");
        }
        verify(bureaus).approveNew(actor, "proposal-a", newBureau);
        verify(bureaus).approveExisting(actor, "proposal-a", existingBureau);
        verify(bureaus).reject(actor, "proposal-a", rejected);
        verify(bureaus).resume(actor, "proposal-a");
        verify(bureaus).retryAudit(actor, "proposal-a");
        verifyNoMoreInteractions(bureaus);
        verifyNoInteractions(applications, settings, submissions);
    }

    @ParameterizedTest
    @MethodSource("invalidBodies")
    void missingMalformedJsonAndNonintegerVersionsNeverReachBusinessServices(HttpMethod method, String path,
                                                                             String body) {
        http.method(method).uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
            .exchange().expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(400);
        verifyNoInteractions(applications, settings, submissions, bureaus);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.5", "\"2\"", "true"})
    void eyeballQuantityAlsoRequiresAJsonInteger(String quantity) {
        http.put().uri(SETTINGS).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"version\":7,\"eyeballEnabled\":true,\"qslEnabled\":false,\"maxEyeballDesigns\":" + quantity + "}")
            .exchange().expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(applications, settings, submissions, bureaus);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404, 503})
    void privateBusinessErrorsKeepTheirStatusMessageAndNoStore(int status) {
        when(applications.get(actor, "instance-a", "application-b"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.valueOf(status), "合成业务错误")));

        http.get().uri(APPLICATIONS + "/application-b").exchange().expectStatus().isEqualTo(status)
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody()
            .jsonPath("status").isEqualTo(status).jsonPath("message").isEqualTo("合成业务错误");
        verify(applications).get(actor, "instance-a", "application-b");
        verifyNoMoreInteractions(applications);
        verifyNoInteractions(settings, submissions, bureaus);
    }

    @ParameterizedTest
    @MethodSource("absentPublicRoutes")
    void consoleEndpointDoesNotExposePublicSubmissionOrProgress(HttpMethod method, String path) {
        http.method(method).uri(path).exchange().expectStatus().isNotFound();
        verifyNoInteractions(access, applications, settings, submissions, bureaus);
    }

    private static Stream<Arguments> privateRoutes() {
        return Stream.of(
            Arguments.of(HttpMethod.GET, APPLICATIONS + "?page=wrong&kind=wrong"),
            Arguments.of(HttpMethod.GET, APPLICATIONS + "/application-b"),
            Arguments.of(HttpMethod.POST, APPLICATIONS + "/application-b/continue-submission"),
            Arguments.of(HttpMethod.POST, APPLICATIONS + "/application-b/approve"),
            Arguments.of(HttpMethod.GET, SETTINGS), Arguments.of(HttpMethod.PUT, SETTINGS),
            Arguments.of(HttpMethod.POST, SETTINGS + "/retry-audit"),
            Arguments.of(HttpMethod.GET, "/bureau-proposals?page=wrong"),
            Arguments.of(HttpMethod.GET, "/bureau-proposals/proposal-a"),
            Arguments.of(HttpMethod.POST, "/bureau-proposals/proposal-a/approve-new"),
            Arguments.of(HttpMethod.POST, "/bureau-proposals/proposal-a/approve-existing"),
            Arguments.of(HttpMethod.POST, "/bureau-proposals/proposal-a/reject"),
            Arguments.of(HttpMethod.POST, "/bureau-proposals/proposal-a/continue"),
            Arguments.of(HttpMethod.POST, "/bureau-proposals/proposal-a/retry-audit"));
    }

    private static Stream<Arguments> invalidBodies() {
        return Stream.of(SETTINGS, APPLICATIONS + "/application-b/approve", "/bureau-proposals/proposal-a/approve-new",
                "/bureau-proposals/proposal-a/approve-existing", "/bureau-proposals/proposal-a/reject")
            .flatMap(path -> Stream.of("", "null", "{", "[]", "{\"version\":1.5}", "{\"version\":\"1\"}",
                    "{\"version\":true}", "{\"version\":9223372036854775808}")
                .map(body -> Arguments.of(path.equals(SETTINGS) ? HttpMethod.PUT : HttpMethod.POST, path, body)));
    }

    private static Stream<Arguments> absentPublicRoutes() {
        return Stream.of(Arguments.of(HttpMethod.POST, APPLICATIONS),
            Arguments.of(HttpMethod.POST, "/applications"),
            Arguments.of(HttpMethod.POST, "/instances/instance-a/applications/submit"),
            Arguments.of(HttpMethod.GET, "/applications/application-b/progress"),
            Arguments.of(HttpMethod.GET, APPLICATIONS + "/application-b/progress"));
    }
}
