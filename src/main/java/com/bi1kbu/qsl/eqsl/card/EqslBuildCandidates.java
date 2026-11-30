package com.bi1kbu.qsl.eqsl.card;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;
import static run.halo.app.extension.index.query.Queries.isNull;
import static run.halo.app.extension.index.query.Queries.not;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.send.EqslSendModels.PendingBuild;
import com.bi1kbu.qsl.eqsl.send.EqslSendService;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class EqslBuildCandidates {
    public record Page(List<ApiModels.QsoView> items, int page, int size, long total,
                       Map<String, String> builtCards, Map<String, PendingBuild> pendingBuilds) { }
    public record Candidate(ApiModels.QsoView qso, String cardId, PendingBuild pendingBuild) { }
    private record Builds(Map<String, String> cards, Map<String, PendingBuild> tasks) { }

    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final EqslOperations operations;
    private final QsoService qsos;
    private final EqslSendService tasks;

    public EqslBuildCandidates(ReactiveExtensionClient client, CallsignService callsigns, EqslOperations operations,
                               QsoService qsos, EqslSendService tasks) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.qsos = qsos;
        this.tasks = tasks;
    }

    public Mono<Page> list(Actor actor, String scope, QsoQuery query, boolean includeBuilt) {
        return callsigns.requireOperation(actor, scope, PermissionNode.P03).then(Mono.defer(() -> {
            if (includeBuilt) {
                return qsos.list(actor, scope, query).flatMap(page -> {
                    var ids = page.items().stream().map(ApiModels.QsoView::qsoId).collect(Collectors.toSet());
                    if (ids.isEmpty()) { return Mono.just(page(page, Map.of(), Map.of())); }
                    return currentBuilds(scope, ids).map(found -> page(page, found.cards(), found.tasks()));
                });
            }
            // Release the eQSL gate before taking the QSO gate, which card creation acquires first.
            return currentBuilds(scope, Set.of()).flatMap(found -> {
                var hidden = new HashSet<>(found.cards().keySet());
                hidden.addAll(found.tasks().keySet());
                return qsos.listExcluding(actor, scope, query, hidden);
            }).map(page -> page(page, Map.of(), Map.of()));
        }));
    }

    public Mono<Candidate> get(Actor actor, String scope, String qsoId) {
        return callsigns.requireOperation(actor, scope, PermissionNode.P03)
            .then(Mono.defer(() -> qsos.get(actor, scope, qsoId)))
            .flatMap(qso -> currentBuilds(scope, Set.of(qso.qsoId()))
                .map(found -> new Candidate(qso, found.cards().get(qso.qsoId()), found.tasks().get(qso.qsoId()))));
    }

    private Mono<Builds> currentBuilds(String scope, Set<String> qsoIds) {
        return operations.run(() -> activeCards(scope, qsoIds).flatMap(cards -> tasks.pendingBuilds(scope, qsoIds).map(pending -> {
            pending.keySet().removeAll(cards.keySet());
            return new Builds(cards, pending);
        })));
    }

    private Mono<Map<String, String>> activeCards(String scope, Set<String> qsoIds) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", scope)).andQuery(not(isNull("activeQsoKey")));
        if (!qsoIds.isEmpty()) { options.andQuery(in("spec.qsoId", List.copyOf(qsoIds))); }
        return client.listAll(EqslCard.class, options.build(), Sort.unsorted())
            .filter(card -> scope.equals(card.getSpec().callsignId()) && !card.getVoided()
                && (qsoIds.isEmpty() || qsoIds.contains(card.getSpec().qsoId())))
            .collectMap(card -> card.getSpec().qsoId(), card -> card.getMetadata().getName());
    }

    private static Page page(ApiModels.Qsos qsos, Map<String, String> builtCards, Map<String, PendingBuild> pendingBuilds) {
        return new Page(qsos.items(), qsos.page(), qsos.size(), qsos.total(), builtCards, pendingBuilds);
    }
}
