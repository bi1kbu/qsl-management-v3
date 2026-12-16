package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.HashSet;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Authorized, bounded selection under the same gate as QSO mutations. */
@Component
public class QsoSelection {
    public static final int LIMIT = 5000;
    private enum Mode { ACTIVE, DELETED, CARD_BUILD }
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final QsoOperations operations;
    private final QsoRecordTags tags;

    public QsoSelection(ReactiveExtensionClient client, CallsignService callsigns,
                        QsoOperations operations, QsoRecordTags tags) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.tags = tags;
    }

    /** A null ID list means the complete filter result; selected IDs are never silently filtered. */
    public Mono<List<Qso>> select(Actor actor, String callsignId, List<String> ids,
                                  QsoQuery query, boolean deleted) {
        return select(actor, callsignId, ids, query, deleted ? Mode.DELETED : Mode.ACTIVE);
    }

    /** Build previews include selected deleted QSO only when the caller may read hidden fields. */
    public Mono<List<Qso>> selectForCardBuild(Actor actor, String callsignId, List<String> ids,
                                              QsoQuery query) {
        return select(actor, callsignId, ids, query, Mode.CARD_BUILD);
    }

    private Mono<List<Qso>> select(Actor actor, String callsignId, List<String> ids,
                                   QsoQuery query, Mode mode) {
        return operations.run(() -> requireExportRead(actor, callsignId, mode == Mode.DELETED)
            .then(Mono.defer(() -> {
                if (ids == null && query.tag() != null) {
                    return tags.matching(callsignId, query, mode == Mode.DELETED)
                        .map(QsoRecordTags.Match::qso).doOnNext(qso -> {
                            if (!callsignId.equals(qso.getSpec().callsignId()) || qso.getDeleted() != (mode == Mode.DELETED)) {
                                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "通联标签索引与实例或删除状态不一致，请重新核对");
                            }
                        }).take(LIMIT + 1L).collectList()
                        .map(QsoSelection::requireSelection);
                }
                Mono<List<String>> names;
                if (ids != null) {
                    if (ids.isEmpty() || ids.size() > LIMIT || new HashSet<>(ids).size() != ids.size()) {
                        return Mono.error(InputText.invalid("请选择 1–5000 条不重复的通联记录"));
                    }
                    ids.forEach(id -> InputText.required(id, "通联编号", 100));
                    names = Mono.just(ids);
                } else {
                    names = client.listAllNames(Qso.class,
                            query.options(callsignId, mode == Mode.DELETED), query.order())
                        .take(LIMIT + 1L).collectList();
                }
                return names.flatMap(selected -> {
                    return Flux.fromIterable(requireSelection(selected)).concatMap(id -> client.fetch(Qso.class, id)
                        .filter(qso -> callsignId.equals(qso.getSpec().callsignId())
                            && (qso.getDeleted() == (mode == Mode.DELETED)
                                || mode == Mode.CARD_BUILD && ids != null))
                        .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                            "所选通联不存在、不属于本实例或删除状态已变化，请重新选择")))
                        .flatMap(qso -> qso.getDeleted() && mode == Mode.CARD_BUILD
                            ? callsigns.requireManagement(actor, callsignId,
                                com.bi1kbu.qsl.callsign.PermissionNode.P02).thenReturn(qso)
                            : Mono.just(qso)))
                        .collectList();
                });
            })));
    }

    public Mono<Void> requireExportRead(Actor actor, String callsignId, boolean deleted) {
        return callsigns.requireAccessible(actor, callsignId)
            .flatMap(instance -> callsigns.permissions(actor, instance).flatMap(permissions -> {
                if (deleted && !permissions.p02Manage()
                    && !(instance.getSpec().blocked() && permissions.readAudit())) {
                    return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "选择已删除通联须有 P02 管理权限"));
                }
                return Mono.<Void>empty();
            }));
    }

    private static <T> List<T> requireSelection(List<T> selected) {
        if (selected.isEmpty()) { throw InputText.invalid("当前范围没有可用的通联记录"); }
        if (selected.size() > LIMIT) {
            throw InputText.invalid("当前筛选超过 5000 条，请缩小范围；系统未截断结果");
        }
        return selected;
    }
}
