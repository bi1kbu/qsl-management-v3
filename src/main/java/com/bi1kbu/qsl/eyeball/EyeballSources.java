package com.bi1kbu.qsl.eyeball;

import com.bi1kbu.qsl.api.InputText;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Read-only source boundary. Callers check their own read or P03 operation permission. */
@Component
public class EyeballSources {
    private final ReactiveExtensionClient client;

    public EyeballSources(ReactiveExtensionClient client) { this.client = client; }

    public Mono<EyeballExchange> requireExisting(String callsignId, String id) {
        return Mono.defer(() -> client.fetch(EyeballExchange.class, InputText.required(id, "眼球交换登记ID", 100))
            .filter(value -> value.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "本实例中不存在此眼球交换登记"))));
    }

    /** Caller holds CardOperations through source selection and Card creation. */
    public Mono<EyeballExchange> requireForCard(String callsignId, String id, Long expectedVersion) {
        return Mono.defer(() -> {
            if (expectedVersion == null || expectedVersion < 0) {
                throw InputText.invalid("须提供当前眼球交换登记版本");
            }
            return requireExisting(callsignId, id).map(value -> {
                if (!expectedVersion.equals(value.getMetadata().getVersion())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "眼球交换登记已修改，请重新读取");
                }
                if (value.getPendingAudit() != null) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "眼球交换登记尚有审计待补记，请先补记");
                }
                return value;
            });
        });
    }
}
