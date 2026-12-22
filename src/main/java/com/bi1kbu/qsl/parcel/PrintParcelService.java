package com.bi1kbu.qsl.parcel;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.TableOrder;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.apache.commons.lang3.Strings;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class PrintParcelService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardOperations operations;
    private final ParcelAudits audits;

    public PrintParcelService(ReactiveExtensionClient client, CallsignService callsigns,
                              CardOperations operations, AuditWriter audit) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audits = new ParcelAudits(client, operations, audit);
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Summary(String parcelId, Long version, String callsignId, Parcel.Route route,
                          String bureauName, List<String> recipientCallsigns, Instant createdAt,
                          boolean auditPending) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Envelope(@JsonUnwrapped Summary parcel, String recipient, String addressLine1, String addressLine2,
                           String postalCode, String country, String phone) { }

    public record Page(List<Summary> items, int page, int size, long total) { }
    public record Envelopes(List<Envelope> items) { }

    public Mono<Page> list(Actor actor, String scope, String keyword, String route, int page, int size) {
        String search = CallsignSubject.searchTerm(InputText.optional(keyword, "搜索关键词", 253));
        Parcel.Route selected = route == null ? null : ParcelService.route(route);
        var options = ListOptions.builder().andQuery(equal("callsignIds", scope)).build();
        var order = TableOrder.by("metadata.creationTimestamp", Sort.Direction.DESC);
        return operations.run(() -> callsigns.requireCardAccessible(actor, scope)
            .thenMany(client.listAll(Parcel.class, options, order))
            .filter(parcel -> selected == null || parcel.route() == selected)
            .concatMap(parcel -> Mono.justOrEmpty(candidate(parcel, scope)))
            .filter(item -> search == null || Strings.CI.contains(item.parcelId(), search)
                || item.recipientCallsigns().stream().anyMatch(call -> Strings.CI.contains(call, search)))
            .collectList().map(items -> {
                int start = (int) Math.min((long) (page - 1) * size, items.size());
                int end = Math.min(start + size, items.size());
                return new Page(items.subList(start, end), page, size, items.size());
            }));
    }

    public Mono<Envelope> get(Actor actor, String scope, String parcelId) {
        return callsigns.requireCardAccessible(actor, scope)
            .flatMap(instance -> client.fetch(Parcel.class, parcelId))
            .flatMap(parcel -> Mono.justOrEmpty(candidate(parcel, scope))
                .delayUntil(item -> audits.read(actor, parcel, "READ_CONTACT", scope))
                .map(item -> {
                    var contact = parcel.getSpec().contact();
                    return new Envelope(item, contact.recipient(), contact.addressLine1(), contact.addressLine2(),
                        contact.postalCode(), contact.country(), contact.phone());
                }))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "本实例中不存在此待投递包裹")));
    }

    public Mono<Envelopes> envelopes(Actor actor, String scope, List<String> ids) {
        return Flux.fromIterable(ids).concatMap(id -> get(actor, scope, id))
            .collectList().map(Envelopes::new);
    }

    private static Optional<Summary> candidate(Parcel parcel, String scope) {
        var spec = parcel.getSpec();
        if (spec.dispatch() != null) { return Optional.empty(); }
        // The callsignIds index includes historical groups even after their last card was removed.
        var recipients = spec.groups().stream()
            .filter(group -> scope.equals(group.callsignId()) && !group.cardIds().isEmpty())
            .map(Parcel.ConfirmationGroup::recipientCallsign).distinct().toList();
        if (recipients.isEmpty()) { return Optional.empty(); }
        return Optional.of(new Summary(parcel.getMetadata().getName(), parcel.getMetadata().getVersion(),
            scope, parcel.route(), parcel.getBureau() == null ? null : parcel.getBureau().name(),
            recipients, spec.createdAt(), parcel.auditPending()));
    }
}
