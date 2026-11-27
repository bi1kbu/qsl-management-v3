package com.bi1kbu.qsl.eqsl.card;

import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.CardQuery;
import com.bi1kbu.qsl.card.CardRecordsQuery;
import com.bi1kbu.qsl.card.CardRecordsQuery.ElectronicRecord;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.List;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Component
public class EqslSendCandidates {
    public record Candidate(ElectronicRecord card, EqslCardService.SendSelection selection) { }
    public record Page(List<Candidate> items, int page, int size, long total) { }

    private final CardRecordsQuery records;
    private final EqslCardService cards;
    private final CallsignService callsigns;
    private final EqslOperations operations;

    public EqslSendCandidates(CardRecordsQuery records, EqslCardService cards, CallsignService callsigns,
                              EqslOperations operations) {
        this.records = records;
        this.cards = cards;
        this.callsigns = callsigns;
        this.operations = operations;
    }

    public Mono<Page> list(Actor actor, String scope, CardQuery query, boolean includeSent) {
        var page = includeSent ? records.list(actor, scope, query, CardRecordsQuery.Form.ELECTRONIC, false, false)
            : records.listUnsent(actor, scope, query);
        return page.flatMap(result -> operations.run(() -> callsigns.requireCardAccessible(actor, scope)
            .flatMap(instance -> callsigns.cardPermissions(actor, instance))
            .flatMapMany(permissions -> Flux.fromIterable(result.items()).cast(ElectronicRecord.class)
                .concatMap(record -> permissions.canContinueCards()
                    ? cards.find(scope, record.cardId()).flatMap(card -> cards.sendSelection(actor, card))
                        .map(selection -> new Candidate(record, selection)).defaultIfEmpty(new Candidate(record, null))
                    : Mono.just(new Candidate(record, null))))
            .collectList().map(items -> new Page(items, result.page(), result.size(), result.total()))));
    }
}
