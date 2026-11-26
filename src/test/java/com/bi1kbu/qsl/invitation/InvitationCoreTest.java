package com.bi1kbu.qsl.invitation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.reference.ProfileClaimService;
import com.bi1kbu.qsl.reference.ProfileClaim;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.User;
import run.halo.app.core.user.service.UserPreCreatingHandler;
import run.halo.app.core.user.service.UserService;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.ConfigMap;
import run.halo.app.infra.SystemSetting;
import run.halo.app.infra.utils.JsonUtils;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

class InvitationCoreTest {
    private static final Account SPONSOR = new Account("sponsor", Instant.parse("2026-01-01T00:00:00Z"));
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final SelfProfileAccounts accounts = mock(SelfProfileAccounts.class);
    private final ProfileClaimService claims = mock(ProfileClaimService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final UserService users = mock(UserService.class);
    private final ExtensionGetter extensions = mock(ExtensionGetter.class);
    private final InvitationRevocationCommands revocations = mock(InvitationRevocationCommands.class);
    private final InvitationRegistrationOptions options = mock(InvitationRegistrationOptions.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ReferenceOperations operations = new ReferenceOperations(maintenance);
    private final CallsignOperations callsignOperations = new CallsignOperations(maintenance);
    private final CallsignService callsigns = new CallsignService(client, audit, callsignOperations, mock(AccessControl.class));
    private final MutableClock clock = new MutableClock();
    private final Map<String, RegistrationInvitation> invitations = new HashMap<>();
    private final Map<String, InvitationRegistration> commands = new HashMap<>();
    private final Map<String, User> registered = new HashMap<>();
    private final Map<String, InvitationRevocationCommand> revocationTasks = new HashMap<>();
    private final List<AuditEvent> events = new ArrayList<>();
    private final InvitationUserCreatingHandler handler = new InvitationUserCreatingHandler();
    private final InvitationRegistrationValidation validation = new InvitationRegistrationValidation(new DefaultListableBeanFactory());
    private InvitationService service;
    private InvitationRegistrationService registration;

    @BeforeEach
    void setup() {
        operations.indexesReady();
        callsignOperations.indexesReady();
        service = new InvitationService(client, operations, accounts, claims, audit, revocations, clock);
        registration = new InvitationRegistrationService(client, operations, service, validation, users, extensions, options, claims, callsigns);
        when(client.listAll(eq(CallsignInstance.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(options.requireBeforeCreation(any())).thenReturn(Mono.empty());
        when(claims.requireInvitableWithinGate(anyString())).thenReturn(Mono.empty());
        when(claims.approveInvitedWithinGate(any(Account.class), anyString(), anyString())).thenReturn(Mono.empty());
        when(accounts.require(any(Account.class))).thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(claims.canSponsorWithinGate(any(Account.class))).thenReturn(Mono.just(true));
        when(claims.sponsorshipWithinGate(any(Account.class))).thenReturn(Mono.just(new ProfileClaimService.Sponsorship(true, false)));
        when(revocations.pendingWithinGate(any(Account.class))).thenReturn(Mono.just(new InvitationRevocationCommands.Pending(false, null)));
        when(extensions.getExtensions(UserPreCreatingHandler.class)).thenReturn(Flux.just(handler));
        when(client.listAll(eq(RegistrationInvitation.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(invocation -> Flux.defer(() -> Flux.fromIterable(new ArrayList<>(invitations.values()))
                .map(value -> copy(value, RegistrationInvitation.class))));
        when(client.listBy(eq(RegistrationInvitation.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            ListOptions options = invocation.getArgument(1); PageRequest page = invocation.getArgument(2);
            var expected = ListOptions.builder().andQuery(run.halo.app.extension.index.query.Queries.equal("spec.sponsor.username", SPONSOR.username()))
                .andQuery(run.halo.app.extension.index.query.Queries.equal("spec.sponsor.createdAt", SPONSOR.createdAt().toString())).build();
            var selected = options.equals(expected) ? new ArrayList<>(invitations.values()) : List.<RegistrationInvitation>of();
            var items = selected.stream().skip((long) (page.getPageNumber() - 1) * page.getPageSize()).limit(page.getPageSize())
                .map(value -> copy(value, RegistrationInvitation.class)).toList();
            return new ListResult<>(page.getPageNumber(), page.getPageSize(), selected.size(), items);
        }));
        when(client.countBy(eq(RegistrationInvitation.class), any(ListOptions.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            ListOptions options = invocation.getArgument(1);
            return invitations.values().stream().filter(value -> InvitationQueryFixture.matches(options, value)).count();
        }));
        when(client.countBy(eq(ProfileClaim.class), any(ListOptions.class))).thenReturn(Mono.just(1L));
        when(client.fetch(eq(RegistrationInvitation.class), anyString())).thenAnswer(invocation ->
            Mono.defer(() -> Mono.justOrEmpty(copy(invitations.get(invocation.getArgument(1)), RegistrationInvitation.class))));
        when(client.fetch(eq(InvitationRegistration.class), anyString())).thenAnswer(invocation ->
            Mono.defer(() -> Mono.justOrEmpty(copy(commands.get(invocation.getArgument(1)), InvitationRegistration.class))));
        when(client.fetch(eq(User.class), anyString())).thenAnswer(invocation ->
            Mono.defer(() -> Mono.justOrEmpty(copy(registered.get(invocation.getArgument(1)), User.class))));
        when(client.fetch(eq(InvitationRevocationCommand.class), anyString())).thenAnswer(invocation ->
            Mono.defer(() -> Mono.justOrEmpty(copy(revocationTasks.get(invocation.getArgument(1)), InvitationRevocationCommand.class))));
        when(client.listAll(eq(InvitationRevocationCommand.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(invocation -> Flux.defer(() -> Flux.fromIterable(new ArrayList<>(revocationTasks.values()))
                .map(value -> copy(value, InvitationRevocationCommand.class))));
        when(client.create(any(InvitationRevocationCommand.class))).thenAnswer(invocation -> saveRevocation(invocation.getArgument(0)));
        when(client.update(any(InvitationRevocationCommand.class))).thenAnswer(invocation -> saveRevocation(invocation.getArgument(0)));
        when(client.create(any(RegistrationInvitation.class))).thenAnswer(invocation -> saveInvitation(invocation.getArgument(0)));
        when(client.update(any(RegistrationInvitation.class))).thenAnswer(invocation -> saveInvitation(invocation.getArgument(0)));
        when(client.create(any(InvitationRegistration.class))).thenAnswer(invocation -> saveCommand(invocation.getArgument(0)));
        when(client.update(any(InvitationRegistration.class))).thenAnswer(invocation -> saveCommand(invocation.getArgument(0)));
        when(audit.append(any(AuditEvent.class))).thenAnswer(invocation -> Mono.fromRunnable(() -> events.add(invocation.getArgument(0))));
        nativeRegistration(false);
    }

    @AfterEach void close() { validation.destroy(); }

    @Test
    void issueIsOwnedIdempotentAndOnlyPersistsTokenDigest() {
        var input = new InvitationModels.Issue(UUID.randomUUID().toString(), token(1));
        var first = service.issue(SPONSOR, input).block();
        assertThat(service.issue(SPONSOR, input).block().id()).isEqualTo(first.id());
        assertThat(invitations).hasSize(1);
        assertThat(events).hasSize(1);
        assertThat(JsonUtils.objectToJson(invitations) + JsonUtils.objectToJson(events)).doesNotContain(input.token());
        fails(409, () -> service.issue(SPONSOR, new InvitationModels.Issue(input.requestId(), token(2))).block());
        var sameNameNewAccount = new Account(SPONSOR.username(), SPONSOR.createdAt().plusSeconds(1));
        assertThat(service.list(sameNameNewAccount, 1, 20).block().items()).isEmpty();
        fails(404, () -> service.revoke(sameNameNewAccount, first.id(), revision(first)).block());
    }

    @Test
    void newIssuanceRequiresShortCodeButExistingLegacyInvitationRetainsItsLifetime() {
        String legacy = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var command = new InvitationModels.Issue(UUID.randomUUID().toString(), legacy);
        fails(400, () -> service.issue(SPONSOR, command).block());
        fails(400, () -> service.issue(SPONSOR, new InvitationModels.Issue(UUID.randomUUID().toString(), "aBcD1224")).block());
        assertThat(invitations).isEmpty();

        var invitation = new RegistrationInvitation();
        var id = RequestIdentity.name("invitation", SPONSOR.username() + ":" + SPONSOR.createdAt(), command.requestId());
        invitation.setMetadata(RequestIdentity.metadata(id));
        var expires = clock.instant().plus(Duration.ofDays(7));
        invitation.setSpec(new RegistrationInvitation.Spec(SPONSOR, InvitationTokens.digest(legacy), command.requestId(), clock.instant(), expires));
        invitation.setBusinessRevision(UUID.randomUUID().toString());
        invitations.put(id, invitation);
        assertThat(service.issue(SPONSOR, command).block().id()).isEqualTo(id);
        assertThat(service.inspect(legacy).block().expiresAt()).isEqualTo(expires);
        var signup = register(1);
        var result = registration.register(new InvitationModels.Register(signup.requestId(), legacy, signup.callsign(), signup.registration())).block();
        assertThat(result.state()).isEqualTo(InvitationRegistration.State.COMPLETED);
        assertThat(invitations.get(id).getUsedBy()).isEqualTo(signup.registration().getUsername());
        fails(409, () -> service.inspect(legacy).block());
    }

    @Test
    void maxFiveCountsAllUnusedUnexpiredAndRevokeOrExpiryFreesCapacity() {
        var first = issue(1);
        for (int i = 2; i <= 5; i++) { issue(i); }
        fails(409, () -> issue(6));
        assertThat(service.list(SPONSOR, 1, 20).block().activeCount()).isEqualTo(5);
        service.revoke(SPONSOR, first.id(), revision(first)).block();
        issue(6);
        clock.now = clock.now.plus(Duration.ofDays(7));
        assertThat(service.list(SPONSOR, 1, 20).block().activeCount()).isZero();
        issue(7);
    }

    @Test
    void onlySuperuserCanSetUseLimitAndExpiryAndOriginalIssueOptionsCannotBeChanged() {
        var id = UUID.randomUUID().toString();
        var expiry = clock.instant().plusSeconds(600);
        var input = new InvitationModels.Issue(id, token(1), 2L, expiry);
        assertThat(service.list(SPONSOR, 1, 20).block().canConfigureLimits()).isFalse();
        fails(403, () -> service.issue(SPONSOR, input).block());
        fails(403, () -> service.issue(SPONSOR, new InvitationModels.Issue(id, token(1), null, expiry)).block());
        assertThat(invitations).isEmpty();
        allowCustomLimits();
        assertThat(service.list(SPONSOR, 1, 20).block().canConfigureLimits()).isTrue();
        fails(400, () -> service.issue(SPONSOR, new InvitationModels.Issue(id, token(1), 0L, expiry)).block());
        fails(400, () -> service.issue(SPONSOR, new InvitationModels.Issue(id, token(1), 2L, clock.instant())).block());
        var issued = service.issue(SPONSOR, input).block();
        assertThat(issued.maxUses()).isEqualTo(2);
        assertThat(issued.usedCount()).isZero();
        assertThat(issued.expiresAt()).isEqualTo(expiry);
        fails(409, () -> service.issue(SPONSOR, new InvitationModels.Issue(id, token(1), 3L, expiry)).block());
        fails(409, () -> service.issue(SPONSOR, new InvitationModels.Issue(id, token(1), 2L, expiry.plusSeconds(1))).block());
        clock.now = expiry;
        assertThat(service.issue(SPONSOR, input).block().id()).isEqualTo(issued.id());
        assertThat(invitations).hasSize(1);
    }

    @Test
    void successfulDistinctRegistrationsUseUpQuotaAndEarlierResultNeverConsumesAgain() {
        allowCustomLimits();
        service.issue(SPONSOR, new InvitationModels.Issue(UUID.randomUUID().toString(), token(1), 2L, null)).block();
        var first = register(1);
        var second = registerWithToken(2, first.token());
        var third = registerWithToken(3, first.token());
        assertThat(registration.register(first).block().state()).isEqualTo(InvitationRegistration.State.COMPLETED);
        assertThat(service.inspect(first.token()).block()).isNotNull();
        var partial = service.list(SPONSOR, 1, 20).block();
        assertThat(partial.activeCount()).isEqualTo(1);
        assertThat(partial.items().getFirst().usedCount()).isEqualTo(1);
        assertThat(partial.items().getFirst().state()).isEqualTo("AVAILABLE");
        assertThat(registration.register(second).block().state()).isEqualTo(InvitationRegistration.State.COMPLETED);
        assertThat(registration.register(first).block().state()).isEqualTo(InvitationRegistration.State.COMPLETED);
        assertThat(registration.check(new InvitationModels.Check(second.requestId(), second.token())).block().state())
            .isEqualTo(InvitationRegistration.State.COMPLETED);
        fails(409, () -> registration.register(third).block());
        var exhausted = service.list(SPONSOR, 1, 20).block();
        assertThat(exhausted.activeCount()).isZero();
        assertThat(exhausted.items().getFirst().usedCount()).isEqualTo(2);
        assertThat(exhausted.items().getFirst().state()).isEqualTo("USED");
        assertThat(events.stream().filter(event -> "REGISTER".equals(event.action()))).hasSize(2);
        verify(users, times(2)).signUp(any());
    }

    @Test
    void recheckingCompletedRegistrationRepairsItsAuditAndLeavesItsUseCountUnchanged() {
        allowCustomLimits();
        service.issue(SPONSOR, new InvitationModels.Issue(UUID.randomUUID().toString(), token(1), 2L, null)).block();
        var failedAudit = new AtomicBoolean();
        when(audit.append(any(AuditEvent.class))).thenAnswer(invocation -> {
            AuditEvent event = invocation.getArgument(0);
            return "REGISTER".equals(event.action()) && !failedAudit.getAndSet(true)
                ? Mono.error(new IllegalStateException("audit unavailable")) : Mono.fromRunnable(() -> events.add(event));
        });
        var first = register(1);
        fails(503, () -> registration.register(first).block());
        var partial = service.list(SPONSOR, 1, 20).block().items().getFirst();
        assertThat(partial.usedCount()).isEqualTo(1);
        assertThat(partial.auditPending()).isTrue();
        fails(409, () -> service.inspect(first.token()).block());
        assertThat(registration.check(new InvitationModels.Check(first.requestId(), first.token())).block().state())
            .isEqualTo(InvitationRegistration.State.COMPLETED);
        assertThat(service.list(SPONSOR, 1, 20).block().items().getFirst().usedCount()).isEqualTo(1);
        assertThat(registration.register(registerWithToken(2, first.token())).block().state()).isEqualTo(InvitationRegistration.State.COMPLETED);
        assertThat(events.stream().filter(event -> "REGISTER".equals(event.action()))).hasSize(2);
    }

    @Test
    void expiryCrossedDuringValidationStopsNextRegistrationWithCapacityRemaining() {
        allowCustomLimits();
        var expiry = clock.instant().plusSeconds(300);
        service.issue(SPONSOR, new InvitationModels.Issue(UUID.randomUUID().toString(), token(1), 3L, expiry)).block();
        var first = register(1);
        assertThat(registration.register(first).block().state()).isEqualTo(InvitationRegistration.State.COMPLETED);
        when(claims.requireInvitableWithinGate(anyString())).thenReturn(Mono.fromRunnable(() -> clock.now = expiry));
        fails(409, () -> registration.register(registerWithToken(2, first.token())).block());
        var expired = service.list(SPONSOR, 1, 20).block();
        assertThat(expired.activeCount()).isZero();
        assertThat(expired.items().getFirst().state()).isEqualTo("EXPIRED");
        assertThat(expired.items().getFirst().usedCount()).isEqualTo(1);
        assertThat(commands).hasSize(1);
        verify(users, times(1)).signUp(any());
    }

    @Test
    void expirationBoundaryAndCurrentSponsorQualificationAreRecheckedBeforeNativeCall() {
        issue(1);
        clock.now = clock.now.plus(Duration.ofDays(7));
        fails(409, () -> registration.register(register(1)).block());
        clock.now = clock.now.minus(Duration.ofDays(7));
        when(claims.canSponsorWithinGate(SPONSOR)).thenReturn(Mono.just(false));
        fails(403, () -> registration.register(register(1)).block());
        assertThat(commands).isEmpty();
        verify(users, never()).signUp(any());
    }

    @Test
    void successfulNativeRegistrationConsumesOnceAndDoesNotPersistSecrets() {
        issue(1);
        var request = register(1);
        var result = registration.register(request).block();
        assertThat(result.state()).isEqualTo(InvitationRegistration.State.COMPLETED);
        assertThat(result.userCreated()).isTrue();
        assertThat(result.claimedCallsign()).isEqualTo("BG1TEST1");
        assertThat(registered.get("invitee1").getSpec().getDisplayName()).isEqualTo("BG1TEST1");
        assertThat(registration.register(request).block().state()).isEqualTo(InvitationRegistration.State.COMPLETED);
        assertThat(registration.check(new InvitationModels.Check(request.requestId(), request.token())).block().state())
            .isEqualTo(InvitationRegistration.State.COMPLETED);
        verify(users, times(1)).signUp(any());
        verify(claims, times(1)).approveInvitedWithinGate(eq(new Account("invitee1", registered.get("invitee1")
            .getMetadata().getCreationTimestamp())), eq("BG1TEST1"), anyString());
        assertThat(service.list(SPONSOR, 1, 20).block().items().getFirst().state()).isEqualTo("USED");
        fails(409, () -> registration.register(register(1)).block());
        String stored = JsonUtils.objectToJson(invitations) + JsonUtils.objectToJson(commands) + JsonUtils.objectToJson(events);
        assertThat(stored).doesNotContain(request.token(), request.registration().getPassword(), request.registration().getEmailCode());
        assertThat(registered.get("invitee1").getMetadata().getAnnotations()).containsKeys(
            InvitationUserCreatingHandler.COMMAND, InvitationUserCreatingHandler.INVITATION);
    }

    @Test
    void conflictingCallsignDoesNotCreateAnAccountOrUseTheInvitation() {
        var view = issue(1);
        when(claims.requireInvitableWithinGate("BG1TEST1"))
            .thenReturn(Mono.error(InvitationService.conflict("此呼号已有有效认领")));
        fails(409, () -> registration.register(register(1)).block());
        assertThat(commands).isEmpty();
        assertThat(invitations.get(view.id()).getRegistrationId()).isNull();
        assertThat(registered).isEmpty();
        verify(users, never()).signUp(any());
    }

    @Test
    void evenAnUnreadyBlockedBusinessInstancePreventsRegistrationAndCodeConsumption() {
        var view = issue(1);
        var existing = new CallsignInstance();
        existing.setMetadata(RequestIdentity.metadata("existing-instance"));
        existing.setSpec(new CallsignInstance.Spec("Bg1TeSt1", "station-owner", "default", false, true,
            "root", clock.instant(), "root", clock.instant(), null, 0));
        when(client.listAll(eq(CallsignInstance.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.just(existing));
        fails(409, () -> registration.register(register(1)).block());
        assertThat(commands).isEmpty();
        assertThat(invitations.get(view.id()).getRegistrationId()).isNull();
        verify(users, never()).signUp(any());
    }

    @Test
    void claimFailureAfterNativeSignupResumesTheSameClaimWithoutRegisteringAgain() {
        var view = issue(1);
        var request = register(1);
        when(claims.approveInvitedWithinGate(any(Account.class), eq("BG1TEST1"), anyString()))
            .thenReturn(Mono.error(new IllegalStateException("claim storage unavailable")), Mono.empty());
        fails(503, () -> registration.register(request).block());
        assertThat(registered).containsOnlyKeys("invitee1");
        var command = commands.values().iterator().next();
        assertThat(command.getState()).isEqualTo(InvitationRegistration.State.CLAIM_PENDING);
        assertThat(command.reservedCallsign()).isEqualTo("BG1TEST1");
        assertThat(invitations.get(view.id()).getUsedAt()).isNull();
        var result = registration.check(new InvitationModels.Check(request.requestId(), request.token())).block();
        assertThat(result.state()).isEqualTo(InvitationRegistration.State.COMPLETED);
        assertThat(result.claimedCallsign()).isEqualTo("BG1TEST1");
        assertThat(invitations.get(view.id()).getUsedAt()).isNotNull();
        verify(users, times(1)).signUp(any());
    }

    @Test
    void sameCommandCannotChangePublicRegistrationIdentity() {
        issue(1);
        var request = register(1);
        registration.register(request).block();
        request.registration().setEmail("different@example.invalid");
        fails(409, () -> registration.register(request).block());
        verify(users, times(1)).signUp(any());
    }

    @Test
    void postCreationFailureStaysUnknownDespiteMatchingUserMarkerAndNeverReinvokesNativeService() {
        issue(1);
        nativeRegistration(true);
        var request = register(1);
        assertThat(registration.register(request).block().state()).isEqualTo(InvitationRegistration.State.UNKNOWN);
        var checked = registration.check(new InvitationModels.Check(request.requestId(), request.token())).block();
        assertThat(checked.state()).isEqualTo(InvitationRegistration.State.UNKNOWN);
        assertThat(checked.userCreated()).isTrue();
        assertThat(checked.reason()).contains("后续处理未确认");
        assertThat(registration.register(request).block().state()).isEqualTo(InvitationRegistration.State.UNKNOWN);
        verify(users, times(1)).signUp(any());
        assertThat(invitations.values().iterator().next().getUsedAt()).isNull();
        var current = service.list(SPONSOR, 1, 20).block().items().getFirst();
        fails(409, () -> service.revoke(SPONSOR, current.id(), revision(current)).block());
    }

    @Test
    void existingSameNameWithoutProvenanceNeverCountsAsCreatedByThisCommand() {
        issue(1);
        when(users.signUp(any())).thenReturn(Mono.error(new IllegalStateException("unknown native failure")));
        var request = register(1);
        registration.register(request).block();
        var other = user("invitee1");
        registered.put("invitee1", other);
        var result = registration.check(new InvitationModels.Check(request.requestId(), request.token())).block();
        assertThat(result.state()).isEqualTo(InvitationRegistration.State.UNKNOWN);
        assertThat(result.userCreated()).isFalse();
        assertThat(result.reason()).contains("同名账号不构成成功证明");
        verify(users, times(1)).signUp(any());
    }

    @Test
    void invalidNativeFieldsAndMissingHandlerRejectBeforeCreatingCommand() {
        issue(1);
        var request = register(1);
        request.registration().setConfirmPassword("different-password");
        fails(400, () -> registration.register(request).block());
        assertThat(commands).isEmpty();
        when(extensions.getExtensions(UserPreCreatingHandler.class)).thenReturn(Flux.empty());
        fails(503, () -> registration.register(register(1)).block());
        assertThat(commands).isEmpty();
        verify(users, never()).signUp(any());
    }

    @Test
    void unknownCommandWriteDoesNotCallNativeAndFencesLaterDecisions() {
        issue(1);
        when(client.create(any(InvitationRegistration.class))).thenAnswer(invocation -> saveCommand(invocation.getArgument(0))
            .then(Mono.error(new IllegalStateException("commit result unknown"))));
        var request = register(1);
        fails(503, () -> registration.register(request).block());
        fails(503, () -> service.list(SPONSOR, 1, 20).block());
        operations.indexesReady();
        assertThat(registration.check(new InvitationModels.Check(request.requestId(), request.token())).block().state())
            .isEqualTo(InvitationRegistration.State.UNKNOWN);
        verify(users, never()).signUp(any());
    }

    @Test
    void statusOfUnknownCommandDoesNotTreatMissingRecordAsDefinitiveFailure() {
        issue(1);
        fails(404, () -> registration.check(new InvitationModels.Check(UUID.randomUUID().toString(), token(1))).block());
        verify(users, never()).signUp(any());
    }

    @Test
    void replayOfEarlierFailedCommandNeverReleasesAnotherRegistrationReservation() {
        var invitation = issue(1);
        var stored = invitations.get(invitation.id());
        var old = new InvitationRegistration();
        old.setMetadata(RequestIdentity.metadata("failed-command"));
        old.setSpec(new InvitationRegistration.Spec(invitation.id(), UUID.randomUUID().toString(), "earlier", "digest", clock.instant(), null));
        old.setState(InvitationRegistration.State.FAILED);
        stored.setRegistrationId("later-command");
        service.conclude(copy(stored, RegistrationInvitation.class), old).block();
        assertThat(invitations.get(invitation.id()).getRegistrationId()).isEqualTo("later-command");
    }

    @Test
    void historyIsPagedWhileActiveCountCoversAllPagesAndCountFailureIsNotZero() {
        for (int i = 1; i <= 5; i++) { issue(i); }
        var result = service.list(SPONSOR, 2, 2).block();
        assertThat(result.items()).hasSize(2); assertThat(result.total()).isEqualTo(5);
        assertThat(result.page()).isEqualTo(2); assertThat(result.activeCount()).isEqualTo(5);
        when(client.countBy(eq(RegistrationInvitation.class), any(ListOptions.class))).thenReturn(Mono.error(new IllegalStateException("count unavailable")));
        assertThatThrownBy(() -> service.list(SPONSOR, 1, 20).block()).hasMessageContaining("count unavailable");
    }

    @Test
    void completedHistoryDoesNotAdoptMissingOrRecreatedAccount() {
        issue(1); var request = register(1); registration.register(request).block();
        registered.clear();
        var missing = registration.check(new InvitationModels.Check(request.requestId(), request.token())).block();
        assertThat(missing.state()).isEqualTo(InvitationRegistration.State.COMPLETED);
        assertThat(missing.userCreated()).isTrue(); assertThat(missing.currentAccountMatches()).isFalse();
        var sameName = user("invitee1"); sameName.getMetadata().setCreationTimestamp(Instant.parse("2026-11-25T00:00:00Z"));
        var command = commands.values().iterator().next();
        sameName.getMetadata().setAnnotations(Map.of(InvitationUserCreatingHandler.COMMAND, command.getMetadata().getName(),
            InvitationUserCreatingHandler.INVITATION, command.getSpec().invitationId()));
        registered.put("invitee1", sameName);
        assertThat(registration.check(new InvitationModels.Check(request.requestId(), request.token())).block().currentAccountMatches()).isFalse();
    }

    @Test
    void eligibilityRevocationRetriesPendingAuditEvenAfterUnusedIndexBecomesFalse() {
        clock.now = Instant.now(); var view = issue(1);
        when(client.listAll(eq(RegistrationInvitation.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(invocation -> Flux.defer(() -> Flux.fromIterable(new ArrayList<>(invitations.values()))
                .filter(value -> InvitationQueryFixture.matches(invocation.getArgument(1), value))
                .map(value -> copy(value, RegistrationInvitation.class))));
        var fail = new AtomicBoolean(true);
        when(audit.append(any(AuditEvent.class))).thenAnswer(invocation -> {
            AuditEvent event = invocation.getArgument(0);
            return fail.get() && event.action().equals("REVOKE_ELIGIBILITY")
                ? Mono.error(new IllegalStateException("audit unavailable")) : Mono.fromRunnable(() -> events.add(event));
        });
        var revocation = new InvitationRevocation(client, operations, audit);
        fails(503, () -> operations.run(() -> revocation.revokeSponsorWithinGate(SPONSOR, InvitationRevocation.Reason.NO_APPROVED_CLAIM)).block());
        assertThat(invitations.get(view.id()).getRevokedAt()).isNotNull();
        assertThat(invitations.get(view.id()).getPendingAudit()).isNotNull();
        fail.set(false);
        operations.run(() -> revocation.revokeSponsorWithinGate(SPONSOR, InvitationRevocation.Reason.NO_APPROVED_CLAIM)).block();
        assertThat(invitations.get(view.id()).getPendingAudit()).isNull();
        fails(409, () -> service.available(copy(invitations.get(view.id()), RegistrationInvitation.class)).block());
        assertThat(events.stream().filter(event -> event.action().equals("REVOKE_ELIGIBILITY"))).hasSize(1);
    }

    @Test
    void sponsorRevocationPreservesUsedHistoryAndDoesNotCrossAccountRecreation() {
        clock.now = Instant.now(); var used = issue(1); registration.register(register(1)).block(); var unused = issue(2);
        var revocation = new InvitationRevocation(client, operations, audit);
        operations.run(() -> revocation.revokeSponsorWithinGate(new Account(SPONSOR.username(), SPONSOR.createdAt().plusSeconds(1)),
            InvitationRevocation.Reason.SPONSOR_DISABLED)).block();
        assertThat(invitations.get(unused.id()).getRevokedAt()).isNull();
        operations.run(() -> revocation.revokeSponsorWithinGate(SPONSOR, InvitationRevocation.Reason.SPONSOR_DISABLED)).block();
        assertThat(invitations.get(unused.id()).getRevokedAt()).isNotNull();
        assertThat(invitations.get(used.id()).getRevokedAt()).isNull();
        assertThat(invitations.get(used.id()).getUsedBy()).isEqualTo("invitee1");
    }

    @Test
    void missingRequiredEmailCodeIsRejectedBeforeAnyDurableRegistrationCommand() {
        issue(1); var nativeOptions = new InvitationRegistrationOptions(client);
        var config = new ConfigMap(); config.setMetadata(RequestIdentity.metadata("settings"));
        config.setData(Map.of(SystemSetting.User.GROUP, "{\"allowRegistration\":true,\"mustVerifyEmailOnRegistration\":true}"));
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG_DEFAULT)).thenReturn(Mono.just(config));
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG)).thenReturn(Mono.empty());
        var nativeRegistration = new InvitationRegistrationService(client, operations, service, validation, users, extensions, nativeOptions, claims, callsigns);
        var request = register(1); request.registration().setEmailCode(" ");
        fails(400, () -> nativeRegistration.register(request).block());
        assertThat(commands).isEmpty(); assertThat(invitations.values().iterator().next().getRegistrationId()).isNull();
        verify(users, never()).signUp(any());
    }

    @Test
    void pendingRevocationBlocksIssueAndUseAndMarksTheListedCodeUnusable() {
        issue(1);
        when(revocations.pendingWithinGate(SPONSOR)).thenReturn(Mono.just(new InvitationRevocationCommands.Pending(true, clock.instant().plusSeconds(1))));
        var listing = service.list(SPONSOR, 1, 20).block();
        assertThat(listing.eligible()).isFalse(); assertThat(listing.unavailableReason()).contains("撤码任务");
        assertThat(listing.items().getFirst().state()).isEqualTo("REVOKING");
        fails(409, () -> issue(2)); fails(409, () -> registration.register(register(1)).block());
        verify(users, never()).signUp(any());
    }

    @Test
    void maintenanceCapturesAnAccountEventDurablyButDefersAllInvitationAndAuditWrites() {
        clock.now = Instant.now().minusSeconds(1); var invitation = issue(1); var tasks = taskService(); int auditBefore = events.size();
        var lease = maintenance.reserveTask("test-maintenance"); maintenance.begin("test-maintenance").block();
        try {
            tasks.captureAccountEvent(SPONSOR, InvitationRevocationCommand.Source.ACCOUNT_DISABLED, "observed-1", Instant.now()).block();
            assertThat(revocationTasks).hasSize(1);
            var id = revocationTasks.keySet().iterator().next();
            assertThat(tasks.process(id).block().state()).isEqualTo(InvitationRevocationCommand.State.PENDING);
            assertThat(invitations.get(invitation.id()).getRevokedAt()).isNull(); assertThat(events).hasSize(auditBefore);
        } finally { maintenance.finish("test-maintenance"); lease.close(); }
        String id = revocationTasks.keySet().iterator().next();
        assertThat(tasks.process(id).block().state()).isEqualTo(InvitationRevocationCommand.State.COMPLETED);
        assertThat(invitations.get(invitation.id()).getRevokedAt()).isNotNull();
    }

    @Test
    void manualCommandHasFixedCutoffAndCompletedReplayCannotRevokeNewCodes() {
        clock.now = Instant.now().minusSeconds(1); var first = issue(1); var tasks = taskService();
        var input = new InvitationRevocationCommands.Create(UUID.randomUUID().toString(), SPONSOR.username(), SPONSOR.createdAt(), "人工核对资格历史");
        var created = tasks.create(admin(), input).block();
        clock.now = created.cutoff().plusSeconds(1); var later = issue(2);
        var completed = tasks.process(created.id()).block();
        assertThat(completed.state()).isEqualTo(InvitationRevocationCommand.State.COMPLETED);
        assertThat(invitations.get(first.id()).getRevokedAt()).isNotNull(); assertThat(invitations.get(later.id()).getRevokedAt()).isNull();
        assertThat(tasks.create(admin(), input).block().state()).isEqualTo(InvitationRevocationCommand.State.COMPLETED);
        tasks.continueCommand(admin(), created.id()).block();
        assertThat(invitations.get(later.id()).getRevokedAt()).isNull();
    }

    @Test
    void failedTaskRetainsSafeStageReasonAndOnlyExplicitContinueCompletesAudit() {
        clock.now = Instant.now().minusSeconds(1); var first = issue(1); var tasks = taskService();
        var created = tasks.create(admin(), new InvitationRevocationCommands.Create(UUID.randomUUID().toString(), SPONSOR.username(),
            SPONSOR.createdAt(), "人工核对资格历史")).block();
        when(audit.append(any(AuditEvent.class))).thenAnswer(invocation -> {
            AuditEvent event = invocation.getArgument(0);
            return event.action().equals("REVOKE_ADMIN") ? Mono.error(new IllegalStateException("PRIVATE-CONTENT"))
                : Mono.fromRunnable(() -> events.add(event));
        });
        var failed = tasks.process(created.id()).block();
        assertThat(failed.state()).isEqualTo(InvitationRevocationCommand.State.FAILED);
        assertThat(failed.error()).contains("撤销邀请码").doesNotContain("PRIVATE-CONTENT"); assertThat(failed.canContinue()).isTrue();
        assertThat(tasks.process(created.id()).block().state()).isEqualTo(InvitationRevocationCommand.State.FAILED);
        when(audit.append(any(AuditEvent.class))).thenAnswer(invocation -> Mono.fromRunnable(() -> events.add(invocation.getArgument(0))));
        assertThat(tasks.continueCommand(admin(), created.id()).block().state()).isEqualTo(InvitationRevocationCommand.State.COMPLETED);
        assertThat(invitations.get(first.id()).getPendingAudit()).isNull();
    }

    @Test
    void restoredOldEventDoesNotCollideWithANewObservedTransition() {
        var tasks = taskService(); Instant cutoff = Instant.now();
        tasks.captureAccountEvent(SPONSOR, InvitationRevocationCommand.Source.ACCOUNT_DISABLED, "disabled:old-observation", cutoff).block();
        var old = revocationTasks.values().iterator().next(); old.archiveAfterRestore("恢复已令未用码失效");
        tasks.captureAccountEvent(SPONSOR, InvitationRevocationCommand.Source.ACCOUNT_DISABLED, "disabled:new-observation", cutoff.plusSeconds(1)).block();
        assertThat(revocationTasks).hasSize(2);
        assertThat(revocationTasks.values().stream().filter(value -> value.getState() == InvitationRevocationCommand.State.PENDING)).hasSize(1);
        tasks.captureAccountEvent(SPONSOR, InvitationRevocationCommand.Source.ACCOUNT_DISABLED, "disabled:new-observation", cutoff.plusSeconds(2)).block();
        assertThat(revocationTasks).hasSize(2);
        assertThat(revocationTasks.values().stream().filter(value -> value.getState() == InvitationRevocationCommand.State.PENDING).findFirst().orElseThrow()
            .getSpec().cutoff()).isEqualTo(cutoff.plusSeconds(1));
    }

    @Test
    void anAdmittedIssueCannotEscapeALaterDisableCutoffWhileItsWriteIsStillPending() {
        clock.now = Instant.now(); Instant admittedAt = clock.now; var tasks = taskService();
        var issuing = new InvitationService(client, operations, accounts, claims, audit, tasks, clock);
        var count = Sinks.<Long>one(); var counted = new AtomicBoolean();
        when(client.countBy(eq(RegistrationInvitation.class), any(ListOptions.class)))
            .thenReturn(count.asMono().doOnSubscribe(ignored -> counted.set(true)));
        var result = issuing.issue(SPONSOR, new InvitationModels.Issue(UUID.randomUUID().toString(), token(1))).toFuture();
        assertThat(counted).isTrue(); assertThat(result).isNotDone();
        Instant cutoff = Instant.now();
        tasks.captureAccountEvent(SPONSOR, InvitationRevocationCommand.Source.ACCOUNT_DISABLED, "observed-in-flight", cutoff).block();
        assertThat(revocationTasks).hasSize(1);
        clock.now = cutoff.plusSeconds(1); count.tryEmitValue(0L);
        var view = result.orTimeout(2, java.util.concurrent.TimeUnit.SECONDS).join();
        assertThat(view.createdAt()).isEqualTo(admittedAt); assertThat(view.state()).isEqualTo("REVOKING");
        assertThat(tasks.process(revocationTasks.keySet().iterator().next()).block().state()).isEqualTo(InvitationRevocationCommand.State.COMPLETED);
        assertThat(invitations.get(view.id()).getRevokedAt()).isNotNull();
    }

    @Test
    void unrelatedNativeAccountEventsCannotCreateTheFirstBusinessObjectInAnEmptyRestoreTarget() {
        when(client.countBy(eq(ProfileClaim.class), any(ListOptions.class))).thenReturn(Mono.just(0L));
        taskService().captureAccountEvent(SPONSOR, InvitationRevocationCommand.Source.ACCOUNT_DISABLED, "no-claims-or-codes", Instant.now()).block();
        assertThat(revocationTasks).isEmpty();
    }

    private InvitationRevocationCommands taskService() {
        var access = mock(AccessControl.class);
        when(access.actorFor(admin().username())).thenReturn(Mono.just(new AccessControl.Actor(admin().username(), false, true, true)));
        return new InvitationRevocationCommands(client, operations, maintenance, accounts, access, new InvitationRevocation(client, operations, audit), audit);
    }
    private static Account admin() { return new Account("administrator", Instant.parse("2026-01-01T00:00:00Z")); }
    private Mono<InvitationRevocationCommand> saveRevocation(InvitationRevocationCommand value) {
        return Mono.fromSupplier(() -> {
            var saved = copy(value, InvitationRevocationCommand.class);
            saved.getMetadata().setVersion(saved.getMetadata().getVersion() == null ? 1L : saved.getMetadata().getVersion() + 1);
            revocationTasks.put(saved.getMetadata().getName(), saved); return copy(saved, InvitationRevocationCommand.class);
        });
    }

    private InvitationModels.View issue(int seed) {
        return service.issue(SPONSOR, new InvitationModels.Issue(UUID.randomUUID().toString(), token(seed))).block();
    }
    private void allowCustomLimits() {
        when(claims.sponsorshipWithinGate(SPONSOR)).thenReturn(Mono.just(new ProfileClaimService.Sponsorship(true, true)));
    }
    private InvitationModels.Register registerWithToken(int seed, String token) {
        var request = register(seed);
        return new InvitationModels.Register(request.requestId(), token, request.callsign(), request.registration());
    }
    private InvitationModels.Register register(int seed) {
        var input = new InvitationSignUpData();
        input.setUsername("invitee" + seed); input.setDisplayName("Invitee " + seed);
        input.setEmail("invitee" + seed + "@example.invalid"); input.setPassword("ValidPassword123!");
        input.setConfirmPassword("ValidPassword123!"); input.setEmailCode("654321"); input.setAgreedToTerms(true);
        return new InvitationModels.Register(UUID.randomUUID().toString(), token(seed), "bg1test" + seed, input);
    }
    private void nativeRegistration(boolean failAfterCreation) {
        when(users.signUp(any())).thenAnswer(invocation -> Mono.defer(() -> {
            InvitationSignUpData input = invocation.getArgument(0);
            var value = user(input.getUsername());
            value.getSpec().setDisplayName(input.getDisplayName());
            return handler.preCreating(value).then(Mono.defer(() -> {
                registered.put(input.getUsername(), copy(value, User.class));
                return failAfterCreation ? Mono.error(new IllegalStateException("role creation failed")) : Mono.just(value);
            }));
        }));
    }
    private static User user(String username) {
        var user = new User(); user.setMetadata(RequestIdentity.metadata(username));
        user.getMetadata().setCreationTimestamp(Instant.parse("2026-11-24T02:00:00Z"));
        user.setSpec(new User.UserSpec());
        return user;
    }
    private Mono<RegistrationInvitation> saveInvitation(RegistrationInvitation value) {
        return Mono.fromSupplier(() -> {
            var saved = copy(value, RegistrationInvitation.class);
            saved.getMetadata().setVersion(saved.getMetadata().getVersion() == null ? 1L : saved.getMetadata().getVersion() + 1);
            invitations.put(saved.getMetadata().getName(), saved);
            return copy(saved, RegistrationInvitation.class);
        });
    }
    private Mono<InvitationRegistration> saveCommand(InvitationRegistration value) {
        return Mono.fromSupplier(() -> {
            var saved = copy(value, InvitationRegistration.class);
            saved.getMetadata().setVersion(saved.getMetadata().getVersion() == null ? 1L : saved.getMetadata().getVersion() + 1);
            commands.put(saved.getMetadata().getName(), saved);
            return copy(saved, InvitationRegistration.class);
        });
    }
    private static String token(int seed) {
        return String.format(Locale.ROOT, "BG%06d", seed);
    }
    private static InvitationModels.Revision revision(InvitationModels.View view) {
        return new InvitationModels.Revision(view.version(), view.businessRevision());
    }
    private static <T> T copy(T value, Class<T> type) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), type);
    }
    private static void fails(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-24T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
