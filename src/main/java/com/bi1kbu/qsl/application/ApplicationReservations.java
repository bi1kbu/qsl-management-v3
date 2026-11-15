package com.bi1kbu.qsl.application;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.cardbuild.CardBuildPlanning;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Derives unconverted reservations from saved plans and real cards, including all historical cards. */
@Component
public class ApplicationReservations {
    private final ReactiveExtensionClient client;

    public ApplicationReservations(ReactiveExtensionClient client) { this.client = client; }

    /** Freeze physical-card groups while the caller still owns the stock gate. */
    Mono<List<ApplicationAllocation>> plan(String callsignId, CardApplication.Kind kind,
                                          List<CardApplication.Selection> choices) {
        if (kind == CardApplication.Kind.EYEBALL) {
            var items = new ArrayList<ApplicationAllocation>();
            for (var choice : choices) {
                items.add(new ApplicationAllocation(items.size() + 1, choice.designId(), List.of()));
            }
            return Mono.just(List.copyOf(items));
        }
        return Flux.fromIterable(choices.stream().map(CardApplication.Selection::designId).distinct().toList())
            .concatMap(id -> client.fetch(CardDesign.class, id)
                .filter(design -> callsignId.equals(design.getSpec().callsignId()))
                .switchIfEmpty(Mono.error(new IllegalStateException("预占计划中的卡款不存在"))))
            .collectMap(design -> design.getMetadata().getName(), design -> design.getSpec().effectiveQsoCapacity())
            .map(capacities -> QslApplicationPlanning.plan(choices.stream().map(choice -> {
                var qso = choice.qso();
                var hint = new CardBuildTask.QsoHint(choice.qsoId(), choice.qsoRevision(), qso.stationCallsign(),
                    qso.call(), qso.qsoDate(), qso.timeOn(), qso.mode(), qso.band(), qso.freq());
                return new QslApplicationPlanning.Selection(choice.designId(), new CardBuildPlanning.Candidate(hint, null));
            }).toList(), capacities).stream().map(planned -> {
                if (planned.exclusionReason() != null) {
                    throw new IllegalStateException("申请通联未满足预占建卡条件：" + planned.exclusionReason());
                }
                return new ApplicationAllocation(planned.number(), planned.cardDesignId(), planned.qsos());
            }).toList());
    }

    /** Caller holds CardOperations across the read and any stock-dependent write. */
    public Mono<Long> remaining(String callsignId, String designId) {
        return unconverted(callsignId, designId).map(items -> (long) items.size());
    }

    public record Unconverted(CardApplication.Kind kind, ApplicationAllocation allocation) { }

    /** Saved groups still needing a card. Caller holds the same stock gate as remaining(). */
    public Mono<List<Unconverted>> unconverted(String callsignId, String designId) {
        return client.listAll(CardApplication.class, ListOptions.builder()
                .andQuery(equal("spec.callsignId", callsignId))
                .andQuery(equal("reservedDesignIds", designId)).build(), Sort.unsorted())
            .concatMap(application -> unconverted(application, designId))
            .flatMapIterable(items -> items)
            .collectList();
    }

    private Mono<List<Unconverted>> unconverted(CardApplication application, String designId) {
        String id = application.getMetadata().getName();
        var allocations = application.getAllocations().stream()
            .filter(item -> item.cardDesignId().equals(designId)).toList();
        return client.listAll(Card.class, ListOptions.builder()
                .andQuery(equal("spec.callsignId", application.getSpec().callsignId()))
                .andQuery(equal("applicationId", id))
                .andQuery(equal("spec.cardDesignId", designId)).build(), Sort.unsorted())
            .collectList().map(cards -> {
                var converted = new HashSet<Integer>();
                for (var card : cards) {
                    var source = card.getApplicationSource();
                    var allocation = allocations.stream().filter(item -> item.number() == source.item())
                        .findFirst().orElseThrow(() -> new IllegalStateException("申请卡片来源不属于预占计划"));
                    if (!allocation.commandId(id).equals(source.commandId()) || !converted.add(source.item())) {
                        throw new IllegalStateException("申请预占转换身份冲突，请核对卡片来源");
                    }
                }
                // ENDED is finalized only after its audit; later pending work cannot restore that reservation.
                // Validate every historical source above even when all planned items have ended.
                var ended = application.getItemResults().stream()
                    .filter(result -> result.state() == ApplicationFulfilment.ItemState.ENDED)
                    .map(ApplicationFulfilment.Result::number).collect(java.util.stream.Collectors.toSet());
                return allocations.stream().filter(item -> !converted.contains(item.number()) && !ended.contains(item.number()))
                    .map(item -> new Unconverted(application.getSpec().kind(), item)).toList();
            });
    }
}
