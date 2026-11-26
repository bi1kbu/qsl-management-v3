package com.bi1kbu.qsl.eqsl.card;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Uses the existing P02 read boundary; paper card suppression is deliberately irrelevant. */
@Component
public class EqslQsoSource {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final QsoOperations operations;
    public EqslQsoSource(ReactiveExtensionClient client, CallsignService callsigns, QsoOperations operations) {
        this.client = client; this.callsigns = callsigns; this.operations = operations;
    }
    public Mono<EqslCard.QsoSnapshot> read(Actor actor, String scope, String id) {
        return operations.run(() -> readLocked(actor, scope, id));
    }
    /** Action may acquire EqslOperations; never call this from inside that gate. No rendering or SMTP in action. */
    public <T> Mono<T> verifyAndCommit(Actor actor, String scope, EqslCard.QsoSnapshot expected, Supplier<Mono<T>> action) {
        return operations.run(() -> readLocked(actor, scope, expected.qsoId()).flatMap(current -> {
            if (!Objects.equals(expected.businessRevision(), current.businessRevision())) {
                throw new SourceChanged("通联已在预览后更正，已跳过，请重新选择并核对");
            }
            return action.get();
        }));
    }
    private Mono<EqslCard.QsoSnapshot> readLocked(Actor actor, String scope, String id) {
        return callsigns.requireAccessible(actor, scope).then(Mono.defer(() -> client.fetch(Qso.class, id)))
            .filter(qso -> scope.equals(qso.getSpec().callsignId()) && !qso.getDeleted())
            .switchIfEmpty(Mono.error(new SourceChanged("通联不存在、已软删除或不属于本实例，已跳过")))
            .map(qso -> {
                var fields = qso.getSpec().fields();
                if (fields.stationCallsign() == null || fields.stationCallsign().isBlank() || fields.call() == null || fields.call().isBlank()
                    || fields.qsoDate() == null || fields.timeOn() == null || fields.timeOn().isBlank()) {
                    throw new SourceChanged("正式电子卡须有双方完整呼号及 UTC 日期、时间，请先补齐通联");
                }
                if (qso.getBusinessRevision() == null || qso.getBusinessRevision().isBlank()) {
                    throw new SourceChanged("通联业务修订标识未知，请先核对记录");
                }
                if (qso.getPendingAudit() != null || qso.getPendingReference() != null) {
                    throw new SourceChanged("通联仍有待完成操作，请先补记或完成资料处理");
                }
                return new EqslCard.QsoSnapshot(id, qso.getBusinessRevision(), ApiModels.QsoView.from(qso));
            });
    }
    public static final class SourceChanged extends ResponseStatusException {
        public SourceChanged(String reason) { super(HttpStatus.CONFLICT, reason); }
    }
}
