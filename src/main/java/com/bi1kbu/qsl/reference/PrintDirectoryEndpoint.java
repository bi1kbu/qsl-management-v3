package com.bi1kbu.qsl.reference;

import static com.bi1kbu.qsl.printing.PrintAccess.page;
import static com.bi1kbu.qsl.printing.PrintAccess.respond;
import static com.bi1kbu.qsl.printing.PrintAccess.size;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.printing.PrintAccess;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class PrintDirectoryEndpoint implements CustomEndpoint {
    private final PrintAccess access;
    private final PrintDirectoryService directory;

    public PrintDirectoryEndpoint(PrintAccess access, PrintDirectoryService directory) {
        this.access = access;
        this.directory = directory;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/print-addresses", request -> respond(access.currentActor().flatMap(actor ->
                directory.addresses(actor, request.queryParam("keyword").orElse(null), page(request), size(request)))))
            .GET("/print-addresses/{addressId}", request -> respond(access.currentActor().flatMap(actor -> {
                var profiles = request.queryParams().get("profileId");
                if (profiles == null || profiles.size() != 1) {
                    throw InputText.invalid("须提供一个 profileId 参数");
                }
                return directory.address(actor, InputText.required(profiles.getFirst(), "档案编号", 253),
                    InputText.required(request.pathVariable("addressId"), "地址编号", 253));
            })))
            .GET("/print-bureaus", request -> respond(access.currentActor().flatMap(actor ->
                directory.bureaus(actor, request.queryParam("keyword").orElse(null), page(request), size(request)))))
            .GET("/print-bureaus/{bureauId}", request -> respond(access.currentActor().flatMap(actor ->
                directory.bureau(actor, InputText.required(request.pathVariable("bureauId"), "卡片局编号", 253)))))
            .build();
    }
}
