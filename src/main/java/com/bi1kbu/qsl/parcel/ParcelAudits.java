package com.bi1kbu.qsl.parcel;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Parcel-owned durable audit delivery; each instance receives only its own membership facts. */
final class ParcelAudits {
    private final ReactiveExtensionClient client;
    private final CardOperations operations;
    private final AuditWriter audit;
    ParcelAudits(ReactiveExtensionClient client, CardOperations operations, AuditWriter audit) {
        this.client = client; this.operations = operations; this.audit = audit;
    }
    Mono<Parcel> completePending(Parcel parcel, String action) {
        if (parcel.pendingEvents().stream().anyMatch(event -> !event.action().equals(action))) {
            return Mono.error(ParcelPacking.conflict("包裹尚有其他操作审计待补记，请先补记后核对"));
        }
        return savePendingAudit(parcel);
    }

    Mono<Parcel> completeConfirmation(Parcel parcel, Parcel.ConfirmationGroup group) {
        if (parcel.pendingEvents().stream().anyMatch(event -> !event.action().equals("CONFIRM_RECEIPT")
            || !event.id().equals(parcel.getMetadata().getName() + ":confirm:" + group.groupId()))) {
            return Mono.error(unavailableLink());
        }
        return savePendingAudit(parcel);
    }

    Mono<Parcel> completeAddition(Parcel parcel, String actor, String requestId) {
        String prefix = parcel.getMetadata().getName() + ":add:" + actor + ":" + requestId;
        if (parcel.pendingEvents().stream().anyMatch(event -> !event.action().equals("ADD_CARDS")
            || !(event.id().equals(prefix) || parcel.callsignIds().stream()
                .anyMatch(scope -> event.id().equals(prefix + ":" + scope))))) {
            return Mono.error(ParcelPacking.conflict("包裹尚有其他加卡请求待补审计，请先恢复对应原请求"));
        }
        return savePendingAudit(parcel);
    }

    Mono<Void> appendPending(Parcel parcel) {
        return Flux.fromIterable(parcel.pendingEvents()).concatMap(audit::append).then();
    }
    Mono<Parcel> savePendingAudit(Parcel parcel) {
        if (!parcel.auditPending()) { return Mono.just(parcel); }
        return appendPending(parcel).then(Mono.defer(() -> {
            parcel.setPendingAudit(null); parcel.setPendingAudits(List.of());
            return operations.write(client.update(parcel));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "包裹业务已保存，审计追加或确认失败；请查询状态并补记，勿重新打包", error));
    }

    Mono<Parcel> read(Actor actor, Parcel parcel, String action, String scope) {
        var scopes = scope == null ? parcel.callsignIds() : java.util.Set.of(scope);
        return Flux.fromIterable(scopes).concatMap(owner -> audit.append(event(parcel, owner, actor.username(),
            Instant.now(), action, "read:" + UUID.randomUUID(), List.of())))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "本次查看未能记入操作记录，暂时无法显示寄送资料和确认入口。请稍后重新打开包裹", error))
            .then(Mono.just(parcel));
    }

    void queueAudit(Parcel parcel, String actor, Instant at, String action, String suffix,
                             List<AuditEvent.Change> common) {
        queueAudit(parcel, actor, at, action, suffix, common, owner -> List.of());
    }
    void queueAudit(Parcel parcel, String actor, Instant at, String action, String suffix,
                             List<AuditEvent.Change> common,
                             java.util.function.Function<String, List<AuditEvent.Change>> local) {
        var events = parcel.callsignIds().stream().sorted().map(owner -> {
            var changes = new ArrayList<>(common); changes.addAll(local.apply(owner));
            if (action.equals("CREATE")) {
                parcel.getSpec().groups().stream().filter(group -> owner.equals(group.callsignId())).forEach(group -> {
                    changes.add(new AuditEvent.Change("cardIds", null, String.join(",", group.cardIds())));
                    changes.add(new AuditEvent.Change("groups." + group.groupId() + ".recipientCallsign", null, group.recipientCallsign()));
                    changes.add(new AuditEvent.Change("groups." + group.groupId() + ".email", null, parcel.groupEmail(group.groupId())));
                });
                changes.add(new AuditEvent.Change("route", null, parcel.route().name()));
                changes.addAll(ParcelService.contactChanges(
                    new Parcel.Contact(null, null, null, null, null, null, null), parcel.getSpec().contact()));
            }
            return event(parcel, owner, actor, at, action, parcel.callsignIds().size() == 1 ? suffix : suffix + ":" + owner, changes);
        }).toList();
        parcel.setPendingAudit(events.size() == 1 ? events.getFirst() : null);
        parcel.setPendingAudits(events.size() == 1 ? List.of() : events);
    }
    static AuditEvent event(Parcel parcel, String scope, String actor, Instant at,
                                    String action, String suffix, List<AuditEvent.Change> changes) {
        String id = parcel.getMetadata().getName();
        return new AuditEvent(id + ":" + suffix, at, actor, scope, "Parcel", id, action, changes);
    }

    private static ResponseStatusException unavailableLink() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "确认入口不可用");
    }
}
