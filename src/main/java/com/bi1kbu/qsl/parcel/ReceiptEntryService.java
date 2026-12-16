package com.bi1kbu.qsl.parcel;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.application.ApplicationOperations;
import com.bi1kbu.qsl.application.ApplicationSiteSettingsService;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Resolve the public form once; subsequent requests carry its explicit instance identity. */
@Component
public class ReceiptEntryService {
    private final ReactiveExtensionClient client;
    private final ApplicationOperations operations;
    private final ApplicationSiteSettingsService site;

    public ReceiptEntryService(ReactiveExtensionClient client, ApplicationOperations operations,
                               ApplicationSiteSettingsService site) {
        this.client = client;
        this.operations = operations;
        this.site = site;
    }

    public record Entry(String callsignId, String callsign) { }

    public Mono<Entry> entry(String explicitId) {
        return operations.run(() -> site.resolveWithinOperation(InputText.optional(explicitId, "呼号实例编号", 128))
            .flatMap(scope -> client.fetch(CallsignInstance.class, scope)
                .filter(ReceiptEntryService::available)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "确认入口不可用")))
                .map(instance -> new Entry(scope, instance.getSpec().callsign()))));
    }

    static boolean available(CallsignInstance instance) {
        // Blocking stops new cards; both public receipt methods continue existing deliveries.
        return instance.getMetadata().getDeletionTimestamp() == null && instance.getSpec().ready();
    }
}
