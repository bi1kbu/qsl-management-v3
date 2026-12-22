package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels.InstancePermissions;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ApplicationReadServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant SUBMITTED = Instant.parse("2026-11-11T03:04:05.123456Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, ApplicationTestSupport.cards(maintenance));
    private final ApplicationReadService service = new ApplicationReadService(client, operations, callsigns, audit);
    private final Actor operator = actor("operator");
    private final Map<String, CardApplication> records = new LinkedHashMap<>();
    private final List<AuditEvent> events = new ArrayList<>();
    private boolean revoked;
    private boolean blocked;
    private int permissionsChecked;
    private int fetched;

    @BeforeEach
    void setup() {
        operations.indexesReady();
        records.put("application-a", application("a", "application-a"));
        records.put("application-b", application("b", "application-b"));
        when(callsigns.requireAccessible(any(Actor.class), anyString()))
            .thenAnswer(call -> Mono.defer(() -> {
                permissionsChecked++;
                Actor actor = call.getArgument(0);
                if (revoked || List.of("removed-role", "blocked-instance").contains(actor.username())
                    || blocked && !actor.username().equals("superuser")) {
                    return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "current instance access required"));
                }
                var instance = new CallsignInstance();
                instance.setMetadata(RequestIdentity.metadata(call.getArgument(1)));
                instance.setSpec(new CallsignInstance.Spec("BI1AAA", "owner", "default", true, blocked,
                    "owner", Instant.EPOCH, "owner", Instant.EPOCH, Instant.EPOCH, 0));
                return Mono.just(instance);
            }));
        when(callsigns.permissions(any(Actor.class), any(CallsignInstance.class))).thenAnswer(call -> Mono.defer(() -> {
            Actor actor = call.getArgument(0);
            boolean operates = !blocked && List.of("operator", "manager", "superuser").contains(actor.username());
            boolean manages = operates && !actor.username().equals("operator");
            boolean readsAudit = List.of("superuser", "audit-only").contains(actor.username());
            return Mono.just(new InstancePermissions(false, false, false, false, operates, manages,
                false, readsAudit, false, false, false, false, false));
        }));
        when(client.fetch(eq(CardApplication.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> {
            fetched++;
            return copy(records.get(call.getArgument(1)));
        }));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() ->
            events.add(call.getArgument(0))));
    }

    @Test
    void listUsesScopedServerPaginationAndOnlyReturnsSummaryWithoutContentAudits() {
        var expected = ListOptions.builder().andQuery(equal("spec.callsignId", "a")).build();
        when(client.listBy(eq(CardApplication.class), any(ListOptions.class), any(PageRequest.class)))
            .thenAnswer(call -> {
                assertThat(call.<ListOptions>getArgument(1).getFieldSelector().query())
                    .isEqualTo(expected.getFieldSelector().query());
                PageRequest page = call.getArgument(2);
                assertThat(page.getPageNumber()).isEqualTo(2);
                assertThat(page.getPageSize()).isEqualTo(1);
                assertThat(page.getSort()).isEqualTo(Sort.by(Sort.Order.desc("spec.submittedAt"),
                    Sort.Order.asc("metadata.name")));
                return Mono.just(new ListResult<>(2, 1, 3, List.of(copy(records.get("application-a")))));
            });

        var page = service.list(operator, "a", 2, 1, null, null, null).block();

        assertThat(page.page()).isEqualTo(2);
        assertThat(page.size()).isEqualTo(1);
        assertThat(page.total()).isEqualTo(3);
        assertThat(page.items()).singleElement().satisfies(item -> {
            assertThat(item.id()).isEqualTo("application-a");
            assertThat(item.callsignId()).isEqualTo("a");
            assertThat(item.submittedAt()).isEqualTo(SUBMITTED);
            assertThat(item.selectionCount()).isEqualTo(1);
            assertThat(item.auditPending()).isTrue();
            assertThat(item.preparationPending()).isTrue();
        });
        var json = JSON.valueToTree(page.items().getFirst());
        assertThat(json.propertyNames()).containsExactlyInAnyOrder("id", "callsignId", "version", "kind",
            "stationCallsign", "call", "submittedAt", "state", "route", "selectionCount",
            "preparationPending", "auditPending");
        assertThat(JSON.writeValueAsString(page)).doesNotContain("private-marker", "credential-marker",
            "digest-marker", "audit-marker", "metadata-marker", "qso-a", "design-a");
        verifyNoInteractions(audit);
        assertThat(fetched).isZero();
    }

    @Test
    void filtersKindStateAndCallSubjectBeforePagination() {
        var expected = ListOptions.builder().andQuery(equal("spec.callsignId", "a"))
            .andQuery(equal("spec.kind", "QSL")).andQuery(equal("state", "APPROVED"))
            .andQuery(equal("callSubject", "BG1ABC")).build();
        when(client.listBy(eq(CardApplication.class), any(ListOptions.class), any(PageRequest.class)))
            .thenAnswer(call -> {
                assertThat(call.<ListOptions>getArgument(1).getFieldSelector().query())
                    .isEqualTo(expected.getFieldSelector().query());
                return Mono.just(new ListResult<CardApplication>(1, 20, 0, List.of()));
            });

        var page = service.list(operator, "a", 1, 20, CardApplication.Kind.QSL,
            CardApplication.State.APPROVED, " bg1abc/p ").block();

        assertThat(page.items()).isEmpty();
        assertThat(page.total()).isZero();
        verifyNoInteractions(audit);
    }

    @Test
    void listUsesTheLatestAcceptedRouteWhileAnotherCorrectionIsAwaitingSubmission() {
        var application = records.get("application-a");
        var correctedDelivery = new CardApplication.Delivery(CardApplication.Route.BUREAU, null,
            "private-marker-bureau", null);
        application.setState(CardApplication.State.WAITING_CORRECTION);
        application.setCorrections(List.of(correction("first", new ApplicationCorrection.Submission(
            "private-marker-request", "digest-marker-submission", "operator", SUBMITTED.plusSeconds(30),
            correctedDelivery, "private-marker-explanation")),
            correction("second", null)));
        when(client.listBy(eq(CardApplication.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 20, 1, List.of(copy(application)))));

        var page = service.list(operator, "a", 1, 20, null, null, null).block();

        assertThat(page.items()).singleElement().satisfies(item -> {
            assertThat(item.route()).isEqualTo(CardApplication.Route.BUREAU);
            assertThat(item.state()).isEqualTo(CardApplication.State.WAITING_CORRECTION);
        });
        assertThat(JSON.writeValueAsString(page)).doesNotContain("private-marker", "credential-marker",
            "digest-marker", "corrections", "instructions", "explanation");
        assertThat(application.getSpec().delivery().route()).isEqualTo(CardApplication.Route.DIRECT);
        verifyNoInteractions(audit);
    }

    @ParameterizedTest
    @CsvSource({"0,20", "-1,20", "1,0", "1,-1", "1,101"})
    void rejectsInvalidPaginationBeforeQuerying(int page, int size) {
        assertStatus(400, () -> service.list(operator, "a", page, size, null, null, null).block());
        verifyNoInteractions(client, audit);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 100})
    void acceptsBothPageSizeBoundariesAndTreatsBlankCallAsNoFilter(int size) {
        var expected = ListOptions.builder().andQuery(equal("spec.callsignId", "a")).build();
        when(client.listBy(eq(CardApplication.class), any(ListOptions.class), any(PageRequest.class)))
            .thenAnswer(call -> {
                assertThat(call.<ListOptions>getArgument(1).getFieldSelector().query())
                    .isEqualTo(expected.getFieldSelector().query());
                assertThat(call.<PageRequest>getArgument(2).getPageSize()).isEqualTo(size);
                return Mono.just(new ListResult<CardApplication>(1, size, 0, List.of()));
            });

        assertThat(service.list(operator, "a", 1, size, null, null, "  ").block().size()).isEqualTo(size);
    }

    @Test
    void rejectsOverlongCallBeforeQuerying() {
        assertStatus(400, () -> service.list(operator, "a", 1, 20, null, null, "A".repeat(65)).block());
        verifyNoInteractions(client, audit);
    }

    @ParameterizedTest
    @ValueSource(strings = {"read-only", "audit-only", "removed-role", "blocked-instance"})
    void rejectedCurrentP03CheckPreventsBothListAndDetailAccess(String username) {
        var unauthorized = actor(username);
        assertStatus(403, () -> service.list(unauthorized, "a", 1, 20, null, null, null).block());
        assertStatus(403, () -> service.get(unauthorized, "a", "application-a").block());
        assertThat(permissionsChecked).isEqualTo(2);
        verifyNoInteractions(client, audit);
    }

    @Test
    void blockedSuperuserCanReadListAndPrivateDetailWithoutEnablingBusinessOperations() {
        blocked = true;
        var superuser = actor("superuser");
        when(client.listBy(eq(CardApplication.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 20, 1, List.of(copy(records.get("application-a"))))));
        String original = JSON.writeValueAsString(records.get("application-a"));

        var page = service.list(superuser, "a", 1, 20, null, null, null).block();
        var detail = service.get(superuser, "a", "application-a").block();

        assertThat(page.items()).singleElement().satisfies(item -> assertThat(item.callsignId()).isEqualTo("a"));
        assertThat(detail.delivery().contact().addressLine1()).isEqualTo("private-marker-region");
        assertThat(detail.delivery().contact().addressLine2()).isEqualTo("private-marker-address");
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.actor()).isEqualTo("superuser");
            assertThat(event.action()).isEqualTo("READ_CONTENT");
        });
        assertThat(JSON.writeValueAsString(records.get("application-a"))).isEqualTo(original);
    }

    @ParameterizedTest
    @ValueSource(strings = {"operator", "manager"})
    void blockingStillPreventsOrdinaryP03OperatorsAndManagersFromReading(String username) {
        blocked = true;
        var ordinary = actor(username);

        assertStatus(403, () -> service.list(ordinary, "a", 1, 20, null, null, null).block());
        assertStatus(403, () -> service.get(ordinary, "a", "application-a").block());

        verifyNoInteractions(client, audit);
    }

    @ParameterizedTest
    @ValueSource(strings = {"operator", "manager"})
    void eachPermittedDetailReadRecordsAnIndependentAuditAndReturnsExplicitPrivateProjection(String username) {
        String original = JSON.writeValueAsString(records.get("application-a"));
        var permitted = actor(username);
        Instant before = Instant.now();

        var detail = service.get(permitted, "a", "application-a").block();
        service.get(permitted, "a", "application-a").block();

        assertThat(detail.summary().id()).isEqualTo("application-a");
        assertThat(detail.summary().version()).isEqualTo(4);
        assertThat(detail.delivery().contact().addressLine1()).isEqualTo("private-marker-region");
        assertThat(detail.delivery().contact().addressLine2()).isEqualTo("private-marker-address");
        assertThat(detail.email()).isEqualTo("private-marker@example.test");
        assertThat(detail.message()).isEqualTo("private-marker-message");
        assertThat(detail.originalDelivery()).isEqualTo(detail.delivery());
        assertThat(detail.decisions()).containsExactly(detail.decision());
        assertThat(detail.corrections()).isEmpty();
        assertThat(detail.publicAccessAvailable()).isTrue();
        assertThat(detail.selections()).singleElement().satisfies(selection -> {
            assertThat(selection.qsoId()).isEqualTo("qso-a");
            assertThat(selection.designId()).isEqualTo("design-a");
        });
        assertThat(detail.decision().reason()).isEqualTo("private-marker-reason");
        assertThat(JSON.valueToTree(detail).propertyNames()).containsExactlyInAnyOrder(
            "summary", "selections", "delivery", "email", "message", "decision",
            "originalDelivery", "decisions", "corrections", "notificationSubscription", "notifications", "publicAccessAvailable",
            "callSubject", "stationNotification");
        assertThat(JSON.writeValueAsString(detail)).doesNotContain("credential-marker", "digest-marker",
            "audit-marker", "metadata-marker", "progressToken", "submissionDigest", "pendingAudit", "spec");
        assertThat(events).hasSize(2).allSatisfy(event -> {
            assertThat(event.actor()).isEqualTo(username);
            assertThat(event.callsignId()).isEqualTo("a");
            assertThat(event.objectId()).isEqualTo("application-a");
            assertThat(event.resource()).isEqualTo("CardApplication");
            assertThat(event.action()).isEqualTo("READ_CONTENT");
            assertThat(event.occurredAt()).isBetween(before, Instant.now());
            assertThat(event.changes()).isEmpty();
        });
        assertThat(events.get(0).id()).isNotEqualTo(events.get(1).id());
        assertThat(permissionsChecked).isEqualTo(2);
        assertThat(JSON.writeValueAsString(records.get("application-a"))).isEqualTo(original);
    }

    @Test
    void staffOnlyDetailReportsNoPublicAccessWithoutCreatingCredentialsOrChangingPrivateData() {
        records.get("application-a").setProgressToken(null);
        String original = JSON.writeValueAsString(records.get("application-a"));

        var detail = service.get(operator, "a", "application-a").block();

        assertThat(detail.publicAccessAvailable()).isFalse();
        assertThat(detail.email()).isEqualTo("private-marker@example.test");
        assertThat(JSON.writeValueAsString(detail)).doesNotContain("progressToken", "digest-marker");
        assertThat(JSON.writeValueAsString(records.get("application-a"))).isEqualTo(original);
    }

    @Test
    void detailSeparatesOriginalAndCurrentContactAndKeepsSafeCorrectionHistoryWithoutChangingTheSpec() {
        var application = records.get("application-a");
        var originalSpec = application.getSpec();
        var previousDelivery = new CardApplication.Delivery(CardApplication.Route.BUREAU, null,
            "previous-bureau", null);
        var currentDelivery = new CardApplication.Delivery(CardApplication.Route.DIRECT,
            new CardApplication.Contact("current-recipient", "current-region", "current-address", "中国",
                "200000", "current-phone"),
            null, null);
        application.setState(CardApplication.State.WAITING_CORRECTION);
        application.setCorrections(List.of(correction("first", new ApplicationCorrection.Submission(
            "first-request", "digest-marker-first-submission", "operator", SUBMITTED.plusSeconds(30),
            previousDelivery, "first-explanation")),
            correction("second", new ApplicationCorrection.Submission("second-request", "digest-marker-second-submission",
                "visitor", SUBMITTED.plusSeconds(60), currentDelivery, "second-explanation")),
            correction("third", null)));
        String original = JSON.writeValueAsString(application);

        var detail = service.get(operator, "a", "application-a").block();

        assertThat(detail.delivery()).isEqualTo(currentDelivery);
        assertThat(detail.email()).isEqualTo(originalSpec.email());
        assertThat(detail.originalDelivery()).isEqualTo(originalSpec.delivery());
        assertThat(detail.decision()).isNull();
        assertThat(detail.decisions()).containsExactlyElementsOf(application.getDecisions());
        assertThat(detail.decisions()).singleElement().satisfies(decision -> {
            assertThat(decision.result()).isEqualTo(CardApplication.State.APPROVED);
            assertThat(decision.reason()).isEqualTo("private-marker-reason");
        });
        assertThat(detail.message()).isEqualTo(originalSpec.message());
        assertThat(detail.selections()).isEqualTo(originalSpec.selections());
        assertThat(detail.corrections()).hasSize(3);
        assertThat(detail.corrections().get(0).delivery()).isEqualTo(previousDelivery);
        assertThat(detail.corrections().get(1)).satisfies(history -> {
            assertThat(history.id()).isEqualTo("second");
            assertThat(history.requestedBy()).isEqualTo("reviewer");
            assertThat(history.instructions()).isEqualTo("private-marker-instructions-second");
            assertThat(history.submittedBy()).isEqualTo("visitor");
            assertThat(history.submittedAt()).isEqualTo(SUBMITTED.plusSeconds(60));
            assertThat(history.delivery()).isEqualTo(currentDelivery);
            assertThat(history.explanation()).isEqualTo("second-explanation");
        });
        assertThat(detail.corrections().get(2)).satisfies(history -> {
            assertThat(history.submittedAt()).isNull();
            assertThat(history.delivery()).isNull();
            assertThat(history.explanation()).isNull();
        });
        assertThat(JSON.valueToTree(detail.corrections().get(1)).propertyNames()).containsExactlyInAnyOrder(
            "id", "requestedBy", "requestedAt", "deadline", "instructions", "submittedBy", "submittedAt",
            "delivery", "explanation");
        assertThat(JSON.writeValueAsString(detail)).doesNotContain("credential-marker", "digest-marker",
            "progressToken", "submissionDigest", "commandDigest", "\"token\"", "\"digest\"", "requestId");
        assertThat(application.getSpec()).isSameAs(originalSpec);
        assertThat(JSON.writeValueAsString(application)).isEqualTo(original);
    }

    @Test
    void detailIncludesEarlierApprovalAlongsideTheCurrentRejection() {
        var application = records.get("application-a");
        var approval = application.currentDecision();
        var rejection = new CardApplication.Decision(CardApplication.State.REJECTED, "later-reviewer",
            SUBMITTED.plusSeconds(60), "补充核实后拒绝");
        application.decide(rejection);
        String original = JSON.writeValueAsString(application);

        var detail = service.get(operator, "a", "application-a").block();

        assertThat(detail.decision()).isEqualTo(rejection);
        assertThat(detail.decisions()).containsExactly(approval, rejection);
        assertThat(detail.email()).isEqualTo(application.getSpec().email());
        assertThat(JSON.writeValueAsString(application)).isEqualTo(original);
    }

    @Test
    void revocationIsCheckedAgainWhenTheSameReadPublisherIsSubscribedAgain() {
        var read = service.get(operator, "a", "application-a");
        assertThat(read.block()).isNotNull();
        revoked = true;

        assertStatus(403, read::block);

        assertThat(permissionsChecked).isEqualTo(2);
        assertThat(fetched).isEqualTo(1);
        assertThat(events).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"application-b", "absent"})
    void missingAndCrossInstanceIdsAreIndistinguishableAndAreNeverContentAudited(String id) {
        assertStatus(404, () -> service.get(operator, "a", id).block());
        verifyNoInteractions(audit);
    }

    @Test
    void indexFailureIsNotConvertedToAnEmptyPage() {
        var failure = new IllegalStateException("index unavailable");
        when(client.listBy(eq(CardApplication.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.error(failure));

        assertThatThrownBy(() -> service.list(operator, "a", 1, 20, null, null, null).block()).isSameAs(failure);
        verifyNoInteractions(audit);
    }

    @Test
    void missingListResultIsAnErrorRatherThanAnInventedZeroTotal() {
        when(client.listBy(eq(CardApplication.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.empty());

        assertStatus(503, () -> service.list(operator, "a", 1, 20, null, null, null).block());
    }

    @Test
    void fetchFailureRemainsAnErrorInsteadOfBecomingNotFound() {
        var failure = new IllegalStateException("storage unavailable");
        when(client.fetch(CardApplication.class, "application-a")).thenReturn(Mono.error(failure));

        assertThatThrownBy(() -> service.get(operator, "a", "application-a").block()).isSameAs(failure);
        verifyNoInteractions(audit);
    }

    @Test
    void auditFailureEmitsNoPrivateDetailAndDoesNotAlterTheStoredRequest() {
        var failure = new IllegalStateException("audit unavailable");
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(failure));
        String original = JSON.writeValueAsString(records.get("application-a"));
        var emitted = new ArrayList<ApplicationReadModels.Detail>();

        assertThatThrownBy(() -> service.get(operator, "a", "application-a").doOnNext(emitted::add).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode().value()).isEqualTo(503);
                assertThat(error.getCause()).isSameAs(failure);
            });

        assertThat(emitted).isEmpty();
        assertThat(JSON.writeValueAsString(records.get("application-a"))).isEqualTo(original);
    }

    @Test
    void privateDetailWaitsForAuditCompletion() throws Exception {
        var completion = Sinks.<Void>one();
        when(audit.append(any(AuditEvent.class))).thenReturn(completion.asMono());

        var read = service.get(operator, "a", "application-a").toFuture();
        assertThat(read.isDone()).isFalse();
        completion.tryEmitEmpty();

        assertThat(read.get(2, TimeUnit.SECONDS).email()).isEqualTo("private-marker@example.test");
    }

    @ParameterizedTest
    @ValueSource(strings = {"maintenance", "indexes"})
    void maintenanceAndUnavailableIndexesPreventBothReadEntrypoints(String hold) {
        if (hold.equals("maintenance")) { maintenance.begin("backup").block(); }
        else { operations.indexesStopped(); }
        try {
            assertStatus(503, () -> service.list(operator, "a", 1, 20, null, null, null).block());
            assertStatus(503, () -> service.get(operator, "a", "application-a").block());
            assertThat(permissionsChecked).isZero();
            verifyNoInteractions(client, audit);
        } finally {
            if (hold.equals("maintenance")) { maintenance.finish("backup"); }
        }
    }

    private static CardApplication application(String scope, String id) {
        var value = new CardApplication();
        value.setMetadata(RequestIdentity.metadata(id));
        value.getMetadata().setVersion(4L);
        value.getMetadata().setAnnotations(Map.of("internal", "metadata-marker"));
        value.setSpec(new CardApplication.Spec(scope, CardApplication.Kind.QSL, "BI1AAA", "BG1ABC/P", SUBMITTED,
            List.of(new CardApplication.Selection("qso-a", "qso-version-a", new PublicQsoFields("BI1AAA",
                "BG1ABC/P", "2026-11-11", "030405", "SSB", "20m", "14.2", "北京"),
                "design-a", "卡款名称", "design-version-a")),
            new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("private-marker-recipient", "private-marker-region",
                    "private-marker-address", "中国", "100000",
                    "private-marker-phone"), null, null), "private-marker@example.test", "private-marker-message",
            "digest-marker"));
        value.decide(new CardApplication.Decision(CardApplication.State.APPROVED, "reviewer",
            SUBMITTED.plusSeconds(10), "private-marker-reason"));
        value.setProgressToken("credential-marker");
        value.setPreparationPending(true);
        value.setPendingAudit(new AuditEvent(id + ":pending", SUBMITTED, "original", scope, "CardApplication", id,
            "audit-marker", List.of(new AuditEvent.Change("private", null, "audit-marker"))));
        return value;
    }

    private static CardApplication copy(CardApplication value) {
        return value == null ? null : JSON.readValue(JSON.writeValueAsString(value), CardApplication.class);
    }

    private static ApplicationCorrection correction(String id, ApplicationCorrection.Submission submission) {
        return new ApplicationCorrection(id, "digest-marker-command-" + id, "credential-marker-correction-" + id,
            "reviewer", SUBMITTED.plusSeconds(20), SUBMITTED.plusSeconds(604800),
            "private-marker-instructions-" + id, submission);
    }

    private static Actor actor(String username) { return new Actor(username, false, false, true); }

    private static void assertStatus(int expected, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
