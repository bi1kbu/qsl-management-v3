package com.bi1kbu.qsl.reference;

import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;
import static run.halo.app.extension.index.query.Queries.not;
import static run.halo.app.extension.index.query.Queries.startsWith;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.PostalAddress;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.reference.ReferenceModels.AddressInput;
import com.bi1kbu.qsl.reference.ReferenceModels.BasicContactResult;
import com.bi1kbu.qsl.reference.ReferenceModels.BasicContactStatus;
import com.bi1kbu.qsl.reference.ReferenceModels.CandidateInput;
import com.bi1kbu.qsl.reference.ReferenceModels.CompleteContactInput;
import com.bi1kbu.qsl.reference.ReferenceModels.ContactFollowUp;
import com.bi1kbu.qsl.reference.ReferenceModels.ContactFollowUpStatus;
import com.bi1kbu.qsl.reference.ReferenceModels.DefaultAddress;
import com.bi1kbu.qsl.reference.ReferenceModels.Page;
import com.bi1kbu.qsl.reference.ReferenceModels.ProfileInput;
import com.bi1kbu.qsl.reference.ReferenceModels.ProfileView;
import com.bi1kbu.qsl.reference.ReferenceModels.State;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.spi.ProfileAddressService;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Condition;

@Component
public class SharedProfileService {
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final ReferenceAudit audit;
    private final AccessControl access;
    private final EquipmentService equipment;
    private final ProfileClaimLifecycle claims;

    public SharedProfileService(ReactiveExtensionClient client, ReferenceOperations operations,
                                ReferenceAudit audit, AccessControl access, EquipmentService equipment, ProfileClaimLifecycle claims) {
        this.client = client;
        this.operations = operations;
        this.audit = audit;
        this.access = access;
        this.equipment = equipment;
        this.claims = claims;
    }

    public Mono<Page<ProfileView>> list(Actor actor, String query, boolean deleted, int page, int size,
                                       Sort.Direction order) {
        return authorized(actor, current -> {
            if (page < 1 || size < 1 || size > 100) {
                return Mono.error(InputText.invalid("页码须大于 0，每页条数须为 1–100"));
            }
            String text = CallsignSubject.searchTerm(InputText.optional(query, "检索内容", 500));
            var options = ListOptions.builder().andQuery(equal("deleted", Boolean.toString(deleted)));
            if (text != null) { options.andQuery(contains("search", ReferenceText.key(text))); }
            return client.listBy(SharedProfile.class, options.build(), PageRequestImpl.of(page, size,
                    Sort.by(new Sort.Order(order, "subject"), Sort.Order.asc("metadata.name"))))
                .flatMap(result -> claims.claimedProfiles(result.getItems().stream().map(value -> value.getMetadata().getName()).toList())
                    .map(claimed -> new Page<>(result.getItems().stream().map(value -> view(value, current, claimed.contains(value.getMetadata().getName()))).toList(),
                        page, size, result.getTotal())));
        });
    }

    /** Console RBAC and current-account checks are applied at the subject suggestions endpoint. */
    public Mono<List<String>> subjectSuggestions(String query, int limit) {
        if (limit < 1 || limit > 20) {
            throw InputText.invalid("limit 须为 1–20");
        }
        String text = InputText.optional(query, "主体呼号片段", 64);
        if (text == null) {
            return Mono.just(List.of());
        }
        String key = CallsignSubject.searchTerm(text);
        Condition exact = equal("subject", key);
        Condition prefix = startsWith("subject", key);
        return operations.run(() -> Flux.concat(
                subjectsMatching(exact),
                subjectsMatching(prefix, not(exact)),
                subjectsMatching(contains("subject", key), not(prefix)))
            .distinct().take(limit).collectList());
    }

    private Flux<String> subjectsMatching(Condition condition, Condition... exclusions) {
        var options = ListOptions.builder().andQuery(equal("deleted", "false")).andQuery(condition);
        for (var exclusion : exclusions) {
            options.andQuery(exclusion);
        }
        return Flux.defer(() -> client.listAll(SharedProfile.class, options.build(), Sort.by("subject")))
            .filter(profile -> profile.getMetadata().getDeletionTimestamp() == null)
            .map(profile -> profile.getSpec().subject());
    }

    public Mono<ProfileView> get(Actor actor, String id) {
        return authorized(actor, current -> require(id).flatMap(value -> view(value, current)));
    }

    static ProfileAddressService.Profile addressProfile(ProfileView profile) {
        return new ProfileAddressService.Profile(profile.id(), profile.version(), profile.subject(),
            profile.addresses().stream().filter(address -> !address.deleted())
                .map(SharedProfileService::addressView).toList(), profile.defaultAddressId(), profile.auditPending());
    }

    static ProfileAddressService.Address addressView(SharedProfile.Address address) {
        var postal = new PostalAddress(address.addressLine1(), address.addressLine2());
        return new ProfileAddressService.Address(address.id(), new ProfileAddressService.AddressFields(
            address.recipient(), address.country(), postal.text(), address.postalCode(), address.phone(),
            address.email(), address.instructions(), address.source()), address.verifiedAt());
    }

    private static AddressInput addressInput(Long version, ProfileAddressService.AddressFields fields,
                                             SharedProfile.Address source) {
        // 外部插件只传整段地址。原文未改时沿用已知分行，不猜测新文本的行政区。
        var postal = new PostalAddress(null, fields.address());
        if (source != null) {
            var original = new PostalAddress(source.addressLine1(), source.addressLine2());
            if (Objects.equals(original.text(), fields.address())) { postal = original; }
        }
        return new AddressInput(version, fields.recipient(), fields.country(),
            postal.addressLine1(), postal.addressLine2(), fields.postalCode(), fields.phone(), fields.email(),
            fields.instructions(), fields.source(), null);
    }

    Mono<Page<ContactFollowUp>> contactFollowUps(Actor actor, Set<String> subjects,
                                                  ContactFollowUpStatus status, int page, int size) {
        return authorized(actor, current -> Flux.fromIterable(subjects).sort().buffer(100)
            .concatMap(batch -> client.listAll(SharedProfile.class,
                    ListOptions.builder().andQuery(in("subject", Set.copyOf(batch))).build(), Sort.by("subject"))
                .collectMap(profile -> profile.getSpec().subject())
                .flatMapMany(profiles -> Flux.fromIterable(batch).<ContactFollowUp>handle((subject, sink) -> {
                    var profile = profiles.get(subject);
                    if (profile == null) {
                        sink.next(new ContactFollowUp(subject, null, false, true, true));
                    } else {
                        var spec = profile.getSpec();
                        boolean missingEmail = !hasContactEmail(spec);
                        boolean missingAddress = !hasMailingAddress(spec);
                        if (spec.deleted() || missingEmail || missingAddress) {
                            sink.next(new ContactFollowUp(subject, profile.getMetadata().getName(), spec.deleted(),
                                missingEmail, missingAddress));
                        }
                    }
                })))
            .filter(item -> status == null || switch (status) {
                case MISSING_PROFILE -> item.profileId() == null;
                case MISSING_EMAIL -> !item.deleted() && item.profileId() != null && item.missingEmail();
                case MISSING_ADDRESS -> !item.deleted() && item.profileId() != null && item.missingAddress();
                case DELETED -> item.deleted();
            })
            .collectList().map(items -> {
                int start = (int) Math.min((long) (page - 1) * size, items.size());
                int end = start + Math.min(size, items.size() - start);
                return new Page<>(List.copyOf(items.subList(start, end)), page, size, items.size());
            }));
    }

    Mono<BasicContactResult> contactLookupBlock(Actor actor, String subject) {
        return authorized(actor, current -> bySubject(subject).mapNotNull(SharedProfileService::contactLookupBlock));
    }

    private static BasicContactResult contactLookupBlock(SharedProfile profile) {
        BasicContactStatus status = profile.getSpec().deleted() ? BasicContactStatus.DELETED
            : profile.getPendingAudit() != null ? BasicContactStatus.AUDIT_PENDING : null;
        return status == null ? null : new BasicContactResult(status, profile.getMetadata().getName(), null);
    }

    private static BasicContactResult basicContactBlock(SharedProfile profile) {
        var blocked = contactLookupBlock(profile);
        if (blocked != null) { return blocked; }
        var spec = profile.getSpec();
        BasicContactStatus status = hasContactEmail(spec) ? BasicContactStatus.ALREADY_HAS_EMAIL : null;
        return status == null ? null : new BasicContactResult(status, profile.getMetadata().getName(),
            status == BasicContactStatus.ALREADY_HAS_EMAIL && hasEmail(spec.email()) ? spec.email() : null);
    }

    Mono<BasicContactResult> saveBasicContact(Actor actor, String subject, String address,
                                             Mono<Void> requireReadableContactBeforeWrite) {
        return authorized(actor, current -> requireReadableContactBeforeWrite.then(Mono.defer(() -> {
            String email = ReferenceText.email(address);
            if (email == null) { return Mono.error(InputText.invalid("须提供 QRZ 联系邮箱")); }
            return bySubject(subject).flatMap(profile -> {
                // Recheck the latest profile under the write lock after the external lookup.
                var blocked = basicContactBlock(profile);
                if (blocked != null) { return Mono.just(blocked); }
                var before = profile.getSpec();
                Instant now = Instant.now();
                profile.setSpec(spec(before, before.note(), email, false, before.candidates(),
                    before.addresses(), before.defaultAddressId(), current, now));
                return save(profile, before, current, now, "QRZ_BASIC_UPDATE", "qrz-basic:" + UUID.randomUUID())
                    .map(saved -> new BasicContactResult(BasicContactStatus.UPDATED, saved.getMetadata().getName(), email));
            }).switchIfEmpty(Mono.defer(() -> {
                Instant now = Instant.now();
                var profile = newProfile(subject, "profile-" + UUID.randomUUID(), current, now);
                profile.setSpec(spec(profile.getSpec(), null, email, false, List.of(), List.of(), null, current, now));
                return save(profile, null, current, now, "QRZ_BASIC_CREATE", "create")
                    .map(saved -> new BasicContactResult(BasicContactStatus.CREATED, saved.getMetadata().getName(), email));
            }));
        })));
    }

    public Mono<ProfileView> completeContact(Actor actor, CompleteContactInput input,
                                              Mono<Void> requireReadableContactBeforeWrite) {
        return authorized(actor, current -> requireReadableContactBeforeWrite.then(Mono.defer(() -> {
            if (input.address() == null) { return Mono.error(InputText.invalid("须提供已核对的完整地址")); }
            String subject = CallsignSubject.resolve(input.subject(), input.subject());
            String profileId = InputText.optional(input.profileId(), "档案编号", 128);
            String addressId = RequestIdentity.name("qrz-address", current.username(), input.requestId());
            Instant now = Instant.now();
            var address = confirmedContactAddress(current.username(), addressId, input.address(), now, now);
            String command = "qrz-complete:" + addressId;
            if (profileId != null) {
                return require(profileId).flatMap(profile -> {
                    if (!subject.equals(profile.getSpec().subject())) {
                        return Mono.error(InputText.invalid("核对呼号与当前档案不一致"));
                    }
                    if (profile.getSpec().deleted()) {
                        return Mono.error(ReferenceAudit.conflict("此档案已删除，请先人工恢复"));
                    }
                    var previous = profile.getSpec().addresses().stream()
                        .filter(item -> item.id().equals(addressId)).findFirst();
                    if (previous.isPresent()) {
                        var saved = previous.get();
                        var replay = confirmedContactAddress(current.username(), addressId, input.address(),
                            saved.verifiedAt(), now);
                        if (saved.deleted() || !sameAddress(saved, replay)) {
                            return Mono.error(ReferenceAudit.conflict("此请求已保存的地址发生变化，请重新核对"));
                        }
                        return finishCompleteContact(profile, command);
                    }
                    editable(profile, input.address().version());
                    var before = profile.getSpec();
                    // Unverified entries remain historical facts; this confirmation creates its own verified address.
                    boolean alreadySaved = before.addresses().stream()
                        .filter(item -> !item.deleted() && item.verifiedAt() != null)
                        .anyMatch(item -> sameAddress(item, confirmedContactAddress(current.username(), addressId,
                            input.address(), item.verifiedAt(), now)));
                    if (alreadySaved) { return Mono.just(profile); }
                    var addresses = new ArrayList<>(before.addresses());
                    addresses.add(address);
                    profile.setSpec(spec(before, before.note(), before.email(), false, before.candidates(),
                        addresses, before.defaultAddressId(), current, now));
                    return save(profile, before, current, now, "QRZ_COMPLETE_ADDRESS", command);
                }).flatMap(value -> view(value, current));
            }
            if (input.address().version() != null) {
                return Mono.error(InputText.invalid("新建档案不能提供既有资料版本"));
            }
            String id = RequestIdentity.name("profile-complete", current.username(), input.requestId());
            String digest = contactDigest(subject, address);
            return fetch(id).flatMap(existing -> {
                if (!digest.equals(existing.getCreationDigest())) {
                    return Mono.error(ReferenceAudit.conflict("此请求编号已用于其他建档内容，请重新发起"));
                }
                if (existing.getSpec().deleted() || existing.getSpec().addresses().stream()
                    .noneMatch(item -> item.id().equals(addressId) && !item.deleted())) {
                    return Mono.error(ReferenceAudit.conflict("原建档资料或地址已删除，请重新读取核对"));
                }
                return finishCompleteContact(existing, command);
            }).switchIfEmpty(Mono.defer(() -> bySubject(subject)
                .flatMap(existing -> Mono.<SharedProfile>error(ReferenceAudit.conflict(
                    existing.getSpec().deleted() ? "同主体档案已删除，请人工恢复原档案" : "此呼号已有档案，请重新读取核对后追加地址")))
                .switchIfEmpty(Mono.defer(() -> {
                    var profile = newProfile(subject, id, current, now);
                    profile.setCreationDigest(digest);
                    profile.setSpec(spec(profile.getSpec(), null, null, false, List.of(), List.of(address), null, current, now));
                    return save(profile, null, current, now, "QRZ_COMPLETE_CREATE", command);
                })))).flatMap(value -> view(value, current));
        })));
    }

    Mono<ProfileAddressService.ApplyResult> addConfirmedCopies(Actor actor, ProfileAddressService.CopyInput input) {
        return authorized(actor, current -> {
            if (input == null || input.items() == null || input.items().isEmpty() || input.items().size() > 100) {
                throw InputText.invalid("每次须确认 1–100 组地址副本");
            }
            String profileId = InputText.required(input.profileId(), "档案编号", 128);
            String requestKey = RequestIdentity.name("copy", current.username() + ":" + profileId, input.requestId());
            String command = "ai-copy:" + requestKey;
            return require(profileId).flatMap(profile -> {
                if (profile.getSpec().deleted()) { throw ReferenceAudit.conflict("此档案已删除，请先恢复档案"); }
                var before = profile.getSpec();
                Instant now = Instant.now();
                var priorCopies = before.addresses().stream()
                    .filter(item -> item.id().startsWith(requestKey + "-"))
                    .collect(java.util.stream.Collectors.toMap(SharedProfile.Address::id, Function.identity()));
                var candidates = new LinkedHashMap<String, SharedProfile.Address>();
                for (var item : input.items()) {
                    if (item == null || item.fields() == null) { throw InputText.invalid("须提供已核对的完整地址"); }
                    String sourceId = InputText.required(item.sourceAddressId(), "来源地址编号", 128);
                    if (candidates.containsKey(sourceId)) { throw InputText.invalid("不能重复提交同一组来源地址"); }
                    var source = editableAddress(profile, sourceId);
                    String id = copyAddressId(requestKey, sourceId);
                    // 重放时来源可能已编辑，按此请求保存的副本还原原有分行。
                    var address = addressInput(input.reviewedVersion(), item.fields(), priorCopies.getOrDefault(id, source));
                    candidates.put(sourceId, confirmedContactAddress(current.username(), id, address, now, now));
                }
                var proposedIds = candidates.values().stream().map(SharedProfile.Address::id)
                    .collect(java.util.stream.Collectors.toSet());
                if (!proposedIds.containsAll(priorCopies.keySet())) {
                    throw ReferenceAudit.conflict("此请求已保存的地址副本与本次确认项不一致，请重新发起");
                }
                var addresses = new ArrayList<>(before.addresses());
                var results = new ArrayList<ProfileAddressService.CopyResult>();
                for (var entry : candidates.entrySet()) {
                    var candidate = entry.getValue();
                    var replay = priorCopies.get(candidate.id());
                    if (replay != null) {
                        requireUnchangedCopy(replay, candidate);
                        results.add(new ProfileAddressService.CopyResult(entry.getKey(), candidate.id(),
                            ProfileAddressService.CopyStatus.ADDED));
                        continue;
                    }
                    var duplicate = matchingAiAddress(addresses, candidate);
                    if (duplicate != null) {
                        results.add(new ProfileAddressService.CopyResult(entry.getKey(), duplicate.id(),
                            ProfileAddressService.CopyStatus.DUPLICATE));
                        continue;
                    }
                    if (!priorCopies.isEmpty()) {
                        throw ReferenceAudit.conflict("此请求已执行，不能加入新的地址副本，请重新发起");
                    }
                    addresses.add(candidate);
                    results.add(new ProfileAddressService.CopyResult(entry.getKey(), candidate.id(),
                        ProfileAddressService.CopyStatus.ADDED));
                }
                Mono<SharedProfile> saved;
                if (addresses.size() == before.addresses().size()) {
                    // A no-op needs no stale-version write, but may only finish this request's pending audit.
                    saved = finishCompleteContact(profile, command);
                } else {
                    editable(profile, input.reviewedVersion());
                    profile.setSpec(spec(before, before.note(), before.email(), false, before.candidates(), addresses,
                        before.defaultAddressId(), current, now));
                    saved = save(profile, before, current, now, "AI_ADDRESS_COPY", command);
                }
                return saved.flatMap(value -> view(value, current)).map(value ->
                    new ProfileAddressService.ApplyResult(addressProfile(value), List.copyOf(results)));
            });
        });
    }

    Mono<ProfileAddressService.WebApplyResult> completeAiContact(Actor actor, ProfileAddressService.WebAddressInput input,
                                                                Mono<Void> requireReadableContactBeforeWrite) {
        return authorized(actor, current -> requireReadableContactBeforeWrite.then(Mono.defer(() -> {
            if (input == null || input.fields() == null) { throw InputText.invalid("须提供已核对的完整地址"); }
            String subject = CallsignSubject.resolve(CallsignSubject.query(input.subject()), null);
            String profileId = InputText.optional(input.profileId(), "档案编号", 128);
            String addressId = RequestIdentity.name("ai-web-address", current.username(), input.requestId());
            String newProfileId = RequestIdentity.name("profile-ai-web", current.username(), input.requestId());
            String command = "ai-web:" + addressId;
            Instant now = Instant.now();
            var address = confirmedContactAddress(current.username(), addressId,
                addressInput(input.reviewedVersion(), input.fields(), null), now, now);
            String digest = contactDigest(subject, address);
            if (profileId == null && input.reviewedVersion() != null) {
                throw InputText.invalid("新建档案不能提供既有资料版本");
            }
            Mono<SharedProfile> existing = profileId == null ? fetch(newProfileId).map(profile -> {
                if (!digest.equals(profile.getCreationDigest())) {
                    throw ReferenceAudit.conflict("此请求编号已用于其他建档内容，请重新发起");
                }
                return profile;
            }).switchIfEmpty(Mono.defer(() -> bySubject(subject))) : require(profileId);
            return existing.flatMap(profile -> {
                if (!subject.equals(profile.getSpec().subject())) { throw InputText.invalid("核对呼号与当前档案不一致"); }
                if (profile.getSpec().deleted()) { throw ReferenceAudit.conflict("此档案已删除，请先人工恢复"); }
                var before = profile.getSpec();
                var replay = before.addresses().stream().filter(item -> item.id().equals(addressId)).findFirst();
                if (replay.isPresent()) {
                    requireUnchangedCopy(replay.get(), address);
                    return finishCompleteContact(profile, command).flatMap(value -> aiWebResult(value, current,
                        addressId, ProfileAddressService.CopyStatus.ADDED));
                }
                if (profile.getMetadata().getName().equals(newProfileId)) {
                    throw ReferenceAudit.conflict("原建档地址已不存在，请重新读取核对");
                }
                if (profile.getPendingAudit() != null) { throw ReferenceAudit.conflict("资料尚有审计待补记，请先补记"); }
                var duplicate = matchingAiAddress(before.addresses(), address);
                if (duplicate != null) {
                    return aiWebResult(profile, current, duplicate.id(), ProfileAddressService.CopyStatus.DUPLICATE);
                }
                if (profileId == null) { throw ReferenceAudit.conflict("此呼号已有档案，请重新读取核对后追加地址"); }
                editable(profile, input.reviewedVersion());
                var addresses = new ArrayList<>(before.addresses());
                addresses.add(address);
                profile.setSpec(spec(before, before.note(), before.email(), false, before.candidates(), addresses,
                    before.defaultAddressId(), current, now));
                return save(profile, before, current, now, "AI_WEB_ADDRESS", command)
                    .flatMap(value -> aiWebResult(value, current, addressId, ProfileAddressService.CopyStatus.ADDED));
            }).switchIfEmpty(Mono.defer(() -> {
                var profile = newProfile(subject, newProfileId, current, now);
                profile.setCreationDigest(digest);
                profile.setSpec(spec(profile.getSpec(), null, null, false, List.of(), List.of(address), null, current, now));
                return save(profile, null, current, now, "AI_WEB_CREATE", command)
                    .flatMap(value -> aiWebResult(value, current, addressId, ProfileAddressService.CopyStatus.ADDED));
            }));
        })));
    }

    private Mono<ProfileAddressService.WebApplyResult> aiWebResult(SharedProfile profile, Actor actor, String addressId,
                                                                  ProfileAddressService.CopyStatus status) {
        return view(profile, actor).map(value -> new ProfileAddressService.WebApplyResult(addressProfile(value), addressId, status));
    }

    private static void requireUnchangedCopy(SharedProfile.Address saved, SharedProfile.Address submitted) {
        if (saved.deleted() || !sameAiAddress(saved, submitted) || !Objects.equals(addressText(saved.source()), submitted.source())) {
            throw ReferenceAudit.conflict("此请求已保存的地址发生变化，请重新核对");
        }
    }

    private static SharedProfile.Address matchingAiAddress(List<SharedProfile.Address> addresses, SharedProfile.Address candidate) {
        return addresses.stream().filter(item -> !item.deleted() && sameAiAddress(item, candidate)).findFirst().orElse(null);
    }

    private static boolean sameAiAddress(SharedProfile.Address left, SharedProfile.Address right) {
        return Objects.equals(addressText(left.recipient()), addressText(right.recipient()))
            && Objects.equals(addressText(left.country()), addressText(right.country()))
            && Objects.equals(addressText(left.addressLine1()), addressText(right.addressLine1()))
            && Objects.equals(addressText(left.addressLine2()), addressText(right.addressLine2()))
            && Objects.equals(addressText(left.postalCode()), addressText(right.postalCode()))
            && Objects.equals(addressText(left.phone()), addressText(right.phone()))
            && Objects.equals(addressText(left.email()), addressText(right.email()))
            && Objects.equals(addressText(left.instructions()), addressText(right.instructions()));
    }

    private static String addressText(String value) { return value == null || value.isBlank() ? null : value.strip(); }

    private static String copyAddressId(String requestKey, String sourceId) {
        var sourceKey = UUID.nameUUIDFromBytes(sourceId.getBytes(StandardCharsets.UTF_8));
        // Preserve both 128-bit identities within the existing 64-character address-ID contract.
        byte[] bytes = ByteBuffer.allocate(16).putLong(sourceKey.getMostSignificantBits())
            .putLong(sourceKey.getLeastSignificantBits()).array();
        return requestKey + "-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private Mono<SharedProfile> finishCompleteContact(SharedProfile profile, String command) {
        var pending = profile.getPendingAudit();
        if (pending == null) { return Mono.just(profile); }
        if (!pending.id().equals(profile.getMetadata().getName() + ":" + command)) {
            return Mono.error(ReferenceAudit.conflict("档案尚有其他审计待补记，请先完成原操作"));
        }
        return audit.finish(profile);
    }

    private static String contactDigest(String subject, SharedProfile.Address address) {
        return RequestIdentity.digest(subject, address.recipient(), address.country(), address.addressLine1(),
            address.addressLine2(), address.postalCode(), address.phone(), address.email(),
            address.instructions(), address.source());
    }

    private static SharedProfile.Address confirmedContactAddress(String username, String id, AddressInput input,
                                                                 Instant verifiedAt, Instant now) {
        var value = addressValue(username, null, input, InputText.optional(input.source(), "资料来源", 500), verifiedAt, now);
        return new SharedProfile.Address(id, value.recipient(), value.country(), value.addressLine1(),
            value.addressLine2(), value.postalCode(), value.phone(), value.email(), value.instructions(),
            value.source(), value.verifiedAt(), false, username, now, username, now);
    }

    private static boolean hasContactEmail(SharedProfile.Spec profile) {
        return hasEmail(profile.email()) || profile.addresses().stream()
            .anyMatch(address -> !address.deleted() && hasEmail(address.email()));
    }

    private static boolean hasMailingAddress(SharedProfile.Spec profile) {
        return profile.addresses().stream().anyMatch(address -> !address.deleted()
            && address.recipient() != null && !address.recipient().isBlank()
            && address.addressLine2() != null && !address.addressLine2().isBlank());
    }

    private static boolean hasEmail(String value) {
        return value != null && !value.isBlank();
    }

    public Mono<ProfileView> lookup(Actor actor, String subject) {
        return authorized(actor, current -> bySubject(CallsignSubject.resolve(CallsignSubject.query(subject), null))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "尚无此主体的共享档案")))
            .flatMap(value -> view(value, current)));
    }

    public record Contact(String profileId, String email) { }

    public Mono<Contact> contact(Actor actor, String subject) {
        return authorized(actor, current -> bySubject(subject)
            .map(profile -> new Contact(profile.getMetadata().getName(),
                !profile.getSpec().deleted() && hasEmail(profile.getSpec().email()) ? profile.getSpec().email() : null)));
    }

    public Mono<ProfileView> create(Actor actor, ProfileInput input) {
        return authorized(actor, current -> {
            String subject = CallsignSubject.resolve(input.subject(), input.subject());
            String note = InputText.optional(input.note(), "档案说明", 2000);
            String email = ReferenceText.email(input.email());
            String id = RequestIdentity.name("profile", current.username(), input.requestId());
            String digest = RequestIdentity.digest(subject, note, email);
            return fetch(id).flatMap(existing -> {
                if (!Objects.equals(existing.getCreationDigest(), digest)
                    || !existing.getSpec().createdBy().equals(current.username())) {
                    return Mono.error(ReferenceAudit.conflict("此请求编号已用于其他档案内容，请重新发起"));
                }
                return existing.getPendingAudit() != null
                    && "CREATE".equals(existing.getPendingAudit().action())
                    ? audit.finish(existing) : Mono.just(existing);
            }).switchIfEmpty(Mono.defer(() -> bySubject(subject)
                .flatMap(existing -> Mono.<SharedProfile>error(ReferenceAudit.conflict(
                    existing.getSpec().deleted() ? "同主体档案已删除，请人工恢复原档案" : "此主体已有共享档案")))
                .switchIfEmpty(Mono.defer(() -> {
                    Instant now = Instant.now();
                    var profile = newProfile(subject, id, current, now);
                    profile.setSpec(spec(profile.getSpec(), note, email, false, List.of(), List.of(),
                        null, current, now));
                    profile.setCreationDigest(digest);
                    return save(profile, null, current, now, "CREATE", "create");
                })))).flatMap(value -> view(value, current));
        });
    }

    public Mono<ProfileView> edit(Actor actor, String id, ProfileInput input) {
        return authorized(actor, current -> require(id).flatMap(profile -> {
            editable(profile, input.version());
            var before = profile.getSpec();
            if (input.subject() != null && !CallsignSubject.resolve(input.subject(), input.subject()).equals(before.subject())) {
                return Mono.error(InputText.invalid("档案主体创建后固定；请为正确主体另建档案"));
            }
            String note = InputText.optional(input.note(), "档案说明", 2000);
            String email = ReferenceText.email(input.email());
            if (Objects.equals(note, before.note()) && Objects.equals(email, before.email())) {
                return Mono.just(profile);
            }
            Instant now = Instant.now();
            profile.setSpec(spec(before, note, email, before.deleted(), before.candidates(),
                before.addresses(), before.defaultAddressId(), current, now));
            return save(profile, before, current, now, "MANUAL_UPDATE", "edit:" + UUID.randomUUID());
        }).flatMap(value -> view(value, current)));
    }

    public Mono<ProfileView> state(Actor actor, String id, State input) {
        return authorized(actor, current -> require(id).flatMap(profile -> {
            ReferenceAudit.editable(input.version(), profile.getMetadata().getVersion(), profile.getPendingAudit());
            var before = profile.getSpec();
            if (before.deleted() == input.deleted()) { return Mono.just(profile); }
            return claims.claimedProfiles(List.of(id)).flatMap(claimed -> {
                boolean releasing = input.deleted() && claimed.contains(id);
                if (releasing && !current.superuser()) {
                    return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "已认领档案仅超级管理员可删除，并须同时解除认领"));
                }
                Instant now = Instant.now();
                profile.setSpec(spec(before, before.note(), before.email(), input.deleted(), before.candidates(),
                    before.addresses(), before.defaultAddressId(), current, now));
                return save(profile, before, current, now, releasing ? ProfileClaimLifecycle.DELETE_CLAIMED
                    : input.deleted() ? "SOFT_DELETE" : "RESTORE", "state:" + UUID.randomUUID());
            });
        }).flatMap(value -> view(value, current)));
    }

    public Mono<ProfileView> retryAudit(Actor actor, String id) {
        return authorized(actor, current -> require(id).flatMap(profile -> {
            if (claimedDeletion(profile) && !current.superuser()) {
                return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "已认领档案删除的解除认领和审计须由超级管理员补办"));
            }
            return finish(profile);
        }).flatMap(value -> view(value, current)));
    }

    private Mono<ProfileView> view(SharedProfile profile, Actor actor) {
        return claims.claimedProfiles(List.of(profile.getMetadata().getName()))
            .map(claimed -> view(profile, actor, claimed.contains(profile.getMetadata().getName())));
    }
    private static ProfileView view(SharedProfile profile, Actor actor, boolean claimed) {
        return ProfileView.from(profile, claimed, !profile.getSpec().deleted() && profile.getPendingAudit() == null
            && (!claimed || actor.superuser()), profile.getPendingAudit() != null && (!claimedDeletion(profile) || actor.superuser()));
    }
    private static boolean claimedDeletion(SharedProfile profile) {
        return profile.getPendingAudit() != null && ProfileClaimLifecycle.DELETE_CLAIMED.equals(profile.getPendingAudit().action());
    }
    private Mono<SharedProfile> finish(SharedProfile profile) {
        return (claimedDeletion(profile) ? claims.releaseProfile(profile) : Mono.<Void>empty()).then(Mono.defer(() -> audit.finish(profile)));
    }

    public Mono<ProfileView> candidate(Actor actor, String id, String candidateId, CandidateInput input) {
        return authorized(actor, current -> require(id).flatMap(profile -> changeCandidate(current.username(), profile,
            candidateId, input, InputText.optional(input.source(), "资料来源", 500))).flatMap(value -> view(value, current)));
    }

    private Mono<SharedProfile> changeCandidate(String username, SharedProfile profile, String candidateId,
                                               CandidateInput input, String source) {
        editable(profile, input.version());
        var before = profile.getSpec();
        SharedProfile.Candidate previous = candidateId == null ? null : candidate(before, candidateId);
        var field = previous == null ? input.field() : previous.field();
        if (field == null) { return Mono.error(InputText.invalid("须指定曾用资料字段")); }
        if (previous != null && input.field() != null && input.field() != previous.field()) {
            return Mono.error(InputText.invalid("不能修改曾用资料所属字段，请在目标字段新增"));
        }
        if (previous != null && previous.deleted()) {
            return Mono.error(ReferenceAudit.conflict("此曾用资料已删除，请先恢复原项"));
        }
        String value = ReferenceText.candidate(field, input.value());
        return canonicalCandidate(field, value).flatMap(canonical -> {
            var duplicate = before.candidates().stream().filter(item -> item.field() == field
                && !item.id().equals(candidateId) && sameValue(item, canonical)).findFirst();
            if (duplicate.isPresent()) {
                if (previous == null && !duplicate.get().deleted()) { return Mono.just(profile); }
                return Mono.error(ReferenceAudit.conflict(duplicate.get().deleted()
                    ? "同值曾用资料已删除，请人工恢复原项" : "同字段已有此曾用资料"));
            }
            if (previous != null && previous.value().equals(canonical.value())
                && Objects.equals(previous.modelId(), canonical.modelId())
                && Objects.equals(previous.source(), source)) { return Mono.just(profile); }
            Instant now = Instant.now();
            var next = new SharedProfile.Candidate(previous == null ? UUID.randomUUID().toString() : previous.id(),
                field, canonical.value(), canonical.modelId(), source, false,
                previous == null ? username : previous.createdBy(),
                previous == null ? now : previous.createdAt(), username, now);
            var candidates = new ArrayList<>(before.candidates());
            if (previous == null) { candidates.add(next); }
            else { candidates.set(candidates.indexOf(previous), next); }
            profile.setSpec(spec(before, before.note(), before.email(), before.deleted(), candidates,
                before.addresses(), before.defaultAddressId(), username, now));
            return save(profile, before, username, now, previous == null ? "ADD_CANDIDATE" : "UPDATE_CANDIDATE",
                "candidate:" + UUID.randomUUID());
        });
    }

    public Mono<ProfileView> candidateState(Actor actor, String id, String candidateId, State input) {
        return authorized(actor, current -> require(id).flatMap(profile ->
            changeCandidateState(current.username(), profile, candidateId, input)).flatMap(value -> view(value, current)));
    }

    private Mono<SharedProfile> changeCandidateState(String username, SharedProfile profile, String candidateId, State input) {
        editable(profile, input.version());
        var before = profile.getSpec();
        var previous = candidate(before, candidateId);
        if (previous.deleted() == input.deleted()) { return Mono.just(profile); }
        if (!input.deleted() && before.candidates().stream().anyMatch(item -> item.field() == previous.field()
            && !item.id().equals(previous.id())
            && sameValue(item, new CanonicalCandidate(previous.value(), previous.modelId())))) {
            return Mono.error(ReferenceAudit.conflict("同字段已有此曾用资料，不能恢复重复条目"));
        }
        Mono<Void> ready = input.deleted() || category(previous.field()) == null ? Mono.empty()
            : requireModel(previous).then();
        return ready.then(Mono.defer(() -> {
            Instant now = Instant.now();
            var next = new SharedProfile.Candidate(previous.id(), previous.field(), previous.value(),
                previous.modelId(), previous.source(), input.deleted(), previous.createdBy(),
                previous.createdAt(), username, now);
            var candidates = new ArrayList<>(before.candidates());
            candidates.set(candidates.indexOf(previous), next);
            profile.setSpec(spec(before, before.note(), before.email(), before.deleted(), candidates,
                before.addresses(), before.defaultAddressId(), username, now));
            return save(profile, before, username, now,
                input.deleted() ? "DELETE_CANDIDATE" : "RESTORE_CANDIDATE", "candidate-state:" + UUID.randomUUID());
        }));
    }

    public Mono<ProfileView> address(Actor actor, String id, String addressId, AddressInput input) {
        return authorized(actor, current -> require(id).flatMap(profile -> {
            editable(profile, input.version());
            var previous = editableAddress(profile, addressId);
            Instant now = Instant.now();
            var next = addressValue(current.username(), previous, input,
                InputText.optional(input.source(), "资料来源", 500), input.verifiedAt(), now);
            return saveAddress(current.username(), profile, previous, next, now);
        }).flatMap(value -> view(value, current)));
    }

    public Mono<ProfileView> addressState(Actor actor, String id, String addressId, State input) {
        return authorized(actor, current -> require(id).flatMap(profile ->
            changeAddressState(current.username(), profile, addressId, input)).flatMap(value -> view(value, current)));
    }

    private Mono<SharedProfile> changeAddressState(String username, SharedProfile profile, String addressId, State input) {
        editable(profile, input.version());
        var before = profile.getSpec();
        var previous = address(before, addressId);
        if (previous.deleted() == input.deleted()) { return Mono.just(profile); }
        Instant now = Instant.now();
        var next = new SharedProfile.Address(previous.id(), previous.recipient(), previous.country(),
            previous.addressLine1(), previous.addressLine2(), previous.postalCode(), previous.phone(),
            previous.email(), previous.instructions(), previous.source(), previous.verifiedAt(),
            input.deleted(), previous.createdBy(), previous.createdAt(), username, now);
        var addresses = new ArrayList<>(before.addresses());
        addresses.set(addresses.indexOf(previous), next);
        String defaultId = input.deleted() && addressId.equals(before.defaultAddressId())
            ? null : before.defaultAddressId();
        profile.setSpec(spec(before, before.note(), before.email(), before.deleted(), before.candidates(),
            addresses, defaultId, username, now));
        return save(profile, before, username, now,
            input.deleted() ? "DELETE_ADDRESS" : "RESTORE_ADDRESS", "address-state:" + UUID.randomUUID());
    }

    public Mono<ProfileView> defaultAddress(Actor actor, String id, DefaultAddress input) {
        return authorized(actor, current -> require(id).flatMap(profile ->
            changeDefaultAddress(current.username(), profile, input)).flatMap(value -> view(value, current)));
    }

    private Mono<SharedProfile> changeDefaultAddress(String username, SharedProfile profile, DefaultAddress input) {
        editable(profile, input.version());
        var before = profile.getSpec();
        String addressId = InputText.optional(input.addressId(), "默认地址编号", 64);
        if (addressId != null && address(before, addressId).deleted()) {
            return Mono.error(InputText.invalid("默认地址须为本档案内未删除的完整地址组"));
        }
        if (Objects.equals(addressId, before.defaultAddressId())) { return Mono.just(profile); }
        Instant now = Instant.now();
        profile.setSpec(spec(before, before.note(), before.email(), before.deleted(), before.candidates(),
            before.addresses(), addressId, username, now));
        return save(profile, before, username, now, "SET_DEFAULT_ADDRESS", "default-address:" + UUID.randomUUID());
    }

    /** Internal self-service mutations: caller owns ReferenceOperations and current approved-claim authorization. */
    Mono<SharedProfile> selfEmail(String username, SharedProfile profile, Long version, String email) {
        return selfContact(username, profile, new SelfProfileModels.Contact(version, profile.getSpec().phone(), email));
    }

    Mono<SharedProfile> selfContact(String username, SharedProfile profile, SelfProfileModels.Contact input) {
        editable(profile, input.version());
        var before = profile.getSpec();
        String email = ReferenceText.email(input.email());
        String phone = InputText.optional(input.phone(), "电话", 64);
        if (Objects.equals(before.email(), email) && Objects.equals(before.phone(), phone)) { return Mono.just(profile); }
        Instant now = Instant.now();
        profile.setSpec(new SharedProfile.Spec(before.subject(), before.note(), email, before.deleted(), before.candidates(),
            before.addresses(), before.defaultAddressId(), before.createdBy(), before.createdAt(), username, now,
            phone, before.receivingMethod(), before.receivingBureauId()));
        return save(profile, before, username, now, "MANUAL_UPDATE", "edit:" + UUID.randomUUID());
    }

    Mono<SharedProfile> selfCandidate(String username, SharedProfile profile, String candidateId, CandidateInput input) {
        var previous = candidateId == null ? null : candidate(profile.getSpec(), candidateId);
        selfField(previous == null ? input.field() : previous.field());
        if (input.field() != null) { selfField(input.field()); }
        return changeCandidate(username, profile, candidateId, input, previous == null ? null : previous.source());
    }

    Mono<SharedProfile> selfCandidateState(String username, SharedProfile profile, String candidateId, State input) {
        selfField(candidate(profile.getSpec(), candidateId).field());
        return changeCandidateState(username, profile, candidateId, input);
    }

    Mono<SharedProfile> selfAddress(String username, SharedProfile profile, String addressId, AddressInput input) {
        editable(profile, input.version());
        var previous = editableAddress(profile, addressId);
        Instant now = Instant.now();
        var next = selfAddressValue(username, previous, input, now);
        if (previous != null && Objects.equals(profile.getSpec().defaultAddressId(), addressId)
            && profile.getSpec().receivingMethod() == SharedProfile.ReceivingMethod.DIRECT) {
            return saveReceiving(username, profile, SharedProfile.ReceivingMethod.DIRECT, null, previous, next, now);
        }
        return saveAddress(username, profile, previous, next, now);
    }

    Mono<SharedProfile> selfReceiving(String username, SharedProfile profile, SelfProfileModels.Receiving input) {
        editable(profile, input.version());
        Instant now = Instant.now();
        if (input.method() != SharedProfile.ReceivingMethod.DIRECT) {
            return saveReceiving(username, profile, input.method(), input.bureauId(), null, null, now);
        }
        var previous = editableAddress(profile, input.addressId());
        var next = input.address() == null ? previous : selfAddressValue(username, previous, input.address().input(input.version()), now);
        if (next == null || next.recipient() == null || next.recipient().isBlank()
            || next.addressLine2() == null || next.addressLine2().isBlank()) {
            throw InputText.invalid("请选择或填写含收件人和完整通信地址的直邮地址");
        }
        return saveReceiving(username, profile, input.method(), null, previous, next, now);
    }

    private Mono<SharedProfile> saveReceiving(String username, SharedProfile profile, SharedProfile.ReceivingMethod method,
                                              String bureauId, SharedProfile.Address previous, SharedProfile.Address next, Instant now) {
        var before = profile.getSpec();
        var addresses = new ArrayList<>(before.addresses());
        String defaultId = before.defaultAddressId();
        String phone = before.phone();
        String email = before.email();
        if (next != null) {
            defaultId = next.id();
            if (previous == null) { addresses.add(next); }
            else if (!sameAddress(previous, next)) { addresses.set(addresses.indexOf(previous), next); }
            if (phone == null || phone.isBlank()) { phone = next.phone(); }
            if (email == null || email.isBlank()) { email = next.email(); }
        }
        if (method == before.receivingMethod() && Objects.equals(bureauId, before.receivingBureauId())
            && Objects.equals(defaultId, before.defaultAddressId()) && Objects.equals(phone, before.phone())
            && Objects.equals(email, before.email()) && addresses.equals(before.addresses())) { return Mono.just(profile); }
        profile.setSpec(new SharedProfile.Spec(before.subject(), before.note(), email, before.deleted(), before.candidates(),
            addresses, defaultId, before.createdBy(), before.createdAt(), username, now, phone, method, bureauId));
        return save(profile, before, username, now, "SET_RECEIVING", "receiving:" + UUID.randomUUID());
    }

    private static SharedProfile.Address selfAddressValue(String username, SharedProfile.Address previous, AddressInput input, Instant now) {
        var next = addressValue(username, previous, input, previous == null ? null : previous.source(),
            previous == null ? null : previous.verifiedAt(), now);
        if (previous != null && !sameAddress(previous, next)) {
            // The old verification describes old business content; self-service never certifies the replacement.
            next = new SharedProfile.Address(next.id(), next.recipient(), next.country(), next.addressLine1(),
                next.addressLine2(), next.postalCode(), next.phone(), next.email(), next.instructions(), next.source(),
                null, next.deleted(), next.createdBy(), next.createdAt(), next.updatedBy(), next.updatedAt());
        }
        return next;
    }

    Mono<SharedProfile> selfAddressState(String username, SharedProfile profile, String addressId, State input) {
        return changeAddressState(username, profile, addressId, input);
    }

    Mono<SharedProfile> selfDefaultAddress(String username, SharedProfile profile, DefaultAddress input) {
        return changeDefaultAddress(username, profile, input);
    }

    private static void selfField(SharedProfile.Field field) {
        if (field != SharedProfile.Field.QTH && field != SharedProfile.Field.GRID) {
            throw InputText.invalid("本人仅可维护 QTH 和网格候选");
        }
    }

    private static SharedProfile.Address editableAddress(SharedProfile profile, String addressId) {
        var previous = addressId == null ? null : address(profile.getSpec(), addressId);
        if (previous != null && previous.deleted()) { throw ReferenceAudit.conflict("此地址已删除，请先恢复原项"); }
        return previous;
    }

    static SharedProfile.Address addressValue(String username, SharedProfile.Address previous, AddressInput input,
                                                      String source, Instant verifiedAt, Instant now) {
        var address = PostalAddress.required(input.addressLine1(), input.addressLine2());
        return new SharedProfile.Address(previous == null ? UUID.randomUUID().toString() : previous.id(),
            InputText.required(input.recipient(), "收件人", 200), PostalAddress.country(input.country()),
            address.addressLine1(), address.addressLine2(), InputText.optional(input.postalCode(), "邮编", 32),
            InputText.optional(input.phone(), "电话", 64), ReferenceText.email(input.email()),
            InputText.optional(input.instructions(), "寄送说明", 2000), source, verifiedAt, false,
            previous == null ? username : previous.createdBy(), previous == null ? now : previous.createdAt(), username, now);
    }

    private Mono<SharedProfile> saveAddress(String username, SharedProfile profile, SharedProfile.Address previous,
                                          SharedProfile.Address next, Instant now) {
        if (previous != null && sameAddress(previous, next)) { return Mono.just(profile); }
        var before = profile.getSpec(); var addresses = new ArrayList<>(before.addresses());
        if (previous == null) { addresses.add(next); }
        else { addresses.set(addresses.indexOf(previous), next); }
        profile.setSpec(spec(before, before.note(), before.email(), before.deleted(), before.candidates(),
            addresses, before.defaultAddressId(), username, now));
        return save(profile, before, username, now, previous == null ? "ADD_ADDRESS" : "UPDATE_ADDRESS", "address:" + UUID.randomUUID());
    }

    Mono<SharedProfile> fetch(String id) { return client.fetch(SharedProfile.class, id); }

    Mono<SharedProfile> bySubject(String subject) {
        return client.listAll(SharedProfile.class,
            ListOptions.builder().andQuery(equal("subject", subject)).build(), Sort.by("metadata.name"))
            .collectList().flatMap(items -> {
                if (items.size() > 1) { return Mono.error(ReferenceAudit.conflict("同主体存在重复档案，请先核对修复")); }
                return items.isEmpty() ? Mono.empty() : Mono.just(items.getFirst());
            });
    }

    Mono<SharedProfile> save(SharedProfile profile, SharedProfile.Spec before, Actor actor, Instant at,
                             String action, String command) {
        return save(profile, before, actor.username(), at, action, command);
    }

    Mono<SharedProfile> save(SharedProfile profile, SharedProfile.Spec before, String username, Instant at,
                             String action, String command) {
        profile.setPendingAudit(audit.event("SharedProfile", profile.getMetadata().getName(), command,
            username, at, action, before, profile.getSpec()));
        return operations.write(before == null ? client.create(profile) : client.update(profile))
            .flatMap(this::finish);
    }

    SharedProfile newProfile(String subject, String id, Actor actor, Instant at) {
        return newProfile(subject, id, actor.username(), at);
    }

    SharedProfile newProfile(String subject, String id, String username, Instant at) {
        var profile = new SharedProfile();
        profile.setMetadata(RequestIdentity.metadata(id));
        profile.setSpec(new SharedProfile.Spec(subject, null, null, false, List.of(), List.of(), null,
            username, at, username, at));
        return profile;
    }

    private <T> Mono<T> authorized(Actor actor, Function<Actor, Mono<T>> action) {
        return operations.run(() -> access.actorFor(actor.username()).flatMap(current -> current.operator()
            ? action.apply(current) : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要操作员权限"))));
    }

    private Mono<SharedProfile> require(String id) {
        return fetch(id).switchIfEmpty(Mono.error(notFound("不存在此共享呼号档案")));
    }

    private static void editable(SharedProfile profile, Long version) {
        ReferenceAudit.editable(version, profile.getMetadata().getVersion(), profile.getPendingAudit());
        if (profile.getSpec().deleted()) { throw ReferenceAudit.conflict("此档案已删除，请先恢复档案"); }
    }

    private Mono<CanonicalCandidate> canonicalCandidate(SharedProfile.Field field, String value) {
        var category = category(field);
        if (category == null) { return Mono.just(new CanonicalCandidate(value, null)); }
        return equipment.find(category, value).filter(model -> !model.getSpec().deleted()
                && model.getSpec().review() == EquipmentModel.Review.APPROVED)
            .map(model -> new CanonicalCandidate(model.getSpec().name(), model.getMetadata().getName()))
            .switchIfEmpty(Mono.error(InputText.invalid("设备和天线须选用有效正式型号，请先维护型号或采纳待整理候选")));
    }

    private Mono<EquipmentModel> requireModel(SharedProfile.Candidate candidate) {
        Mono<EquipmentModel> found = candidate.modelId() == null
            ? equipment.find(category(candidate.field()), candidate.value())
            : client.fetch(EquipmentModel.class, candidate.modelId());
        return found.filter(model -> !model.getSpec().deleted() && model.getSpec().review() == EquipmentModel.Review.APPROVED)
            .switchIfEmpty(Mono.error(InputText.invalid("此曾用资料关联的正式型号不可用，请先恢复或维护型号")));
    }

    static EquipmentModel.Category category(SharedProfile.Field field) {
        return switch (field) {
            case RIG -> EquipmentModel.Category.RIG;
            case ANTENNA -> EquipmentModel.Category.ANTENNA;
            default -> null;
        };
    }

    private static boolean sameValue(SharedProfile.Candidate existing, CanonicalCandidate value) {
        return existing.modelId() != null && value.modelId() != null
            ? existing.modelId().equals(value.modelId())
            : ReferenceText.key(existing.value()).equals(ReferenceText.key(value.value()));
    }

    private static SharedProfile.Candidate candidate(SharedProfile.Spec spec, String id) {
        return spec.candidates().stream().filter(item -> item.id().equals(id)).findFirst()
            .orElseThrow(() -> notFound("本档案不存在此曾用资料"));
    }

    private static SharedProfile.Address address(SharedProfile.Spec spec, String id) {
        return spec.addresses().stream().filter(item -> item.id().equals(id)).findFirst()
            .orElseThrow(() -> notFound("本档案不存在此地址组"));
    }

    private static boolean sameAddress(SharedProfile.Address before, SharedProfile.Address after) {
        return Objects.equals(before.recipient(), after.recipient()) && Objects.equals(before.country(), after.country())
            && Objects.equals(before.addressLine1(), after.addressLine1())
            && Objects.equals(before.addressLine2(), after.addressLine2())
            && Objects.equals(before.postalCode(), after.postalCode())
            && Objects.equals(before.phone(), after.phone()) && Objects.equals(before.email(), after.email())
            && Objects.equals(before.instructions(), after.instructions()) && Objects.equals(before.source(), after.source())
            && Objects.equals(before.verifiedAt(), after.verifiedAt());
    }

    private static SharedProfile.Spec spec(SharedProfile.Spec before, String note, String email, boolean deleted,
                                           List<SharedProfile.Candidate> candidates, List<SharedProfile.Address> addresses,
                                           String defaultId, Actor actor, Instant at) {
        return spec(before, note, email, deleted, candidates, addresses, defaultId, actor.username(), at);
    }

    private static SharedProfile.Spec spec(SharedProfile.Spec before, String note, String email, boolean deleted,
                                           List<SharedProfile.Candidate> candidates, List<SharedProfile.Address> addresses,
                                           String defaultId, String username, Instant at) {
        return new SharedProfile.Spec(before.subject(), note, email, deleted, candidates, addresses, defaultId,
            before.createdBy(), before.createdAt(), username, at, before.phone(), before.receivingMethod(), before.receivingBureauId());
    }

    private static ResponseStatusException notFound(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }

    private record CanonicalCandidate(String value, String modelId) { }
}
