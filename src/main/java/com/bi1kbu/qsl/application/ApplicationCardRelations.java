package com.bi1kbu.qsl.application;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.card.Card;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Reads real card sources, including released/voided/deleted cards; an empty task result is not evidence. */
final class ApplicationCardRelations {
    private final ReactiveExtensionClient client;

    ApplicationCardRelations(ReactiveExtensionClient client) { this.client = client; }

    Mono<CardApplication> requireUnstarted(CardApplication application) {
        if (application.getFulfilment() != null) {
            return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                "此申请已开始建卡，不能补正或整体拒绝；请继续办理或结束尚未建卡项"));
        }
        return client.listAll(Card.class, ListOptions.builder()
                .andQuery(equal("spec.callsignId", application.getSpec().callsignId()))
                .andQuery(equal("applicationId", application.getMetadata().getName())).build(), Sort.unsorted())
            .hasElements().flatMap(exists -> exists
                ? Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                    "此申请已经创建过卡片，不能补正或拒绝；请在后续办理时核对寄送资料"))
                : Mono.just(application));
    }
}
