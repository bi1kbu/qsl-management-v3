package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.reference.ReferenceModels.AddressInput;
import com.bi1kbu.qsl.reference.ReferenceModels.CandidateInput;
import com.bi1kbu.qsl.reference.ReferenceModels.CompleteContactInput;
import com.bi1kbu.qsl.reference.ReferenceModels.DefaultAddress;
import com.bi1kbu.qsl.reference.ReferenceModels.ProfileInput;
import com.bi1kbu.qsl.reference.ReferenceModels.ProfileView;
import com.bi1kbu.qsl.reference.ReferenceModels.State;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.spi.ProfileAddressService;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

class SharedProfileServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ReferenceOperations operations = new ReferenceOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final AuditWriter writer = mock(AuditWriter.class);
    private final ReferenceAudit audit = new ReferenceAudit(client, operations, writer);
    private final AccessControl access = mock(AccessControl.class);
    private final EquipmentService equipment = mock(EquipmentService.class);
    private final ProfileClaimLifecycle lifecycle = mock(ProfileClaimLifecycle.class);
    private final SharedProfileService service = new SharedProfileService(client, operations, audit, access, equipment, lifecycle);
    private final Actor alice = new Actor("alice", false, false, true);
    private final Actor bob = new Actor("bob", false, false, true);
    private final Map<String, SharedProfile> records = new HashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();

    @BeforeEach
    void storage() {
        operations.indexesReady();
        when(lifecycle.claimedProfiles(any())).thenReturn(Mono.just(java.util.Set.of()));
        when(access.actorFor(anyString())).thenAnswer(call -> Mono.just(
            new Actor(call.getArgument(0), false, false, true)));
        when(client.fetch(eq(SharedProfile.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(records.get(call.getArgument(1)))));
        when(client.listAll(eq(SharedProfile.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> {
                ListOptions query = call.getArgument(1);
                for (String subject : List.of("BA1ABC", "BG2XYZ")) {
                    if (query.equals(ListOptions.builder().andQuery(equal("subject", subject)).build())) {
                        return Flux.fromStream(records.values().stream()
                            .filter(item -> item.getSpec().subject().equals(subject)).map(SharedProfileServiceTest::copy));
                    }
                }
                throw new AssertionError("Unsupported profile lookup: " + query);
            });
        when(client.create(any(SharedProfile.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), true)));
        when(client.update(any(SharedProfile.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), false)));
        when(equipment.find(any(EquipmentModel.Category.class), anyString())).thenReturn(Mono.empty());
        successfulAudit();
    }

    @Test
    void emptyOrInvalidSubjectSuggestionInputDoesNotReadTheIndex() {
        assertThat(service.subjectSuggestions("  ", 8).block()).isEmpty();
        assertStatus(400, () -> service.subjectSuggestions("A".repeat(65), 8).block());
        assertStatus(400, () -> service.subjectSuggestions(null, 0).block());
        assertStatus(400, () -> service.subjectSuggestions("BI1", 21).block());
        verifyNoInteractions(client);
    }

    @Test
    void subjectSuggestionReadFailureIsPropagated() {
        var unavailable = new IllegalStateException("test index failure");
        var options = ListOptions.builder().andQuery(equal("deleted", "false"))
            .andQuery(equal("subject", "BI1")).build();
        doReturn(Flux.error(unavailable)).when(client).listAll(SharedProfile.class, options, Sort.by("subject"));

        assertThatThrownBy(() -> service.subjectSuggestions(" bi1 ", 8).block()).isSameAs(unavailable);
    }

    @Test
    void lookupUsesSubjectForKnownSuffixAndKeepsStoredProfileIdentity() {
        var saved = service.create(alice, profileInput("BA1ABC", null, "operator@example.test")).block();
        assertThat(service.lookup(alice, " ba1abc/mm ").block().id()).isEqualTo(saved.id());
        assertThat(service.lookup(alice, "BA1ABC").block().subject()).isEqualTo("BA1ABC");
        assertStatus(400, () -> service.lookup(alice, "EA8/BA1ABC/P").block());
    }

    @Test
    void creationIsIdempotentAndReplayReturnsCurrentWithoutReapplyingOldContent() {
        var input = profileInput(" ba1abc ", "原始说明", "operator@example.test");
        var saved = service.create(alice, input).block();
        assertThat(saved.subject()).isEqualTo("BA1ABC");
        assertThat(service.create(alice, input).block()).isEqualTo(saved);
        var changed = service.edit(bob, saved.id(), new ProfileInput(null, saved.version(), null,
            "另一位操作员更正", null)).block();
        assertThat(changed.createdBy()).isEqualTo("alice");
        assertThat(changed.updatedBy()).isEqualTo("bob");
        assertThat(service.create(alice, input).block()).isEqualTo(changed);
        assertStatus(409, () -> service.create(alice, new ProfileInput(input.requestId(), null,
            "BA1ABC", "另一次内容", null)).block());
        assertThat(records).hasSize(1);
        assertThat(events.values()).extracting(AuditEvent::actor).containsExactly("alice", "bob");
        assertThat(events.values()).allSatisfy(event -> assertThat(event.callsignId()).isNull());
    }

    @Test
    void subjectIsUniqueAcrossSoftDeletedProfilesAndCannotBeChanged() {
        var saved = create();
        assertStatus(400, () -> service.edit(alice, saved.id(),
            new ProfileInput(null, saved.version(), "BG2XYZ", null, null)).block());
        var deleted = service.state(bob, saved.id(), new State(saved.version(), true)).block();
        assertStatus(409, () -> service.create(bob, profileInput("BA1ABC", null, null)).block());
        assertStatus(409, () -> service.edit(bob, saved.id(),
            new ProfileInput(null, deleted.version(), null, "更改", null)).block());
        var restored = service.state(alice, saved.id(), new State(deleted.version(), false)).block();
        assertThat(restored.id()).isEqualTo(saved.id());
        assertThat(restored.createdAt()).isEqualTo(saved.createdAt());
        assertThat(restored.deleted()).isFalse();
        assertThat(service.create(alice, profileInput("BG2XYZ", null, null)).block().subject()).isEqualTo("BG2XYZ");
    }

    @Test
    void followUpsKeepEitherMissingContactFieldAndFilterDeletedProfilesSeparately() {
        var addressProfile = create();
        addressProfile = service.address(alice, addressProfile.id(), null, new AddressInput(addressProfile.version(),
            "收件人", null, null, "地址", null, null, "address@example.test", null, null, null)).block();
        var contactProfile = service.create(alice, profileInput("BG2XYZ", null, "station@example.test")).block();
        var subjects = Set.of("BA1ABC", "BG2XYZ", "BI1ABC");
        doAnswer(call -> Flux.fromIterable(records.values())).when(client).listAll(SharedProfile.class,
            ListOptions.builder().andQuery(in("subject", subjects)).build(), Sort.by("subject"));

        assertThat(service.contactFollowUps(alice, subjects, null, 1, 20).block().items())
            .containsExactly(new ReferenceModels.ContactFollowUp("BG2XYZ", contactProfile.id(), false, false, true),
                new ReferenceModels.ContactFollowUp("BI1ABC", null, false, true, true));
        var missingAddress = service.contactFollowUps(alice, subjects,
            ReferenceModels.ContactFollowUpStatus.MISSING_ADDRESS, 1, 20).block();
        assertThat(missingAddress.items()).containsExactly(
            new ReferenceModels.ContactFollowUp("BG2XYZ", contactProfile.id(), false, false, true));

        service.addressState(alice, addressProfile.id(), addressProfile.addresses().getFirst().id(),
            new State(addressProfile.version(), true)).block();
        service.state(alice, contactProfile.id(), new State(contactProfile.version(), true)).block();

        var result = service.contactFollowUps(alice, subjects, null, 1, 2).block();
        assertThat(result.total()).isEqualTo(3);
        assertThat(result.items()).containsExactly(
            new ReferenceModels.ContactFollowUp("BA1ABC", addressProfile.id(), false, true, true),
            new ReferenceModels.ContactFollowUp("BG2XYZ", contactProfile.id(), true, false, true));
        assertThat(service.contactFollowUps(alice, subjects, null, 2, 2).block().items())
            .containsExactly(new ReferenceModels.ContactFollowUp("BI1ABC", null, false, true, true));
        var missingEmail = service.contactFollowUps(alice, subjects,
            ReferenceModels.ContactFollowUpStatus.MISSING_EMAIL, 1, 1).block();
        assertThat(missingEmail.total()).isEqualTo(1);
        assertThat(missingEmail.items()).containsExactly(
            new ReferenceModels.ContactFollowUp("BA1ABC", addressProfile.id(), false, true, true));
    }

    @Test
    void basicContactCreatesOrFillsOnlyEmailAndRechecksCurrentProfile() {
        var existing = service.create(alice, profileInput("BA1ABC", "原说明", null)).block();
        var updated = service.saveBasicContact(bob, existing.subject(), "first@example.test", Mono.empty()).block();
        assertThat(updated.status()).isEqualTo(ReferenceModels.BasicContactStatus.UPDATED);
        var current = service.get(alice, existing.id()).block();
        assertThat(current.note()).isEqualTo("原说明");
        assertThat(current.email()).isEqualTo("first@example.test");
        assertThat(service.saveBasicContact(alice, existing.subject(), "second@example.test", Mono.empty()).block())
            .isEqualTo(new ReferenceModels.BasicContactResult(
                ReferenceModels.BasicContactStatus.ALREADY_HAS_EMAIL, existing.id(), "first@example.test"));
        assertThat(service.get(alice, existing.id()).block().email()).isEqualTo("first@example.test");

        var created = service.saveBasicContact(alice, "BG2XYZ", "new@example.test", Mono.empty()).block();
        assertThat(created.status()).isEqualTo(ReferenceModels.BasicContactStatus.CREATED);
        var basic = service.get(alice, created.profileId()).block();
        assertThat(basic.email()).isEqualTo("new@example.test");
        assertThat(basic.addresses()).isEmpty();
        assertThat(basic.receivingMethod()).isNull();
        var deleted = service.state(alice, basic.id(), new State(basic.version(), true)).block();
        assertThat(service.saveBasicContact(alice, deleted.subject(), "second@example.test", Mono.empty()).block().status())
            .isEqualTo(ReferenceModels.BasicContactStatus.DELETED);
    }

    @Test
    void queuedContactWritesRecheckReadableLogsAfterAcquiringTheReferenceQueue() {
        var existing = create();
        int previousEvents = events.size();
        var gate = Sinks.<Void>empty();
        var holdingQueue = operations.run(gate::asMono).toFuture();
        var readable = new AtomicBoolean(true);
        var checks = new AtomicInteger();
        Mono<Void> requireReadable = Mono.defer(() -> {
            checks.incrementAndGet();
            return readable.get() ? Mono.empty() : Mono.error(new ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN, "当前已无可读取的相关通联"));
        });
        var email = service.saveBasicContact(alice, existing.subject(), "ham@example.test", requireReadable).toFuture();
        var address = service.completeContact(alice, new CompleteContactInput(UUID.randomUUID().toString(),
            "BG2XYZ", null, addressInput(null, "收件人", "地址")), requireReadable).toFuture();
        assertThat(email).isNotDone();
        assertThat(address).isNotDone();
        assertThat(checks.get()).isZero();

        readable.set(false);
        gate.tryEmitEmpty();
        holdingQueue.join();
        for (var pending : List.of(email, address)) {
            assertThatThrownBy(pending::join).hasCauseInstanceOf(ResponseStatusException.class)
                .satisfies(error -> assertThat(((ResponseStatusException) error.getCause()).getStatusCode().value())
                    .isEqualTo(403));
        }
        assertThat(checks.get()).isEqualTo(2);
        assertThat(service.get(alice, existing.id()).block()).isEqualTo(existing);
        assertThat(records).hasSize(1);
        assertThat(events).hasSize(previousEvents);
    }

    @Test
    void contactDetailsMayBeReadForExistingEmailButDeletedOrPendingProfilesStayBlocked() {
        var profile = service.create(alice, profileInput("BA1ABC", null, "existing@example.test")).block();
        assertThat(service.contactLookupBlock(alice, profile.subject()).block()).isNull();
        assertThat(service.saveBasicContact(alice, profile.subject(), "new@example.test", Mono.empty()).block().status())
            .isEqualTo(ReferenceModels.BasicContactStatus.ALREADY_HAS_EMAIL);
        when(writer.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.edit(alice, profile.id(),
            new ProfileInput(null, profile.version(), null, "新说明", profile.email())).block());
        assertThat(service.contactLookupBlock(alice, profile.subject()).block().status())
            .isEqualTo(ReferenceModels.BasicContactStatus.AUDIT_PENDING);
        successfulAudit();
        var recovered = service.retryAudit(alice, profile.id()).block();
        service.state(alice, profile.id(), new State(recovered.version(), true)).block();
        assertThat(service.contactLookupBlock(alice, profile.subject()).block().status())
            .isEqualTo(ReferenceModels.BasicContactStatus.DELETED);
    }

    @Test
    void completeContactCreatesAddressWithoutEmailAndReplaysWithoutChangingConfirmedTime() {
        var input = new CompleteContactInput(UUID.randomUUID().toString(), " ba1abc ", null,
            addressInput(null, "收件人", "已人工核对的地址"));
        Instant before = Instant.now();
        var saved = service.completeContact(alice, input, Mono.empty()).block();
        Instant after = Instant.now();
        assertThat(saved.subject()).isEqualTo("BA1ABC");
        assertThat(saved.email()).isNull();
        assertThat(saved.addresses()).hasSize(1);
        assertThat(saved.addresses().getFirst().verifiedAt()).isBetween(before, after);
        assertThat(saved.addresses().getFirst().source()).isEqualTo("对方提供");
        assertThat(saved.defaultAddressId()).isNull();
        assertThat(saved.receivingMethod()).isNull();
        assertThat(service.completeContact(alice, input, Mono.empty()).block()).isEqualTo(saved);
        assertThat(records).hasSize(1);
        assertThat(events).hasSize(1);
        assertStatus(409, () -> service.completeContact(alice, new CompleteContactInput(input.requestId(), "BA1ABC", null,
            addressInput(null, "另一收件人", "已人工核对的地址")), Mono.empty()).block());

        var corrected = service.address(bob, saved.id(), saved.addresses().getFirst().id(),
            addressInput(saved.version(), "收件人", "后续人工更正地址")).block();
        assertThat(service.completeContact(alice, input, Mono.empty()).block()).isEqualTo(corrected);
        assertThat(records).hasSize(1);
        var withoutAddress = service.addressState(bob, corrected.id(), corrected.addresses().getFirst().id(),
            new State(corrected.version(), true)).block();
        assertStatus(409, () -> service.completeContact(alice, input, Mono.empty()).block());
        var restoredAddress = service.addressState(bob, withoutAddress.id(), withoutAddress.addresses().getFirst().id(),
            new State(withoutAddress.version(), false)).block();
        service.state(bob, restoredAddress.id(), new State(restoredAddress.version(), true)).block();
        assertStatus(409, () -> service.completeContact(alice, input, Mono.empty()).block());
    }

    @Test
    void completeContactAppendsWithoutOverwritingExistingFactsAndUsesReviewedVersion() {
        var profile = service.create(alice, profileInput("BA1ABC", "原说明", "existing@example.test")).block();
        profile = service.address(alice, profile.id(), null, addressInput(profile.version(), "原收件人", "原地址")).block();
        profile = service.defaultAddress(alice, profile.id(),
            new DefaultAddress(profile.version(), profile.addresses().getFirst().id())).block();
        var original = profile;
        var input = new CompleteContactInput(UUID.randomUUID().toString(), original.subject(), original.id(),
            new AddressInput(original.version(), "新收件人", "国家", null, "新地址", "100000", "12345",
                "address@example.test", "寄送说明", "QRZ.com 网页", null));
        var saved = service.completeContact(bob, input, Mono.empty()).block();
        assertThat(saved.addresses()).hasSize(2);
        assertThat(saved.addresses().getFirst()).isEqualTo(original.addresses().getFirst());
        assertThat(saved.defaultAddressId()).isEqualTo(original.defaultAddressId());
        assertThat(saved.receivingMethod()).isEqualTo(original.receivingMethod());
        assertThat(saved.email()).isEqualTo(original.email());
        assertThat(saved.note()).isEqualTo(original.note());
        assertThat(saved.createdBy()).isEqualTo("alice");
        assertThat(saved.addresses().getLast().createdBy()).isEqualTo("bob");
        assertThat(service.completeContact(bob, input, Mono.empty()).block()).isEqualTo(saved);
        assertStatus(409, () -> service.completeContact(bob, new CompleteContactInput(UUID.randomUUID().toString(),
            original.subject(), original.id(), input.address()), Mono.empty()).block());
        assertStatus(409, () -> service.completeContact(bob, new CompleteContactInput(input.requestId(),
            original.subject(), original.id(), addressInput(saved.version(), "更换收件人", "另一地址")), Mono.empty()).block());
        assertThat(service.completeContact(bob, new CompleteContactInput(UUID.randomUUID().toString(), original.subject(),
            original.id(), new AddressInput(saved.version(), "新收件人", "国家", null, "新地址", "100000", "12345",
                "address@example.test", "寄送说明", "QRZ.com 网页", null)), Mono.empty()).block()).isEqualTo(saved);
        assertThat(service.get(alice, original.id()).block()).isEqualTo(saved);
    }

    @Test
    void completeContactPreservesAnIdenticalUnverifiedAddressAndAddsTheFirstConfirmationOnce() {
        var profile = create();
        profile = service.address(alice, profile.id(), null, new AddressInput(profile.version(),
            "收件人", null, null, "待核实地址", null, null, null, null, "对方提供", null)).block();
        profile = service.defaultAddress(alice, profile.id(),
            new DefaultAddress(profile.version(), profile.addresses().getFirst().id())).block();
        var original = profile;
        var input = new CompleteContactInput(UUID.randomUUID().toString(), original.subject(), original.id(),
            addressInput(original.version(), "收件人", "待核实地址"));

        Instant before = Instant.now();
        var saved = service.completeContact(bob, input, Mono.empty()).block();
        Instant after = Instant.now();
        assertThat(saved.addresses()).hasSize(2);
        assertThat(saved.addresses().getFirst()).isEqualTo(original.addresses().getFirst());
        assertThat(saved.addresses().getFirst().verifiedAt()).isNull();
        assertThat(saved.addresses().getLast().id()).isNotEqualTo(original.addresses().getFirst().id());
        assertThat(saved.addresses().getLast().verifiedAt()).isBetween(before, after);
        assertThat(saved.defaultAddressId()).isEqualTo(original.defaultAddressId());
        int savedEvents = events.size();
        assertThat(service.completeContact(bob, input, Mono.empty()).block()).isEqualTo(saved);
        assertThat(events).hasSize(savedEvents);
    }

    @Test
    void completeContactRejectsInvalidUnreviewedAndNoLongerAuthorizedRequests() {
        var profile = create();
        assertStatus(400, () -> service.completeContact(alice, new CompleteContactInput(UUID.randomUUID().toString(),
            profile.subject(), profile.id(), null), Mono.empty()).block());
        assertStatus(400, () -> service.completeContact(alice, new CompleteContactInput(UUID.randomUUID().toString(),
            profile.subject(), profile.id(), addressInput(profile.version(), "", "地址")), Mono.empty()).block());
        assertStatus(400, () -> service.completeContact(alice, new CompleteContactInput(UUID.randomUUID().toString(),
            "BG2XYZ", profile.id(), addressInput(profile.version(), "收件人", "地址")), Mono.empty()).block());
        assertStatus(400, () -> service.completeContact(alice, new CompleteContactInput(UUID.randomUUID().toString(),
            "BG2XYZ", null, addressInput(1L, "收件人", "地址")), Mono.empty()).block());
        assertStatus(409, () -> service.completeContact(alice, new CompleteContactInput(UUID.randomUUID().toString(),
            profile.subject(), null, addressInput(null, "收件人", "地址")), Mono.empty()).block());
        var input = new CompleteContactInput(UUID.randomUUID().toString(), profile.subject(), profile.id(),
            addressInput(profile.version(), "收件人", "地址"));
        var deferred = service.completeContact(alice, input, Mono.empty());
        when(access.actorFor("alice")).thenReturn(Mono.just(new Actor("alice", false, false, false)));
        assertStatus(403, deferred::block);
        service.state(bob, profile.id(), new State(profile.version(), true)).block();
        assertStatus(409, () -> service.completeContact(bob, input, Mono.empty()).block());
        assertThat(service.get(bob, profile.id()).block().addresses()).isEmpty();
    }

    @Test
    void completeContactAuditRetryFinishesOriginalWriteWithoutAddingAnotherAddress() {
        var original = create();
        var input = new CompleteContactInput(UUID.randomUUID().toString(), original.subject(), original.id(),
            addressInput(original.version(), "收件人", "地址"));
        when(writer.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.completeContact(alice, input, Mono.empty()).block());
        var pending = service.get(bob, original.id()).block();
        assertThat(pending.addresses()).hasSize(1);
        assertThat(pending.auditPending()).isTrue();
        Instant confirmed = pending.addresses().getFirst().verifiedAt();
        successfulAudit();
        var recovered = service.completeContact(alice, input, Mono.empty()).block();
        assertThat(recovered.addresses()).hasSize(1);
        assertThat(recovered.addresses().getFirst().verifiedAt()).isEqualTo(confirmed);
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events).hasSize(2);
    }

    @Test
    void concurrentCompleteContactsCannotApplyAStaleAddressReview() {
        var original = create();
        var gate = Sinks.<Void>empty();
        when(client.update(any(SharedProfile.class))).thenAnswer(call -> {
            SharedProfile requested = call.getArgument(0);
            return gate.asMono().then(Mono.fromSupplier(() -> persist(requested, false)));
        });
        var first = service.completeContact(alice, new CompleteContactInput(UUID.randomUUID().toString(), original.subject(),
            original.id(), addressInput(original.version(), "第一位收件人", "第一处地址")), Mono.empty()).toFuture();
        var second = service.completeContact(bob, new CompleteContactInput(UUID.randomUUID().toString(), original.subject(),
            original.id(), addressInput(original.version(), "第二位收件人", "第二处地址")), Mono.empty()).toFuture();
        assertThat(first).isNotDone();
        assertThat(second).isNotDone();
        gate.tryEmitEmpty();
        assertThat(first.join().addresses()).hasSize(1);
        assertThatThrownBy(second::join).hasCauseInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error.getCause()).getStatusCode().value()).isEqualTo(409));
        assertThat(service.get(alice, original.id()).block().addresses()).extracting(SharedProfile.Address::recipient)
            .containsExactly("第一位收件人");
    }

    @Test
    void copyingTheUnchangedTwoLineTextFromThePluginApiKeepsTheAddressGroup() {
        var profile = create();
        var current = service.address(alice, profile.id(), null, new AddressInput(profile.version(),
            "收件人", "中国", "北京市海淀区", "示例路  12号", null, null, null, null, "原资料", null)).block();
        var source = SharedProfileService.addressProfile(current).addresses().getFirst();
        assertThat(source.fields().address()).isEqualTo("北京市海淀区\n示例路  12号");
        var input = new ProfileAddressService.CopyInput(UUID.randomUUID().toString(), current.id(),
            current.version(), List.of(new ProfileAddressService.CopyItem(source.addressId(), source.fields())));
        var result = service.addConfirmedCopies(bob, input).block();
        assertThat(result.items().getFirst().status()).isEqualTo(ProfileAddressService.CopyStatus.DUPLICATE);
        assertThat(service.get(alice, profile.id()).block()).isEqualTo(current);
    }

    @Test
    void replayingATwoLineCopyAfterEditingItsSourceKeepsTheSavedCopy() {
        var profile = create();
        var current = service.address(alice, profile.id(), null, new AddressInput(profile.version(),
            "收件人", "中国", "北京市海淀区", "示例路12号", null, null, null, null, "原资料", null)).block();
        var source = SharedProfileService.addressProfile(current).addresses().getFirst();
        var item = new ProfileAddressService.CopyItem(source.addressId(), copyFields(source.fields().address()));
        var input = new ProfileAddressService.CopyInput(UUID.randomUUID().toString(), current.id(),
            current.version(), List.of(item));
        var added = service.addConfirmedCopies(bob, input).block();
        assertThat(added.items().getFirst().status()).isEqualTo(ProfileAddressService.CopyStatus.ADDED);
        var updated = service.address(alice, profile.id(), source.addressId(),
            addressInput(added.profile().version(), "收件人", "另一条街")).block();
        assertThat(service.addConfirmedCopies(bob, input).block().items()).isEqualTo(added.items());
        assertThat(service.get(alice, profile.id()).block()).isEqualTo(updated);
    }

    @Test
    void confirmedAddressCopiesAppendTogetherAndPreserveSourcesAndDefault() {
        var original = create();
        original = service.address(alice, original.id(), null, addressInput(original.version(), "原收件人一", "原地址一")).block();
        original = service.address(alice, original.id(), null, addressInput(original.version(), "原收件人二", "原地址二")).block();
        original = service.defaultAddress(alice, original.id(), new DefaultAddress(original.version(),
            original.addresses().getFirst().id())).block();
        var first = new ProfileAddressService.CopyItem(original.addresses().getFirst().id(), copyFields("整理后地址一"));
        var second = new ProfileAddressService.CopyItem(original.addresses().getLast().id(), copyFields("整理后地址二"));
        var input = new ProfileAddressService.CopyInput(UUID.randomUUID().toString(), original.id(), original.version(),
            List.of(first, second));
        int previousEvents = events.size();
        var applied = service.addConfirmedCopies(bob, input).block();
        var current = service.get(alice, original.id()).block();
        assertThat(current.addresses()).hasSize(4);
        assertThat(current.addresses().subList(0, 2)).isEqualTo(original.addresses());
        assertThat(current.defaultAddressId()).isEqualTo(original.defaultAddressId());
        assertThat(current.receivingMethod()).isEqualTo(original.receivingMethod());
        assertThat(current.email()).isEqualTo(original.email());
        assertThat(current.version()).isEqualTo(original.version() + 2);
        assertThat(applied.items()).extracting(ProfileAddressService.CopyResult::status)
            .containsExactly(ProfileAddressService.CopyStatus.ADDED, ProfileAddressService.CopyStatus.ADDED);
        assertThat(events).hasSize(previousEvents + 1);
        assertThat(service.addConfirmedCopies(bob, input).block()).isEqualTo(applied);
        assertThat(events).hasSize(previousEvents + 1);
        assertThat(service.get(alice, original.id()).block().addresses()).hasSize(4);
        String copiedId = applied.items().getFirst().addressId();
        assertThat(service.defaultAddress(alice, original.id(), new DefaultAddress(current.version(), copiedId))
            .block().defaultAddressId()).isEqualTo(copiedId);
    }

    @Test
    void addressCopyValidationDoesNotPartiallyApplyOrOverwriteAChangedSourceProfile() {
        var original = create();
        original = service.address(alice, original.id(), null, addressInput(original.version(), "收件人", "原地址")).block();
        var saved = original;
        var item = new ProfileAddressService.CopyItem(saved.addresses().getFirst().id(), copyFields("新地址"));
        var requestId = UUID.randomUUID().toString();
        assertStatus(400, () -> service.addConfirmedCopies(alice, new ProfileAddressService.CopyInput(requestId,
            saved.id(), saved.version(), List.of(item, item))).block());
        assertStatus(404, () -> service.addConfirmedCopies(alice, new ProfileAddressService.CopyInput(requestId,
            saved.id(), saved.version(), List.of(item, new ProfileAddressService.CopyItem("missing", copyFields("另一地址"))))).block());
        assertStatus(400, () -> service.addConfirmedCopies(alice, new ProfileAddressService.CopyInput(requestId,
            saved.id(), saved.version(), List.of(new ProfileAddressService.CopyItem(item.sourceAddressId(), copyFields(""))))).block());
        assertThat(service.get(alice, saved.id()).block()).isEqualTo(saved);
        var changed = service.edit(bob, saved.id(), new ProfileInput(null, saved.version(), null, "并发修改", null)).block();
        assertStatus(409, () -> service.addConfirmedCopies(alice, new ProfileAddressService.CopyInput(requestId,
            saved.id(), saved.version(), List.of(item))).block());
        assertThat(service.get(bob, saved.id()).block()).isEqualTo(changed);
        var pending = service.addConfirmedCopies(alice, new ProfileAddressService.CopyInput(requestId,
            saved.id(), changed.version(), List.of(item)));
        when(access.actorFor("alice")).thenReturn(Mono.just(new Actor("alice", false, false, false)));
        assertStatus(403, pending::block);
        assertThat(service.get(bob, saved.id()).block()).isEqualTo(changed);
    }

    @Test
    void addressCopyAuditRecoveryReplaysOriginalCopiesAndRejectsChangedOrDeletedCopies() {
        var original = create();
        original = service.address(alice, original.id(), null, addressInput(original.version(), "收件人", "原地址")).block();
        var item = new ProfileAddressService.CopyItem(original.addresses().getFirst().id(), copyFields("整理后地址"));
        var input = new ProfileAddressService.CopyInput(UUID.randomUUID().toString(), original.id(), original.version(), List.of(item));
        when(writer.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.addConfirmedCopies(alice, input).block());
        var pending = service.get(bob, original.id()).block();
        assertThat(pending.addresses()).hasSize(2);
        assertThat(pending.auditPending()).isTrue();
        successfulAudit();
        var recovered = service.addConfirmedCopies(alice, input).block();
        assertThat(recovered.profile().auditPending()).isFalse();
        assertThat(recovered.profile().addresses()).hasSize(2);
        assertStatus(409, () -> service.addConfirmedCopies(alice, new ProfileAddressService.CopyInput(input.requestId(),
            input.profileId(), recovered.profile().version(), List.of(new ProfileAddressService.CopyItem(
                item.sourceAddressId(), copyFields("篡改原请求内容"))))).block());
        var copiedId = recovered.items().getFirst().addressId();
        var edited = service.address(bob, input.profileId(), copiedId,
            addressInput(recovered.profile().version(), "收件人", "人工更正后的副本")).block();
        assertStatus(409, () -> service.addConfirmedCopies(alice, input).block());
        service.addressState(bob, input.profileId(), copiedId, new State(edited.version(), true)).block();
        assertStatus(409, () -> service.addConfirmedCopies(alice, input).block());
    }

    @Test
    void copyingADeletedSourceIsRejectedWithoutRestoringIt() {
        var original = create();
        original = service.address(alice, original.id(), null, addressInput(original.version(), "收件人", "原地址")).block();
        String sourceId = original.addresses().getFirst().id();
        var deleted = service.addressState(bob, original.id(), sourceId, new State(original.version(), true)).block();
        var input = new ProfileAddressService.CopyInput(UUID.randomUUID().toString(), deleted.id(), deleted.version(),
            List.of(new ProfileAddressService.CopyItem(sourceId, copyFields("整理后地址"))));
        assertStatus(409, () -> service.addConfirmedCopies(alice, input).block());
        assertThat(service.get(bob, deleted.id()).block()).isEqualTo(deleted);
    }

    @Test
    void duplicateCopiesIgnoreSourceAndVerificationAndNeedNoCurrentVersionOrWrite() {
        var original = create();
        original = service.address(alice, original.id(), null, new AddressInput(original.version(), "收件人", null,
            null, "通信地址", null, null, null, null, "旧来源", null)).block();
        var source = original.addresses().getFirst();
        var fields = new ProfileAddressService.AddressFields(" 收件人 ", "  ", " 通信地址 ", " ", null,
            "  ", " ", "AI 整理来源");
        int previousEvents = events.size();
        var input = new ProfileAddressService.CopyInput(UUID.randomUUID().toString(), original.id(), 0L,
            List.of(new ProfileAddressService.CopyItem(source.id(), fields)));
        var result = service.addConfirmedCopies(bob, input).block();
        assertThat(result.items()).containsExactly(new ProfileAddressService.CopyResult(source.id(), source.id(),
            ProfileAddressService.CopyStatus.DUPLICATE));
        assertThat(result.profile().version()).isEqualTo(original.version());
        assertThat(result.profile().addresses().getFirst().verifiedAt()).isNull();
        assertThat(service.get(alice, original.id()).block()).isEqualTo(original);
        assertThat(events).hasSize(previousEvents);
    }

    @Test
    void everyMailingFieldParticipatesInDuplicateComparison() {
        var original = create();
        original = service.address(alice, original.id(), null, new AddressInput(original.version(), "收件人", "国家",
            null, "地址", "100000", "12345", "old@example.test", "说明", "来源", Instant.EPOCH)).block();
        var sourceId = original.addresses().getFirst().id();
        var variants = List.of(
            new ProfileAddressService.AddressFields("另一收件人", "国家", "地址", "100000", "12345", "old@example.test", "说明", "来源"),
            new ProfileAddressService.AddressFields("收件人", "另一国家", "地址", "100000", "12345", "old@example.test", "说明", "来源"),
            new ProfileAddressService.AddressFields("收件人", "国家", "另一地址", "100000", "12345", "old@example.test", "说明", "来源"),
            new ProfileAddressService.AddressFields("收件人", "国家", "地址", "200000", "12345", "old@example.test", "说明", "来源"),
            new ProfileAddressService.AddressFields("收件人", "国家", "地址", "100000", "67890", "old@example.test", "说明", "来源"),
            new ProfileAddressService.AddressFields("收件人", "国家", "地址", "100000", "12345", "new@example.test", "说明", "来源"),
            new ProfileAddressService.AddressFields("收件人", "国家", "地址", "100000", "12345", "old@example.test", "另一说明", "来源"));
        var current = SharedProfileService.addressProfile(original);
        for (var fields : variants) {
            var result = service.addConfirmedCopies(bob, new ProfileAddressService.CopyInput(UUID.randomUUID().toString(),
                original.id(), current.version(), List.of(new ProfileAddressService.CopyItem(sourceId, fields)))).block();
            assertThat(result.items().getFirst().status()).isEqualTo(ProfileAddressService.CopyStatus.ADDED);
            current = result.profile();
        }
        assertThat(current.addresses()).hasSize(8);
    }

    @Test
    void deletedAndOtherProfilesAddressesDoNotSuppressANewCopy() {
        var original = create();
        original = service.address(alice, original.id(), null, addressInput(original.version(), "收件人", "原地址")).block();
        String sourceId = original.addresses().getFirst().id();
        original = service.address(alice, original.id(), null, addressInput(original.version(), "收件人", "整理后地址")).block();
        String deletedId = original.addresses().getLast().id();
        original = service.addressState(alice, original.id(), deletedId, new State(original.version(), true)).block();
        var other = service.create(alice, profileInput("BG2XYZ", null, null)).block();
        service.address(alice, other.id(), null, addressInput(other.version(), "收件人", "整理后地址")).block();
        var result = service.addConfirmedCopies(bob, new ProfileAddressService.CopyInput(UUID.randomUUID().toString(),
            original.id(), original.version(), List.of(new ProfileAddressService.CopyItem(sourceId, copyFields("整理后地址"))))).block();
        assertThat(result.items().getFirst().status()).isEqualTo(ProfileAddressService.CopyStatus.ADDED);
        assertThat(result.items().getFirst().addressId()).isNotEqualTo(deletedId);
        assertThat(service.get(alice, original.id()).block().addresses()).hasSize(3);
        assertThat(service.get(alice, other.id()).block().addresses()).hasSize(1);
    }

    @Test
    void repeatedCandidatesInOneBatchShareOneNewCopyAndReplayTheirActualResults() {
        var original = create();
        original = service.address(alice, original.id(), null, addressInput(original.version(), "收件人一", "原地址一")).block();
        original = service.address(alice, original.id(), null, addressInput(original.version(), "收件人二", "原地址二")).block();
        var input = new ProfileAddressService.CopyInput(UUID.randomUUID().toString(), original.id(), original.version(), List.of(
            new ProfileAddressService.CopyItem(original.addresses().getFirst().id(), copyFields("同一整理地址")),
            new ProfileAddressService.CopyItem(original.addresses().getLast().id(), copyFields("同一整理地址"))));
        var result = service.addConfirmedCopies(alice, input).block();
        assertThat(result.profile().addresses()).hasSize(3);
        assertThat(result.items()).extracting(ProfileAddressService.CopyResult::status)
            .containsExactly(ProfileAddressService.CopyStatus.ADDED, ProfileAddressService.CopyStatus.DUPLICATE);
        assertThat(result.items().getFirst().addressId()).isEqualTo(result.items().getLast().addressId());
        assertThat(service.addConfirmedCopies(alice, input).block()).isEqualTo(result);
        var extended = new ProfileAddressService.CopyInput(input.requestId(), original.id(), result.profile().version(), List.of(
            input.items().getFirst(), new ProfileAddressService.CopyItem(input.items().getLast().sourceAddressId(), copyFields("另一新地址"))));
        assertStatus(409, () -> service.addConfirmedCopies(alice, extended).block());
        assertThat(service.get(alice, original.id()).block().addresses()).hasSize(3);
    }

    @Test
    void concurrentCopiesSkipTheSameResultButRejectANewResultFromAStaleReview() {
        var original = create();
        original = service.address(alice, original.id(), null, addressInput(original.version(), "收件人", "原地址")).block();
        var item = new ProfileAddressService.CopyItem(original.addresses().getFirst().id(), copyFields("整理后地址"));
        var gate = Sinks.<Void>empty();
        when(client.update(any(SharedProfile.class))).thenAnswer(call -> {
            SharedProfile requested = call.getArgument(0);
            return gate.asMono().then(Mono.fromSupplier(() -> persist(requested, false)));
        });
        var first = service.addConfirmedCopies(alice, new ProfileAddressService.CopyInput(UUID.randomUUID().toString(),
            original.id(), original.version(), List.of(item))).toFuture();
        var repeated = service.addConfirmedCopies(bob, new ProfileAddressService.CopyInput(UUID.randomUUID().toString(),
            original.id(), original.version(), List.of(item))).toFuture();
        var changed = service.addConfirmedCopies(bob, new ProfileAddressService.CopyInput(UUID.randomUUID().toString(),
            original.id(), original.version(), List.of(new ProfileAddressService.CopyItem(item.sourceAddressId(), copyFields("另一地址"))))).toFuture();
        assertThat(first).isNotDone();
        assertThat(repeated).isNotDone();
        assertThat(changed).isNotDone();
        gate.tryEmitEmpty();
        assertThat(first.join().items().getFirst().status()).isEqualTo(ProfileAddressService.CopyStatus.ADDED);
        assertThat(repeated.join().items().getFirst().status()).isEqualTo(ProfileAddressService.CopyStatus.DUPLICATE);
        assertThatThrownBy(changed::join).hasCauseInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error.getCause()).getStatusCode().value()).isEqualTo(409));
        assertThat(service.get(alice, original.id()).block().addresses()).hasSize(2);
    }

    @Test
    void aiWebConfirmationUsesWholeAddressDeduplicationWithoutChangingTheManualFlow() {
        var original = create();
        original = service.address(alice, original.id(), null, new AddressInput(original.version(), "收件人", null,
            null, "通信地址", null, null, null, null, "旧来源", null)).block();
        var input = new ProfileAddressService.WebAddressInput(UUID.randomUUID().toString(), original.subject(), original.id(),
            0L, copyFields("通信地址"));
        var result = service.completeAiContact(bob, input, Mono.empty()).block();
        assertThat(result.status()).isEqualTo(ProfileAddressService.CopyStatus.DUPLICATE);
        assertThat(result.addressId()).isEqualTo(original.addresses().getFirst().id());
        assertThat(result.profile().version()).isEqualTo(original.version());
        assertThat(service.get(alice, original.id()).block()).isEqualTo(original);
        var changed = new ProfileAddressService.WebAddressInput(UUID.randomUUID().toString(), original.subject(), original.id(),
            0L, copyFields("新的通信地址"));
        assertStatus(409, () -> service.completeAiContact(bob, changed, Mono.empty()).block());
        assertStatus(403, () -> service.completeAiContact(bob, input, Mono.error(new ResponseStatusException(
            org.springframework.http.HttpStatus.FORBIDDEN))).block());
    }

    @Test
    void aiWebConfirmationCreatesWithoutEmailAndSafelyReplaysOrRejectsChangedAndDeletedResults() {
        var input = new ProfileAddressService.WebAddressInput(UUID.randomUUID().toString(), "BA1ABC", null, null,
            copyFields("新的通信地址"));
        var created = service.completeAiContact(alice, input, Mono.empty()).block();
        assertThat(created.status()).isEqualTo(ProfileAddressService.CopyStatus.ADDED);
        assertThat(created.profile().addresses()).hasSize(1);
        assertThat(created.profile().defaultAddressId()).isNull();
        assertThat(service.get(alice, created.profile().profileId()).block().email()).isNull();
        assertThat(service.completeAiContact(alice, input, Mono.empty()).block()).isEqualTo(created);
        assertStatus(409, () -> service.completeAiContact(alice, new ProfileAddressService.WebAddressInput(input.requestId(),
            input.subject(), null, null, copyFields("换成其他内容")), Mono.empty()).block());
        service.addressState(bob, created.profile().profileId(), created.addressId(), new State(created.profile().version(), true)).block();
        assertStatus(409, () -> service.completeAiContact(alice, input, Mono.empty()).block());
    }

    @Test
    void aiWebConfirmationNormalizesKnownQuerySuffixesAndRejectsAmbiguousCalls() {
        var complex = new ProfileAddressService.WebAddressInput(UUID.randomUUID().toString(), "EA8/BA1ABC/P", null, null,
            copyFields("通信地址"));
        assertStatus(400, () -> service.completeAiContact(alice, complex, Mono.empty()).block());
        assertThat(records).isEmpty();
        var portable = new ProfileAddressService.WebAddressInput(UUID.randomUUID().toString(), " ba1abc/p ", null, null,
            copyFields("通信地址"));
        assertThat(service.completeAiContact(alice, portable, Mono.empty()).block().profile().subject()).isEqualTo("BA1ABC");
    }

    @Test
    void aiWebConfirmationAppendsAndRecoversItsPendingAuditWithoutAddingAnotherAddress() {
        var original = create();
        original = service.address(alice, original.id(), null, addressInput(original.version(), "原收件人", "原地址")).block();
        original = service.defaultAddress(alice, original.id(), new DefaultAddress(original.version(), original.addresses().getFirst().id())).block();
        var input = new ProfileAddressService.WebAddressInput(UUID.randomUUID().toString(), original.subject(), original.id(),
            original.version(), copyFields("新地址"));
        when(writer.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.completeAiContact(bob, input, Mono.empty()).block());
        var pending = service.get(alice, original.id()).block();
        assertThat(pending.addresses()).hasSize(2);
        assertThat(pending.defaultAddressId()).isEqualTo(original.defaultAddressId());
        assertThat(pending.addresses().getFirst()).isEqualTo(original.addresses().getFirst());
        successfulAudit();
        var recovered = service.completeAiContact(bob, input, Mono.empty()).block();
        assertThat(recovered.status()).isEqualTo(ProfileAddressService.CopyStatus.ADDED);
        assertThat(recovered.profile().auditPending()).isFalse();
        assertThat(recovered.profile().addresses()).hasSize(2);
        assertThat(recovered.profile().addresses().getLast().verifiedAt()).isEqualTo(pending.addresses().getLast().verifiedAt());
        assertThat(service.completeAiContact(bob, input, Mono.empty()).block()).isEqualTo(recovered);
    }

    @Test
    void queuedAddressCopiesRecheckOperatorAndDoNotSaveAfterRoleRevocation() {
        var original = create();
        original = service.address(alice, original.id(), null, addressInput(original.version(), "收件人", "原地址")).block();
        var gate = Sinks.<Void>empty();
        var holding = operations.run(gate::asMono).toFuture();
        var pending = service.addConfirmedCopies(alice, new ProfileAddressService.CopyInput(UUID.randomUUID().toString(),
            original.id(), original.version(), List.of(new ProfileAddressService.CopyItem(
                original.addresses().getFirst().id(), copyFields("整理后地址"))))).toFuture();
        assertThat(pending).isNotDone();
        when(access.actorFor("alice")).thenReturn(Mono.just(new Actor("alice", false, false, false)));
        gate.tryEmitEmpty();
        holding.join();
        assertThatThrownBy(pending::join).hasCauseInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error.getCause()).getStatusCode().value()).isEqualTo(403));
        assertThat(service.get(bob, original.id()).block()).isEqualTo(original);
    }

    private static ProfileAddressService.AddressFields copyFields(String address) {
        return new ProfileAddressService.AddressFields("收件人", null, address, null, null, null, null, "原资料");
    }

    @Test
    void manualEquipmentCandidatesRequireApprovedModelsAndAliasesDeduplicateByModelIdentity() {
        var saved = create();
        assertStatus(400, () -> service.candidate(alice, saved.id(), null,
            new CandidateInput(saved.version(), SharedProfile.Field.RIG, "未整理设备", null)).block());
        var model = model("rig-1", "ICOM", "IC-7300", false);
        when(equipment.find(EquipmentModel.Category.RIG, "7300")).thenReturn(Mono.just(model));
        when(equipment.find(EquipmentModel.Category.RIG, "IC 7300")).thenReturn(Mono.just(model));
        var first = service.candidate(alice, saved.id(), null,
            new CandidateInput(saved.version(), SharedProfile.Field.RIG, "7300", "对方提供")).block();
        assertThat(first.candidates()).singleElement().satisfies(candidate -> {
            assertThat(candidate.value()).isEqualTo("ICOM IC-7300");
            assertThat(candidate.modelId()).isEqualTo("rig-1");
        });
        var same = service.candidate(bob, first.id(), null,
            new CandidateInput(first.version(), SharedProfile.Field.RIG, "IC 7300", null)).block();
        assertThat(same).isEqualTo(first);
        String candidateId = first.candidates().getFirst().id();
        var deleted = service.candidateState(bob, first.id(), candidateId, new State(first.version(), true)).block();
        assertStatus(409, () -> service.candidate(alice, first.id(), null,
            new CandidateInput(deleted.version(), SharedProfile.Field.RIG, "IC 7300", null)).block());
        when(client.fetch(EquipmentModel.class, "rig-1")).thenReturn(Mono.just(model));
        var restored = service.candidateState(alice, first.id(), candidateId, new State(deleted.version(), false)).block();
        assertThat(restored.candidates()).singleElement().satisfies(candidate -> {
            assertThat(candidate.id()).isEqualTo(candidateId);
            assertThat(candidate.createdAt()).isEqualTo(first.candidates().getFirst().createdAt());
            assertThat(candidate.deleted()).isFalse();
        });
    }

    @Test
    void deletedOfficialModelsCannotCreateOrRestoreUsedCandidates() {
        var saved = create();
        when(equipment.find(EquipmentModel.Category.RIG, "停用设备")).thenReturn(
            Mono.just(model("rig-1", null, "停用设备", true)));
        assertStatus(400, () -> service.candidate(alice, saved.id(), null,
            new CandidateInput(saved.version(), SharedProfile.Field.RIG, "停用设备", null)).block());
        when(equipment.find(EquipmentModel.Category.RIG, "有效设备")).thenReturn(
            Mono.just(model("rig-2", null, "有效设备", false)));
        var used = add(saved, SharedProfile.Field.RIG, "有效设备");
        String candidateId = used.candidates().getFirst().id();
        var deleted = service.candidateState(alice, used.id(), candidateId, new State(used.version(), true)).block();
        when(client.fetch(EquipmentModel.class, "rig-2")).thenReturn(
            Mono.just(model("rig-2", null, "有效设备", true)));
        assertStatus(400, () -> service.candidateState(bob, used.id(), candidateId,
            new State(deleted.version(), false)).block());
        assertThat(service.get(alice, used.id()).block()).isEqualTo(deleted);
    }

    @Test
    void scalarCandidatesDeduplicateWithinFieldAndPreserveOriginalHistoryOnExplicitRestore() {
        var saved = create();
        var first = add(saved, SharedProfile.Field.POWER, "0.00");
        assertThat(first.candidates().getFirst().value()).isEqualTo("0");
        assertThat(add(first, SharedProfile.Field.POWER, "0")).isEqualTo(first);
        var qth = add(first, SharedProfile.Field.QTH, "北京 海淀");
        assertThat(add(qth, SharedProfile.Field.QTH, "北京海淀")).isEqualTo(qth);
        var grid = add(qth, SharedProfile.Field.GRID, "OM89");
        assertThat(add(grid, SharedProfile.Field.GRID, "om89")).isEqualTo(grid);
        assertStatus(400, () -> add(grid, SharedProfile.Field.GRID, "ZZ99"));
        assertStatus(400, () -> add(grid, SharedProfile.Field.POWER, "-1"));
        String id = first.candidates().getFirst().id();
        var deleted = service.candidateState(alice, grid.id(), id, new State(grid.version(), true)).block();
        assertStatus(409, () -> add(deleted, SharedProfile.Field.POWER, "0.0"));
        var restored = service.candidateState(bob, deleted.id(), id, new State(deleted.version(), false)).block();
        assertThat(restored.candidates().getFirst().id()).isEqualTo(id);
        assertThat(restored.candidates().getFirst().createdBy()).isEqualTo("alice");
        assertThat(restored.candidates().getFirst().updatedBy()).isEqualTo("bob");
        assertThat(restored.candidates()).hasSize(3);
    }

    @Test
    void candidateEditsAndRestorationCannotIntroduceDuplicateValues() {
        var saved = add(add(create(), SharedProfile.Field.QTH, "北京"), SharedProfile.Field.QTH, "上海");
        String second = saved.candidates().get(1).id();
        assertStatus(409, () -> service.candidate(alice, saved.id(), second,
            new CandidateInput(saved.version(), null, "北 京", null)).block());
        var deleted = service.candidateState(alice, saved.id(), second, new State(saved.version(), true)).block();
        // Defensive coverage for old/imported duplicates: a restore must preserve the uniqueness rule.
        var record = records.get(saved.id());
        var before = record.getSpec();
        var duplicate = new SharedProfile.Candidate(second, SharedProfile.Field.QTH, "北 京", null, null,
            true, "alice", before.createdAt(), "alice", before.updatedAt());
        record.setSpec(new SharedProfile.Spec(before.subject(), before.note(), before.email(), before.deleted(),
            List.of(before.candidates().getFirst(), duplicate), before.addresses(), before.defaultAddressId(),
            before.createdBy(), before.createdAt(), before.updatedBy(), before.updatedAt()));
        assertStatus(409, () -> service.candidateState(bob, saved.id(), second, new State(deleted.version(), false)).block());
    }

    @Test
    void addressesAreWholeGroupsAndDeletingDefaultClearsItInTheSameAggregateWrite() {
        var saved = create();
        assertStatus(400, () -> service.address(alice, saved.id(), null, addressInput(saved.version(), "", "地址一")).block());
        assertStatus(400, () -> service.address(alice, saved.id(), null, addressInput(saved.version(), "甲", "")).block());
        var first = service.address(alice, saved.id(), null, addressInput(saved.version(), "甲", "地址一")).block();
        var second = service.address(bob, saved.id(), null, addressInput(first.version(), "乙", "地址二")).block();
        assertThat(second.defaultAddressId()).isNull();
        String firstId = second.addresses().getFirst().id();
        String secondId = second.addresses().get(1).id();
        var selected = service.defaultAddress(alice, saved.id(), new DefaultAddress(second.version(), firstId)).block();
        var switched = service.defaultAddress(bob, saved.id(), new DefaultAddress(selected.version(), secondId)).block();
        assertThat(switched.defaultAddressId()).isEqualTo(secondId);
        assertThat(switched.addresses()).hasSize(2);
        assertStatus(404, () -> service.defaultAddress(alice, saved.id(), new DefaultAddress(switched.version(), "foreign-address")).block());
        var deleted = service.addressState(bob, saved.id(), secondId, new State(switched.version(), true)).block();
        assertThat(deleted.defaultAddressId()).isNull();
        assertThat(deleted.addresses().get(1).deleted()).isTrue();
        assertStatus(400, () -> service.defaultAddress(alice, saved.id(), new DefaultAddress(deleted.version(), secondId)).block());
        var restored = service.addressState(alice, saved.id(), secondId, new State(deleted.version(), false)).block();
        assertThat(restored.defaultAddressId()).isNull();
        assertThat(restored.addresses().get(1).id()).isEqualTo(secondId);
        assertThat(restored.addresses().get(1).recipient()).isEqualTo("乙");
        assertThat(restored.addresses().get(1).verifiedAt()).isEqualTo(Instant.parse("2026-10-20T10:00:00Z"));
    }

    @Test
    void addressEditPreservesIdCreationAndOmittedOptionalFieldsRemainUnknown() {
        var first = create();
        var saved = service.address(alice, first.id(), null, addressInput(first.version(), "甲", "地址一")).block();
        var original = saved.addresses().getFirst();
        var edited = service.address(bob, first.id(), original.id(), addressInput(saved.version(), "乙", "中文新地址")).block();
        var address = edited.addresses().getFirst();
        assertThat(address.id()).isEqualTo(original.id());
        assertThat(address.createdAt()).isEqualTo(original.createdAt());
        assertThat(address.createdBy()).isEqualTo("alice");
        assertThat(address.updatedBy()).isEqualTo("bob");
        assertThat(address.addressLine2()).isEqualTo("中文新地址");
        assertThat(address.country()).isNull();
        assertThat(address.postalCode()).isNull();
        assertThat(address.phone()).isNull();
        assertThat(address.email()).isNull();
    }

    @Test
    void historicalMissingRecipientCanBeCompletedWithoutInventingCreationFactsOrRelaxingValidation() {
        var saved = create();
        var record = records.get(saved.id());
        var before = record.getSpec();
        var address = new SharedProfile.Address("historical-address", null, null, null, "原地址", null,
            null, null, "原备注", null, null, false, null, null, null, null);
        record.setSpec(new SharedProfile.Spec(before.subject(), null, null, false, List.of(), List.of(address),
            null, null, null, null, null));
        assertStatus(400, () -> service.address(bob, saved.id(), address.id(),
            addressInput(saved.version(), "", "原地址")).block());
        var corrected = service.address(bob, saved.id(), address.id(), new AddressInput(saved.version(),
            "已核对收件人", null, null, "原地址", null, null, null, "原备注", null, null)).block();
        var next = corrected.addresses().getFirst();
        assertThat(next.id()).isEqualTo(address.id());
        assertThat(next.recipient()).isEqualTo("已核对收件人");
        assertThat(next.instructions()).isEqualTo("原备注");
        assertThat(next.createdBy()).isNull();
        assertThat(next.createdAt()).isNull();
        assertThat(next.updatedBy()).isEqualTo("bob");
        assertThat(next.updatedAt()).isNotNull();
        assertThat(corrected.createdAt()).isNull();
        assertThat(corrected.defaultAddressId()).isNull();
    }

    @Test
    void historicalMissingAddressCanBeCompletedWhileNewAddressStillRequiresIt() {
        var saved = create();
        var record = records.get(saved.id());
        var before = record.getSpec();
        var address = new SharedProfile.Address("historical-address", "甲", null, null, null, null,
            null, null, null, null, null, false, null, null, null, null);
        record.setSpec(new SharedProfile.Spec(before.subject(), null, null, false, List.of(), List.of(address),
            null, null, null, null, null));
        assertStatus(400, () -> service.address(bob, saved.id(), address.id(),
            addressInput(saved.version(), "甲", "")).block());
        var corrected = service.address(bob, saved.id(), address.id(),
            addressInput(saved.version(), "甲", "已核对地址")).block();
        assertThat(corrected.addresses().getFirst().addressLine2()).isEqualTo("已核对地址");
        assertThat(corrected.addresses().getFirst().createdBy()).isNull();
        assertThat(corrected.addresses().getFirst().createdAt()).isNull();
    }

    @Test
    void allPublicOperationsRecheckCurrentOperatorStatusAndVersion() {
        var saved = create();
        var deferred = service.edit(alice, saved.id(), new ProfileInput(null, saved.version(), null, "尚未执行", null));
        when(access.actorFor("alice")).thenReturn(Mono.just(new Actor("alice", false, false, false)));
        assertStatus(403, deferred::block);
        assertStatus(403, () -> service.get(alice, saved.id()).block());
        assertStatus(403, () -> service.list(alice, null, false, 1, 20, Sort.Direction.ASC).block());
        assertStatus(403, () -> service.retryAudit(alice, saved.id()).block());
        assertStatus(403, () -> service.candidate(alice, saved.id(), null,
            new CandidateInput(saved.version(), SharedProfile.Field.QTH, "北京", null)).block());
        assertStatus(409, () -> service.edit(bob, saved.id(), new ProfileInput(null, saved.version() - 1,
            null, "版本过时", null)).block());
        assertThat(service.get(bob, saved.id()).block()).isEqualTo(saved);
    }

    @Test
    void concurrentCreatesOfOneSubjectCannotCreateTwoProfiles() {
        var gate = Sinks.<Void>empty();
        when(client.create(any(SharedProfile.class))).thenAnswer(call -> {
            SharedProfile requested = call.getArgument(0);
            return gate.asMono().then(Mono.fromSupplier(() -> persist(requested, true)));
        });
        var first = service.create(alice, profileInput("BA1ABC", null, null)).toFuture();
        var second = service.create(bob, profileInput("BA1ABC", null, null)).toFuture();
        assertThat(first).isNotDone();
        assertThat(second).isNotDone();
        assertThat(records).isEmpty();
        gate.tryEmitEmpty();
        assertThat(first.join().createdBy()).isEqualTo("alice");
        assertThatThrownBy(second::join).hasCauseInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error.getCause()).getStatusCode().value()).isEqualTo(409));
        assertThat(records).hasSize(1);
        assertThat(events).hasSize(1);
    }

    @Test
    void queuedActionRechecksRoleAfterEarlierOperationCompletes() {
        var gate = Sinks.<Void>empty();
        when(client.create(any(SharedProfile.class))).thenAnswer(call -> {
            SharedProfile requested = call.getArgument(0);
            return gate.asMono().then(Mono.fromSupplier(() -> persist(requested, true)));
        });
        var first = service.create(alice, profileInput("BA1ABC", null, null)).toFuture();
        var queued = service.create(bob, profileInput("BG2XYZ", null, null)).toFuture();
        assertThat(queued).isNotDone();
        when(access.actorFor("bob")).thenReturn(Mono.just(new Actor("bob", false, false, false)));
        gate.tryEmitEmpty();
        first.join();
        assertThatThrownBy(queued::join).hasCauseInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error.getCause()).getStatusCode().value()).isEqualTo(403));
        assertThat(records).hasSize(1);
        assertThat(events).hasSize(1);
    }

    @Test
    void storageCasConflictIsAnErrorAndDoesNotReportOrAuditAnUnwrittenCandidate() {
        var saved = create();
        when(client.update(any(SharedProfile.class))).thenReturn(
            Mono.error(new OptimisticLockingFailureException("concurrent storage update")));
        assertStatus(409, () -> add(saved, SharedProfile.Field.QTH, "北京"));
        assertThat(service.get(bob, saved.id()).block()).isEqualTo(saved);
        assertThat(records.get(saved.id()).getSpec().candidates()).isEmpty();
        assertThat(events).hasSize(1);
    }

    @Test
    void failedAuditLeavesPersistentTaskAndBlocksFurtherMutationUntilExplicitRecovery() {
        var input = profileInput("BA1ABC", "中文说明", null);
        when(writer.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.create(alice, input).block());
        String id = RequestIdentity.name("profile", "alice", input.requestId());
        var pending = service.get(bob, id).block();
        assertThat(pending.auditPending()).isTrue();
        var event = records.get(id).getPendingAudit();
        assertStatus(409, () -> service.edit(bob, id, new ProfileInput(null, pending.version(), null, "覆盖", null)).block());
        assertStatus(409, () -> service.state(bob, id, new State(pending.version(), true)).block());
        successfulAudit();
        var recovered = service.retryAudit(bob, id).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.updatedBy()).isEqualTo("alice");
        assertThat(recovered.createdAt()).isEqualTo(pending.createdAt());
        assertThat(events.values()).containsExactly(event);
        assertThat(service.create(alice, input).block()).isEqualTo(recovered);
    }

    private ProfileView create() { return service.create(alice, profileInput("BA1ABC", null, null)).block(); }

    private ProfileView add(ProfileView profile, SharedProfile.Field field, String value) {
        return service.candidate(alice, profile.id(), null, new CandidateInput(profile.version(), field, value, null)).block();
    }

    private static ProfileInput profileInput(String subject, String note, String email) {
        return new ProfileInput(UUID.randomUUID().toString(), null, subject, note, email);
    }

    private static AddressInput addressInput(Long version, String recipient, String address) {
        return new AddressInput(version, recipient, null, null, address, null, null, null, null, "对方提供",
            Instant.parse("2026-10-20T10:00:00Z"));
    }

    private static EquipmentModel model(String id, String brand, String name, boolean deleted) {
        Instant at = Instant.parse("2026-10-20T09:00:00Z");
        var model = new EquipmentModel();
        model.setMetadata(RequestIdentity.metadata(id));
        model.setSpec(new EquipmentModel.Spec(EquipmentModel.Category.RIG, brand, name, List.of(), null, null,
            deleted, EquipmentModel.Review.APPROVED, null, null, "alice", at, "alice", at));
        return model;
    }

    private void successfulAudit() {
        when(writer.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            var previous = events.putIfAbsent(event.id(), event);
            assertThat(previous == null || previous.equals(event)).isTrue();
        }));
    }

    private SharedProfile persist(SharedProfile value, boolean create) {
        var saved = copy(value);
        String id = saved.getMetadata().getName();
        if (create) { saved.getMetadata().setVersion(1L); }
        else {
            var previous = records.get(id);
            if (!previous.getMetadata().getVersion().equals(saved.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale storage version");
            }
            saved.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
        }
        records.put(id, copy(saved));
        return copy(saved);
    }

    private static SharedProfile copy(SharedProfile value) {
        if (value == null) { return null; }
        var copied = new SharedProfile();
        copied.setMetadata(RequestIdentity.metadata(value.getMetadata().getName()));
        copied.getMetadata().setVersion(value.getMetadata().getVersion());
        // Specs, their lists, and audit records are immutable; metadata is the mutable storage envelope.
        copied.setSpec(value.getSpec());
        copied.setCreationDigest(value.getCreationDigest());
        copied.setPendingAudit(value.getPendingAudit());
        return copied;
    }

    private static void assertStatus(int status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
