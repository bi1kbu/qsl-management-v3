package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.adif.AdifFieldCatalog;
import com.bi1kbu.qsl.callsign.ContestPreset;
import com.bi1kbu.qsl.qso.AdifValues;
import com.bi1kbu.qsl.security.AccessControl;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class QsoFieldEndpoint implements CustomEndpoint {
    private static final Map<String, String> PRESET_FIELD_TYPES = presetFieldTypes();
    private final AccessControl access;

    public QsoFieldEndpoint(AccessControl access) {
        this.access = access;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/qso-field-options", request -> access.currentActor()
                .then(json(AdifValues.options())))
            .GET("/contest-field-catalog", request -> access.currentActor()
                .then(json(PRESET_FIELD_TYPES)))
            .GET("/activity-preset-default", request -> access.currentActor()
                .then(json(ContestPreset.standardFields())))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> json(error.getStatusCode().value(),
                    new ApiModels.Error(error.getStatusCode().value(),
                        error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static Map<String, String> presetFieldTypes() {
        var types = new LinkedHashMap<>(AdifFieldCatalog.dataTypes());
        // Counterpart antenna already maps to the local QSO. It remains a custom ADIF extension.
        types.putIfAbsent("ANTENNA", "String");
        return Map.copyOf(types);
    }

    private static Mono<ServerResponse> json(Object value) {
        return json(HttpStatus.OK.value(), value);
    }

    private static Mono<ServerResponse> json(int status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
