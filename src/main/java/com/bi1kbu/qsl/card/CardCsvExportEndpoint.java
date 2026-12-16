package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.exportcsv.CsvExports;
import com.bi1kbu.qsl.security.AccessControl;
import java.nio.charset.StandardCharsets;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class CardCsvExportEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final CardCsvExportService service;

    public CardCsvExportEndpoint(AccessControl access, CardCsvExportService service) {
        this.access = access; this.service = service;
    }

    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/record-exports";
        return RouterFunctions.route()
            .GET(path + "/cards", request -> access.currentActor().flatMap(actor -> {
                requireNoPage(request);
                return service.cards(actor, request.pathVariable("callsignId"), CardRecordsEndpoint.exportQuery(request),
                    CardRecordsEndpoint.form(request), CardRecordsEndpoint.flag(request, "deleted"),
                    CardRecordsEndpoint.flag(request, "pending"), CardRecordsEndpoint.flag(request, "unsentOnly"));
            }).flatMap(CardCsvExportEndpoint::file))
            .GET(path + "/preissued-cards", request -> access.currentActor().flatMap(actor -> {
                requireNoPage(request);
                return service.preissued(actor, request.pathVariable("callsignId"));
            }).flatMap(CardCsvExportEndpoint::file))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store").bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private static void requireNoPage(ServerRequest request) {
        if (request.queryParam("page").isPresent() || request.queryParam("size").isPresent()) {
            throw InputText.invalid("CSV 导出包含全部筛选结果，不能指定页码或每页条数");
        }
    }

    private static Mono<ServerResponse> file(CsvExports.File file) {
        return ServerResponse.ok().contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
            .header("Cache-Control", "no-store")
            .header("Content-Disposition", ContentDisposition.attachment().filename(file.filename()).build().toString())
            .bodyValue(file.bytes());
    }
}
