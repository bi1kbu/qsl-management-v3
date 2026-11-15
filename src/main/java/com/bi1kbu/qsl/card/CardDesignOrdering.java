package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.annotation.JsonDeserialize;

@Component
public class CardDesignOrdering {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardOperations operations;
    private final AuditWriter audit;

    public CardDesignOrdering(ReactiveExtensionClient client, CallsignService callsigns,
                              CardOperations operations, AuditWriter audit) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
    }

    public record Input(@JsonDeserialize(using = IntegerInput.class) Long version, List<String> designIds) { }
    public record Item(String cardDesignId, String name, boolean enabled) { }
    public record View(long version, List<Item> items, boolean auditPending) { }
    private record Current(CardDesignOrder order, boolean exists) { }

    public Mono<View> get(Actor actor, String callsignId) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId)
            .then(current(callsignId)).flatMap(current -> view(callsignId, current.order())));
    }

    public Mono<View> update(Actor actor, String callsignId, Input input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .then(current(callsignId)).flatMap(current -> {
                var order = current.order();
                if (input.version() == null || input.version() < 0 || input.designIds() == null
                    || input.designIds().stream().anyMatch(id -> id == null || id.isBlank())
                    || new HashSet<>(input.designIds()).size() != input.designIds().size()) {
                    throw InputText.invalid("须提供当前顺序版本及不重复的卡款编号");
                }
                if (order.getPendingAudit() != null) { throw conflict("顺序审计待补记，请先完成补记"); }
                if (!input.version().equals(order.getMetadata().getVersion())) {
                    throw conflict("卡款顺序已改变，请重新加载后调整");
                }
                return designs(callsignId).flatMap(values -> {
                    var currentIds = sorted(values, order).stream().map(value -> value.getMetadata().getName()).toList();
                    if (!new HashSet<>(currentIds).equals(new HashSet<>(input.designIds()))) {
                        throw conflict("卡款清单已改变，请重新加载后调整");
                    }
                    if (currentIds.equals(input.designIds())) { return view(callsignId, order); }
                    Instant now = Instant.now();
                    order.setSpec(new CardDesignOrder.Spec(callsignId, List.copyOf(input.designIds()), actor.username(), now));
                    order.setPendingAudit(new AuditEvent(order.getMetadata().getName() + ":reorder:" + UUID.randomUUID(),
                        now, actor.username(), callsignId, "CardDesignOrder", order.getMetadata().getName(), "REORDER",
                        List.of(new AuditEvent.Change("designIds", String.join(",", currentIds),
                            String.join(",", input.designIds())))));
                    return operations.write(current.exists() ? client.update(order) : client.create(order))
                        .flatMap(this::finish).flatMap(saved -> view(callsignId, saved));
                });
            }));
    }

    public Mono<View> retry(Actor actor, String callsignId) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P03)
            .then(current(callsignId)).flatMap(current -> finish(current.order()))
            .flatMap(order -> view(callsignId, order)));
    }

    /** Called inside StockService's CardOperations lock; this method never reacquires it. */
    public Mono<List<CardDesign>> sort(List<CardDesign> designs, String callsignId) {
        return current(callsignId).map(current -> sorted(designs, current.order()));
    }

    private Mono<Current> current(String callsignId) {
        String id = "design-order-" + UUID.nameUUIDFromBytes(callsignId.getBytes(StandardCharsets.UTF_8));
        return client.fetch(CardDesignOrder.class, id).map(order -> new Current(order, true))
            .switchIfEmpty(Mono.fromSupplier(() -> {
            var order = new CardDesignOrder();
            order.setMetadata(RequestIdentity.metadata(id));
            order.getMetadata().setVersion(0L);
            order.setSpec(new CardDesignOrder.Spec(callsignId, List.of(), null, null));
            return new Current(order, false);
        }));
    }

    private Mono<List<CardDesign>> designs(String callsignId) {
        return client.listAll(CardDesign.class, ListOptions.builder().andQuery(equal("spec.callsignId", callsignId))
            .andQuery(equal("deleted", "false")).build(), Sort.unsorted()).collectList();
    }

    private Mono<View> view(String callsignId, CardDesignOrder order) {
        return designs(callsignId).map(values -> new View(order.getMetadata().getVersion(),
            sorted(values, order).stream().map(value -> new Item(value.getMetadata().getName(),
                value.getSpec().name(), value.getSpec().isEnabled())).toList(), order.getPendingAudit() != null));
    }

    static List<CardDesign> sorted(List<CardDesign> designs, CardDesignOrder order) {
        var positions = new HashMap<String, Integer>();
        var ids = order.getSpec().designIds();
        for (int index = 0; index < ids.size(); index++) { positions.put(ids.get(index), index); }
        return designs.stream().sorted(Comparator
            .comparingInt((CardDesign value) -> positions.getOrDefault(value.getMetadata().getName(), Integer.MAX_VALUE))
            .thenComparing(value -> value.getSpec().createdAt(), Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(value -> value.getMetadata().getName())).toList();
    }

    private Mono<CardDesignOrder> finish(CardDesignOrder order) {
        if (order.getPendingAudit() == null) { return Mono.just(order); }
        return audit.append(order.getPendingAudit()).then(Mono.defer(() -> {
            order.setPendingAudit(null);
            return operations.write(client.update(order));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "顺序已保存，审计尚未确认完成，请重新加载并补记", error));
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
