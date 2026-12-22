package com.bi1kbu.qsl.reference;

import static com.bi1kbu.qsl.reference.ReferenceAudit.conflict;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.PostalAddress;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.reference.BureauModels.Input;
import com.bi1kbu.qsl.reference.BureauModels.Page;
import com.bi1kbu.qsl.reference.BureauModels.State;
import com.bi1kbu.qsl.reference.BureauModels.View;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class BureauService {
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final ReferenceAudit audit;
    private final AccessControl access;

    public BureauService(ReactiveExtensionClient client, ReferenceOperations operations,
                         ReferenceAudit audit, AccessControl access) {
        this.client = client;
        this.operations = operations;
        this.audit = audit;
        this.access = access;
    }

    private Mono<Actor> reader(Actor actor) {
        return access.actorFor(actor.username()).filter(Actor::operator)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要操作员权限")));
    }

    private Mono<Actor> manager(Actor actor) {
        return access.actorFor(actor.username()).filter(Actor::callsignAdmin)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                "正式卡片局维护需要呼号管理员及以上权限")));
    }

    public Mono<Page> list(Actor actor, String query, Boolean enabled, boolean deleted, int page, int size) {
        return operations.run(() -> reader(actor).flatMap(current -> {
            EquipmentService.checkPage(page, size);
            var options = options(query).andQuery(equal("deleted", Boolean.toString(deleted)));
            if (enabled != null) { options.andQuery(equal("enabled", enabled.toString())); }
            return page(options, current, page, size);
        }));
    }

    public Mono<Page> choices(Actor actor, String query, int page, int size) {
        return operations.run(() -> reader(actor).flatMap(current -> {
            EquipmentService.checkPage(page, size);
            return page(options(query).andQuery(equal("enabled", "true"))
                .andQuery(equal("deleted", "false")).andQuery(equal("auditPending", "false")),
                current, page, size);
        }));
    }

    private Mono<Page> page(ListOptions.ListOptionsBuilder options, Actor actor, int page, int size) {
        return client.listBy(Bureau.class, options.build(), EquipmentService.pageRequest(page, size))
            .map(result -> new Page(result.getItems().stream()
                .map(value -> View.from(value, actor.callsignAdmin())).toList(),
                page, size, result.getTotal(), actor.callsignAdmin()));
    }

    public Mono<View> get(Actor actor, String id) {
        return operations.run(() -> reader(actor).flatMap(current -> fetch(id)
            .map(value -> View.from(value, current.callsignAdmin()))));
    }

    public Mono<View> create(Actor actor, Input input) {
        return operations.run(() -> manager(actor).flatMap(current -> {
            var data = data(input);
            String id = RequestIdentity.name("bureau", current.username(), input.requestId());
            String digest = data.digest();
            return client.fetch(Bureau.class, id).flatMap(existing -> {
                if (!digest.equals(existing.getCreationDigest())) {
                    return Mono.error(conflict("请求编号已用于其他卡片局内容，请重新发起"));
                }
                return audit.finish(existing);
            }).switchIfEmpty(Mono.defer(() -> insert(data, id, current.username(), "CREATE")))
                .map(value -> View.from(value, current.callsignAdmin()));
        }));
    }

    Mono<Bureau> insert(Data data, String id, String username, String action) {
        Instant now = Instant.now();
        var value = new Bureau();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(data.spec(false, username, now, username, now));
        value.setCreationDigest(data.digest());
        return save(value, null, username, now, action, "create");
    }

    public Mono<View> edit(Actor actor, String id, Input input) {
        return operations.run(() -> manager(actor).flatMap(current -> fetch(id).flatMap(value -> {
            ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
            var data = data(input);
            var before = value.getSpec();
            if (data.equals(Data.from(before))) { return Mono.just(value); }
            Instant now = Instant.now();
            value.setSpec(data.spec(before.deleted(), before.createdBy(), before.createdAt(),
                current.username(), now));
            return save(value, before, current.username(), now, "MANUAL_UPDATE", "edit:" + UUID.randomUUID());
        }).map(value -> View.from(value, current.callsignAdmin()))));
    }

    public Mono<View> state(Actor actor, String id, State input) {
        return operations.run(() -> manager(actor).flatMap(current -> fetch(id).flatMap(value -> {
            ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
            var before = value.getSpec();
            if (before.deleted() == input.deleted()) { return Mono.just(value); }
            Instant now = Instant.now();
            value.setSpec(Data.from(before).spec(input.deleted(), before.createdBy(), before.createdAt(),
                current.username(), now));
            return save(value, before, current.username(), now, input.deleted() ? "SOFT_DELETE" : "RESTORE",
                "state:" + UUID.randomUUID());
        }).map(value -> View.from(value, current.callsignAdmin()))));
    }

    public Mono<View> retryAudit(Actor actor, String id) {
        return operations.run(() -> manager(actor).flatMap(current -> fetch(id).flatMap(audit::finish)
            .map(value -> View.from(value, current.callsignAdmin()))));
    }

    private Mono<Bureau> fetch(String id) {
        return client.fetch(Bureau.class, id).switchIfEmpty(Mono.error(
            new ResponseStatusException(HttpStatus.NOT_FOUND, "正式卡片局不存在")));
    }

    private Mono<Bureau> save(Bureau value, Bureau.Spec before, String actor, Instant at,
                              String action, String command) {
        value.setPendingAudit(audit.event("Bureau", value.getMetadata().getName(), command,
            actor, at, action, before, value.getSpec()));
        return operations.write(before == null ? client.create(value) : client.update(value)).flatMap(audit::finish);
    }

    private static ListOptions.ListOptionsBuilder options(String query) {
        var options = ListOptions.builder();
        String text = InputText.optional(query, "查询内容", 500);
        if (text != null) { options.andQuery(contains("search", ReferenceText.key(text))); }
        return options;
    }

    public static String search(Bureau value) {
        var s = value.getSpec();
        return ReferenceText.key(Stream.of(s.name(), s.country(), s.recipient(),
            s.addressLine1(), s.addressLine2(), s.serviceArea())
            .filter(Objects::nonNull).reduce("", (left, right) -> left + " " + right));
    }

    static Data data(Input input) {
        if (input.enabled() == null) { throw InputText.invalid("enabled 不能为空"); }
        var address = PostalAddress.required(input.addressLine1(), input.addressLine2());
        return new Data(InputText.required(input.name(), "卡片局名称", 200),
            PostalAddress.requiredCountry(input.country()),
            InputText.required(input.recipient(), "收件名称", 200),
            address.addressLine1(), address.addressLine2(),
            InputText.optional(input.postalCode(), "邮政编码", 40),
            InputText.optional(input.serviceArea(), "服务范围", 1000),
            InputText.optional(input.phone(), "电话", 100), ReferenceText.email(input.email()),
            InputText.optional(input.instructions(), "接收说明", 2000), input.verifiedAt(), input.enabled());
    }

    record Data(String name, String country, String recipient, String addressLine1, String addressLine2,
                        String postalCode, String serviceArea, String phone, String email,
                        String instructions, Instant verifiedAt, boolean enabled) {
        static Data from(Bureau.Spec s) {
            return new Data(s.name(), s.country(), s.recipient(), s.addressLine1(), s.addressLine2(),
                s.postalCode(), s.serviceArea(), s.phone(), s.email(), s.instructions(), s.verifiedAt(), s.enabled());
        }

        String digest() {
            return RequestIdentity.digest(name, country, recipient, addressLine1, addressLine2, postalCode, serviceArea,
                phone, email, instructions, Objects.toString(verifiedAt, null), Boolean.toString(enabled));
        }

        Bureau.Spec spec(boolean deleted, String creator, Instant created,
                         String editor, Instant updated) {
            return new Bureau.Spec(name, country, recipient, addressLine1, addressLine2, postalCode, serviceArea, phone,
                email, instructions, verifiedAt, enabled, deleted, creator, created, editor, updated);
        }
    }
}
