package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.reference.EquipmentCatalogFile;
import com.bi1kbu.qsl.reference.EquipmentService;
import com.bi1kbu.qsl.reference.ReferenceDataTransfer;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpStatus;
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
public class ReferenceTransferEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final EquipmentService equipment;
    private final ReferenceDataTransfer transfer;

    public ReferenceTransferEndpoint(AccessControl access, EquipmentService equipment, ReferenceDataTransfer transfer) {
        this.access = access;
        this.equipment = equipment;
        this.transfer = transfer;
    }

    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/equipment-catalog", request -> administrator().flatMap(equipment::exportCatalog)
                .flatMap(file -> download(file, "qsl-equipment-catalog.json")))
            .POST("/equipment-catalog", request -> administrator()
                .flatMap(actor -> upload(request).flatMap(file -> equipment.importCatalog(actor, file)))
                .flatMap(ReferenceTransferEndpoint::result))
            .GET("/reference-transfers/bureaus", request -> administrator().flatMap(transfer::exportBureaus)
                .flatMap(file -> download(file, "qsl-bureaus.json")))
            .POST("/reference-transfers/bureaus", request -> administrator()
                .flatMap(actor -> upload(request).flatMap(file -> transfer.importBureaus(actor, file)))
                .flatMap(ReferenceTransferEndpoint::result))
            .GET("/reference-transfers/profiles", request -> administrator().flatMap(transfer::exportProfiles)
                .flatMap(file -> download(file, "qsl-shared-profiles.json")))
            .POST("/reference-transfers/profiles", request -> administrator()
                .flatMap(actor -> upload(request).flatMap(file -> transfer.importProfiles(actor, file)))
                .flatMap(ReferenceTransferEndpoint::result))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private Mono<Actor> administrator() {
        return access.currentActor().filter(Actor::superuser)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要超级管理员权限")));
    }

    private static Mono<ServerResponse> download(byte[] file, String filename) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
            .header("Content-Disposition", ContentDisposition.attachment().filename(filename).build().toString())
            .bodyValue(file);
    }

    private static Mono<ServerResponse> result(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }

    private static Mono<byte[]> upload(ServerRequest request) {
        if (request.headers().contentLength().orElse(0) > EquipmentCatalogFile.MAX_BYTES) { return Mono.error(tooLarge()); }
        return DataBufferUtils.join(request.bodyToFlux(DataBuffer.class), EquipmentCatalogFile.MAX_BYTES)
            .onErrorMap(DataBufferLimitException.class, error -> tooLarge())
            .map(buffer -> {
                try {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    return bytes;
                } finally { DataBufferUtils.release(buffer); }
            }).switchIfEmpty(Mono.error(InputText.invalid("请选择资料文件")));
    }

    private static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "资料文件不能超过 8 MiB");
    }
}
