package com.bi1kbu.qsl.qso;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class QsoService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;

    public QsoService(ReactiveExtensionClient client, CallsignService callsigns) {
        this.client = client;
        this.callsigns = callsigns;
    }

    public Mono<ApiModels.QsoView> create(Actor actor, String callsignId, ApiModels.CreateQso input) {
        return callsigns.requireAccessible(actor, callsignId)
            .flatMap(instance -> {
                var fields = QsoInput.validate(input);
                String id = RequestIdentity.name("qso",
                    callsignId + ":" + actor.username(), input.requestId());
                return client.fetch(Qso.class, id)
                    .switchIfEmpty(Mono.defer(() -> {
                        var qso = new Qso();
                        Instant now = Instant.now();
                        qso.setMetadata(RequestIdentity.metadata(id));
                        qso.setSpec(new Qso.Spec(callsignId, instance.getSpec().defaultActivityId(),
                            fields, actor.username(), now, actor.username(), now));
                        return client.create(qso).onErrorResume(error ->
                            client.fetch(Qso.class, id).switchIfEmpty(Mono.error(error)));
                    }))
                    .map(qso -> {
                        if (!qso.getSpec().callsignId().equals(callsignId)
                            || !qso.getSpec().createdBy().equals(actor.username())
                            || !qso.getSpec().fields().equals(fields)) {
                            throw new ResponseStatusException(HttpStatus.CONFLICT,
                                "此请求编号已用于其他通联内容，请重新发起");
                        }
                        return ApiModels.QsoView.from(qso);
                    });
            });
    }

    public Mono<ApiModels.Qsos> list(Actor actor, String callsignId, int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "页码须大于 0，每页条数须为 1–100"));
        }
        return callsigns.requireAccessible(actor, callsignId)
            .flatMap(instance -> client.listBy(Qso.class,
                ListOptions.builder().andQuery(equal("spec.callsignId", callsignId)).build(),
                PageRequestImpl.of(page, size, Sort.by(
                    Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name")))))
            .map(result -> new ApiModels.Qsos(result.getItems().stream()
                .map(ApiModels.QsoView::from).toList(), page, size, result.getTotal()));
    }
}
