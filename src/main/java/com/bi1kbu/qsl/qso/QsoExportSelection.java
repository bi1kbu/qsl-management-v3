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
public class QsoExportSelection {
    public static final int LIMIT = 5000;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final QsoOperations operations;

    public QsoExportSelection(ReactiveExtensionClient client, CallsignService callsigns,
                              QsoOperations operations) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
    }

    /** A null ID list means the complete filter result; selected IDs are never silently filtered. */
    public Mono<List<Qso>> select(Actor actor, String callsignId, List<String> ids,
                                  QsoQuery query, boolean deleted) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId)
            .flatMap(instance -> callsigns.permissions(actor, instance).flatMap(permissions -> {
                if (deleted && !permissions.p02Manage()
                    && !(instance.getSpec().blocked() && permissions.readAudit())) {
                    return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "导出已软删除通联须有 P02 管理权限"));
                }
                Mono<List<String>> names;
                if (ids != null) {
                    if (ids.isEmpty() || ids.size() > LIMIT || new HashSet<>(ids).size() != ids.size()) {
                        return Mono.error(InputText.invalid("请选择 1–5000 条不重复的通联记录"));
                    }
                    ids.forEach(id -> InputText.required(id, "通联编号", 100));
                    names = Mono.just(ids);
                } else {
                    names = client.listAllNames(Qso.class, query.options(callsignId, deleted), QsoQuery.sort())
                        .take(LIMIT + 1L).collectList();
                }
                return names.flatMap(selected -> {
                    if (selected.isEmpty()) return Mono.error(InputText.invalid("当前范围没有可导出的通联记录"));
                    if (selected.size() > LIMIT) return Mono.error(InputText.invalid(
                        "当前筛选超过 5000 条，请缩小范围后导出；系统未截断结果"));
                    return Flux.fromIterable(selected).concatMap(id -> client.fetch(Qso.class, id)
                        .filter(qso -> callsignId.equals(qso.getSpec().callsignId()) && qso.getDeleted() == deleted)
                        .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                            "所选通联不存在、不属于本实例或删除状态已变化，请重新选择"))))
                        .collectList();
                });
            })));
    }
}
