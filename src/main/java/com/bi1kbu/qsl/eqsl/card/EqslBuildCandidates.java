package com.bi1kbu.qsl.eqsl.card;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;
import static run.halo.app.extension.index.query.Queries.isNull;
import static run.halo.app.extension.index.query.Queries.not;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class EqslBuildCandidates {
    public record Page(List<ApiModels.QsoView> items, int page, int size, long total, Map<String, String> builtCards) { }

    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final EqslOperations operations;
    private final QsoService qsos;

    public EqslBuildCandidates(ReactiveExtensionClient client, CallsignService callsigns, EqslOperations operations, QsoService qsos) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.qsos = qsos;
    }

    public Mono<Page> list(Actor actor, String scope, QsoQuery query, boolean includeBuilt) {
        return callsigns.requireOperation(actor, scope, PermissionNode.P03).then(Mono.defer(() -> {
            if (includeBuilt) {
                return qsos.list(actor, scope, query).flatMap(page -> {
                    var ids = page.items().stream().map(ApiModels.QsoView::qsoId).toList();
                    var cards = ids.isEmpty() ? Mono.just(Map.<String, String>of()) : activeCards(scope, ids);
                    return cards.map(found -> page(page, found));
                });
            }
            // Release the eQSL gate before taking the QSO gate, which card creation acquires first.
            return activeCards(scope, List.of()).flatMap(found -> qsos.listExcluding(actor, scope, query, Set.copyOf(found.keySet())))
                .map(page -> page(page, Map.of()));
        }));
    }

    private Mono<Map<String, String>> activeCards(String scope, List<String> qsoIds) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", scope)).andQuery(not(isNull("activeQsoKey")));
        if (!qsoIds.isEmpty()) { options.andQuery(in("spec.qsoId", List.copyOf(qsoIds))); }
        return operations.run(() -> client.listAll(EqslCard.class, options.build(), Sort.unsorted())
            .filter(card -> scope.equals(card.getSpec().callsignId()) && !card.getVoided()
                && (qsoIds.isEmpty() || qsoIds.contains(card.getSpec().qsoId())))
            .collectMap(card -> card.getSpec().qsoId(), card -> card.getMetadata().getName()));
    }

    private static Page page(ApiModels.Qsos qsos, Map<String, String> builtCards) {
        return new Page(qsos.items(), qsos.page(), qsos.size(), qsos.total(), builtCards);
    }
}
