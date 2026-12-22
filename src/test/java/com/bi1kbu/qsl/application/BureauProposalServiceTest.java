package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.BureauProposalModels.ApproveExisting;
import com.bi1kbu.qsl.application.BureauProposalModels.ApproveNew;
import com.bi1kbu.qsl.application.BureauProposalModels.Details;
import com.bi1kbu.qsl.application.BureauProposalModels.Reject;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.reference.BureauModels;
import com.bi1kbu.qsl.reference.BureauService;
import com.bi1kbu.qsl.reference.ReferenceAudit;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class BureauProposalServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant SUBMITTED = Instant.parse("2026-11-11T03:04:05Z");
    private static final Instant ACCOUNT_CREATED = Instant.parse("2020-01-01T00:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AccessControl access = mock(AccessControl.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final ReferenceOperations operations = new ReferenceOperations(new QslMaintenance());
    private final BureauService bureaus = new BureauService(client, operations,
        new ReferenceAudit(client, operations, audit), access);
    private final BureauProposalService service = new BureauProposalService(client, operations, access, audit, bureaus);
    private final Actor admin = new Actor("admin", false, true, true);
    private final Actor nextAdmin = new Actor("next-admin", true, true, true);
    private final Actor operator = new Actor("operator", false, false, true);
    private final Map<String, BureauProposal> proposals = new LinkedHashMap<>();
    private final Map<String, Bureau> directory = new LinkedHashMap<>();
    private final Map<String, Actor> roles = new LinkedHashMap<>();
    private final Map<String, User> accounts = new LinkedHashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private boolean failFinalize;
    private boolean failFinalizeAfterSave;
    private String failAuditAction;

    @BeforeEach
    void storage() {
        operations.indexesReady();
        for (var actor : List.of(admin, nextAdmin, operator)) {
            roles.put(actor.username(), actor);
            var user = new User();
            user.setMetadata(RequestIdentity.metadata(actor.username()));
            user.getMetadata().setCreationTimestamp(ACCOUNT_CREATED);
            user.setSpec(new User.UserSpec());
            accounts.put(actor.username(), user);
        }
        when(access.actorFor(anyString())).thenAnswer(call -> Mono.fromSupplier(() -> roles.get(call.getArgument(0))));
        when(client.fetch(eq(User.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> accounts.get(call.getArgument(1))));
        when(client.fetch(eq(BureauProposal.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(proposals.get(call.getArgument(1)), BureauProposal.class)));
        when(client.create(any(BureauProposal.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), proposals, BureauProposal.class, true)));
        when(client.update(any(BureauProposal.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            BureauProposal value = call.getArgument(0);
            if (value.getState() == BureauProposal.State.APPROVED && failFinalize) {
                failFinalize = false;
                throw new OptimisticLockingFailureException("finalization response failed before write");
            }
            var saved = persist(value, proposals, BureauProposal.class, false);
            if (value.getState() == BureauProposal.State.APPROVED && failFinalizeAfterSave) {
                failFinalizeAfterSave = false;
                throw new IllegalStateException("finalization response lost after save");
            }
            return saved;
        }));
        when(client.fetch(eq(Bureau.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(directory.get(call.getArgument(1)), Bureau.class)));
        when(client.create(any(Bureau.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), directory, Bureau.class, true)));
        when(client.update(any(Bureau.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), directory, Bureau.class, false)));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            if (event.action().equals(failAuditAction)) { throw new IllegalStateException("audit unavailable"); }
            events.putIfAbsent(event.id(), event);
        }));
    }

    @Test
    void correctionCreatesDistinctProposalWithoutReopeningTheRejectedOriginal() {
        var original = submit();
        var rejected = service.reject(admin, original.id(), new Reject(
            proposals.get(original.id()).getMetadata().getVersion(), "原地址不可用")).block();
        var corrected = new Details("新卡片局", "CN", "接收组", null, "新中转地址", null, null, null, null);
        var next = service.submit("instance", "application-1", "correction-1", corrected, SUBMITTED.plusSeconds(60)).block();

        assertThat(next.id()).isNotEqualTo(original.id());
        assertThat(next.applicationId()).isEqualTo("application-1");
        assertThat(proposals.get(original.id()).getState()).isEqualTo(BureauProposal.State.REJECTED);
        assertThat(service.get(admin, original.id()).block()).isEqualTo(rejected);
        assertThat(service.submit("instance", "application-1", "correction-1", corrected, SUBMITTED.plusSeconds(60)).block())
            .isEqualTo(next);
        assertThat(proposals).hasSize(2);
        assertStatus(409, () -> service.submit("instance", "application-1", "correction-1", details(), SUBMITTED.plusSeconds(60)).block());
    }

    @Test
    void submissionIsIndependentAndOriginalRequestReplaysWithoutChangingItsInput() {
        var submitted = submit();
        var view = service.get(admin, submitted.id()).block();
        assertThat(submitted.state()).isEqualTo(BureauProposal.State.PENDING);
        assertThat(submitted.id()).isEqualTo(BureauProposal.idFor("application-1"));
        assertThat(directory).isEmpty();
        assertThat(view.submittedAt()).isEqualTo(SUBMITTED);
        assertThat(view.details().recipient()).isEqualTo("收件组");
        assertThat(service.submit("instance", "application-1", details(), SUBMITTED).block()).isEqualTo(submitted);
        assertThat(proposals).hasSize(1);
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.actor()).isEqualTo("anonymous");
            assertThat(event.callsignId()).isEqualTo("instance");
        });
        assertStatus(409, () -> service.submit("another-instance", "application-1", details(), SUBMITTED).block());
        assertStatus(409, () -> service.submit("instance", "application-1", corrected(), SUBMITTED).block());
        assertThat(service.get(admin, submitted.id()).block().details()).isEqualTo(view.details());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void allFourPostalFactsAreRequiredAndRecipientIsNeverInferredFromName(int missing) {
        String[] values = {"卡片局", "中国", "收件组", "完整地址"};
        values[missing] = " ";
        var input = new Details(values[0], values[1], values[2], null, values[3], null, null, null, null);
        assertStatus(400, () -> service.submit("instance", "application-1", input, SUBMITTED).block());
        assertThat(proposals).isEmpty();
        assertThat(directory).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void acceptsRequiredFieldLengthBoundaryAndRejectsAnOverlongValue(int field) {
        String[] values = {"卡片局", "中国", "收件组", "完整地址"};
        int limit = field == 3 ? 2000 : 200;
        values[field] = "字".repeat(limit);
        var valid = new Details(values[0], values[1], values[2], null, values[3], null, null, null, null);
        service.submit("instance", "valid", valid, SUBMITTED).block();
        values[field] += "字";
        var invalid = new Details(values[0], values[1], values[2], null, values[3], null, null, null, null);
        assertStatus(400, () -> service.submit("instance", "invalid", invalid, SUBMITTED).block());
        assertThat(proposals).hasSize(1);
    }

    @Test
    void currentGlobalRoleIsRequiredForEveryReviewAndReadEntry() {
        var submitted = submit();
        var version = version(submitted.id());
        roles.put(admin.username(), new Actor(admin.username(), false, false, true));
        for (var actor : List.of(operator, admin)) {
            assertStatus(403, () -> service.list(actor, 1, 20, false).block());
            assertStatus(403, () -> service.get(actor, submitted.id()).block());
            assertStatus(403, () -> service.approveNew(actor, submitted.id(), new ApproveNew(version, corrected())).block());
            assertStatus(403, () -> service.approveExisting(actor, submitted.id(), new ApproveExisting(version, "bureau")).block());
            assertStatus(403, () -> service.reject(actor, submitted.id(), new Reject(version, "拒绝")).block());
            assertStatus(403, () -> service.resume(actor, submitted.id()).block());
            assertStatus(403, () -> service.retryAudit(actor, submitted.id()).block());
        }
        assertThat(service.readStatus(submitted.id()).block().state()).isEqualTo(BureauProposal.State.PENDING);
        assertThat(directory).isEmpty();
    }

    @Test
    void approvalCreatesCorrectedDirectoryEntryAndKeepsOriginalProposal() {
        var submitted = submit();
        var result = service.approveNew(admin, submitted.id(), new ApproveNew(version(submitted.id()), corrected())).block();
        assertThat(result.status().state()).isEqualTo(BureauProposal.State.APPROVED);
        assertThat(result.details().name()).isEqualTo("测试卡片局");
        assertThat(result.approvedDetails()).isEqualTo(corrected());
        assertThat(directory).hasSize(1);
        var bureau = directory.get(result.status().bureauId());
        assertThat(bureau.getSpec().name()).isEqualTo("核对后名称");
        assertThat(bureau.getSpec().addressLine1()).isEqualTo("北京市西城区");
        assertThat(bureau.getSpec().addressLine2()).isEqualTo("中转路二号");
        assertThat(bureau.getSpec().enabled()).isTrue();
        assertThat(bureau.getSpec().verifiedAt()).isNull();
        assertThat(bureau.getSpec().createdBy()).isEqualTo(admin.username());
        assertThat(service.submit("instance", "application-1", details(), SUBMITTED).block()).isEqualTo(result.status());
        assertStatus(409, () -> service.reject(admin, submitted.id(), new Reject(result.version(), "改变决定")).block());
        assertStatus(409, () -> service.approveNew(admin, submitted.id(), new ApproveNew(result.version(), details())).block());
    }

    @Test
    void createdBureauSurvivesFailedFinalizationAndAnotherReviewerResumesOriginalCommand() {
        var submitted = submit();
        failFinalize = true;
        assertStatus(409, () -> service.approveNew(admin, submitted.id(),
            new ApproveNew(version(submitted.id()), corrected())).block());
        var staged = proposals.get(submitted.id());
        var command = staged.getCreation();
        assertThat(staged.getState()).isEqualTo(BureauProposal.State.APPROVING_NEW);
        assertThat(directory).hasSize(1).containsKey(command.bureauId());
        assertStatus(409, () -> service.reject(nextAdmin, submitted.id(), new Reject(version(submitted.id()), "改拒绝")).block());
        var resumed = service.resume(nextAdmin, submitted.id()).block();
        assertThat(resumed.status().bureauId()).isEqualTo(command.bureauId());
        assertThat(resumed.decision().actor()).isEqualTo(admin.username());
        assertThat(resumed.decision().at()).isEqualTo(command.decidedAt());
        assertThat(directory).hasSize(1);
        assertThat(directory.get(command.bureauId()).getSpec().createdBy()).isEqualTo(admin.username());
        assertThat(service.resume(nextAdmin, submitted.id()).block()).isEqualTo(resumed);
    }

    @Test
    void lostFinalizationResponseIsReadBackAfterIndexRecoveryWithoutAnotherBureau() {
        var submitted = submit();
        failFinalizeAfterSave = true;
        assertStatus(503, () -> service.approveNew(admin, submitted.id(),
            new ApproveNew(version(submitted.id()), corrected())).block());
        assertThat(service.readStatus(submitted.id()).block().state()).isEqualTo(BureauProposal.State.APPROVED);
        operations.indexesReady();
        var resumed = service.resume(nextAdmin, submitted.id()).block();
        assertThat(resumed.status().auditPending()).isFalse();
        assertThat(directory).hasSize(1);
    }

    @Test
    void preparationAuditFailureCanBeContinuedAndRecreatedAccountCannotTakeOriginalIdentity() {
        var submitted = submit();
        failAuditAction = "APPROVE_NEW_STARTED";
        assertStatus(503, () -> service.approveNew(admin, submitted.id(),
            new ApproveNew(version(submitted.id()), corrected())).block());
        assertThat(directory).isEmpty();
        failAuditAction = null;
        accounts.get(admin.username()).getMetadata().setCreationTimestamp(ACCOUNT_CREATED.plusSeconds(1));
        assertStatus(409, () -> service.resume(nextAdmin, submitted.id()).block());
        assertThat(directory).isEmpty();
        accounts.get(admin.username()).getMetadata().setCreationTimestamp(ACCOUNT_CREATED);
        roles.put(admin.username(), new Actor(admin.username(), false, false, true));
        assertStatus(403, () -> service.resume(nextAdmin, submitted.id()).block());
        roles.put(admin.username(), admin);
        var resumed = service.resume(nextAdmin, submitted.id()).block();
        assertThat(resumed.status().state()).isEqualTo(BureauProposal.State.APPROVED);
        assertThat(directory).hasSize(1);
        assertThat(events.get(submitted.id() + ":prepare").actor()).isEqualTo(admin.username());
    }

    @Test
    void existingBureauMustBeExplicitAndSelectableAndSameNameIsNotAutomaticallyMerged() {
        var existing = createBureau(true);
        var submitted = submit();
        var result = service.approveExisting(admin, submitted.id(),
            new ApproveExisting(version(submitted.id()), existing.id())).block();
        assertThat(result.status().bureauId()).isEqualTo(existing.id());
        assertThat(directory).hasSize(1);
        var another = service.submit("instance", "application-2", details(), SUBMITTED).block();
        service.approveNew(admin, another.id(), new ApproveNew(version(another.id()), details())).block();
        assertThat(directory).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "deleted", "audit", "missing"})
    void refusesExistingDirectoryEntriesThatAreNoLongerSelectable(String invalid) {
        var existing = createBureau(!invalid.equals("disabled"));
        if (invalid.equals("deleted")) {
            bureaus.state(admin, existing.id(), new BureauModels.State(existing.version(), true)).block();
        } else if (invalid.equals("audit")) {
            directory.get(existing.id()).setPendingAudit(new AuditEvent("pending", SUBMITTED,
                admin.username(), null, "Bureau", existing.id(), "UPDATE", List.of()));
        }
        var submitted = submit();
        String id = invalid.equals("missing") ? "missing" : existing.id();
        assertStatus(invalid.equals("missing") ? 404 : 409, () -> service.approveExisting(admin,
            submitted.id(), new ApproveExisting(version(submitted.id()), id)).block());
        assertThat(service.readStatus(submitted.id()).block().state()).isEqualTo(BureauProposal.State.PENDING);
    }

    @Test
    void rejectedDecisionAndAuditRemainFixedWhileAnotherManagerCompletesAudit() {
        var submitted = submit();
        failAuditAction = "REJECT";
        assertStatus(503, () -> service.reject(admin, submitted.id(), new Reject(version(submitted.id()), "地址无法核实")).block());
        var fixed = proposals.get(submitted.id()).getDecision();
        failAuditAction = null;
        var result = service.retryAudit(nextAdmin, submitted.id()).block();
        assertThat(result.status().state()).isEqualTo(BureauProposal.State.REJECTED);
        assertThat(result.status().auditPending()).isFalse();
        assertThat(result.decision()).isEqualTo(fixed);
        assertThat(events.get(submitted.id() + ":reject").actor()).isEqualTo(admin.username());
        assertStatus(409, () -> service.approveExisting(admin, submitted.id(),
            new ApproveExisting(result.version(), "bureau")).block());
        assertThat(directory).isEmpty();
    }

    private BureauProposalModels.Status submit() {
        return service.submit("instance", "application-1", details(), SUBMITTED).block();
    }

    private long version(String id) { return proposals.get(id).getMetadata().getVersion(); }

    private BureauModels.View createBureau(boolean enabled) {
        var d = details();
        return bureaus.create(admin, new BureauModels.Input(UUID.randomUUID().toString(), null, d.name(),
            d.country(), d.recipient(), d.addressLine1(), d.addressLine2(), d.postalCode(), null, d.phone(), d.email(),
            d.instructions(), null, enabled)).block();
    }

    private static Details details() {
        return new Details("测试卡片局", "中国", "收件组", "北京市海淀区", "中转路一号二层", null, null, null, null);
    }

    private static Details corrected() {
        return new Details("核对后名称", "中国", "收件组", "北京市西城区", "中转路二号", "100000", null, null, "接收说明");
    }

    private static <T extends AbstractExtension> T persist(T source, Map<String, T> records, Class<T> type,
                                                           boolean create) {
        var value = copy(source, type);
        var previous = records.get(value.getMetadata().getName());
        if (create) {
            if (previous != null) { throw new AssertionError("unexpected duplicate create"); }
            value.getMetadata().setVersion(1L);
        } else {
            if (previous == null || !previous.getMetadata().getVersion().equals(value.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale version");
            }
            value.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
        }
        records.put(value.getMetadata().getName(), copy(value, type));
        return copy(value, type);
    }

    private static <T> T copy(T value, Class<T> type) {
        return value == null ? null : JSON.readValue(JSON.writeValueAsString(value), type);
    }

    private static void assertStatus(int expected, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
