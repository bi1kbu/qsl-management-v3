package com.bi1kbu.qsl.printing;

import com.bi1kbu.qsl.printing.PrintConfiguration.Kind;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class PrintConfigurationEndpoint implements CustomEndpoint {
    private final PrintAccess access;
    private final PrintConfigurationService service;

    PrintConfigurationEndpoint(PrintAccess access, PrintConfigurationService service) {
        this.access = access;
        this.service = service;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        var routes = RouterFunctions.route();
        register(routes, "/print-instances/{callsignId}/templates", Kind.TEMPLATE);
        register(routes, "/print-instances/{callsignId}/printer-profiles", Kind.CALIBRATION);
        return routes.build();
    }

    private void register(RouterFunctions.Builder routes, String path, Kind kind) {
        String item = path + "/{id}";
        routes.GET(path, request -> PrintAccess.respond(Mono.defer(() -> service.list(scope(request), kind))))
            .GET(item, request -> PrintAccess.respond(Mono.defer(() -> service.get(scope(request), kind, id(request)))))
            .POST(path, request -> write(() -> PrintUpload.create(request, kind)
                .flatMap(input -> service.create(scope(request), kind, input))))
            .PUT(item, request -> write(() -> PrintUpload.update(request, kind)
                .flatMap(input -> service.update(scope(request), kind, id(request), input))))
            .POST(item + "/delete", request -> write(() -> PrintUpload.version(request)
                .flatMap(version -> service.delete(scope(request), kind, id(request), version))))
            .POST(item + "/retry-audit", request -> write(() -> PrintUpload.version(request)
                .flatMap(version -> service.retry(scope(request), kind, id(request), version))));
    }

    private Mono<ServerResponse> write(Supplier<Mono<PrintConfigurationService.Summary>> command) {
        return PrintAccess.respond(access.currentActor().then(Mono.defer(command)));
    }

    private static String scope(ServerRequest request) {
        return PrintAccess.id(request.pathVariable("callsignId"));
    }

    private static String id(ServerRequest request) {
        return PrintAccess.id(request.pathVariable("id"));
    }
}
