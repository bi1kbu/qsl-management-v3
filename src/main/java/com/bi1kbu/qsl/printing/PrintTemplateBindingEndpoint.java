package com.bi1kbu.qsl.printing;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.printing.PrintTemplateBindingService.Create;
import com.bi1kbu.qsl.printing.PrintTemplateBindingService.Target;
import com.fasterxml.jackson.databind.JsonNode;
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
public class PrintTemplateBindingEndpoint implements CustomEndpoint {
    private final PrintAccess access;
    private final PrintTemplateBindingService service;

    PrintTemplateBindingEndpoint(PrintAccess access, PrintTemplateBindingService service) {
        this.access = access;
        this.service = service;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        String path = "/print-instances/{callsignId}/template-bindings";
        String item = path + "/{id}";
        return RouterFunctions.route()
            .GET(path, request -> PrintAccess.respond(Mono.defer(() -> service.list(scope(request)))))
            .POST(path, request -> write(() -> PrintUpload.body(request, 4096).flatMap(root -> {
                PrintDocument.object(root, "关联请求", "requestId", "cardDesignId", "cardType",
                    "templateId", "templateVersion", "designLayoutKey");
                Card.Type type;
                try { type = Card.Type.valueOf(PrintDocument.text(root, "cardType")); }
                catch (IllegalArgumentException invalid) { throw InputText.invalid("不支持的卡片类型"); }
                var input = new Create(PrintDocument.text(root, "requestId"),
                    PrintAccess.id(PrintDocument.text(root, "cardDesignId")), type, target(root));
                return service.create(scope(request), input);
            })))
            .PUT(item, request -> write(() -> PrintUpload.body(request, 4096).flatMap(root -> {
                PrintDocument.object(root, "确认请求", "version", "templateId", "templateVersion", "designLayoutKey");
                return service.update(scope(request), id(request), PrintUpload.version(root, "version"), target(root));
            })))
            .POST(item + "/delete", request -> write(() -> PrintUpload.version(request)
                .flatMap(version -> service.delete(scope(request), id(request), version))))
            .POST(item + "/retry-audit", request -> write(() -> PrintUpload.version(request)
                .flatMap(version -> service.retry(scope(request), id(request), version))))
            .build();
    }

    private Mono<ServerResponse> write(Supplier<Mono<PrintTemplateBindingService.Summary>> command) {
        return PrintAccess.respond(access.currentActor().then(Mono.defer(command)));
    }

    private static Target target(JsonNode root) {
        return new Target(PrintAccess.id(PrintDocument.text(root, "templateId")),
            PrintUpload.version(root, "templateVersion"), PrintDocument.text(root, "designLayoutKey"));
    }

    private static String scope(ServerRequest request) {
        return PrintAccess.id(request.pathVariable("callsignId"));
    }

    private static String id(ServerRequest request) {
        return PrintAccess.id(request.pathVariable("id"));
    }
}
