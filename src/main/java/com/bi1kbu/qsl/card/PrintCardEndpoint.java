package com.bi1kbu.qsl.card;

import static com.bi1kbu.qsl.printing.PrintAccess.respond;

import com.bi1kbu.qsl.printing.PrintAccess;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class PrintCardEndpoint implements CustomEndpoint {
    private static final String ROOT = "/print-instances/{callsignId}";
    private final PrintAccess access;
    private final CardService cards;
    private final StockService stock;

    public PrintCardEndpoint(PrintAccess access, CardService cards, StockService stock) {
        this.access = access;
        this.cards = cards;
        this.stock = stock;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET(ROOT + "/designs", request -> respond(access.currentActor().flatMap(actor ->
                stock.listDesigns(actor, request.pathVariable("callsignId"),
                    PrintAccess.page(request), PrintAccess.size(request)).map(PrintCards::designs))))
            .GET(ROOT + "/cards", request -> respond(access.currentActor().flatMap(actor ->
                cards.printCandidates(actor, request.pathVariable("callsignId"), query(request)))))
            .GET(ROOT + "/cards/{cardId}", request -> respond(access.currentActor().flatMap(actor ->
                cards.printContent(actor, request.pathVariable("callsignId"),
                    PrintAccess.id(request.pathVariable("cardId"))))))
            .GET(ROOT + "/card-contents", request -> respond(access.currentActor().flatMap(actor ->
                Flux.fromIterable(PrintAccess.ids(request))
                    .concatMap(id -> cards.printContent(actor, request.pathVariable("callsignId"), id))
                    .collectList().map(PrintCards.Contents::new))))
            .build();
    }

    private static PrintCardQuery query(ServerRequest request) {
        return PrintCardQuery.of(request.queryParam("cardDesignId").orElse(null),
            request.queryParam("stage").orElse("CREATION"), request.queryParam("type").orElse(null),
            request.queryParam("keyword").orElse(null), request.queryParam("from").orElse(null),
            request.queryParam("to").orElse(null), request.queryParam("idOrder").orElse(null),
            PrintAccess.page(request), PrintAccess.size(request));
    }
}
