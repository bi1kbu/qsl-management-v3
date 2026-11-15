package com.bi1kbu.qsl.reference;

import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.reference.ReferenceModels.AddressInput;
import com.bi1kbu.qsl.reference.ReferenceModels.CandidateInput;
import com.bi1kbu.qsl.reference.ReferenceModels.DefaultAddress;
import com.bi1kbu.qsl.reference.ReferenceModels.Page;
import com.bi1kbu.qsl.reference.ReferenceModels.ProfileInput;
import com.bi1kbu.qsl.reference.ReferenceModels.ProfileView;
import com.bi1kbu.qsl.reference.ReferenceModels.State;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class SharedProfileService {
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final ReferenceAudit audit;
    private final AccessControl access;
    private final EquipmentService equipment;

    public SharedProfileService(ReactiveExtensionClient client, ReferenceOperations operations,
                                ReferenceAudit audit, AccessControl access, EquipmentService equipment) {
        this.client = client;
        this.operations = operations;
        this.audit = audit;
        this.access = access;
        this.equipment = equipment;
    }

    public Mono<Page<ProfileView>> list(Actor actor, String query, boolean deleted, int page, int size) {
        return authorized(actor, current -> {
            if (page < 1 || size < 1 || size > 100) {
                return Mono.error(InputText.invalid("页码须大于 0，每页条数须为 1–100"));
            }
            String text = InputText.optional(query, "检索内容", 500);
            var options = ListOptions.builder().andQuery(equal("deleted", Boolean.toString(deleted)));
            if (text != null) { options.andQuery(contains("search", ReferenceText.key(text))); }
            return client.listBy(SharedProfile.class, options.build(), PageRequestImpl.of(page, size,
                    Sort.by(Sort.Order.asc("subject"), Sort.Order.asc("metadata.name"))))
                .map(result -> new Page<>(result.getItems().stream().map(ProfileView::from).toList(),
                    page, size, result.getTotal()));
        });
    }

    public Mono<ProfileView> get(Actor actor, String id) {
        return authorized(actor, current -> require(id).map(ProfileView::from));
    }

    public Mono<ProfileView> lookup(Actor actor, String subject) {
        return authorized(actor, current -> bySubject(CallsignSubject.resolve(subject, subject))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "尚无此主体的共享档案")))
            .map(ProfileView::from));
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
                    existing.getSpec().deleted() ? "同主体档案已软删除，请人工恢复原档案" : "此主体已有共享档案")))
                .switchIfEmpty(Mono.defer(() -> {
                    Instant now = Instant.now();
                    var profile = newProfile(subject, id, current, now);
                    profile.setSpec(spec(profile.getSpec(), note, email, false, List.of(), List.of(),
                        null, current, now));
                    profile.setCreationDigest(digest);
                    return save(profile, null, current, now, "CREATE", "create");
                })))).map(ProfileView::from);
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
        }).map(ProfileView::from));
    }

    public Mono<ProfileView> state(Actor actor, String id, State input) {
        return authorized(actor, current -> require(id).flatMap(profile -> {
            ReferenceAudit.editable(input.version(), profile.getMetadata().getVersion(), profile.getPendingAudit());
            var before = profile.getSpec();
            if (before.deleted() == input.deleted()) { return Mono.just(profile); }
            Instant now = Instant.now();
            profile.setSpec(spec(before, before.note(), before.email(), input.deleted(), before.candidates(),
                before.addresses(), before.defaultAddressId(), current, now));
            return save(profile, before, current, now, input.deleted() ? "SOFT_DELETE" : "RESTORE",
                "state:" + UUID.randomUUID());
        }).map(ProfileView::from));
    }

    public Mono<ProfileView> retryAudit(Actor actor, String id) {
        return authorized(actor, current -> require(id).flatMap(audit::finish).map(ProfileView::from));
    }

    public Mono<ProfileView> candidate(Actor actor, String id, String candidateId, CandidateInput input) {
        return authorized(actor, current -> require(id).flatMap(profile -> {
            editable(profile, input.version());
            var before = profile.getSpec();
            SharedProfile.Candidate previous = candidateId == null ? null : candidate(before, candidateId);
            var field = previous == null ? input.field() : previous.field();
            if (field == null) { return Mono.error(InputText.invalid("须指定曾用资料字段")); }
            if (previous != null && input.field() != null && input.field() != previous.field()) {
                return Mono.error(InputText.invalid("不能修改曾用资料所属字段，请在目标字段新增"));
            }
            if (previous != null && previous.deleted()) {
                return Mono.error(ReferenceAudit.conflict("此曾用资料已软删除，请先恢复原项"));
            }
            String value = ReferenceText.candidate(field, input.value());
            String source = InputText.optional(input.source(), "资料来源", 500);
            return canonicalCandidate(field, value).flatMap(canonical -> {
                var duplicate = before.candidates().stream().filter(item -> item.field() == field
                    && !item.id().equals(candidateId) && sameValue(item, canonical)).findFirst();
                if (duplicate.isPresent()) {
                    if (previous == null && !duplicate.get().deleted()) { return Mono.just(profile); }
                    return Mono.error(ReferenceAudit.conflict(duplicate.get().deleted()
                        ? "同值曾用资料已软删除，请人工恢复原项" : "同字段已有此曾用资料"));
                }
                if (previous != null && previous.value().equals(canonical.value())
                    && Objects.equals(previous.modelId(), canonical.modelId())
                    && Objects.equals(previous.source(), source)) { return Mono.just(profile); }
                Instant now = Instant.now();
                var next = new SharedProfile.Candidate(previous == null ? UUID.randomUUID().toString() : previous.id(),
                    field, canonical.value(), canonical.modelId(), source, false,
                    previous == null ? current.username() : previous.createdBy(),
                    previous == null ? now : previous.createdAt(), current.username(), now);
                var candidates = new ArrayList<>(before.candidates());
                if (previous == null) { candidates.add(next); }
                else { candidates.set(candidates.indexOf(previous), next); }
                profile.setSpec(spec(before, before.note(), before.email(), before.deleted(), candidates,
                    before.addresses(), before.defaultAddressId(), current, now));
                return save(profile, before, current, now, previous == null ? "ADD_CANDIDATE" : "UPDATE_CANDIDATE",
                    "candidate:" + UUID.randomUUID());
            });
        }).map(ProfileView::from));
    }

    public Mono<ProfileView> candidateState(Actor actor, String id, String candidateId, State input) {
        return authorized(actor, current -> require(id).flatMap(profile -> {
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
                    previous.createdAt(), current.username(), now);
                var candidates = new ArrayList<>(before.candidates());
                candidates.set(candidates.indexOf(previous), next);
                profile.setSpec(spec(before, before.note(), before.email(), before.deleted(), candidates,
                    before.addresses(), before.defaultAddressId(), current, now));
                return save(profile, before, current, now,
                    input.deleted() ? "DELETE_CANDIDATE" : "RESTORE_CANDIDATE", "candidate-state:" + UUID.randomUUID());
            }));
        }).map(ProfileView::from));
    }

    public Mono<ProfileView> address(Actor actor, String id, String addressId, AddressInput input) {
        return authorized(actor, current -> require(id).flatMap(profile -> {
            editable(profile, input.version());
            var before = profile.getSpec();
            SharedProfile.Address previous = addressId == null ? null : address(before, addressId);
            if (previous != null && previous.deleted()) {
                return Mono.error(ReferenceAudit.conflict("此地址已软删除，请先恢复原项"));
            }
            Instant now = Instant.now();
            var next = new SharedProfile.Address(previous == null ? UUID.randomUUID().toString() : previous.id(),
                InputText.required(input.recipient(), "收件人", 200),
                InputText.optional(input.country(), "国家/地区", 200),
                InputText.required(input.address(), "完整通信地址", 2000),
                InputText.optional(input.postalCode(), "邮编", 32),
                InputText.optional(input.phone(), "电话", 64), ReferenceText.email(input.email()),
                InputText.optional(input.instructions(), "寄送说明", 2000),
                InputText.optional(input.source(), "资料来源", 500), input.verifiedAt(), false,
                previous == null ? current.username() : previous.createdBy(),
                previous == null ? now : previous.createdAt(), current.username(), now);
            if (previous != null && sameAddress(previous, next)) { return Mono.just(profile); }
            var addresses = new ArrayList<>(before.addresses());
            if (previous == null) { addresses.add(next); }
            else { addresses.set(addresses.indexOf(previous), next); }
            profile.setSpec(spec(before, before.note(), before.email(), before.deleted(), before.candidates(),
                addresses, before.defaultAddressId(), current, now));
            return save(profile, before, current, now, previous == null ? "ADD_ADDRESS" : "UPDATE_ADDRESS",
                "address:" + UUID.randomUUID());
        }).map(ProfileView::from));
    }

    public Mono<ProfileView> addressState(Actor actor, String id, String addressId, State input) {
        return authorized(actor, current -> require(id).flatMap(profile -> {
            editable(profile, input.version());
            var before = profile.getSpec();
            var previous = address(before, addressId);
            if (previous.deleted() == input.deleted()) { return Mono.just(profile); }
            Instant now = Instant.now();
            var next = new SharedProfile.Address(previous.id(), previous.recipient(), previous.country(),
                previous.address(), previous.postalCode(), previous.phone(), previous.email(), previous.instructions(),
                previous.source(), previous.verifiedAt(), input.deleted(), previous.createdBy(), previous.createdAt(),
                current.username(), now);
            var addresses = new ArrayList<>(before.addresses());
            addresses.set(addresses.indexOf(previous), next);
            String defaultId = input.deleted() && addressId.equals(before.defaultAddressId())
                ? null : before.defaultAddressId();
            profile.setSpec(spec(before, before.note(), before.email(), before.deleted(), before.candidates(),
                addresses, defaultId, current, now));
            return save(profile, before, current, now,
                input.deleted() ? "DELETE_ADDRESS" : "RESTORE_ADDRESS", "address-state:" + UUID.randomUUID());
        }).map(ProfileView::from));
    }

    public Mono<ProfileView> defaultAddress(Actor actor, String id, DefaultAddress input) {
        return authorized(actor, current -> require(id).flatMap(profile -> {
            editable(profile, input.version());
            var before = profile.getSpec();
            String addressId = InputText.optional(input.addressId(), "默认地址编号", 64);
            if (addressId != null && address(before, addressId).deleted()) {
                return Mono.error(InputText.invalid("默认地址须为本档案内未删除的完整地址组"));
            }
            if (Objects.equals(addressId, before.defaultAddressId())) { return Mono.just(profile); }
            Instant now = Instant.now();
            profile.setSpec(spec(before, before.note(), before.email(), before.deleted(), before.candidates(),
                before.addresses(), addressId, current, now));
            return save(profile, before, current, now, "SET_DEFAULT_ADDRESS", "default-address:" + UUID.randomUUID());
        }).map(ProfileView::from));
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
        profile.setPendingAudit(audit.event("SharedProfile", profile.getMetadata().getName(), command,
            actor.username(), at, action, before, profile.getSpec()));
        return operations.write(before == null ? client.create(profile) : client.update(profile))
            .flatMap(audit::finish);
    }

    SharedProfile newProfile(String subject, String id, Actor actor, Instant at) {
        var profile = new SharedProfile();
        profile.setMetadata(RequestIdentity.metadata(id));
        profile.setSpec(new SharedProfile.Spec(subject, null, null, false, List.of(), List.of(), null,
            actor.username(), at, actor.username(), at));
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
        if (profile.getSpec().deleted()) { throw ReferenceAudit.conflict("此档案已软删除，请先恢复档案"); }
    }

    private Mono<CanonicalCandidate> canonicalCandidate(SharedProfile.Field field, String value) {
        var category = category(field);
        if (category == null) { return Mono.just(new CanonicalCandidate(value, null)); }
        return equipment.find(category, value).filter(model -> !model.getSpec().deleted()
                && model.getSpec().review() == EquipmentModel.Review.APPROVED)
            .map(model -> new CanonicalCandidate(model.getSpec().name(), model.getMetadata().getName()))
            .switchIfEmpty(Mono.error(InputText.invalid("设备、天线和馈线须选用有效正式型号，请先维护型号或采纳待整理候选")));
    }

    private Mono<EquipmentModel> requireModel(SharedProfile.Candidate candidate) {
        Mono<EquipmentModel> found = candidate.modelId() == null
            ? equipment.find(category(candidate.field()), candidate.value())
            : client.fetch(EquipmentModel.class, candidate.modelId());
        return found.filter(model -> !model.getSpec().deleted() && model.getSpec().review() == EquipmentModel.Review.APPROVED)
            .switchIfEmpty(Mono.error(InputText.invalid("此曾用资料关联的正式型号不可用，请先恢复或维护型号")));
    }

    private static EquipmentModel.Category category(SharedProfile.Field field) {
        return switch (field) {
            case RIG -> EquipmentModel.Category.RIG;
            case ANTENNA -> EquipmentModel.Category.ANTENNA;
            case FEEDLINE -> EquipmentModel.Category.FEEDLINE;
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
            && Objects.equals(before.address(), after.address()) && Objects.equals(before.postalCode(), after.postalCode())
            && Objects.equals(before.phone(), after.phone()) && Objects.equals(before.email(), after.email())
            && Objects.equals(before.instructions(), after.instructions()) && Objects.equals(before.source(), after.source())
            && Objects.equals(before.verifiedAt(), after.verifiedAt());
    }

    private static SharedProfile.Spec spec(SharedProfile.Spec before, String note, String email, boolean deleted,
                                           List<SharedProfile.Candidate> candidates, List<SharedProfile.Address> addresses,
                                           String defaultId, Actor actor, Instant at) {
        return new SharedProfile.Spec(before.subject(), note, email, deleted, candidates, addresses, defaultId,
            before.createdBy(), before.createdAt(), actor.username(), at);
    }

    private static ResponseStatusException notFound(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }

    private record CanonicalCandidate(String value, String modelId) { }
}
