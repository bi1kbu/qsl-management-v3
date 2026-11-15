package com.bi1kbu.qsl.application;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.parcel.ParcelCardRelations;
import java.util.HashMap;
import java.util.Map;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.ListOptions;

/** Possession grants read access only; this service has no correction or receipt-confirmation action. */
@Component
public class ApplicationProgressService {
    private final ReactiveExtensionClient client;
    private final ApplicationOperations operations;

    public ApplicationProgressService(ReactiveExtensionClient client, ApplicationOperations operations) {
        this.client = client;
        this.operations = operations;
    }

    public record Access(String applicationId, String token) { }

    public Mono<ApplicationProgress> get(Access input) {
        return operations.run(() -> {
            if (input == null || input.applicationId() == null || input.applicationId().isBlank()
                || input.applicationId().length() > 128 || input.token() == null
                || !input.token().matches("[A-Za-z0-9_-]{43}")) {
                return Mono.error(unavailable());
            }
            // Closing new applications never expires an existing read-only progress link.
            return client.fetch(CardApplication.class, input.applicationId())
                .filter(value -> ApplicationSubmissionService.sameToken(value, input.token()))
                .switchIfEmpty(Mono.error(unavailable()))
                .flatMap(this::progress);
        });
    }

    Mono<ApplicationProgress> progress(CardApplication application) {
        if (application.getAllocations().isEmpty()) {
            return Mono.just(ApplicationProgress.from(application, Map.of(), Map.of()));
        }
        String scope = application.getSpec().callsignId();
        return client.listAll(Card.class, ListOptions.builder().andQuery(equal("spec.callsignId", scope))
                .andQuery(equal("applicationId", application.getMetadata().getName())).build(), Sort.unsorted())
            .collectList().flatMap(cards -> {
                var actual = new HashMap<Integer, Card>();
                for (var card : cards) {
                    var source = card.getApplicationSource();
                    var plan = application.getAllocations().stream().filter(item -> item.number() == source.item())
                        .findFirst().orElseThrow(ApplicationProgressService::inconsistent);
                    if (!scope.equals(card.getSpec().callsignId())
                        || !application.getMetadata().getName().equals(source.applicationId())
                        || !plan.commandId(application.getMetadata().getName()).equals(source.commandId())
                        || !plan.cardDesignId().equals(card.getSpec().cardDesignId())
                        || actual.putIfAbsent(source.item(), card) != null) { throw inconsistent(); }
                }
                for (var result : application.getItemResults()) {
                    if (result.state() == ApplicationFulfilment.ItemState.CREATED
                        && (!actual.containsKey(result.number())
                            || !actual.get(result.number()).getMetadata().getName().equals(result.cardId()))) {
                        throw inconsistent();
                    }
                    if (result.state() == ApplicationFulfilment.ItemState.ENDED && actual.containsKey(result.number())) {
                        throw inconsistent();
                    }
                }
                if (actual.isEmpty()) { return Mono.just(ApplicationProgress.from(application, actual, Map.of())); }
                return new ParcelCardRelations(client).deliveries(scope)
                    .map(deliveries -> ApplicationProgress.from(application, actual, deliveries));
            });
    }

    private static ResponseStatusException inconsistent() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "申请办理资料待核对，请联系办理人员");
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "此申请进度链接不可用");
    }
}
