package com.bi1kbu.qsl.reference;

import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.PostalAddress;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.reference.ReferenceTransferFile.AddressEntry;
import com.bi1kbu.qsl.reference.ReferenceTransferFile.BureauEntry;
import com.bi1kbu.qsl.reference.ReferenceTransferFile.BureauKey;
import com.bi1kbu.qsl.reference.ReferenceTransferFile.CandidateEntry;
import com.bi1kbu.qsl.reference.ReferenceTransferFile.ProfileEntry;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class ReferenceDataTransfer {
    private static final String BUREAUS = "qsl-bureaus";
    private static final String PROFILES = "qsl-shared-profiles";
    private static final String IMPORT = "CATALOG_IMPORT";
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final AccessControl access;
    private final ReferenceAudit audit;
    private final BureauService bureaus;
    private final SharedProfileService profiles;
    private final EquipmentService equipment;

    public ReferenceDataTransfer(ReactiveExtensionClient client, ReferenceOperations operations, AccessControl access,
                                 ReferenceAudit audit, BureauService bureaus, SharedProfileService profiles,
                                 EquipmentService equipment) {
        this.client = client;
        this.operations = operations;
        this.access = access;
        this.audit = audit;
        this.bureaus = bureaus;
        this.profiles = profiles;
        this.equipment = equipment;
    }

    public record Skipped(int row, String name, String reason) { }
    public record ImportResult(int added, List<Skipped> skipped) { }

    public Mono<byte[]> exportBureaus(Actor actor) {
        return operations.run(() -> access.requireSuperuser(actor).then(Mono.defer(() ->
            client.listAll(Bureau.class, active(), Sort.by("metadata.name"))
                .take(ReferenceTransferFile.MAX_ENTRIES + 1L).map(bureau -> BureauEntry.from(bureau.getSpec()))
                .collectList().map(entries -> ReferenceTransferFile.write(BUREAUS, entries)))));
    }

    public Mono<byte[]> exportProfiles(Actor actor) {
        return operations.run(() -> access.requireSuperuser(actor).then(Mono.defer(() ->
            client.listAll(SharedProfile.class, active(), Sort.by("subject", "metadata.name"))
                .take(ReferenceTransferFile.MAX_ENTRIES + 1L).concatMap(profile -> exportProfile(profile.getSpec()), 1)
                .collectList().map(entries -> ReferenceTransferFile.write(PROFILES, entries)))));
    }

    public Mono<ImportResult> importBureaus(Actor actor, byte[] bytes) {
        return access.requireSuperuser(actor).flatMap(current -> importRows(
            ReferenceTransferFile.read(bytes, BUREAUS, BureauEntry.class), BureauEntry::name,
            entry -> importBureau(current, entry)));
    }

    public Mono<ImportResult> importProfiles(Actor actor, byte[] bytes) {
        return access.requireSuperuser(actor).flatMap(current -> importRows(
            ReferenceTransferFile.read(bytes, PROFILES, ProfileEntry.class), ProfileEntry::subject,
            entry -> importProfile(current, entry)));
    }

    private static ListOptions active() {
        return ListOptions.builder().andQuery(equal("deleted", "false")).build();
    }

    private <T> Mono<ImportResult> importRows(List<T> entries, Function<T, String> name,
                                             Function<T, Mono<String>> insert) {
        return Flux.range(0, entries.size()).concatMap(index -> {
            T entry = entries.get(index);
            if (entry == null) { return Mono.just(new Skipped(index + 1, null, "条目为空")); }
            return operations.run(() -> insert.apply(entry))
                .onErrorResume(ResponseStatusException.class, failure -> failure.getStatusCode() == HttpStatus.BAD_REQUEST
                    ? Mono.just(failure.getReason()) : Mono.error(failure))
                .map(reason -> new Skipped(index + 1, name.apply(entry), reason));
        }, 1).collectList().map(skipped -> new ImportResult(entries.size() - skipped.size(), skipped));
    }

    private Mono<String> importBureau(Actor actor, BureauEntry entry) {
        var data = BureauService.data(entry.input());
        var key = new BureauKey(data.name(), data.country(), data.addressLine1(), data.addressLine2()).normalized();
        String id = ReferenceText.id("bureau-import", RequestIdentity.digest(
            key.name(), key.country(), key.addressLine1(), key.addressLine2()));
        return bureauMatches(key).next().switchIfEmpty(Mono.defer(() -> client.fetch(Bureau.class, id)))
            .flatMap(existing -> {
                String reason = existing.getSpec().deleted() ? "相同卡片局已删除，请人工恢复" : "卡片局已存在";
                return importedAuditPending(existing.getPendingAudit()) ? audit.finish(existing).thenReturn(reason) : Mono.just(reason);
            }).switchIfEmpty(Mono.defer(() -> bureaus.insert(data, id, actor.username(), IMPORT).then(Mono.empty())));
    }

    private Flux<Bureau> bureauMatches(BureauKey key) {
        return client.listAll(Bureau.class, ListOptions.builder().andQuery(contains("search", key.name())).build(),
                Sort.by("metadata.name"))
            .filter(existing -> BureauKey.from(existing.getSpec()).normalized().equals(key));
    }

    private Mono<ProfileEntry> exportProfile(SharedProfile.Spec spec) {
        var candidates = Flux.fromIterable(spec.candidates()).filter(candidate -> !candidate.deleted())
            .concatMap(candidate -> {
                if (candidate.modelId() == null || candidate.field() == SharedProfile.Field.FEEDLINE) {
                    return Mono.just(new CandidateEntry(candidate.field(), candidate.value(), null, candidate.source()));
                }
                return exportModelName(candidate.modelId())
                    .map(model -> new CandidateEntry(candidate.field(), candidate.value(), model, candidate.source()))
                    .defaultIfEmpty(new CandidateEntry(candidate.field(), candidate.value(), null, candidate.source()));
            }, 1).collectList();
        var addresses = spec.addresses().stream().filter(address -> !address.deleted())
            .map(address -> AddressEntry.from(address, Objects.equals(spec.defaultAddressId(), address.id()))).toList();
        var bureau = spec.receivingBureauId() == null ? Mono.<BureauKey>empty()
            : client.fetch(Bureau.class, spec.receivingBureauId()).map(value -> BureauKey.from(value.getSpec()));
        return candidates.flatMap(entries -> bureau
            .map(key -> new ProfileEntry(spec.subject(), spec.note(), spec.email(), spec.phone(), entries,
                addresses, spec.receivingMethod(), key))
            .defaultIfEmpty(new ProfileEntry(spec.subject(), spec.note(), spec.email(), spec.phone(), entries,
                addresses, spec.receivingMethod(), null)));
    }

    private Mono<String> exportModelName(String id) {
        return equipment.approved(id).map(model -> model.getSpec().name())
            .onErrorResume(ResponseStatusException.class, failure -> failure.getStatusCode() == HttpStatus.NOT_FOUND
                ? Mono.empty() : Mono.error(failure));
    }

    private Mono<String> importProfile(Actor actor, ProfileEntry entry) {
        String subject = CallsignSubject.resolve(entry.subject(), entry.subject());
        return client.listAll(SharedProfile.class, ListOptions.builder().andQuery(equal("subject", subject)).build(),
                Sort.by("metadata.name")).next()
            .flatMap(existing -> {
                String reason = existing.getSpec().deleted() ? "同主体档案已删除，请人工恢复" : "同主体档案已存在";
                return importedAuditPending(existing.getPendingAudit()) ? audit.finish(existing).thenReturn(reason) : Mono.just(reason);
            }).switchIfEmpty(Mono.defer(() -> insertProfile(actor, subject, entry).then(Mono.empty())));
    }

    private Mono<SharedProfile> insertProfile(Actor actor, String subject, ProfileEntry entry) {
        String username = actor.username();
        var now = Instant.now();
        String note = InputText.optional(entry.note(), "档案说明", 2000);
        String phone = InputText.optional(entry.phone(), "电话", 64);
        String email = ReferenceText.email(entry.email());
        if (entry.addresses() == null || entry.candidates() == null) {
            throw InputText.invalid("须提供地址组和曾用资料清单，可为空列表");
        }
        var addresses = new java.util.ArrayList<SharedProfile.Address>();
        String preferred = null;
        for (AddressEntry address : entry.addresses()) {
            if (address == null) { throw InputText.invalid("地址组含空条目"); }
            var input = new ReferenceModels.AddressInput(null, address.recipient(), address.country(),
                address.addressLine1(), address.addressLine2(), address.postalCode(), address.phone(), address.email(),
                address.instructions(), address.source(), ReferenceTransferFile.parseTime(address.verifiedAt()));
            var value = SharedProfileService.addressValue(username, null, input,
                InputText.optional(address.source(), "资料来源", 500), input.verifiedAt(), now);
            addresses.add(value);
            if (Boolean.TRUE.equals(address.preferred())) {
                if (preferred != null) { throw InputText.invalid("只能指定一个默认地址组"); }
                preferred = value.id();
            }
        }
        if (entry.receivingMethod() == SharedProfile.ReceivingMethod.DIRECT && preferred == null) {
            throw InputText.invalid("直邮须指定默认地址组");
        }
        String defaultAddress = preferred;
        return receivingBureau(entry).flatMap(bureauId -> importCandidates(entry.candidates(), username, now)
            .flatMap(candidates -> {
                var value = profiles.newProfile(subject, ReferenceText.id("profile-import", subject), actor, now);
                value.setSpec(new SharedProfile.Spec(subject, note, email, false, candidates, addresses, defaultAddress,
                    username, now, username, now, phone, entry.receivingMethod(), bureauId.orElse(null)));
                return profiles.save(value, null, actor, now, IMPORT, "create");
            }));
    }

    private Mono<java.util.Optional<String>> receivingBureau(ProfileEntry entry) {
        if (entry.receivingMethod() != SharedProfile.ReceivingMethod.BURO) {
            if (entry.receivingBureau() != null) { throw InputText.invalid("仅卡片局接收方式可以指定卡片局"); }
            return Mono.just(java.util.Optional.empty());
        }
        var key = entry.receivingBureau();
        if (key == null) { throw InputText.invalid("缺少关联卡片局，请补全局名、国家或地区和地址"); }
        var address = PostalAddress.required(key.addressLine1(), key.addressLine2());
        var normalized = new BureauKey(InputText.required(key.name(), "卡片局名称", 200),
            PostalAddress.requiredCountry(key.country()), address.addressLine1(), address.addressLine2()).normalized();
        return bureauMatches(normalized).filter(value -> value.getSpec().enabled() && !value.getSpec().deleted()
            && value.getPendingAudit() == null).take(2).collectList().map(matches -> {
                if (matches.size() != 1) { throw InputText.invalid("关联卡片局未匹配到唯一可用记录，请先导入或核对卡片局名录"); }
                return java.util.Optional.of(matches.getFirst().getMetadata().getName());
            });
    }

    private Mono<List<SharedProfile.Candidate>> importCandidates(List<CandidateEntry> entries, String username, Instant now) {
        var keys = new HashSet<List<String>>();
        return Flux.fromIterable(entries.stream().map(java.util.Optional::ofNullable).toList()).concatMap(optional -> {
            var entry = optional.orElseThrow(() -> InputText.invalid("曾用资料含空条目"));
            if (entry.field() == null) { throw InputText.invalid("须指定曾用资料字段"); }
            String value = ReferenceText.candidate(entry.field(), entry.value());
            String source = InputText.optional(entry.source(), "资料来源", 500);
            var category = SharedProfileService.category(entry.field());
            Mono<java.util.Optional<String>> modelId;
            if (category == null) {
                if (entry.model() != null && entry.field() != SharedProfile.Field.FEEDLINE) {
                    throw InputText.invalid("只有设备和天线可以关联型号");
                }
                modelId = Mono.just(java.util.Optional.empty());
            } else {
                String name = entry.model() == null ? value : InputText.required(entry.model(), "正式型号", 500);
                modelId = equipment.find(category, name).filter(model -> !model.getSpec().deleted()
                        && model.getSpec().review() == EquipmentModel.Review.APPROVED)
                    .map(model -> java.util.Optional.of(model.getMetadata().getName()))
                    .switchIfEmpty(Mono.error(InputText.invalid("曾用型号「" + name + "」不可用，请先导入或维护正式型号")));
            }
            return modelId.map(id -> {
                if (!keys.add(List.of(entry.field().name(), id.orElseGet(() -> ReferenceText.key(value))))) {
                    throw InputText.invalid("同字段含重复曾用资料");
                }
                return new SharedProfile.Candidate(UUID.randomUUID().toString(), entry.field(), value, id.orElse(null),
                    source, false, username, now, username, now);
            });
        }, 1).collectList();
    }

    private static boolean importedAuditPending(com.bi1kbu.qsl.audit.AuditEvent event) {
        return event != null && IMPORT.equals(event.action());
    }
}
