package com.bi1kbu.qsl.reference;

import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.reference.ReferenceModels.Page;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Standalone envelopes use one selected shared address or bureau, never a private QSO or parcel. */
@Component
public class PrintDirectoryService {
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final AccessControl access;
    private final BureauService bureaus;
    private final AuditWriter audit;

    public PrintDirectoryService(ReactiveExtensionClient client, ReferenceOperations operations,
                                 AccessControl access, BureauService bureaus, AuditWriter audit) {
        this.client = client;
        this.operations = operations;
        this.access = access;
        this.bureaus = bureaus;
        this.audit = audit;
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AddressChoice(String profileId, String addressId, long version, String subject,
                                String recipient, String country, boolean defaultAddress) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Address(String profileId, String addressId, long version, String subject,
                          String recipient, String country, String addressLine1, String addressLine2,
                          String postalCode, String phone) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record BureauChoice(String bureauId, long version, String name, String country) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record BureauAddress(String bureauId, long version, String name, String recipient, String country,
                                String addressLine1, String addressLine2, String postalCode, String phone) { }

    Mono<Page<AddressChoice>> addresses(Actor actor, String keyword, int page, int size) {
        return operations.run(() -> reader(actor).flatMap(current -> {
            // The general profile search index also matches private notes and email addresses.
            String subject = CallsignSubject.query(keyword);
            var options = ListOptions.builder().andQuery(equal("deleted", "false"));
            if (subject != null) { options.andQuery(contains("subject", subject)); }
            long offset = (long) (page - 1) * size;
            var items = new ArrayList<AddressChoice>(size);
            // Profiles can have zero or many postal addresses. Count the groups, retaining only the requested page.
            return client.listAll(SharedProfile.class, options.build(), Sort.by("subject", "metadata.name"))
                .filter(PrintDirectoryService::available)
                .reduce(0L, (total, profile) -> {
                    var spec = profile.getSpec();
                    for (var address : spec.addresses()) {
                        if (!printable(address)) { continue; }
                        if (total >= offset && items.size() < size) {
                            items.add(new AddressChoice(profile.getMetadata().getName(), address.id(),
                                profile.getMetadata().getVersion(), spec.subject(), address.recipient(),
                                address.country(), address.id().equals(spec.defaultAddressId())));
                        }
                        total++;
                    }
                    return total;
                }).map(total -> new Page<>(List.copyOf(items), page, size, total));
        }));
    }

    Mono<Address> address(Actor actor, String profileId, String addressId) {
        return operations.run(() -> reader(actor).flatMap(current -> client.fetch(SharedProfile.class, profileId)
            .filter(PrintDirectoryService::available)
            .flatMap(profile -> Mono.justOrEmpty(profile.getSpec().addresses().stream()
                .filter(item -> item.id().equals(addressId) && printable(item)).findFirst())
                .map(item -> new Address(profileId, addressId, profile.getMetadata().getVersion(),
                    profile.getSpec().subject(), item.recipient(), item.country(),
                    item.addressLine1(), item.addressLine2(), item.postalCode(), item.phone())))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到可打印的通信地址")))
            .delayUntil(value -> recordRead(current, "SharedProfile", profileId,
                List.of(new AuditEvent.Change("addressId", null, addressId))))));
    }

    private Mono<Actor> reader(Actor actor) {
        return access.actorFor(actor.username()).filter(Actor::operator)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要操作员权限")));
    }

    private static boolean available(SharedProfile profile) {
        return profile.getMetadata().getDeletionTimestamp() == null && !profile.getSpec().deleted()
            && profile.getPendingAudit() == null;
    }

    private static boolean printable(SharedProfile.Address address) {
        // Some migrated addresses lack a recipient. Preserve the unknown name without mixing contact groups.
        return !address.deleted() && address.addressLine2() != null && !address.addressLine2().isBlank();
    }

    Mono<Page<BureauChoice>> bureaus(Actor actor, String keyword, int page, int size) {
        return bureaus.choices(actor, keyword, page, size)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "卡片局查询未返回结果")))
            .map(result -> new Page<>(result.items().stream()
                .map(item -> new BureauChoice(item.id(), item.version(), item.name(), item.country())).toList(),
                page, size, result.total()));
    }

    Mono<BureauAddress> bureau(Actor actor, String bureauId) {
        return bureaus.get(actor, bureauId)
            .filter(item -> item.enabled() && !item.deleted() && !item.auditPending())
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到可打印的卡片局")))
            .map(item -> new BureauAddress(item.id(), item.version(), item.name(), item.recipient(), item.country(),
                item.addressLine1(), item.addressLine2(), item.postalCode(), item.phone()))
            .delayUntil(value -> recordRead(actor, "Bureau", bureauId, List.of()));
    }

    private Mono<Void> recordRead(Actor actor, String resource, String id, List<AuditEvent.Change> scope) {
        return audit.append(new AuditEvent(id + ":read:" + UUID.randomUUID(), Instant.now(), actor.username(),
            null, resource, id, "READ_CONTACT", scope))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "地址读取审计失败，暂时无法提供打印资料", error));
    }
}
