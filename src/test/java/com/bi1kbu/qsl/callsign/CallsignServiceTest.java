package com.bi1kbu.qsl.callsign;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Queries;
import run.halo.app.infra.utils.JsonUtils;

class CallsignServiceTest {
    private static final Instant ACCOUNT_CREATED = Instant.parse("2026-10-01T00:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private CallsignOperations operations;
    private CallsignService service;
    private final AccessControl roles = mock(AccessControl.class);
    private final Map<String, CallsignInstance> instances = new HashMap<>();
    private final Map<String, Activity> activities = new HashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private final Actor alice = new Actor("alice", false, true, true);
    private final Actor bob = new Actor("bob", false, true, true);
    private final Actor admin = new Actor("administrator", true, false, true);

    @BeforeEach
    void storage() {
        when(client.fetch(eq(User.class), anyString())).thenAnswer(call -> {
            var user = new User();
            user.setMetadata(RequestIdentity.metadata(call.getArgument(1)));
            user.getMetadata().setCreationTimestamp(ACCOUNT_CREATED);
            user.setSpec(new User.UserSpec());
            return Mono.just(user);
        });
        when(roles.actorFor(anyString())).thenAnswer(call -> Mono.just(switch ((String) call.getArgument(0)) {
            case "alice" -> alice; case "bob" -> bob; default -> admin;
        }));
        restartAfterIndexRebuild();
        when(client.fetch(eq(CallsignInstance.class), anyString())).thenAnswer(invocation ->
            Mono.fromSupplier(() -> copy(instances.get(invocation.getArgument(1)))));
        when(client.fetch(eq(Activity.class), anyString())).thenAnswer(invocation ->
            Mono.fromSupplier(() -> copy(activities.get(invocation.getArgument(1)))));
        when(client.listAll(eq(CallsignInstance.class), any(ListOptions.class),
            any(Sort.class))).thenAnswer(invocation ->
                Flux.defer(() -> listedInstances(invocation.getArgument(1))));
        when(client.fetch(eq(CallsignGrant.class), anyString())).thenReturn(Mono.empty());
        when(client.listAll(eq(CallsignGrant.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        successfulCreates();
        successfulUpdates();
        successfulAudit();
    }

    @Test
    void sameRequestKeyForDifferentCallsignsRemainsIsolatedBetweenOwners() {
        var input = request("BI1KBU");
        var one = service.create(alice, input).block();
        var two = service.create(bob, new ApiModels.CreateInstance(input.requestId(), "BG4ABC")).block();
        assertThat(one.callsignId()).isNotEqualTo(two.callsignId());
        assertThat(one.defaultActivity().activityId()).isNotEqualTo(two.defaultActivity().activityId());
        assertThat(instances).hasSize(2);
        assertThat(activities).hasSize(2);
        assertThat(events).hasSize(4);
        assertThat(one.profile()).isEqualTo(CallsignProfile.empty());
        assertThat(one.auditPending()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"BI1KBU", "bi1kbu", " Bi1kbu "})
    void repeatedMainCallsignIsRejectedAcrossOwnersWithoutLeakingOwnership(String attempted) {
        var existing = service.create(alice, request("bi1kbu")).block();

        assertThatThrownBy(() -> service.create(bob, request(attempted)).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode().value()).isEqualTo(409);
                assertThat(error.getReason()).isEqualTo("主呼号已被其他实例使用，请使用不同的主呼号");
                assertThat(error.getMessage()).doesNotContain(existing.callsignId(), "alice");
            });

        assertThat(instances).hasSize(1);
        assertThat(activities).hasSize(1);
        assertThat(events).hasSize(2);
    }

    @Test
    void createStoresAndAuditsUppercaseAndAcceptsRetriesFromBeforeNormalization() {
        var input = request(" Bi1kbu ");
        var created = service.create(alice, input).block();
        var stored = instances.get(created.callsignId());
        assertThat(created.callsign()).isEqualTo("BI1KBU");
        assertThat(stored.getSpec().callsign()).isEqualTo("BI1KBU");
        assertThat(events.get(created.callsignId() + ":create").changes())
            .contains(new AuditEvent.Change("callsign", null, "BI1KBU"));

        assertThat(service.create(alice, new ApiModels.CreateInstance(input.requestId(), "bi1kbu")).block())
            .isEqualTo(created);
        stored.setCreationDigest(RequestIdentity.digest("Bi1kbu"));
        assertThat(service.create(alice, input).block()).isEqualTo(created);
        assertThat(instances).hasSize(1);
        assertThat(events).hasSize(2);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,true", "false,true"})
    void incompleteAndBlockedInstancesStillReserveTheirMainCallsign(boolean ready, boolean blocked) {
        var existing = service.create(alice, request("BI1KBU")).block();
        var stored = instances.get(existing.callsignId());
        var spec = stored.getSpec();
        stored.setSpec(new CallsignInstance.Spec(spec.callsign(), spec.ownerUsername(), spec.defaultActivityId(),
            ready, blocked, spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(),
            spec.ownerAccountCreatedAt(), spec.grantGeneration()));

        assertStatus(409, () -> service.create(bob, request("bi1kbu")).block());

        assertThat(instances).hasSize(1);
        assertThat(activities).hasSize(1);
        assertThat(events).hasSize(2);
    }

    @Test
    void editingToAnotherInstancesCallsignLeavesProfileAndAuditUnchanged() {
        service.create(alice, request("BI1KBU")).block();
        var other = service.create(bob, request("BG4ABC")).block();
        String before = JsonUtils.objectToJson(instances.get(other.callsignId()));

        assertStatus(409, () -> service.editProfile(bob, other.callsignId(),
            edit(other.version(), " bi1kbu ", contact())).block());

        assertThat(JsonUtils.objectToJson(instances.get(other.callsignId()))).isEqualTo(before);
        assertThat(events).hasSize(4);
        var edited = service.editProfile(bob, other.callsignId(),
            edit(other.version(), "bg4abc", contact())).block();
        assertThat(edited.callsign()).isEqualTo("BG4ABC");
        assertThat(edited.profile()).isEqualTo(contact());
    }

    @Test
    void originalCreateReplayStillWorksAfterRenameAndReallocationOfOldCallsign() {
        var input = request("BI1KBU");
        var original = service.create(alice, input).block();
        var renamed = service.editProfile(alice, original.callsignId(),
            edit(original.version(), "BG4ABC", contact())).block();
        service.create(bob, request("BI1KBU")).block();

        assertThat(service.create(alice, input).block()).isEqualTo(renamed);
        assertThat(instances).hasSize(2);
        assertThat(events).hasSize(5);
    }

    @Test
    void overlappingCreatesCannotBothClaimTheSameMainCallsign() {
        var firstWrite = reactor.core.publisher.Sinks.<Void>one();
        when(client.create(any(CallsignInstance.class))).thenAnswer(invocation -> {
            CallsignInstance value = invocation.getArgument(0);
            return firstWrite.asMono().then(Mono.fromSupplier(() -> persist(value, true)));
        });
        var first = service.create(alice, request("BI1KBU")).toFuture();
        var second = service.create(bob, request("bi1kbu")).toFuture();
        assertThat(first).isNotDone();
        assertThat(second).isNotDone();

        firstWrite.tryEmitEmpty();

        assertThat(first.join().callsign()).isEqualTo("BI1KBU");
        assertThatThrownBy(second::join).hasCauseInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error.getCause()).getStatusCode().value())
                .isEqualTo(409));
        assertThat(instances).hasSize(1);
        assertThat(activities).hasSize(1);
        assertThat(events).hasSize(2);
    }

    @Test
    void failedUniquenessLookupDoesNotCreateOrChangeAnInstance() {
        var original = service.create(alice, request("BI1KBU")).block();
        String before = JsonUtils.objectToJson(instances.get(original.callsignId()));
        var failure = new IllegalStateException("instance lookup unavailable");
        when(client.listAll(eq(CallsignInstance.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(failure));

        assertThatThrownBy(() -> service.create(bob, request("BG4ABC")).block()).isSameAs(failure);
        assertThatThrownBy(() -> service.editProfile(alice, original.callsignId(),
            edit(original.version(), "BG4ABC", contact())).block()).isSameAs(failure);

        assertThat(JsonUtils.objectToJson(instances.get(original.callsignId()))).isEqualTo(before);
        assertThat(instances).hasSize(1);
        assertThat(activities).hasSize(1);
        assertThat(events).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"all", " ALL "})
    void reservedAllPathCannotBeCreatedOrAssignedToAnExistingInstance(String callsign) {
        assertStatus(400, () -> service.create(alice, request(callsign)).block());
        assertThat(instances).isEmpty();
        var original = service.create(alice, request("BI1KBU")).block();
        assertStatus(400, () -> service.editProfile(alice, original.callsignId(),
            edit(original.version(), callsign, contact())).block());
        assertThat(service.get(alice, original.callsignId()).block()).isEqualTo(original);
        assertThat(events).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void creationRecordsCurrentSuperuserFactAndReplayNeverRewritesIt(boolean wasSuperuser) {
        var current = new Actor("alice", wasSuperuser, true, true);
        when(roles.actorFor("alice")).thenReturn(Mono.just(current));
        var input = request("BI1KBU");
        // The incoming actor deliberately disagrees with the live role lookup.
        var stale = new Actor("alice", !wasSuperuser, true, true);
        var original = service.create(stale, input).block();
        assertThat(instances.get(original.callsignId()).getCreatedBySuperuser()).isEqualTo(wasSuperuser);
        when(roles.actorFor("alice")).thenReturn(Mono.just(new Actor("alice", !wasSuperuser, true, true)));

        service.create(stale, input).block();

        assertThat(instances.get(original.callsignId()).getCreatedBySuperuser()).isEqualTo(wasSuperuser);
        assertThat(events).hasSize(2);
    }

    @Test
    void retryOfAnExistingInstanceDoesNotGuessItsUnknownCreationRole() {
        var input = request("BI1KBU");
        var original = service.create(alice, input).block();
        instances.get(original.callsignId()).setCreatedBySuperuser(null);
        when(roles.actorFor("alice")).thenReturn(Mono.just(new Actor("alice", true, true, true)));

        service.create(alice, input).block();

        assertThat(instances.get(original.callsignId()).getCreatedBySuperuser()).isNull();
        assertThat(events).hasSize(2);
    }

    @Test
    void repeatCreationKeepsOneDefaultActivityAndTwoOriginalEvents() {
        var input = request("BI1KBU");
        var original = service.create(alice, input).block();
        assertThat(service.create(alice, input).block()).isEqualTo(original);
        assertThat(instances).hasSize(1);
        assertThat(activities).hasSize(1);
        assertThat(events).hasSize(2);
        var creation = events.get(original.callsignId() + ":create");
        assertThat(creation.actor()).isEqualTo("alice");
        assertThat(creation.occurredAt()).isEqualTo(original.createdAt());
        assertThat(creation.changes()).containsExactly(
            new AuditEvent.Change("callsign", null, "BI1KBU"),
            new AuditEvent.Change("ownerUsername", null, "alice"),
            new AuditEvent.Change("defaultActivityId", null, original.defaultActivity().activityId()));
        var activity = events.get(original.defaultActivity().activityId() + ":create");
        assertThat(activity.actor()).isEqualTo(creation.actor());
        assertThat(activity.occurredAt()).isEqualTo(creation.occurredAt());
        assertThat(activity.resource()).isEqualTo("Activity");
        assertThat(activity.action()).isEqualTo("CREATE");
        assertStatus(409, () -> service.create(alice,
            new ApiModels.CreateInstance(input.requestId(), "BG4ABC")).block());
    }

    @Test
    void missingOwnerAccountIdentityRequiresExplicitGrantWithoutRestoringImplicitRights() {
        var original = service.create(alice, request("BI1KBU")).block();
        var stored = instances.get(original.callsignId());
        var spec = stored.getSpec();
        stored.setSpec(new CallsignInstance.Spec(spec.callsign(), spec.ownerUsername(), spec.defaultActivityId(),
            spec.ready(), spec.blocked(), spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(),
            null, spec.grantGeneration()));
        assertStatus(403, () -> service.get(alice, original.callsignId()).block());
        assertStatus(403, () -> service.requireGrantManager(alice, original.callsignId()).block());
        assertStatus(403, () -> service.requireAuditAccess(alice, original.callsignId()).block());
        assertThat(service.list(alice).block().items()).isEmpty();
        grantAliceReadAccess(stored);
        var shared = service.get(alice, original.callsignId()).block();
        assertThat(shared.callsignId()).isEqualTo(original.callsignId());
        assertThat(shared.permissions().p01Operate()).isFalse();
        assertThat(shared.permissions().manageGrants()).isFalse();
        assertThat(shared.permissions().readAudit()).isFalse();
        assertStatus(403, () -> service.requireGrantManager(alice, original.callsignId()).block());
        assertStatus(403, () -> service.requireAuditAccess(alice, original.callsignId()).block());
        assertThat(instances.get(original.callsignId()).getSpec().ownerAccountCreatedAt()).isNull();
        assertThat(events).hasSize(2);
    }

    @Test
    void recreatedAccountWithSameUsernameDoesNotInheritImplicitOwnership() {
        var original = service.create(alice, request("BI1KBU")).block();
        var recreated = new User();
        recreated.setMetadata(RequestIdentity.metadata("alice"));
        recreated.getMetadata().setCreationTimestamp(ACCOUNT_CREATED.plusSeconds(3600));
        recreated.setSpec(new User.UserSpec());
        when(client.fetch(User.class, "alice")).thenReturn(Mono.just(recreated));
        assertStatus(403, () -> service.get(alice, original.callsignId()).block());
        assertStatus(403, () -> service.requireGrantManager(alice, original.callsignId()).block());
        assertStatus(403, () -> service.requireAuditAccess(alice, original.callsignId()).block());
        assertStatus(403, () -> service.editProfile(alice, original.callsignId(),
            edit(original.version(), "BG4ABC", contact())).block());
        assertThat(service.list(alice).block().items()).isEmpty();
        assertThat(service.get(admin, original.callsignId()).block()).isEqualTo(original);
        assertThat(instances.get(original.callsignId()).getSpec().ownerAccountCreatedAt()).isEqualTo(ACCOUNT_CREATED);
        assertThat(events).hasSize(2);
    }

    @Test
    void originalCreationReplayAfterReassignmentCannotRestoreFormerOwnerOrRewriteCreationFacts() {
        var input = request("BI1KBU");
        var original = service.create(alice, input).block();
        var originalEvents = new LinkedHashMap<>(events);
        var stored = instances.get(original.callsignId());
        var spec = stored.getSpec();
        stored.setSpec(new CallsignInstance.Spec(spec.callsign(), "bob", spec.defaultActivityId(),
            spec.ready(), spec.blocked(), spec.createdBy(), spec.createdAt(), "administrator", spec.updatedAt().plusSeconds(1),
            ACCOUNT_CREATED, spec.grantGeneration() + 1));
        var assignedSpec = stored.getSpec();
        assertStatus(403, () -> service.create(alice, input).block());
        assertThat(instances.get(original.callsignId()).getSpec()).isEqualTo(assignedSpec);
        grantAliceReadAccess(stored);
        var replay = service.create(alice, input).block();
        assertThat(replay.ownerUsername()).isEqualTo("bob");
        assertThat(replay.createdAt()).isEqualTo(original.createdAt());
        assertThat(replay.defaultActivity()).isEqualTo(original.defaultActivity());
        assertThat(replay.permissions().manageGrants()).isFalse();
        assertThat(replay.permissions().readAudit()).isFalse();
        assertThat(instances.get(original.callsignId()).getSpec()).isEqualTo(assignedSpec);
        assertThat(instances.get(original.callsignId()).getSpec().createdBy()).isEqualTo("alice");
        assertThat(instances).hasSize(1);
        assertThat(activities).hasSize(1);
        assertThat(events).isEqualTo(originalEvents);
    }

    private AuditEvent lastEvent(String objectId, String action) {
        return events.values().stream().filter(event -> event.objectId().equals(objectId)
            && event.action().equals(action)).toList().getLast();
    }

    private void grantAliceReadAccess(CallsignInstance instance) {
        var spec = instance.getSpec();
        var grant = new CallsignGrant();
        String id = instance.getMetadata().getName();
        grant.setMetadata(RequestIdentity.metadata(CallsignGrant.name(id, "alice")));
        grant.setSpec(new CallsignGrant.Spec(id, "alice", ACCOUNT_CREATED, alice.sharedRoleRevision(), true,
            CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.READ,
            "administrator", spec.createdAt(), "administrator", spec.createdAt(), spec.grantGeneration()));
        when(client.fetch(CallsignGrant.class, grant.getMetadata().getName())).thenReturn(Mono.just(grant));
    }

    @Test
    void profileCorrectionPreservesIdentityAndOriginalCreateReplaysCurrentValues() {
        var input = request("BI1KBU");
        var original = service.create(alice, input).block();
        var profile = contact();
        var edited = service.editProfile(admin, original.callsignId(),
            edit(original.version(), "BG4ABC", profile)).block();
        assertThat(edited.callsign()).isEqualTo("BG4ABC");
        assertThat(edited.profile()).isEqualTo(profile);
        assertThat(edited.callsignId()).isEqualTo(original.callsignId());
        assertThat(edited.defaultActivity()).isEqualTo(original.defaultActivity());
        assertThat(edited.ownerUsername()).isEqualTo("alice");
        assertThat(edited.createdAt()).isEqualTo(original.createdAt());
        assertThat(edited.updatedBy()).isEqualTo(admin.username());
        assertThat(instances.get(edited.callsignId()).getSpec().createdBy()).isEqualTo("alice");
        assertThat(service.create(alice, input).block()).isEqualTo(edited);
        assertStatus(409, () -> service.create(alice,
            new ApiModels.CreateInstance(input.requestId(), "BG4ABC")).block());
        var event = lastEvent(original.callsignId(), "MANUAL_UPDATE");
        assertThat(event.actor()).isEqualTo(admin.username());
        assertThat(event.occurredAt()).isEqualTo(edited.updatedAt());
        assertThat(event.changes()).containsExactly(
            new AuditEvent.Change("callsign", "BI1KBU", "BG4ABC"),
            new AuditEvent.Change("grid", null, profile.grid()),
            new AuditEvent.Change("addressLine1", null, profile.addressLine1()),
            new AuditEvent.Change("addressLine2", null, profile.addressLine2()),
            new AuditEvent.Change("recipient", null, profile.recipient()),
            new AuditEvent.Change("postalCode", null, profile.postalCode()),
            new AuditEvent.Change("country", null, profile.country()),
            new AuditEvent.Change("phone", null, profile.phone()),
            new AuditEvent.Change("email", null, profile.email()),
            new AuditEvent.Change("addressLine1En", null, profile.addressLine1En()),
            new AuditEvent.Change("addressLine2En", null, profile.addressLine2En()),
            new AuditEvent.Change("recipientEn", null, profile.recipientEn()),
            new AuditEvent.Change("postalCodeEn", null, profile.postalCodeEn()),
            new AuditEvent.Change("countryEn", null, profile.countryEn()),
            new AuditEvent.Change("phoneEn", null, profile.phoneEn()),
            new AuditEvent.Change("emailEn", null, profile.emailEn()));
        assertThat(events).hasSize(3);
    }

    @Test
    void optionalProfileValuesCanBeClearedWithoutInventingDefaults() {
        var original = service.create(alice, request("BI1KBU")).block();
        var populated = service.editProfile(alice, original.callsignId(),
            edit(original.version(), "BI1KBU", contact())).block();
        var empty = service.editProfile(alice, original.callsignId(),
            edit(populated.version(), "BI1KBU", CallsignProfile.empty())).block();
        assertThat(empty.profile()).isEqualTo(CallsignProfile.empty());
        assertThat(empty.createdAt()).isEqualTo(original.createdAt());
        assertThat(lastEvent(empty.callsignId(), "MANUAL_UPDATE").changes())
            .hasSize(15).allSatisfy(change -> {
                assertThat(change.before()).isNotNull();
                assertThat(change.after()).isNull();
            });
    }

    @Test
    void correctingEnglishContactLeavesChineseContactAndItsAuditFieldsUnchanged() {
        var original = service.create(alice, request("BI1KBU")).block();
        var before = contact();
        var populated = service.editProfile(alice, original.callsignId(),
            edit(original.version(), "BI1KBU", before)).block();
        var corrected = new CallsignProfile(before.grid(), before.addressLine1(), before.addressLine2(), before.recipient(),
            before.postalCode(), before.country(), before.phone(), before.email(),
            before.addressLine1En(), "Corrected Address", "Recipient B", null, null, null, "new@example.invalid");
        var result = service.editProfile(alice, original.callsignId(),
            edit(populated.version(), "BI1KBU", corrected)).block();

        assertThat(result.profile()).isEqualTo(corrected);
        assertThat(lastEvent(original.callsignId(), "MANUAL_UPDATE").changes()).containsExactly(
            new AuditEvent.Change("addressLine2En", before.addressLine2En(), corrected.addressLine2En()),
            new AuditEvent.Change("recipientEn", before.recipientEn(), corrected.recipientEn()),
            new AuditEvent.Change("postalCodeEn", before.postalCodeEn(), null),
            new AuditEvent.Change("countryEn", before.countryEn(), null),
            new AuditEvent.Change("phoneEn", before.phoneEn(), null),
            new AuditEvent.Change("emailEn", before.emailEn(), corrected.emailEn()));
    }

    @Test
    void noChangeReadsAndCompletedRetryDoNotWriteOrRecordAudit() {
        var original = service.create(alice, request("BI1KBU")).block();
        assertThat(service.editProfile(admin, original.callsignId(),
            edit(original.version(), " BI1KBU ", CallsignProfile.empty())).block()).isEqualTo(original);
        assertThat(service.get(admin, original.callsignId()).block()).isEqualTo(original);
        assertThat(service.retryAudit(admin, original.callsignId()).block()).isEqualTo(original);
        assertThat(events).hasSize(2);
    }

    @Test
    void invalidProfileAndVersionCannotMutateStoredRecord() {
        var original = service.create(alice, request("BI1KBU")).block();
        for (Long version : new Long[] {null, -1L}) {
            assertStatus(400, () -> service.editProfile(alice, original.callsignId(),
                edit(version, "BG4ABC", contact())).block());
        }
        assertStatus(409, () -> service.editProfile(alice, original.callsignId(),
            edit(original.version() - 1, "BG4ABC", contact())).block());
        for (String callsign : new String[] {null, " ", "BI1KBU/P"}) {
            assertStatus(400, () -> service.editProfile(alice, original.callsignId(),
                edit(original.version(), callsign, contact())).block());
        }
        var invalid = new CallsignProfile("ZZ99", null, null, null, null, null, null, "invalid", null, null, null, null, null, null, null);
        assertStatus(400, () -> service.editProfile(alice, original.callsignId(),
            edit(original.version(), "BG4ABC", invalid)).block());
        assertThat(service.get(alice, original.callsignId()).block()).isEqualTo(original);
        assertThat(events).hasSize(2);
    }

    @Test
    void otherOwnerAndBlockedOwnerCannotReadEditOrRetryButSuperuserCan() {
        var original = service.create(alice, request("BI1KBU")).block();
        var id = original.callsignId();
        assertStatus(403, () -> service.get(bob, id).block());
        assertStatus(403, () -> service.editProfile(bob, id, edit(original.version(), "BG4ABC", contact())).block());
        assertStatus(403, () -> service.retryAudit(bob, id).block());
        var stored = copy(instances.get(id));
        var spec = stored.getSpec();
        stored.setSpec(new CallsignInstance.Spec(spec.callsign(), spec.ownerUsername(), spec.defaultActivityId(),
            true, true, spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(), spec.ownerAccountCreatedAt(), spec.grantGeneration()));
        instances.put(id, copy(stored));
        assertStatus(403, () -> service.get(alice, id).block());
        assertStatus(403, () -> service.editProfile(alice, id, edit(original.version(), "BG4ABC", contact())).block());
        assertStatus(403, () -> service.retryAudit(alice, id).block());
        var readOnly = service.get(admin, id).block();
        assertThat(readOnly.blocked()).isTrue();
        assertThat(readOnly.profile()).isEqualTo(original.profile());
        assertThat(readOnly.permissions().readAudit()).isTrue();
        assertThat(readOnly.permissions().viewDeletedCards()).isTrue();
        assertThat(readOnly.permissions().manageGrants()).isFalse();
        assertThat(readOnly.permissions().readReceiptLink()).isFalse();
        for (var node : PermissionNode.values()) {
            assertStatus(403, () -> service.requireOperation(admin, id, node).block());
            assertStatus(403, () -> service.requireManagement(admin, id, node).block());
            assertThat(service.requireAuditRecovery(admin, id, node).block()).isNotNull();
        }
        assertStatus(403, () -> service.editProfile(admin, id, edit(original.version(), "BG4ABC", contact())).block());
        assertStatus(403, () -> service.requireGrantManager(admin, id).block());
        assertThat(service.requireGrantRead(admin, id).block()).isNotNull();
        assertThat(service.retryAudit(admin, id).block()).isEqualTo(readOnly);
        assertThat(instances.get(id).getSpec().blocked()).isTrue();
    }

    @Test
    void blockedInstanceRetainsOnlyExistingCardContextAndCurrentAuthorization() {
        var original = service.create(alice, request("BI1KBU")).block();
        String id = original.callsignId();
        var stored = instances.get(id);
        var spec = stored.getSpec();
        stored.setSpec(new CallsignInstance.Spec(spec.callsign(), spec.ownerUsername(), spec.defaultActivityId(),
            true, true, spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(),
            spec.ownerAccountCreatedAt(), spec.grantGeneration()));
        var context = service.cardContext(alice, id).block();
        assertThat(context.blocked()).isTrue();
        assertThat(context.permissions().canContinueCards()).isTrue();
        assertThat(context.permissions().canManageExistingCards()).isTrue();
        assertThat(context.permissions().p03Operate()).isFalse();
        assertThat(context.permissions().p02Operate()).isFalse();
        assertThat(service.requireCardContinuation(alice, id).block()).isNotNull();
        assertThat(service.requireCardManagement(alice, id).block()).isNotNull();
        assertThat(service.requireCardAuditRecovery(alice, id).block()).isNotNull();
        assertThat(service.listCardInstances(alice).block().items()).extracting(ApiModels.Instance::callsignId)
            .containsExactly(id);
        assertStatus(403, () -> service.get(alice, id).block());
        assertStatus(403, () -> service.requireOperation(alice, id, PermissionNode.P03).block());
        assertStatus(403, () -> service.cardContext(bob, id).block());
        when(roles.actorFor("alice")).thenReturn(Mono.just(new Actor("alice", false, false, false)));
        assertStatus(403, () -> service.requireCardContinuation(alice, id).block());
        assertStatus(403, () -> service.cardContext(alice, id).block());
    }

    @Test
    void wholeParcelAuthorityUsesCurrentRoleRatherThanQueuedActor() {
        assertThat(service.requireParcelAdministrator(admin).block()).isEqualTo(admin);
        when(roles.actorFor(admin.username())).thenReturn(Mono.just(new Actor(admin.username(), false, true, true)));
        assertStatus(403, () -> service.requireParcelAdministrator(admin).block());
    }

    @Test
    void missingOrForeignDefaultActivityIsReportedInsteadOfFabricated() {
        var original = service.create(alice, request("BI1KBU")).block();
        String activityId = original.defaultActivity().activityId();
        var activity = activities.remove(activityId);
        assertStatus(409, () -> service.get(alice, original.callsignId()).block());
        var spec = activity.getSpec();
        activity.setSpec(new Activity.Spec("another-instance", spec.name(), true,
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        activities.put(activityId, copy(activity));
        assertStatus(409, () -> service.get(alice, original.callsignId()).block());
        assertStatus(404, () -> service.get(alice, "missing").block());
        assertThat(events).hasSize(2);
    }

    @Test
    void actualCasConflictReturns409WithoutPausingLaterEdits() {
        var original = service.create(alice, request("BI1KBU")).block();
        var replacement = edit(original.version(), "BG4ABC", contact());
        when(client.update(any(CallsignInstance.class)))
            .thenReturn(Mono.error(new OptimisticLockingFailureException("concurrent write")));
        assertStatus(409, () -> service.editProfile(alice, original.callsignId(), replacement).block());
        assertThat(service.get(alice, original.callsignId()).block()).isEqualTo(original);
        successfulUpdates();
        assertThat(service.editProfile(alice, original.callsignId(), replacement).block().callsign()).isEqualTo("BG4ABC");
        assertThat(events).hasSize(3);
    }

    @Test
    void duplicateStorageCreateIsAConflictAndDoesNotPauseNewRequests() {
        when(client.create(any(CallsignInstance.class))).thenReturn(Mono.error(new DuplicateKeyException("race")));
        assertStatus(409, () -> service.create(alice, request("BI1KBU")).block());
        assertThat(instances).isEmpty();
        successfulCreates();
        assertThat(service.create(alice, request("BI1KBU")).block().auditPending()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"CallsignInstance", "Activity"})
    void creationAuditFailureResumesDefaultActivityWithOriginalEvents(String failedResource) {
        var input = request("BI1KBU");
        when(audit.append(any(AuditEvent.class))).thenAnswer(invocation -> Mono.fromRunnable(() -> {
            AuditEvent event = invocation.getArgument(0);
            if (event.resource().equals(failedResource)) throw new IllegalStateException("audit offline");
            append(event);
        }));
        assertStatus(503, () -> service.create(alice, input).block());
        String id = instanceId(input);
        var partial = copy(instances.get(id));
        var activity = copy(activities.get(partial.getSpec().defaultActivityId()));
        assertThat(partial.getSpec().ready()).isFalse();
        assertThat(activity.getPendingAudit()).isNotNull();
        assertStatus(409, () -> service.requireAccessible(alice, id).block());
        assertStatus(409, () -> service.retryAudit(admin, id).block());
        var originalActivityEvent = activity.getPendingAudit();
        successfulAudit();
        var recovered = service.create(alice, input).block();
        assertThat(recovered.callsignId()).isEqualTo(id);
        assertThat(recovered.createdAt()).isEqualTo(partial.getSpec().createdAt());
        assertThat(recovered.updatedBy()).isEqualTo("alice");
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.get(originalActivityEvent.id())).isEqualTo(originalActivityEvent);
        assertThat(events.values()).allSatisfy(event -> assertThat(event.actor()).isEqualTo("alice"));
        assertThat(service.create(alice, input).block()).isEqualTo(recovered);
        assertThat(instances).hasSize(1);
        assertThat(activities).hasSize(1);
        assertThat(events).hasSize(2);
    }

    @ParameterizedTest
    @CsvSource({"instance,false", "instance,true", "activity,false", "activity,true"})
    void uncertainCreationPausesIndexesUntilRebuildAndOriginalRequestRecovers(String target, boolean afterCommit) {
        var input = request("BI1KBU");
        if (target.equals("instance")) {
            when(client.create(any(CallsignInstance.class))).thenAnswer(invocation -> Mono.defer(() -> {
                if (afterCommit) persist(invocation.getArgument(0), true);
                return Mono.error(new IllegalStateException("instance write outcome unknown"));
            }));
        } else {
            when(client.create(any(Activity.class))).thenAnswer(invocation -> Mono.defer(() -> {
                if (afterCommit) persistActivity(invocation.getArgument(0), true);
                return Mono.error(new IllegalStateException("activity write outcome unknown"));
            }));
        }
        assertStatus(503, () -> service.create(alice, input).block());
        assertStatus(503, () -> service.create(alice, input).block());
        assertStatus(503, () -> service.list(alice).block());
        assertThat(events).isEmpty();
        assertThat(instances).hasSize(target.equals("activity") || afterCommit ? 1 : 0);
        assertThat(activities).hasSize(target.equals("activity") && afterCommit ? 1 : 0);
        Instant originalTime = instances.isEmpty() ? null : instances.get(instanceId(input)).getSpec().createdAt();
        successfulCreates();
        restartAfterIndexRebuild();
        var recovered = service.create(alice, input).block();
        if (originalTime != null) assertThat(recovered.createdAt()).isEqualTo(originalTime);
        assertThat(recovered.auditPending()).isFalse();
        assertThat(instances).hasSize(1);
        assertThat(activities).hasSize(1);
        assertThat(events).hasSize(2);
    }

    @ParameterizedTest
    @CsvSource({"instance,false", "instance,true", "activity,false", "activity,true"})
    void lostCreationAuditAcknowledgementRecoversWithoutDuplicatingEvents(String target, boolean afterCommit) {
        var failOnce = new AtomicBoolean(true);
        if (target.equals("instance")) {
            when(client.update(any(CallsignInstance.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
                CallsignInstance value = invocation.getArgument(0);
                if (!value.getSpec().ready() && value.getPendingAudit() == null && failOnce.getAndSet(false)) {
                    if (afterCommit) persist(value, false);
                    throw new IllegalStateException("instance ack unknown");
                }
                return persist(value, false);
            }));
        } else {
            when(client.update(any(Activity.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
                Activity value = invocation.getArgument(0);
                if (value.getPendingAudit() == null && failOnce.getAndSet(false)) {
                    if (afterCommit) persistActivity(value, false);
                    throw new IllegalStateException("activity ack unknown");
                }
                return persistActivity(value, false);
            }));
        }
        var input = request("BI1KBU");
        assertStatus(503, () -> service.create(alice, input).block());
        assertStatus(503, () -> service.create(alice, input).block());
        var original = copy(instances.get(instanceId(input)));
        var preservedEvents = new LinkedHashMap<>(events);
        assertThat(original.getSpec().ready()).isFalse();
        restartAfterIndexRebuild();
        var recovered = service.create(alice, input).block();
        assertThat(recovered.createdAt()).isEqualTo(original.getSpec().createdAt());
        assertThat(recovered.updatedBy()).isEqualTo(original.getSpec().updatedBy());
        assertThat(events).containsAllEntriesOf(preservedEvents).hasSize(2);
        assertThat(activities).hasSize(1);
        assertThat(activities.get(recovered.defaultActivity().activityId()).getPendingAudit()).isNull();
        assertThat(service.create(alice, input).block()).isEqualTo(recovered);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void finalReadyWriteUnknownIsNotSuccessAndRecoveryDoesNotRecreateAnything(boolean afterCommit) {
        var failOnce = new AtomicBoolean(true);
        when(client.update(any(CallsignInstance.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            CallsignInstance value = invocation.getArgument(0);
            if (value.getSpec().ready() && failOnce.getAndSet(false)) {
                if (afterCommit) persist(value, false);
                throw new IllegalStateException("final ready unknown");
            }
            return persist(value, false);
        }));
        var input = request("BI1KBU");
        assertStatus(503, () -> service.create(alice, input).block());
        var before = copy(instances.get(instanceId(input)));
        assertThat(before.getSpec().ready()).isEqualTo(afterCommit);
        assertThat(events).hasSize(2);
        assertStatus(503, () -> service.create(alice, input).block());
        restartAfterIndexRebuild();
        var recovered = service.create(alice, input).block();
        assertThat(recovered.createdAt()).isEqualTo(before.getSpec().createdAt());
        assertThat(activities).hasSize(1);
        assertThat(events).hasSize(2);
    }

    @Test
    void pendingProfileEditIsDiscoverableAndCannotBeOverwrittenOrReattributed() {
        var input = request("BI1KBU");
        var original = service.create(alice, input).block();
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        assertStatus(503, () -> service.editProfile(admin, original.callsignId(),
            edit(original.version(), "BG4ABC", contact())).block());
        var pendingView = service.get(alice, original.callsignId()).block();
        var pending = instances.get(original.callsignId()).getPendingAudit();
        assertThat(pendingView.auditPending()).isTrue();
        assertThat(pendingView.callsign()).isEqualTo("BG4ABC");
        assertThat(service.create(alice, input).block()).isEqualTo(pendingView);
        assertStatus(409, () -> service.editProfile(alice, original.callsignId(),
            edit(pendingView.version(), "BI1KBU", CallsignProfile.empty())).block());
        successfulAudit();
        var recovered = service.retryAudit(alice, original.callsignId()).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.profile()).isEqualTo(pendingView.profile());
        assertThat(recovered.updatedBy()).isEqualTo(admin.username());
        assertThat(recovered.updatedAt()).isEqualTo(pendingView.updatedAt());
        assertThat(recovered.createdAt()).isEqualTo(original.createdAt());
        assertThat(events.get(pending.id())).isEqualTo(pending);
        assertThat(service.retryAudit(alice, original.callsignId()).block()).isEqualTo(recovered);
        assertThat(events).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unknownProfileCommitPreservesDurableStateAndRequiresIndexRecovery(boolean afterCommit) {
        var input = request("BI1KBU");
        var original = service.create(alice, input).block();
        when(client.update(any(CallsignInstance.class))).thenAnswer(invocation -> Mono.defer(() -> {
            if (afterCommit) persist(invocation.getArgument(0), false);
            return Mono.error(new IllegalStateException("profile commit unknown"));
        }));
        var change = edit(original.version(), "BG4ABC", contact());
        assertStatus(503, () -> service.editProfile(admin, original.callsignId(), change).block());
        var current = service.get(alice, original.callsignId()).block();
        assertThat(current.auditPending()).isEqualTo(afterCommit);
        assertThat(current.callsign()).isEqualTo(afterCommit ? "BG4ABC" : "BI1KBU");
        assertStatus(503, () -> service.retryAudit(alice, original.callsignId()).block());
        assertStatus(503, () -> service.list(alice).block());
        successfulUpdates();
        restartAfterIndexRebuild();
        var recovered = afterCommit ? service.retryAudit(alice, original.callsignId()).block()
            : service.editProfile(admin, original.callsignId(), change).block();
        assertThat(recovered.callsign()).isEqualTo("BG4ABC");
        assertThat(recovered.updatedBy()).isEqualTo(admin.username());
        if (afterCommit) assertThat(recovered.updatedAt()).isEqualTo(current.updatedAt());
        assertThat(recovered.createdAt()).isEqualTo(original.createdAt());
        assertThat(service.create(alice, input).block()).isEqualTo(recovered);
        assertThat(events).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lostProfileAuditAcknowledgementRecoversOnceWithOriginalActorAndTime(boolean afterCommit) {
        var original = service.create(alice, request("BI1KBU")).block();
        var failOnce = new AtomicBoolean(true);
        when(client.update(any(CallsignInstance.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            CallsignInstance value = invocation.getArgument(0);
            if (value.getPendingAudit() == null && failOnce.getAndSet(false)) {
                if (afterCommit) persist(value, false);
                throw new IllegalStateException("profile ack unknown");
            }
            return persist(value, false);
        }));
        assertStatus(503, () -> service.editProfile(admin, original.callsignId(),
            edit(original.version(), "BG4ABC", contact())).block());
        var before = service.get(alice, original.callsignId()).block();
        assertThat(before.auditPending()).isEqualTo(!afterCommit);
        var originalEvents = new LinkedHashMap<>(events);
        assertStatus(503, () -> service.retryAudit(alice, original.callsignId()).block());
        restartAfterIndexRebuild();
        var recovered = service.retryAudit(alice, original.callsignId()).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.updatedBy()).isEqualTo(admin.username());
        assertThat(recovered.updatedAt()).isEqualTo(before.updatedAt());
        assertThat(events).isEqualTo(originalEvents).hasSize(3);
        assertThat(service.retryAudit(alice, original.callsignId()).block()).isEqualTo(recovered);
    }


    @Test
    void legacyFirstActualEditCapturesCreationDigestWithoutInventingOldCreationEvents() {
        var input = request("BI1KBU/P");
        var id = instanceId(input);
        Instant created = Instant.parse("2026-10-18T01:00:00Z");
        seedLegacy(id, "BI1KBU/P", created);
        var unchanged = service.create(alice, input).block();
        assertThat(unchanged.version()).isEqualTo(7L);
        assertThat(instances.get(id).getCreationDigest()).isNull();
        assertThat(events).isEmpty();
        var edited = service.editProfile(admin, id, edit(7L, "BG4ABC", contact())).block();
        assertThat(instances.get(id).getCreationDigest()).isEqualTo(RequestIdentity.digest("BI1KBU/P"));
        assertThat(service.create(alice, input).block()).isEqualTo(edited);
        assertThat(edited.createdAt()).isEqualTo(created);
        assertThat(events.values()).extracting(AuditEvent::action).containsExactly("MANUAL_UPDATE");
    }

    @Test
    void legacyCallsignSuffixIsNotSilentlySplitOrRewrittenOnRead() {
        String id = "legacy-instance";
        seedLegacy(id, "BI1KBU/P", Instant.parse("2026-10-18T01:00:00Z"));
        var view = service.get(alice, id).block();
        assertThat(view.callsign()).isEqualTo("BI1KBU/P");
        assertThat(view.profile()).isEqualTo(CallsignProfile.empty());
        assertThat(view.version()).isEqualTo(7L);
        assertThat(events).isEmpty();
    }

    @Test
    void stoppedIndexesRejectWritesAndListButDirectReadRemainsAvailable() {
        var original = service.create(alice, request("BI1KBU")).block();
        operations.indexesStopped();
        assertStatus(503, () -> service.list(alice).block());
        assertStatus(503, () -> service.create(alice, request("BG4ABC")).block());
        assertStatus(503, () -> service.editProfile(alice, original.callsignId(),
            edit(original.version(), "BG4ABC", contact())).block());
        assertThat(service.get(alice, original.callsignId()).block()).isEqualTo(original);
        restartAfterIndexRebuild();
        assertThat(service.editProfile(alice, original.callsignId(),
            edit(original.version(), "BG4ABC", contact())).block().callsign()).isEqualTo("BG4ABC");
    }

    private void seedLegacy(String id, String callsign, Instant created) {
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata(id));
        instance.getMetadata().setVersion(7L);
        instance.setSpec(new CallsignInstance.Spec(callsign, "alice", "default-" + id,
            true, false, "alice", created, "alice", created, ACCOUNT_CREATED, 0));
        instances.put(id, copy(instance));
        var activity = new Activity();
        activity.setMetadata(RequestIdentity.metadata("default-" + id));
        activity.getMetadata().setVersion(3L);
        activity.setSpec(new Activity.Spec(id, "默认活动", true, "alice", created, "alice", created));
        activities.put("default-" + id, copy(activity));
    }

    private void restartAfterIndexRebuild() {
        operations = new CallsignOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        service = new CallsignService(client, audit, operations, roles);
    }

    private void successfulCreates() {
        when(client.create(any(CallsignInstance.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persist(invocation.getArgument(0), true)));
        when(client.create(any(Activity.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persistActivity(invocation.getArgument(0), true)));
    }

    private void successfulUpdates() {
        when(client.update(any(CallsignInstance.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persist(invocation.getArgument(0), false)));
        when(client.update(any(Activity.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persistActivity(invocation.getArgument(0), false)));
    }

    private void successfulAudit() {
        when(audit.append(any(AuditEvent.class))).thenAnswer(invocation ->
            Mono.fromRunnable(() -> append(invocation.getArgument(0))));
    }

    private void append(AuditEvent event) {
        var previous = events.putIfAbsent(event.id(), event);
        assertThat(previous == null || previous.equals(event)).isTrue();
    }

    private CallsignInstance persist(CallsignInstance value, boolean creating) {
        var saved = copy(value);
        var id = saved.getMetadata().getName();
        var previous = instances.get(id);
        if (creating) {
            if (previous != null) throw new DuplicateKeyException("existing instance");
            saved.getMetadata().setVersion(1L);
        } else {
            if (previous == null || !previous.getMetadata().getVersion().equals(saved.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale instance storage version");
            }
            saved.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
        }
        instances.put(id, copy(saved));
        return copy(saved);
    }

    private Activity persistActivity(Activity value, boolean creating) {
        var saved = copy(value);
        var id = saved.getMetadata().getName();
        var previous = activities.get(id);
        if (creating) {
            if (previous != null) throw new DuplicateKeyException("existing activity");
            saved.getMetadata().setVersion(1L);
        } else {
            if (previous == null || !previous.getMetadata().getVersion().equals(saved.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale activity storage version");
            }
            saved.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
        }
        activities.put(id, copy(saved));
        return copy(saved);
    }

    private static CallsignInstance copy(CallsignInstance value) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), CallsignInstance.class);
    }

    private static Activity copy(Activity value) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), Activity.class);
    }

    private static String instanceId(ApiModels.CreateInstance input) {
        return RequestIdentity.name("instance", "alice", input.requestId());
    }

    private static ApiModels.EditProfile edit(Long version, String callsign, CallsignProfile profile) {
        return new ApiModels.EditProfile(version, callsign, profile.grid(), profile.addressLine1(), profile.addressLine2(), profile.recipient(),
            profile.postalCode(), profile.country(), profile.phone(), profile.email(),
            profile.addressLine1En(), profile.addressLine2En(), profile.recipientEn(), profile.postalCodeEn(), profile.countryEn(), profile.phoneEn(), profile.emailEn());
    }

    private static CallsignProfile contact() {
        return new CallsignProfile("OM89EX", "北京市", "测试路18号", "测试收件人", "100000",
            "中国 / 测试地区", "分机 010-1234 #8", "test@example.invalid",
            "Beijing", "18 Test Road", "Test Recipient", "200000", "Test Region", "+86 010-1234", "english@example.invalid");
    }

    private static ApiModels.CreateInstance request(String callsign) {
        return new ApiModels.CreateInstance(UUID.randomUUID().toString(), callsign);
    }

    private static void assertStatus(int status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }


    @Test
    void incompleteCreationIsDiscoverableWithoutExposingForeignOrBlockedInstances() {
        var ready = service.create(alice, request("BI1KBU")).block();
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        var ownRequest = request("BI1KBU1");
        var foreignRequest = request("BI1KBU2");
        var blockedRequest = request("BI1KBU3");
        assertStatus(503, () -> service.create(alice, ownRequest).block());
        assertStatus(503, () -> service.create(bob, foreignRequest).block());
        assertStatus(503, () -> service.create(alice, blockedRequest).block());
        var blocked = instances.get(instanceId(blockedRequest));
        var spec = blocked.getSpec();
        blocked.setSpec(new CallsignInstance.Spec(spec.callsign(), spec.ownerUsername(), spec.defaultActivityId(),
            false, true, spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(), spec.ownerAccountCreatedAt(), spec.grantGeneration()));
        String foreignId = RequestIdentity.name("instance", "bob", foreignRequest.requestId());
        var mine = service.list(alice).block();
        assertThat(mine.items()).containsExactly(ready);
        assertThat(mine.incompleteItems()).extracting(ApiModels.IncompleteInstance::callsignId)
            .containsExactly(instanceId(ownRequest));
        assertThat(mine.incompleteItems().getFirst().createdAt())
            .isEqualTo(instances.get(instanceId(ownRequest)).getSpec().createdAt());
        assertThat(service.list(bob).block().incompleteItems())
            .extracting(ApiModels.IncompleteInstance::callsignId).containsExactly(foreignId);
        var site = service.list(admin).block();
        assertThat(site.items()).containsExactly(ready);
        assertThat(site.incompleteItems()).extracting(ApiModels.IncompleteInstance::callsignId)
            .containsExactlyInAnyOrder(instanceId(ownRequest), foreignId, instanceId(blockedRequest));
        assertThat(events).hasSize(2);
        assertThat(instances.get(instanceId(ownRequest)).getPendingAudit()).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"CallsignInstance", "Activity"})
    void completeByDiscoveredIdPreservesOriginalAuditAndRepeatedCompletionDoesNothing(String failedResource) {
        var input = request("BI1KBU");
        when(audit.append(any(AuditEvent.class))).thenAnswer(invocation -> Mono.fromRunnable(() -> {
            AuditEvent event = invocation.getArgument(0);
            if (event.resource().equals(failedResource)) throw new IllegalStateException("audit offline");
            append(event);
        }));
        assertStatus(503, () -> service.create(alice, input).block());
        var summary = service.list(alice).block().incompleteItems().getFirst();
        assertThat(service.list(alice).block().items()).isEmpty();
        var original = copy(instances.get(summary.callsignId()));
        var activity = copy(activities.get(original.getSpec().defaultActivityId()));
        var originalActivityEvent = activity.getPendingAudit();
        successfulAudit();
        var completed = service.complete(admin, summary.callsignId()).block();
        assertThat(completed.callsignId()).isEqualTo(summary.callsignId());
        assertThat(completed.createdAt()).isEqualTo(summary.createdAt());
        assertThat(completed.updatedAt()).isEqualTo(original.getSpec().updatedAt());
        assertThat(completed.updatedBy()).isEqualTo("alice");
        assertThat(events.get(originalActivityEvent.id())).isEqualTo(originalActivityEvent);
        assertThat(events.values()).hasSize(2).allSatisfy(event -> {
            assertThat(event.actor()).isEqualTo("alice");
            assertThat(event.occurredAt()).isEqualTo(original.getSpec().createdAt());
        });
        var completedEvents = new LinkedHashMap<>(events);
        assertThat(service.complete(admin, summary.callsignId()).block()).isEqualTo(completed);
        assertThat(service.complete(alice, summary.callsignId()).block()).isEqualTo(completed);
        assertThat(events).isEqualTo(completedEvents);
        assertThat(activities).hasSize(1);
        assertThat(service.list(alice).block().items()).containsExactly(completed);
        assertThat(service.list(alice).block().incompleteItems()).isEmpty();
    }

    @Test
    void completeCanCreateMissingDefaultActivityAfterFailedWriteAndIndexRebuild() {
        var input = request("BI1KBU");
        when(client.create(any(Activity.class))).thenReturn(Mono.error(new IllegalStateException("write unavailable")));
        assertStatus(503, () -> service.create(alice, input).block());
        var partial = copy(instances.get(instanceId(input)));
        assertThat(activities).isEmpty();
        assertStatus(503, () -> service.complete(alice, partial.getMetadata().getName()).block());
        successfulCreates();
        restartAfterIndexRebuild();
        var discovered = service.list(alice).block().incompleteItems().getFirst();
        var completed = service.complete(alice, discovered.callsignId()).block();
        assertThat(completed.createdAt()).isEqualTo(partial.getSpec().createdAt());
        assertThat(activities).hasSize(1);
        assertThat(events).hasSize(2);
        assertThat(service.complete(alice, discovered.callsignId()).block()).isEqualTo(completed);
    }

    @Test
    void completeUsesCurrentOwnerAndBlockedRulesAndRejectsUnknownId() {
        var input = request("BI1KBU");
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        assertStatus(503, () -> service.create(alice, input).block());
        String id = instanceId(input);
        assertStatus(403, () -> service.complete(bob, id).block());
        assertStatus(404, () -> service.complete(admin, "missing-instance").block());
        var instance = instances.get(id);
        var spec = instance.getSpec();
        instance.setSpec(new CallsignInstance.Spec(spec.callsign(), spec.ownerUsername(), spec.defaultActivityId(),
            false, true, spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(), spec.ownerAccountCreatedAt(), spec.grantGeneration()));
        assertStatus(403, () -> service.complete(alice, id).block());
        assertThat(events).isEmpty();
        successfulAudit();
        assertStatus(403, () -> service.complete(admin, id).block());
        assertThat(instances.get(id).getSpec().blocked()).isTrue();
        assertThat(instances.get(id).getSpec().ready()).isFalse();
        assertThat(events).isEmpty();
    }

    @Test
    void completeReadyInstanceDoesNotAcknowledgePendingProfileEdit() {
        var original = service.create(alice, request("BI1KBU")).block();
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        assertStatus(503, () -> service.editProfile(admin, original.callsignId(),
            edit(original.version(), "BG4ABC", contact())).block());
        var pending = service.get(alice, original.callsignId()).block();
        assertThat(pending.auditPending()).isTrue();
        assertThat(service.complete(alice, original.callsignId()).block()).isEqualTo(pending);
        assertThat(service.complete(admin, original.callsignId()).block()).isEqualTo(pending);
        assertThat(events).hasSize(2);
    }

    private Flux<CallsignInstance> listedInstances(ListOptions query) {
        // Evaluate the supported equality conjunctions against stored facts; wrong/missing
        // owner or blocked clauses must expose wrong rows and fail the observable list tests.
        for (Boolean ready : new Boolean[] {null, false, true}) {
            for (String owner : new String[] {null, "alice", "bob"}) {
                for (String blocked : new String[] {null, "false", "true"}) {
                    var candidate = ListOptions.builder();
                    if (ready != null) candidate.andQuery(Queries.equal("spec.ready", Boolean.toString(ready)));
                    if (owner != null) candidate.andQuery(
                        Queries.equal("spec.ownerUsername", owner));
                    if (blocked != null) candidate.andQuery(
                        Queries.equal("spec.blocked", blocked));
                    if (query.equals(candidate.build())) {
                        return Flux.fromStream(instances.values().stream()
                            .filter(value -> ready == null || value.getSpec().ready() == ready)
                            .filter(value -> owner == null || owner.equals(value.getSpec().ownerUsername()))
                            .filter(value -> blocked == null || Boolean.parseBoolean(blocked) == value.getSpec().blocked())
                            .map(CallsignServiceTest::copy));
                    }
                }
            }
        }
        throw new AssertionError("Unsupported instance lookup query: " + query);
    }

}
