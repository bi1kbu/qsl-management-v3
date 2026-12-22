package com.bi1kbu.qsl.reference;

import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Objects;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

/** Enabled bureau directory with fields suitable for applicants and callsign owners. */
@Component
public class PublicBureauDirectory {
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;

    public PublicBureauDirectory(ReactiveExtensionClient client, ReferenceOperations operations) {
        this.client = client;
        this.operations = operations;
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Item(String id, String name, String country, String recipient,
                       String addressLine1, String addressLine2, String postalCode) { }
    public record Page(List<Item> items, int page, int size, long total) { }

    public Mono<Page> query(int page, int size, String query) {
        return operations.run(() -> queryWithinGate(page, size, query));
    }

    Mono<Item> findAvailableWithinGate(String id) {
        return client.fetch(Bureau.class, id).filter(PublicBureauDirectory::available).map(PublicBureauDirectory::item);
    }

    Mono<Page> queryWithinGate(int page, int size, String query) {
            if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("页码须大于0，每页条数须为1–100"); }
            String text = InputText.optional(query, "名称或国家／地区", 500);
            var options = ListOptions.builder().andQuery(equal("enabled", "true"))
                .andQuery(equal("deleted", "false")).andQuery(equal("auditPending", "false"));
            var sort = Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name"));
            if (text == null) {
                return client.listBy(Bureau.class, options.build(), PageRequestImpl.of(page, size, sort))
                    .switchIfEmpty(Mono.error(unavailable("卡片局查询未返回结果")))
                    .map(result -> new Page(result.getItems().stream().map(PublicBureauDirectory::item).toList(),
                        page, size, result.getTotal()));
            }
            String key = ReferenceText.key(text);
            options.andQuery(contains("search", key));
            // The shared search index also includes internal service areas. Only public names/countries count here.
            return client.listAll(Bureau.class, options.build(), sort).map(PublicBureauDirectory::item)
                .filter(value -> ReferenceText.key(Objects.toString(value.name(), "")).contains(key)
                    || ReferenceText.key(Objects.toString(value.country(), "")).contains(key))
                .collectList().map(values -> new Page(values.stream().skip((long) (page - 1) * size).limit(size).toList(),
                    page, size, values.size()));
    }

    private static Item item(Bureau bureau) {
        var spec = bureau.getSpec();
        if (!available(bureau)) {
            throw unavailable("卡片局名录暂不可用，请稍后重试");
        }
        return new Item(bureau.getMetadata().getName(), spec.name(), spec.country(), spec.recipient(),
            spec.addressLine1(), spec.addressLine2(), spec.postalCode());
    }

    private static boolean available(Bureau bureau) {
        return bureau.getSpec().enabled() && !bureau.getSpec().deleted() && bureau.getPendingAudit() == null;
    }

    private static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }
}
